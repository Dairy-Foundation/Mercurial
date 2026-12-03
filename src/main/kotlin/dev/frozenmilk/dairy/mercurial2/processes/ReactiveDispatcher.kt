package dev.frozenmilk.dairy.mercurial2.processes

import dev.frozenmilk.dairy.mercurial2.processes.ExitReason.*
import dev.frozenmilk.dairy.mercurial2.processes.Reactive.SchedulingState.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

class ReactiveDispatcher(val name: String, val workerThreads: Int, val processCapacity: Int) {
    companion object {
        // TODO: tune these numbers
        // 1 ms
        const val SLICE = 1_000_000L

        // TODO: maybe have this adapt
        // 20 micro seconds
        const val SPIN = 20_000L
    }

    inner class Worker(i: Int) : Thread("reactive-worker-$name-$i") {
        private var runNext: Reactive? = null

        // TODO: needs to not start at 0
        @JvmSynthetic
        private var sliceEnd = 0L

        private val _reactive = AtomicReference<Reactive?>(null)

        val reactive
            get() = _reactive.get()

        private fun takeNext(): Reactive? {
            // try to stay on the hot path
            runNext?.let { next ->
                runNext = null
                // if we still have time, stay hot
                if (System.nanoTime() < sliceEnd) return next
                // or we are out of time, we will play fair
                shared.offer(next)
            }

            // otherwise, nothing on the hot path, check the shared queue
            shared.poll()?.let { next ->
                sliceEnd = System.nanoTime() + SLICE
                return next
            }

            // TODO: consider only spinning if just finished doing work
            if (spinning.compareAndSet(false, true)) {
                val until = System.nanoTime() + SPIN

                while (System.nanoTime() < until) {
                    shared.poll()?.let { next ->
                        spinning.lazySet(false)
                        sliceEnd = System.nanoTime() + SLICE
                        return next
                    }
                }

                spinning.lazySet(false)
            }

            parked.add(this)
            // one last attempt
            shared.poll()?.let { next ->
                parked.remove(this)
                sliceEnd = System.nanoTime() + SLICE
                return next
            }
            // go to sleep
            LockSupport.park(this)
            // we will resume here when unparked
            parked.remove(this)
            return null
        }

        internal fun scheduleLocal(r: Reactive) {
            if (reactive === r) {
                requeueAtTail(r)
                return
            }
            runNext?.let { next ->
                shared.offer(next)
                signalWork()
            }
            runNext = r
        }

        private fun runTurn(r: Reactive) {
            val before = System.nanoTime()
            if (!r.alive) return
            try {
                r.runUntil(sliceEnd)
            }
            catch (_: ProcessKilled) {
                r._exit(Killed)
                return
            }
            catch (e: Throwable) {
                r._exit(Failed(e))
                return
            }
            val duration = System.nanoTime() - before
            if (duration > 5_000_000L) {
                // TODO:
                //reportSlow(r, duration)
            }
        }

        override fun run() {
            while (alive.get()) {
                val r = takeNext() ?: continue
                _reactive.lazySet(r)
                runTurn(r)
            }
        }
    }

    private val alive = AtomicBoolean(true)

    private val shared = ArrayBlockingQueue<Reactive>(processCapacity)
    private val spinning = AtomicBoolean()
    private val parked = ArrayBlockingQueue<Worker>(workerThreads)
    private val size = AtomicInteger(0)

    @JvmSynthetic
    internal fun increment() {
        if (size.incrementAndGet() > processCapacity) {
            size.decrementAndGet()
            throw IllegalStateException("The dispatcher does not have the capacity for the number of processes used by the program. Increase the capacity.")
        }
    }

    @JvmSynthetic
    internal fun decrement() {
        size.decrementAndGet()
    }

    @Suppress("unused")
    private val workers = List(workerThreads) { i ->
        Worker(i).apply {
            isDaemon = true
            start()
        }
    }

    internal fun dispatch(r: Reactive) {
        val w = Thread.currentThread() as? Worker
        if (w != null) w.scheduleLocal(r)
        else requeueAtTail(r)
    }

    private fun requeueAtTail(r: Reactive) {
        shared.offer(r)
        signalWork()
    }

    private fun signalWork() {
        if (spinning.get()) return
        parked.poll()?.let(LockSupport::unpark)
    }
}
