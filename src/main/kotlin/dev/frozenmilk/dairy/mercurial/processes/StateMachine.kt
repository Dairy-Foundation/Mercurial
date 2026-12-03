package dev.frozenmilk.dairy.mercurial.processes

import dev.frozenmilk.dairy.mercurial.messaging.Handler
import dev.frozenmilk.dairy.mercurial.messaging.Port
import dev.frozenmilk.dairy.mercurial.messaging.SignalSource
import dev.frozenmilk.dairy.mercurial.messaging.Sink

/**
 * A [Reactive] with one current [Mode] at a time.
 *
 * A mode declares its handlers in [Mode.enter] with [Mode.on];
 * switching modes removes every handler the old mode registered,
 * then enters the new one, which registers its own.
 * A switch requested from a handler is applied as soon as that handler returns,
 * before the next message.
 *
 * Built only on [listen], [unlisten] and [defer]: nothing here is privileged.
 */
abstract class StateMachine @JvmOverloads constructor(
    name: String,
    scope: Scope = BuildWindow.current().scope,
) : Reactive(name, scope) {
    abstract class Mode(val label: String) {
        private var machine: StateMachine? = null

        @JvmSynthetic
        internal var mask = 0L

        /**
         * Called when this mode becomes current. Declare its handlers here.
         */
        protected open fun enter(from: Mode?) {}

        /**
         * Called when this mode stops being current, with its handlers still installed.
         * [to] is null when the machine itself exits.
         */
        protected open fun exit(to: Mode?) {}

        /**
         * Handles [sink] with [handler] while this mode is current.
         */
        protected fun <MSG : Any> on(sink: Sink<MSG>, handler: Handler<MSG>) = machine().modeOn(this, sink, handler)
        protected fun <MSG : Any> on(port: Port<MSG>, handler: Handler<MSG>) = machine().modeOn(this, port.sink, handler)

        /**
         * Stops handling [sink] while this mode is current.
         */
        protected fun off(sink: Sink<*>) = machine().modeOff(this, sink)
        protected fun off(port: Port<*>) = machine().modeOff(this, port.sink)

        private fun machine() = checkNotNull(machine) {
            "mode '$label' can only change its handlers while it is current: from enter() or one of its handlers"
        }

        @JvmSynthetic
        internal fun doEnter(machine: StateMachine, from: Mode?) {
            this.machine = machine
            enter(from)
        }

        @JvmSynthetic
        internal fun doExit(to: Mode?) {
            try {
                exit(to)
            } finally {
                machine = null
            }
        }

        override fun toString() = label
    }

    private var current: Mode? = null
    private var pending: Mode? = null

    /**
     * Publishes the current mode's label.
     */
    val currentMode: SignalSource<String> = signalSource("mode", null)

    /**
     * The mode entered when this machine starts.
     */
    protected abstract fun initial(): Mode

    private val applyPending = Runnable {
        val next = pending ?: return@Runnable
        pending = null
        moveTo(next)
    }

    init {
        // the first turn enters the initial mode, before any message is handled
        defer { moveTo(initial()) }
    }

    /**
     * Switches to [next]. From this machine's own code, applied after the current handler returns;
     * from anywhere else, on its next turn. If several switches are requested, the last one wins.
     */
    fun switchTo(next: Mode) {
        if (inContext()) {
            val first = pending === null
            pending = next
            if (first) defer(applyPending)
        } else {
            sendWork { switchTo(next) }
        }
    }

    private fun moveTo(next: Mode) {
        val prev = current
        if (prev === next) return
        if (prev !== null) {
            try {
                prev.doExit(next)
            } finally {
                clear(prev)
            }
        }
        current = next
        next.mask = 0L
        next.doEnter(this, prev)
        publish(currentMode, next.label)
    }

    private fun clear(mode: Mode) {
        var bits = mode.mask
        while (bits != 0L) {
            unlisten(sinkAt(bits.countTrailingZeroBits())!!)
            bits = bits and (bits - 1)
        }
        mode.mask = 0L
    }

    @JvmSynthetic
    internal fun <MSG : Any> modeOn(mode: Mode, sink: Sink<MSG>, handler: Handler<MSG>) {
        check(mode === current) { "mode '${mode.label}' isn't current" }
        val bit = 1L shl sink.slot
        require(mode.mask and bit != 0L || !isListening(sink)) {
            "mode '${mode.label}' can't handle $sink: it already has an always-on handler"
        }
        listen(sink, handler)
        mode.mask = mode.mask or bit
    }

    @JvmSynthetic
    internal fun modeOff(mode: Mode, sink: Sink<*>) {
        check(mode === current) { "mode '${mode.label}' isn't current" }
        val bit = 1L shl sink.slot
        if (mode.mask and bit == 0L) return
        unlisten(sink)
        mode.mask = mode.mask and bit.inv()
    }

    override fun describe() = "$name (mode ${current?.label ?: "none"})"

    override fun onExit(reason: ExitReason) {
        try {
            current?.doExit(null)
        } finally {
            current = null
            super.onExit(reason)
        }
    }
}
