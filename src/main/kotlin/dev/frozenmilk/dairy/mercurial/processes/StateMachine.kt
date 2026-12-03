package dev.frozenmilk.dairy.mercurial.processes

import dev.frozenmilk.dairy.mercurial.messaging.EventSource
import dev.frozenmilk.dairy.mercurial.messaging.Handler
import dev.frozenmilk.dairy.mercurial.messaging.Port
import dev.frozenmilk.dairy.mercurial.messaging.SignalSource
import dev.frozenmilk.dairy.mercurial.messaging.Sink

/**
 * A [Reactive] with one current [Mode] at a time.
 *
 * A mode declares its handlers as it is entered, with [Mode.on],
 * and anything to do as it is left with [Mode.onExit].
 * Switching modes removes every handler the old mode registered (disconnecting any sources it
 * subscribed to), then enters the new one, which registers its own.
 * A switch requested from a handler is applied as soon as that handler returns,
 * before the next message.
 *
 * Modes are usually written as lambdas, with parameters as captured variables:
 * ```kotlin
 * fun holding(at: Double) = mode("holding") {
 *     val pid = Pid(at)
 *     on(snapshots) { s -> power.set(pid.step(s.position(LIFT))) }
 *     on(commands) { c -> switchTo(moving(c.target)) }
 *     onExit { power.set(0.0) }
 * }
 * ```
 * ```java
 * Mode holding(double at) {
 *     return mode("holding", m -> {
 *         Pid pid = new Pid(at);
 *         m.on(snapshots, s -> power.set(pid.step(s.position(LIFT))));
 *         m.on(commands, c -> switchTo(moving(c.target)));
 *         m.onExit(() -> power.set(0.0));
 *     });
 * }
 * ```
 * Subclassing [Mode] and overriding [Mode.enter] works too.
 *
 * Built only on [listen], [unlisten] and [defer]: nothing here is privileged.
 */
abstract class StateMachine @JvmOverloads constructor(
    name: String,
    scope: Scope = BuildWindow.current().scope,
) : Reactive(name, scope) {
    open class Mode(val label: String) {
        /**
         * The body of a mode made with [mode]: runs as the mode is entered.
         */
        fun interface Body {
            fun enter(mode: Mode)
        }

        @JvmSynthetic
        internal var body: Body? = null

        private var machine: StateMachine? = null
        private var exitActions: ArrayList<Runnable>? = null

        @JvmSynthetic
        internal var mask = 0L

        /**
         * The mode this one was entered from, or null for the initial mode.
         */
        var from: Mode? = null
            private set

        /**
         * Called when this mode becomes current. Declare its handlers here.
         * Runs the [Body] for modes made with [mode].
         */
        protected open fun enter(from: Mode?) {
            body?.enter(this)
        }

        /**
         * Called when this mode stops being current, with its handlers still installed,
         * before the actions registered with [onExit]. [to] is null when the machine itself exits.
         */
        protected open fun exit(to: Mode?) {}

        /**
         * Handles [sink] with [handler] while this mode is current.
         */
        fun <MSG : Any> on(sink: Sink<MSG>, handler: Handler<MSG>) = machine().modeOn(this, sink, handler)

        fun <MSG : Any> on(port: Port<MSG>, handler: Handler<MSG>) = machine().modeOn(this, port.sink, handler)

        /**
         * Subscribes to [source] while this mode is current, handling every message with [handler].
         * Disconnected when the mode is left, and anything still queued on it is dropped:
         * for inputs that must carry over between modes, use a port, whose messages are kept.
         *
         * @return the private sink the messages arrive on, for [off]
         */
        @IgnorableReturnValue
        fun <MSG : Any> on(source: EventSource<MSG>, handler: Handler<MSG>) =
            machine().modeOnSource(this, source, handler)

        /**
         * Subscribes to [source] while this mode is current, handling its latest value with [handler]
         * (straight away, then on every change). Disconnected when the mode is left.
         *
         * @return the private sink the values arrive on, for [off]
         */
        @IgnorableReturnValue
        fun <MSG : Any> on(source: SignalSource<MSG>, handler: Handler<MSG>) =
            machine().modeOnSource(this, source, handler)

        /**
         * Stops handling [sink] while this mode is current.
         */
        fun off(sink: Sink<*>) = machine().modeOff(this, sink)

        fun off(port: Port<*>) = machine().modeOff(this, port.sink)

        /**
         * Runs [action] when this mode is left, or when the machine exits.
         * Actions run in reverse order of registration.
         */
        fun onExit(action: Runnable) {
            val actions = machine().let { exitActions ?: ArrayList<Runnable>(2).also { exitActions = it } }
            actions.add(action)
        }

        private fun machine() = checkNotNull(machine) {
            "mode '$label' can only change its handlers while it is current: as it is entered, or from one of its handlers"
        }

        @JvmSynthetic
        internal fun doEnter(machine: StateMachine, from: Mode?) {
            this.machine = machine
            this.from = from
            exitActions = null
            enter(from)
        }

        @JvmSynthetic
        internal fun doExit(to: Mode?) {
            try {
                exit(to)
                exitActions?.let { actions -> for (i in actions.indices.reversed()) actions[i].run() }
            } finally {
                exitActions = null
                machine = null
            }
        }

        override fun toString() = label
    }

    /**
     * A mode whose handlers are declared by [body] as it is entered.
     */
    protected fun mode(label: String, body: Mode.Body): Mode = Mode(label).also { it.body = body }

    /**
     * A mode whose handlers are declared by [body] as it is entered, with the mode as its receiver.
     */
    @JvmSynthetic
    protected fun mode(label: String, body: Mode.() -> Unit): Mode = mode(label, Mode.Body { it.body() })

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
    internal fun <MSG : Any> modeOnSource(mode: Mode, source: EventSource<MSG>, handler: Handler<MSG>): Sink<MSG> {
        check(mode === current) { "mode '${mode.label}' isn't current" }
        val sink = listen(source, handler)
        mode.mask = mode.mask or (1L shl sink.slot)
        return sink
    }

    @JvmSynthetic
    internal fun <MSG : Any> modeOnSource(mode: Mode, source: SignalSource<MSG>, handler: Handler<MSG>): Sink<MSG> {
        check(mode === current) { "mode '${mode.label}' isn't current" }
        val sink = listen(source, handler)
        mode.mask = mode.mask or (1L shl sink.slot)
        return sink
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
