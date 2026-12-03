package dev.frozenmilk.dairy.mercurial2.processes

import dev.frozenmilk.dairy.mercurial2.messaging.MPSC
import java.util.concurrent.locks.LockSupport
import kotlin.math.min

class Host(val name: String, priority: Int, private val time: TimeSource) {
    // host thread only
    @JvmSynthetic
    internal val thread = Thread(::run, "$name-host").apply {
        this.priority = priority
        this.isDaemon = true
    }
    private var adapters = arrayOfNulls<Adapter>(4)
    private var deadlines = LongArray(4)
    private var count = 0

    internal sealed class ControlMessage
    internal class Join(val adapter: Adapter) : ControlMessage()
    internal class Leave(val adapter: Adapter) : ControlMessage()

    // cross-thread
    private val control = MPSC<ControlMessage>()

    @Volatile
    var alive = true

    // some adapter was woken, or control work arrived
    @Volatile
    var dirty = false
        @JvmSynthetic
        internal set

    @Volatile
    @JvmSynthetic
    internal var parked = false

    // the adapter whose step is running, for kill and the sampler
    @Volatile
    internal var current: Adapter? = null
    private val lock = Any()

    private fun removeAt(i: Int) {
        val toRemove = adapters[i]!!
        val last = adapters[--count]!!
        val lastDeadline = deadlines[count]
        adapters[count] = null
        deadlines[count] = 0L
        toRemove.hostIndex = -1
        last.hostIndex = i
        adapters[i] = last
        deadlines[i] = lastDeadline
    }

    private fun earliestDeadline(): Long {
        var i = 0
        var earliestDeadline = Long.MAX_VALUE
        while (i < count) {
            earliestDeadline = min(earliestDeadline, deadlines[i])
            i++
        }
        return earliestDeadline
    }

    private fun applyControl() {
        if (control.isEmpty()) return
        while (true) {
            when (val m = control.poll() ?: break) {
                is Join -> {
                    m.adapter.setup()
                    if (count == adapters.size) {
                        adapters = adapters.copyOf(count * 2)
                        deadlines = deadlines.copyOf(count * 2)
                    }
                    adapters[count] = m.adapter
                    deadlines[count++] = 0L
                }

                is Leave -> retire(m.adapter, ExitReason.Killed)
            }
        }
    }

    private fun retire(adapter: Adapter, reason: ExitReason) {
        try {
            adapter.teardown()
        } finally {
            adapter._exit(reason)
            removeAt(adapter.hostIndex)
        }
    }

    private fun run() {
        while (alive) {
            // Join: setup() then due now; Leave: teardown() then finish()
            applyControl()
            // clear before scanning, so a wake during the scan isn't lost
            dirty = false

            var i = 0
            while (i < count) {
                val a = adapters[i]!!
                val woken = a.pending
                if (woken) a.pending = false
                val now = time.nanos()
                if (woken || deadlines[i] <= now) {
                    synchronized(lock) { current = a }
                    try {
                        a.applyControl()
                        if (!a.alive) {
                            retire(a, ExitReason.Killed)
                            continue
                        }
                        deadlines[i] = a.step(now)
                    } finally {
                        synchronized(lock) { current = null }
                    }
                }
                i++
            }

            val next = earliestDeadline()
            parked = true
            if (!dirty) LockSupport.parkUntil(next)
            parked = false
        }
    }

    init {
        thread.start()
    }
}
