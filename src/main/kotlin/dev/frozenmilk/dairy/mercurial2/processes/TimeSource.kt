package dev.frozenmilk.dairy.mercurial2.processes

import java.util.concurrent.locks.LockSupport

/**
 * Where processes and hosts get the time from, and how they wait for it to pass.
 *
 * Simulation substitutes its own, so everything that reads or waits on time goes through here.
 */
interface TimeSource {
    /**
     * Monotonic nanoseconds.
     */
    fun nanos(): Long

    /**
     * Parks the calling thread until [deadline] (in [nanos]), an unpark, or a spurious return.
     */
    fun parkUntil(blocker: Any?, deadline: Long) {
        val remaining = deadline - nanos()
        if (remaining > 0) LockSupport.parkNanos(blocker, remaining)
    }

    object Monotonic : TimeSource {
        override fun nanos() = System.nanoTime()
    }

    companion object {
        @JvmField
        val Monotonic = TimeSource.Monotonic
    }
}
