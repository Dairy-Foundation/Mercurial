package dev.frozenmilk.dairy.mercurial.processes

import dev.frozenmilk.dairy.mercurial.messaging.MPSC
import java.util.concurrent.locks.LockSupport

/**
 * A thread that runs one or more [Adapter]s, in the order they joined.
 *
 * Each pass: accept joining adapters (running their setup), then step every adapter that is due
 * or was woken, removing any that exited, then park until the earliest deadline or a wake.
 *
 * If any adapter's setup or step throws, every adapter on the host exits:
 * the culprit with [ExitReason.Failed], the others with [ExitReason.HostFailed].
 * The host itself carries on, so new adapters can join it.
 *
 * The arrays are confined to the host's thread; joining goes through a queue,
 * and wakes through each adapter's pending flag plus the host's dirty flag.
 */
class Host @JvmOverloads constructor(
    val name: String,
    priority: Int = Thread.NORM_PRIORITY,
    private val time: TimeSource = TimeSource.Monotonic,
    private val reporter: Runtime.Reporter = Runtime.Reporter.STDERR,
) {
    private inner class HostThread : Thread("$name-host"), ProcessThread {
        override val currentProcess: Process?
            get() = current

        override fun run() = runHost()
    }

    // host thread only
    private var adapters = arrayOfNulls<Adapter>(4)
    private var deadlines = LongArray(4)
    private var count = 0

    // cross-thread
    private val joining = MPSC<Adapter>()

    @Volatile
    private var running = true

    /**
     * Some adapter was woken, or one is joining.
     */
    @Volatile
    private var dirty = false

    @Volatile
    private var parked = false

    /**
     * The adapter whose code is running, for the context check, kills and the sampler.
     */
    @Volatile
    private var current: Adapter? = null

    /**
     * Incremented each time an adapter's code starts running. Read by the sampler.
     */
    @Volatile
    @JvmSynthetic
    internal var stepSeq = 0L

    /**
     * When the running adapter's code started ([System.nanoTime]), or 0 between steps.
     */
    @Volatile
    @JvmSynthetic
    internal var stepStartedAt = 0L

    @get:JvmSynthetic
    internal val runningAdapter: Adapter?
        get() = current
    private val lock = Any()

    // host thread only: the adapter whose setup or step threw, recorded before current is cleared
    private var culprit: Adapter? = null

    @get:JvmSynthetic
    internal val thread: Thread = HostThread().apply {
        this.priority = priority
        isDaemon = true
    }

    @JvmSynthetic
    internal fun join(adapter: Adapter) {
        joining.send(adapter)
        signal()
    }

    /**
     * Any thread. Set dirty before reading parked; the host sets parked before reading dirty.
     */
    @JvmSynthetic
    internal fun signal() {
        dirty = true
        if (parked) LockSupport.unpark(thread)
    }

    /**
     * Interrupts [adapter]'s code only if it is the one running, so the interrupt can't reach another.
     */
    @JvmSynthetic
    internal fun interrupt(adapter: Adapter) {
        synchronized(lock) { if (current === adapter) thread.interrupt() }
    }

    /**
     * Stops the host after its current pass. Adapters still on it don't run again.
     */
    fun shutdown() {
        running = false
        LockSupport.unpark(thread)
    }

    private fun enter(adapter: Adapter) {
        synchronized(lock) { current = adapter }
        stepSeq++
        stepStartedAt = System.nanoTime()
    }

    private fun leave() {
        stepStartedAt = 0L
        synchronized(lock) { current = null }
        // any interrupt was meant for the adapter that just ran
        Thread.interrupted()
    }

    private fun runHost() {
        while (running) {
            try {
                loop()
            } catch (t: Throwable) {
                failAll(t)
            }
        }
    }

    private fun loop() {
        while (running) {
            acceptJoins()
            // clear before scanning, so a wake during the scan isn't lost
            dirty = false

            var i = 0
            while (i < count) {
                val adapter = adapters[i]!!
                val woken = adapter.pending
                if (woken) adapter.pending = false
                val now = time.nanos()
                if (woken || deadlines[i] <= now) {
                    enter(adapter)
                    try {
                        deadlines[i] = adapter.runStep(now)
                    } catch (t: Throwable) {
                        // a kill may interrupt a blocked step: that ends only this adapter
                        if (adapter.killing) adapter.exitInternal(ExitReason.Killed)
                        else {
                            culprit = adapter
                            throw t
                        }
                    } finally {
                        leave()
                    }
                }
                if (adapter.exited) {
                    removeAt(i)
                    continue
                }
                i++
            }

            val next = earliestDeadline()
            parked = true
            if (!dirty && running) time.parkUntil(this, next)
            parked = false
        }
    }

    private fun acceptJoins() {
        while (true) {
            val adapter = joining.poll() ?: return
            if (adapter.exited) continue
            if (count == adapters.size) {
                adapters = adapters.copyOf(count * 2)
                deadlines = deadlines.copyOf(count * 2)
            }
            adapter.hostIndex = count
            adapters[count] = adapter
            // due at once
            deadlines[count] = Long.MIN_VALUE
            count++
            enter(adapter)
            try {
                adapter.runSetup()
            } catch (t: Throwable) {
                culprit = adapter
                throw t
            } finally {
                leave()
            }
            if (adapter.exited) removeAt(adapter.hostIndex)
        }
    }

    private fun failAll(t: Throwable) {
        val culprit = culprit
        this.culprit = null
        leave()
        for (i in count - 1 downTo 0) {
            val adapter = adapters[i]!!
            enter(adapter)
            try {
                adapter.exitInternal(
                    if (adapter === culprit) ExitReason.Failed(t)
                    else ExitReason.HostFailed(culprit?.name, t)
                )
            } catch (e: Throwable) {
                reporter.report("host '$name' couldn't exit ${adapter.name}", e)
            } finally {
                leave()
            }
            adapter.hostIndex = -1
            adapters[i] = null
            deadlines[i] = 0L
        }
        count = 0
        if (culprit === null) reporter.report("host '$name' failed", t)
    }

    /**
     * Swap-back removal: the last adapter moves into the gap.
     */
    private fun removeAt(i: Int) {
        val removed = adapters[i]!!
        val last = --count
        adapters[i] = adapters[last]
        deadlines[i] = deadlines[last]
        adapters[i]!!.hostIndex = i
        adapters[last] = null
        deadlines[last] = 0L
        removed.hostIndex = -1
    }

    private fun earliestDeadline(): Long {
        var earliest = Long.MAX_VALUE
        for (i in 0 until count) if (deadlines[i] < earliest) earliest = deadlines[i]
        return earliest
    }

    init {
        thread.start()
    }

    override fun toString() = name
}
