package dev.frozenmilk.dairy.mercurial.processes

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/**
 * Runs [Reactive] turns on a small pool of worker threads.
 *
 * A reactive is in the run queue at most once (only the idle to scheduled transition enqueues it),
 * so the queue never holds more entries than there are reactives:
 * [capacity] is checked when a reactive is created, and dispatching never fails or blocks.
 *
 * A turn can't be interrupted, so a handler that never returns holds its worker.
 * The runtime's sampler routes around that: it moves the stuck worker's run-next reactive back to the
 * shared queue, and starts a replacement worker, up to [maxExtraWorkers] above [workerThreads].
 * When a stuck turn finally returns, a worker retires if the pool is above its target size.
 */
class ReactiveDispatcher @JvmOverloads constructor(
    val name: String,
    val workerThreads: Int = 2,
    val capacity: Int = 1024,
    val maxExtraWorkers: Int = 2,
) {
    companion object {
        /**
         * The timeslice a turn (and the run-next chain it starts) may use: 1 ms.
         */
        const val SLICE = 1_000_000L

        /**
         * How long one idle worker spins before parking: 20 µs.
         */
        const val SPIN = 20_000L
    }

    inner class Worker internal constructor(i: Int) : Thread("$name-worker-$i"), ProcessThread {
        @JvmSynthetic
        internal val pool = this@ReactiveDispatcher

        @Volatile
        private var current: Reactive? = null

        override val currentProcess: Process?
            get() = current

        /**
         * Incremented at every turn start. Read by the sampler to tell one long turn from several short ones.
         */
        @Volatile
        var turnSeq = 0L
            private set

        /**
         * When the current turn started ([System.nanoTime]), or 0 between turns.
         */
        @Volatile
        var turnStartedAt = 0L
            private set

        /**
         * The reactive this worker runs next while its slice lasts.
         * Atomic only so the sampler can rescue it from a stuck worker.
         */
        @JvmSynthetic
        internal val runNext = AtomicReference<Reactive?>()

        // worker-confined
        private var sliceEnd = 0L

        private fun takeNext(): Reactive? {
            // stay on the hot path while the slice lasts
            runNext.getAndSet(null)?.let { next ->
                if (System.nanoTime() < sliceEnd) return next
                // out of time: play fair
                requeueAtTail(next)
            }

            shared.poll()?.let { return fresh(it) }

            // at most one spinner
            if (spinning.compareAndSet(false, true)) {
                val until = System.nanoTime() + SPIN
                while (System.nanoTime() < until) {
                    val next = shared.poll()
                    if (next !== null) {
                        spinning.set(false)
                        // there may be more: let another worker look
                        signalWork()
                        return fresh(next)
                    }
                }
                spinning.set(false)
            }

            // register as parked before the final check, so a dispatch either sees us or we see it
            val _ = parked.offer(this)
            shared.poll()?.let { next ->
                val _ = parked.remove(this)
                return fresh(next)
            }
            if (!alive.get()) return null
            LockSupport.park(this)
            val _ = parked.remove(this)
            return null
        }

        private fun fresh(next: Reactive): Reactive {
            sliceEnd = System.nanoTime() + SLICE
            return next
        }

        @JvmSynthetic
        internal fun scheduleLocal(r: Reactive) {
            runNext.getAndSet(r)?.let(::requeueAtTail)
        }

        private fun runTurn(r: Reactive) {
            current = r
            turnSeq++
            val start = System.nanoTime()
            turnStartedAt = start
            var requeue = false
            try {
                requeue = r.runTurn(sliceEnd)
            } catch (_: ProcessKilled) {
                r.exitInternal(ExitReason.Killed)
            } catch (t: Throwable) {
                r.exitInternal(ExitReason.Failed(t))
            } finally {
                turnStartedAt = 0L
                current = null
            }
            if (requeue) requeueAtTail(r)
            overruns?.turnFinished(r, start, System.nanoTime())
        }

        /**
         * @return true if this worker should retire, because the pool is above its target size
         */
        private fun shouldRetire(): Boolean {
            while (true) {
                val n = live.get()
                if (n <= workerThreads) return false
                if (live.compareAndSet(n, n - 1)) return true
            }
        }

        override fun run() {
            try {
                while (alive.get()) {
                    val r = takeNext() ?: continue
                    runTurn(r)
                    if (shouldRetire()) return
                }
            } finally {
                val _ = workers.remove(this)
                // anything it was about to run goes back to the others
                runNext.getAndSet(null)?.let(::requeueAtTail)
            }
        }
    }

    private val alive = AtomicBoolean(true)
    private val shared = ArrayBlockingQueue<Reactive>(capacity)
    private val spinning = AtomicBoolean()
    private val parked = ArrayBlockingQueue<Worker>(workerThreads + maxExtraWorkers)
    private val size = AtomicInteger(0)
    private val live = AtomicInteger(0)
    private val nextIndex = AtomicInteger(0)

    /**
     * Set by the runtime: receives every finished turn, to report slow ones.
     */
    @Volatile
    @JvmSynthetic
    internal var overruns: Overruns? = null

    /**
     * The number of live reactives using this dispatcher.
     */
    val reactives: Int
        get() = size.get()

    @JvmSynthetic
    internal fun increment() {
        if (size.incrementAndGet() > capacity) {
            size.decrementAndGet()
            throw IllegalStateException("dispatcher '$name' is full ($capacity reactives): raise its capacity")
        }
    }

    @JvmSynthetic
    internal fun decrement() {
        size.decrementAndGet()
    }

    private val workers = CopyOnWriteArrayList<Worker>()

    /**
     * The current workers, for the sampler.
     */
    @get:JvmSynthetic
    internal val workerSnapshot: List<Worker>
        get() = workers

    private fun startWorker() {
        val worker = Worker(nextIndex.getAndIncrement())
        worker.isDaemon = true
        workers += worker
        worker.start()
    }

    init {
        repeat(workerThreads) {
            val _ = live.incrementAndGet()
            startWorker()
        }
    }

    /**
     * Starts a replacement for a stuck worker.
     *
     * @return false if the pool is already at its cap
     */
    @JvmSynthetic
    internal fun addReplacement(): Boolean {
        while (true) {
            val n = live.get()
            if (n >= workerThreads + maxExtraWorkers) return false
            if (live.compareAndSet(n, n + 1)) {
                startWorker()
                return true
            }
        }
    }

    /**
     * Moves a stuck worker's run-next reactive back to the shared queue.
     */
    @JvmSynthetic
    internal fun rescue(worker: Worker) {
        worker.runNext.getAndSet(null)?.let(::requeueAtTail)
    }

    @JvmSynthetic
    internal fun dispatch(r: Reactive) {
        val w = Thread.currentThread() as? Worker
        if (w !== null && w.pool === this) w.scheduleLocal(r)
        else requeueAtTail(r)
    }

    private fun requeueAtTail(r: Reactive) {
        check(shared.offer(r)) { "run queue overflow: a reactive was queued twice" }
        signalWork()
    }

    private fun signalWork() {
        if (spinning.get()) return
        parked.poll()?.let(LockSupport::unpark)
    }

    /**
     * Stops the workers after their current turns. Reactives still queued don't run.
     */
    fun shutdown() {
        alive.set(false)
        workers.forEach(LockSupport::unpark)
    }
}
