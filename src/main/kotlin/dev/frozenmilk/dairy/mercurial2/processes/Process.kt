package dev.frozenmilk.dairy.mercurial2.processes

import dev.frozenmilk.dairy.mercurial2.messaging.Port
import dev.frozenmilk.dairy.mercurial2.messaging.Sink
import dev.frozenmilk.dairy.mercurial2.messaging.SinkOrPort
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.Volatile

sealed class Process(val name: String, val scope: Scope) {
    //
    // lifecycle
    //

    private val _exitReason = AtomicReference<ExitReason?>(null)

    val exitReason: ExitReason?
        get() = _exitReason.get()

    val alive
        get() = exitReason === null

    @Volatile
    internal var killRequested = false
        private set

    var scopeIndex = scope.register(this)
        internal set

    open fun kill() {
        killRequested = true
        wake()
    }

    /**
     * Something of interest to this process has arrived
     */
    internal abstract fun wake()

    internal abstract fun inContext(): Boolean

    internal fun checkInContext(what: String) =
        check(inContext()) { "only $name may $what, from its own turn or before it starts" }

    internal fun finish(reason: ExitReason) {
        if(!_exitReason.compareAndSet(null, reason)) return
        val _ = updateInterest(0L)
        scope.exited(this)
        monitors.exited(reason)
    }

    //
    // inboxing
    //

    /**
     * Bit i set = a message on slot i wakes this process.
     * Read by senders; written only by the owner.
     */
    @Volatile
    var interest = 0L
        private set
    private val sinksAndPorts = arrayOfNulls<SinkOrPort<*>>(64)
    private var usedSlots = 0L

    @JvmSynthetic
    internal fun claimSink(sink: Sink<*>): Int {
        checkInContext("create a sink")
        val free = usedSlots.inv()
        check(free != 0L) { "$name already owns 64 sinks" }
        // finds the number of used bits (remember java is big endian)
        val slot = free.countTrailingZeroBits()
        // record slot was used
        usedSlots = usedSlots or (1L shl slot)
        sinksAndPorts[slot] = sink
        return slot
    }

    @JvmSynthetic
    internal fun claimPort(port: Port<*>) {
        checkInContext("create a port")
        sinksAndPorts[port.sink.slot] = port
    }

    @JvmSynthetic
    internal fun releaseSink(slot: Int) {
        checkInContext("release a sink")
        // mask for all but the released slot
        val keep = (1L shl slot).inv()
        val _ = updateInterest(interest and keep)
        usedSlots = usedSlots and keep
        (sinksAndPorts[slot] as? Port<*>)?.deactivateAll()
        sinksAndPorts[slot] = null
    }

    @JvmSynthetic
    internal fun sink(slot: Int): Sink<*>? = when (val sinkOrPort = sinksAndPorts[slot]) {
        is Sink<*> -> sinkOrPort
        is Port<*> -> sinkOrPort.sink
        null -> null
    }

    /**
     * Owner context only. Returns true if a newly listened inbox already holds data.
     * The volatile store comes before the loads in hasPending(); a sender's slot claim is a
     * CAS before its volatile read of interest. So one side always sees the other.
     */
    @JvmSynthetic
    internal fun updateInterest(mask: Long): Boolean {
        // new interests
        val added = mask and interest.inv()
        interest = mask
        var bits = added
        while (bits != 0L) {
            val sink = sink(bits.countTrailingZeroBits())
            // see if any of the added sinks has mail
            if (sink !== null && sink.isNotEmpty()) return true
            bits = bits and (bits - 1)
        }
        return false
    }

    override fun toString() = name
}
