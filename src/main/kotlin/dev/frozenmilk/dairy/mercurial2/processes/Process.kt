package dev.frozenmilk.dairy.mercurial2.processes

import dev.frozenmilk.dairy.mercurial2.Mercurial
import dev.frozenmilk.dairy.mercurial2.messaging.AddSub
import dev.frozenmilk.dairy.mercurial2.messaging.Adopt
import dev.frozenmilk.dairy.mercurial2.messaging.ControlMessage
import dev.frozenmilk.dairy.mercurial2.messaging.Down
import dev.frozenmilk.dairy.mercurial2.messaging.Kill
import dev.frozenmilk.dairy.mercurial2.messaging.LinkDown
import dev.frozenmilk.dairy.mercurial2.messaging.MPSCSink
import dev.frozenmilk.dairy.mercurial2.messaging.Port
import dev.frozenmilk.dairy.mercurial2.messaging.SignalSource
import dev.frozenmilk.dairy.mercurial2.messaging.Sink
import dev.frozenmilk.dairy.mercurial2.messaging.SinkOrPort
import dev.frozenmilk.dairy.mercurial2.messaging.Source
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.Volatile

sealed class Process(val name: String, val scope: Scope) {
    sealed class Status
    data class New(val window: BuildWindow) : Status()
    object Alive : Status()

    companion object {
        @JvmField
        val Alive: Alive = Process.Alive
    }

    //
    // lifecycle
    //

    private val _status = AtomicReference<Status>(New(BuildWindow.current))
    val monitors = SignalSource<Down>(this, "monitors")

    @get:JvmName("status")
    val status: Status
        get() = _status.get()

    @get:JvmName("alive")
    val alive
        get() = status !is ExitReason

    @get:JvmName("exited")
    val exited
        get() = status is ExitReason

    var scopeIndex = scope.register(this)
        internal set

    private var suppressControlApplication = false

    open fun kill() {
        sendControl(Kill)
    }

    @JvmSynthetic
    internal fun check() {
        sinksAndPorts.forEach { port ->
            if (port !is Port<*>) return@forEach
            port.check()
        }
    }

    @JvmSynthetic
    internal fun start() {
        _status.lazySet(Alive)
        val _ = updateInterest(interest and (1L shl control.slot))
        // we wake all processes when they are started,
        // so that they start to do stuff and are warmed up
        wake()
    }

    /**
     * Something of interest to this process has arrived
     */
    @JvmSynthetic
    internal abstract fun wake()

    fun inContext(): Boolean = Mercurial.currentProcess === this || when (val status = status) {
        is New -> BuildWindow.current === status.window
        else -> false
    }

    fun checkInContext(what: String) =
        check(inContext()) { "only $name may $what, from its own turn or before it starts" }

    @Suppress("FunctionName")
    internal fun _exit(reason: ExitReason) {
        val status = _status.get()
        if (status is ExitReason) return
        if (!_status.compareAndSet(status, reason)) return
        val _ = updateInterest(0L)
        val _ = suppressControlMessages {
            val _ = monitors.deliverAll(Down(this, reason))
            sources?.forEach(Source<*>::close)
            sources?.clear()
        }
        sources = null
        applyControl()
        scope.exited(this)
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
    private var sources: ArrayList<Source<*>>? = null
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

    protected fun <MSG : Any> publish(source: Source<MSG>, event: MSG) {
        check(source.owner !== this || !inContext()) {
            "only process ${source.owner.name} may publish to ${source.name}, during its own turn"
        }
        if (source.deliverAll(event)) onLastSubscriber(source)
    }

    protected open fun onFirstSubscriber(source: Source<*>) {}
    protected open fun onLastSubscriber(source: Source<*>) {}

    // on Process, owner context only
    protected fun close(source: Source<*>) {
        checkInContext("close a source")
        require(source.owner === this) { "only process '${source.owner}' can close source '$name'" }
        source.close()
        applyControl()
        sources?.remove(source)
    }

    //
    // control messages inboxes
    //

    private val control: MPSCSink<ControlMessage> = MPSCSink(this)

    @JvmSynthetic
    internal fun sendControl(message: ControlMessage) = control.send(message)

    @JvmSynthetic
    internal inline fun <T> suppressControlMessages(f: () -> T): T =
        if (suppressControlApplication) f()
        else try {
            suppressControlApplication = true
            f()
        } finally {
            suppressControlApplication = false
        }

    @JvmSynthetic
    internal fun applyControl() {
        if (suppressControlApplication || control.isEmpty()) return
        while (true) {
            when (val m = control.poll() ?: break) {
                is LinkDown -> _exit(m.reason)
                Kill -> _exit(ExitReason.Killed)
                is Adopt -> {
                    if (!m.source.open) continue
                    if (!alive) {
                        m.source.close()
                        continue
                    }
                    if (sources === null) sources = ArrayList()
                    sources?.add(m.source)
                }

                is AddSub<*> -> {
                    if (!alive) continue
                    if (m.attach()) onFirstSubscriber(m.subscription.source)
                }
            }
        }
    }

    override fun toString() = name
}
