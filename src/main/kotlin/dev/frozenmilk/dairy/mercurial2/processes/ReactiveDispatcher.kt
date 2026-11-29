package dev.frozenmilk.dairy.mercurial2.processes

import dev.frozenmilk.dairy.mercurial2.processes.ExitReason.*
import dev.frozenmilk.dairy.mercurial2.processes.Reactive.SchedulingState.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport


// TODO: a scheduler should take over a thread?
class ReactiveDispatcher(workers: Int, processes: Int) {
    companion object {
        // TODO: tune these numbers
        // 1 ms
        const val SLICE = 1_000_000L

        // TODO: maybe have this adaptive
        // 20 micro seconds
        const val SPIN = 20_000L
    }

    inner class Worker(i: Int) : Thread("reactive-worker-$i") {
        private var runNext: Reactive? = null

        // TODO: needs to not start at 0
        @JvmSynthetic
        private var sliceEnd = 0L
        private var inTurn = false

        private val reactive = AtomicReference<Reactive?>(null)

        fun inContext(reactive: Reactive) = this.reactive.get() === reactive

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
            if (!inTurn) return
            runNext?.let { next ->
                shared.offer(next)
                signalWork()
            }
            runNext = r
        }

        private fun runTurn(r: Reactive) {
            if (!r.alive) return
            val yielded = try {
                r.runUntil(sliceEnd)
            }
            catch (_: ProcessKilled) {
                r.finish(Killed)
                r.state.set(EXITED)
                return
            }
            catch (e: Throwable) {
                r.finish(Failed(e))
                return
            }
            reportIfSlow(r)
            // TODO: what does this mean
            if (r.killRequested) {
                r.finish(Killed)
                return
            }
            // if we yielded then we need to check if we are dirty
            if (yielded) {
                // if we are not dirty, go to idle
                // otherwise, go to scheduled

                if ( // try to set to idle from running
                    !r.state.compareAndSet(RUNNING, IDLE)
                    // if that fails, we must be dirty, check and reschedule
                    && r.state.compareAndSet(DIRTY, SCHEDULED)
                ) requeueAtTail(r)
            }
            // if we didn't yield, we always reschedule
            else {
                r.state.set(SCHEDULED)
                requeueAtTail(r)
            }
        }

        override fun run() {
            while (!stopping) {
                val r = takeNext() ?: continue
                reactive.lazySet(r)
                runTurn(r)
            }
        }
    }

    private val shared = ArrayBlockingQueue<Reactive>(processes)
    private val spinning = AtomicBoolean()
    private val parked = ArrayBlockingQueue<Worker>(workers)

    @Suppress("unused")
    private val workers = List(workers) { i ->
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
