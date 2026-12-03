package dev.frozenmilk.dairy.mercurial.processes

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport

/**
 * Runs [Reactive] turns on a small pool of worker threads.
 *
 * A reactive is in the run queue at most once (only the idle to scheduled transition enqueues it),
 * so the queue never holds more entries than there are reactives:
 * [capacity] is checked when a reactive is created, and dispatching never fails or blocks.
 *
 * A turn can't be interrupted, so a handler that never returns holds its worker:
 * the runtime's sampler reports it, with a stack trace, and killing it is the scope's job.
 */
class ReactiveDispatcher @JvmOverloads constructor(
    val name: String,
    val workerThreads: Int = 2,
    val capacity: Int = 1024,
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

        // worker-confined
        private var runNext: Reactive? = null
        private var sliceEnd = 0L

        private fun takeNext(): Reactive? {
            // stay on the hot path while the slice lasts
            runNext?.let { next ->
                runNext = null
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
            runNext?.let(::requeueAtTail)
            runNext = r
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

        override fun run() {
            while (alive.get()) {
                val r = takeNext() ?: continue
                runTurn(r)
            }
        }
    }

    private val alive = AtomicBoolean(true)
    private val shared = ArrayBlockingQueue<Reactive>(capacity)
    private val spinning = AtomicBoolean()
    private val parked = ArrayBlockingQueue<Worker>(workerThreads)
    private val size = AtomicInteger(0)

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

    /**
     * The workers, for the sampler.
     */
    @get:JvmSynthetic
    internal val workers: List<Worker> = List(workerThreads) { i ->
        Worker(i).apply {
            isDaemon = true
            start()
        }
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
