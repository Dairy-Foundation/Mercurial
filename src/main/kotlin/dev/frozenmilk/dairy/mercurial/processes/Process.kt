package dev.frozenmilk.dairy.mercurial.processes

import dev.frozenmilk.dairy.mercurial.messaging.AddSub
import dev.frozenmilk.dairy.mercurial.messaging.ControlMessage
import dev.frozenmilk.dairy.mercurial.messaging.Down
import dev.frozenmilk.dairy.mercurial.messaging.EventPort
import dev.frozenmilk.dairy.mercurial.messaging.EventSource
import dev.frozenmilk.dairy.mercurial.messaging.Kill
import dev.frozenmilk.dairy.mercurial.messaging.LinkDown
import dev.frozenmilk.dairy.mercurial.messaging.MPSCSink
import dev.frozenmilk.dairy.mercurial.messaging.Port
import dev.frozenmilk.dairy.mercurial.messaging.RemoveSub
import dev.frozenmilk.dairy.mercurial.messaging.SignalPort
import dev.frozenmilk.dairy.mercurial.messaging.SignalSink
import dev.frozenmilk.dairy.mercurial.messaging.SignalSource
import dev.frozenmilk.dairy.mercurial.messaging.Sink
import dev.frozenmilk.dairy.mercurial.messaging.Source
import dev.frozenmilk.dairy.mercurial.messaging.Subscription
import dev.frozenmilk.dairy.mercurial.messaging.connect
import java.util.concurrent.atomic.AtomicReference
import kotlin.properties.PropertyDelegateProvider
import kotlin.properties.ReadOnlyProperty

/**
 * The unit of ownership: a process owns its fields, its sinks and its sources,
 * and only its own code touches them.
 *
 * [Reactive], [StateMachine] and [Adapter] are the process types shipped with the runtime.
 * A custom process type must:
 * - implement [wake], which may be called from any thread, must be cheap, and must not block;
 * - implement [onStart] to schedule its first run (it must not run user code itself);
 * - call [applyControl] at each of its drain points (publishing does this for it);
 * - only run its code on a [ProcessThread] that reports it as current,
 *   so [inContext] is true for it.
 *
 * Processes can only be created while their scope is being built (see [BuildWindow]),
 * and start when the build completes.
 *
 * Shared state, and how it is synchronised:
 * - [status]: atomic, written once to start and once to exit;
 * - [interest]: volatile, written only by the owner, read by senders;
 * - the control sink: lock-free, any thread sends, the owner receives;
 * - the watchers (monitors and links): behind the process's own lock, taken once at exit.
 *
 * Everything else here is owner-confined.
 */
abstract class Process @JvmOverloads constructor(
    val name: String,
    val scope: Scope = BuildWindow.current().scope,
) {
    sealed class Status

    /**
     * Created, but its build window hasn't completed yet.
     */
    class New internal constructor(@get:JvmSynthetic internal val window: BuildWindow) : Status() {
        override fun toString() = "New"
    }

    /**
     * Started, and not exited.
     */
    object Alive : Status() {
        override fun toString() = "Alive"
    }

    companion object {
        @JvmField
        val Alive: Alive = Process.Alive
    }

    //
    // state, in initialisation order: the control sink and the slot table come first,
    // because creating anything else uses them
    //

    private val window = BuildWindow.current()
    private val _status = AtomicReference<Status>(New(window))

    /**
     * Bit i set: a message on slot i wakes this process.
     * Written only by the owner, read by senders.
     */
    @Volatile
    var interest = 0L
        private set

    private val sinks = arrayOfNulls<Sink<*>>(64)
    private var usedSlots = 0L

    // this process's own dynamic inputs, by slot (ports keep their subscriptions themselves)
    private var subscribed: Array<Subscription<*>?>? = null
    private var sources: ArrayList<Source<*>>? = null
    private var applyingControl = false

    @get:JvmSynthetic
    internal val control: MPSCSink<ControlMessage> = MPSCSink(this)

    private val controlBit = 1L shl control.slot

    init {
        interest = controlBit
    }

    // monitors and links to notify on exit; guarded by watcherLock, null once exited
    private val watcherLock = Any()
    private var watchers: ArrayList<Any>? = ArrayList(0)

    @JvmSynthetic
    internal var scopeIndex = scope.register(this)

    init {
        window.add(this)
    }

    //
    // lifecycle
    //

    val status: Status
        get() = _status.get()

    /**
     * Not exited (it may not have started yet).
     */
    val alive: Boolean
        get() = _status.get() !is ExitReason

    val exited: Boolean
        get() = _status.get() is ExitReason

    val started: Boolean
        get() = _status.get() === Alive

    /**
     * Asks this process to exit with [ExitReason.Killed]. Safe from any thread.
     * Takes effect at its next drain point.
     */
    open fun kill() {
        sendControl(Kill)
    }

    /**
     * True on the thread running this process's code,
     * or, before it starts, on the thread building its scope.
     */
    fun inContext(): Boolean = when (val status = _status.get()) {
        is New -> BuildWindow.currentOrNull() === status.window
        else -> ProcessThread.current() === this
    }

    fun checkInContext(what: String) = check(inContext()) {
        "only $name may $what, from its own code, or while its scope is being built"
    }

    /**
     * Something of interest to this process may have arrived.
     * Called from any thread: must be cheap and must not block.
     * Spurious calls are allowed, and must be ignored before the process starts.
     */
    abstract fun wake()

    /**
     * Called once, on the thread completing the build window, just after this becomes [Alive].
     * Schedule the first run here; don't run user code.
     */
    protected abstract fun onStart()

    /**
     * Called once, in owner context, as this exits, before its sources close.
     * Exceptions are reported, not rethrown.
     */
    protected open fun onExit(reason: ExitReason) {}

    @JvmSynthetic
    internal fun start() {
        _status.set(Alive)
        onStart()
    }

    @JvmSynthetic
    internal fun checkPorts() {
        for (sink in sinks) sink?.port?.check()
    }

    /**
     * Exits a process that never started, on its builder's thread.
     */
    @JvmSynthetic
    internal fun abandon() = exitInternal(ExitReason.Killed)

    /**
     * Owner context only.
     */
    protected fun exit(reason: ExitReason) = exitInternal(reason)

    @JvmSynthetic
    internal fun exitInternal(reason: ExitReason) {
        val status = _status.get()
        if (status is ExitReason) return
        checkInContext("exit")
        if (!_status.compareAndSet(status, reason)) return
        interest = 0L
        try {
            onExit(reason)
        } catch (t: Throwable) {
            scope.runtime.report("$name failed while exiting", t)
        }
        // monitors get a Down, linked processes follow us out unless this was a normal exit
        val toNotify = synchronized(watcherLock) {
            val w = watchers
            watchers = null
            w
        }
        toNotify?.forEach { watcher ->
            try {
                when (watcher) {
                    is Monitor -> watcher.deliver(reason)
                    is Link -> {
                        watcher.partner.forget(watcher.reverse)
                        if (reason !is ExitReason.Normal) watcher.partner.sendControl(LinkDown(this, reason))
                    }
                }
            } catch (t: Throwable) {
                scope.runtime.report("$name failed to notify $watcher", t)
            }
        }
        // our sources: remove every subscription from its port
        sources?.forEach(Source<*>::closeLocal)
        sources = null
        // drain the control sink once:
        // a connect that raced our exit either lands here, or sees that we exited
        while (true) {
            when (val m = control.poll() ?: break) {
                is AddSub -> m.subscription.removeFromPort()
                is RemoveSub -> m.subscription.removeFromPort()
                else -> {}
            }
        }
        // our ports: their sources must stop sending
        for (sink in sinks) sink?.port?.ownerExited()
        // our dynamic inputs: their sources must stop sending too
        subscribed?.forEach { it?.disconnect() }
        subscribed = null
        if (reason is ExitReason.Failed) scope.runtime.report("$name failed", reason.error)
        scope.exited(this)
    }

    //
    // monitors and links
    //

    /**
     * Adds [watcher] to be notified when this exits.
     *
     * @return false if this has already exited, and [watcher] wasn't added
     */
    @JvmSynthetic
    internal fun watch(watcher: Any): Boolean = synchronized(watcherLock) {
        val w = watchers ?: return false
        w.add(watcher)
        true
    }

    @JvmSynthetic
    internal fun forget(watcher: Any) {
        synchronized(watcherLock) { watchers?.remove(watcher) }
    }

    /**
     * Owner context only. Sends a [Down] to [sink], one of this process's own sinks,
     * when [target] exits: exactly once, and straight away if it already has.
     */
    @IgnorableReturnValue
    protected fun monitor(target: Process, sink: Sink<Down>): Monitor {
        checkInContext("monitor")
        require(sink.owner === this) { "$name can only monitor into its own sinks" }
        return Monitor.start(target, sink)
    }

    @IgnorableReturnValue
    protected fun monitor(target: Process, port: Port<Down>): Monitor {
        require(port.owner === this) { "$name can only monitor into its own ports" }
        return monitor(target, port.sink)
    }

    /**
     * Owner context only. Links this process with [other]:
     * when either exits for any reason but [ExitReason.Normal], the other exits with the same reason.
     * If [other] has already exited abnormally, this process exits at its next drain point.
     */
    protected fun link(other: Process) {
        checkInContext("link")
        require(other !== this) { "$name can't link to itself" }
        val mine = Link(other)
        val theirs = Link(this)
        mine.reverse = theirs
        theirs.reverse = mine
        if (!other.watch(theirs)) {
            val reason = other.status as ExitReason
            if (reason !is ExitReason.Normal) sendControl(LinkDown(other, reason))
            return
        }
        if (!watch(mine)) other.forget(theirs)
    }

    /**
     * Owner context only. Removes every link between this process and [other].
     */
    protected fun unlink(other: Process) {
        checkInContext("unlink")
        val mine = synchronized(watcherLock) {
            watchers?.filter { it is Link && it.partner === other }.orEmpty()
        }
        for (link in mine) {
            link as Link
            forget(link)
            other.forget(link.reverse)
        }
    }

    //
    // slots
    //

    @JvmSynthetic
    internal fun claimSink(sink: Sink<*>): Int {
        checkInContext("create a sink")
        val free = usedSlots.inv()
        check(free != 0L) { "$name already owns 64 sinks" }
        val slot = free.countTrailingZeroBits()
        usedSlots = usedSlots or (1L shl slot)
        sinks[slot] = sink
        return slot
    }

    @JvmSynthetic
    internal fun sinkAt(slot: Int): Sink<*>? = sinks[slot]

    /**
     * Frees [sink]'s slot for reuse. Owner context only.
     * Anything still sent to [sink] afterwards goes nowhere.
     */
    private fun releaseSink(sink: Sink<*>) {
        val slot = sink.slot
        if (sinks[slot] !== sink) return
        val keep = (1L shl slot).inv()
        interest = interest and keep
        usedSlots = usedSlots and keep
        sinks[slot] = null
        onSinkReleased(sink)
    }

    /**
     * Called in owner context when a sink created by [subscribe] is released,
     * so a process type can forget anything it kept about it.
     */
    protected open fun onSinkReleased(sink: Sink<*>) {}

    /**
     * Owner context only. Sets which sinks wake this process (the control sink always does).
     *
     * The volatile store comes before checking the newly interesting sinks,
     * and a sender's store or claim comes before its read of interest,
     * so one side always sees the other.
     *
     * @return true if a newly interesting sink already holds a message
     */
    protected fun updateInterest(mask: Long): Boolean {
        val next = mask or controlBit
        val added = next and interest.inv()
        interest = next
        var bits = added
        while (bits != 0L) {
            val sink = sinks[bits.countTrailingZeroBits()]
            if (sink !== null && sink.isNotEmpty()) return true
            bits = bits and (bits - 1)
        }
        return false
    }

    //
    // control
    //

    @JvmSynthetic
    internal fun sendControl(message: ControlMessage) = control.send(message)

    /**
     * Applies pending control work: subscriptions joining or leaving this process's sources,
     * kills and link exits. Owner context only; does nothing if already applying.
     */
    protected fun applyControl() = applyControlInternal()

    @JvmSynthetic
    internal fun applyControlInternal() {
        if (applyingControl || exited) return
        if (control.isEmpty()) return
        applyingControl = true
        try {
            while (true) {
                when (val m = control.poll() ?: break) {
                    is AddSub -> if (m.subscription.attach()) onFirstSubscriber(m.subscription.source)
                    is RemoveSub -> if (m.subscription.detach()) onLastSubscriber(m.subscription.source)
                    is Kill -> {
                        exitInternal(ExitReason.Killed)
                        return
                    }

                    is LinkDown -> {
                        exitInternal(m.reason)
                        return
                    }
                }
            }
        } finally {
            applyingControl = false
        }
    }

    @JvmSynthetic
    internal fun list(source: Source<*>) {
        val list = sources ?: ArrayList<Source<*>>(4).also { sources = it }
        list.add(source)
    }

    //
    // sources
    //

    /**
     * Owner context only. Applies control work first, so a subscription connected
     * before this call always receives [message].
     */
    protected fun <MSG : Any> publish(source: Source<MSG>, message: MSG) {
        require(source.owner === this) { "$name can't publish to $source, which belongs to ${source.owner.name}" }
        checkInContext("publish")
        applyControlInternal()
        if (exited) return
        source.deliverAll(message)
    }

    /**
     * Called in owner context when [source] goes from no subscribers to one.
     */
    protected open fun onFirstSubscriber(source: Source<*>) {}

    /**
     * Called in owner context when [source] loses its last subscriber.
     */
    protected open fun onLastSubscriber(source: Source<*>) {}

    /**
     * Owner context only. Closes [source] early: every subscription is removed from its port,
     * and later connections to it are refused.
     */
    protected fun close(source: Source<*>) {
        require(source.owner === this) { "$name can't close $source, which belongs to ${source.owner.name}" }
        checkInContext("close a source")
        applyControlInternal()
        val wasListed = source.listed
        source.closeLocal()
        if (wasListed) sources?.remove(source)
    }

    //
    // dynamic inputs
    //

    /**
     * Owner context only. Connects [source] to a new private sink of this process, and returns it.
     * Every message published from now on arrives there, until [unsubscribe] or this process exits.
     */
    protected fun <MSG : Any> subscribe(source: EventSource<MSG>): MPSCSink<MSG> =
        subscribeInto(MPSCSink(this), source)

    /**
     * Owner context only. Connects [source] to a new private sink of this process, which keeps
     * only the latest value, and returns it. It receives the source's latest value straight away.
     */
    protected fun <MSG : Any> subscribe(source: SignalSource<MSG>): SignalSink<MSG> =
        subscribeInto(SignalSink(this), source)

    private fun <MSG : Any, S : Sink<MSG>> subscribeInto(sink: S, source: Source<MSG>): S {
        val table = subscribed ?: arrayOfNulls<Subscription<*>>(64).also { subscribed = it }
        table[sink.slot] = connect(source, sink)
        return sink
    }

    /**
     * Owner context only. Disconnects a sink [subscribe] returned, and frees its slot.
     * Does nothing for any other sink.
     */
    protected fun unsubscribe(sink: Sink<*>) {
        checkInContext("unsubscribe")
        val table = subscribed ?: return
        val subscription = table[sink.slot] ?: return
        if (subscription.target !== sink) return
        table[sink.slot] = null
        subscription.disconnect()
        releaseSink(sink)
    }

    /**
     * Whether [sink] is one [subscribe] returned and that is still connected.
     */
    protected fun isSubscribed(sink: Sink<*>): Boolean = subscribed?.get(sink.slot)?.target === sink

    //
    // factories
    //

    /**
     * A sink that keeps every message, from any number of senders.
     */
    protected fun <MSG : Any> eventSink(): MPSCSink<MSG> = MPSCSink(this)

    /**
     * A sink that keeps only the latest message.
     */
    protected fun <MSG : Any> signalSink(): SignalSink<MSG> = SignalSink(this)

    @JvmOverloads
    protected fun <MSG : Any> eventPort(
        name: String,
        need: Port.Need = Port.Need.Required,
        senders: Port.Senders = Port.Senders.Single,
    ) = EventPort<MSG>(name, this, need, senders)

    @JvmOverloads
    protected fun <MSG : Any> signalPort(
        name: String,
        need: Port.Need = Port.Need.Required,
        senders: Port.Senders = Port.Senders.Single,
    ) = SignalPort<MSG>(name, this, need, senders)

    protected fun <MSG : Any> eventSource(name: String): EventSource<MSG> {
        checkInContext("create a source")
        return EventSource(this, name)
    }

    /**
     * A signal source. [initial] (which may be null) is sent to subscribers until the first publish.
     */
    protected fun <MSG : Any> signalSource(name: String, initial: MSG?): SignalSource<MSG> {
        checkInContext("create a source")
        return SignalSource(this, name, initial)
    }

    /**
     * `val beam by eventPort<Boolean>()`: an event port named after the property.
     */
    @JvmSynthetic
    protected fun <MSG : Any> eventPort(
        need: Port.Need = Port.Need.Required,
        senders: Port.Senders = Port.Senders.Single,
    ) = PropertyDelegateProvider<Process, ReadOnlyProperty<Process, EventPort<MSG>>> { thisRef, property ->
        require(thisRef === this) { "port '${property.name}' must belong to its owner, $name" }
        val port = eventPort<MSG>(property.name, need, senders)
        ReadOnlyProperty { _, _ -> port }
    }

    /**
     * `val pose by signalPort<Pose>()`: a signal port named after the property.
     */
    @JvmSynthetic
    protected fun <MSG : Any> signalPort(
        need: Port.Need = Port.Need.Required,
        senders: Port.Senders = Port.Senders.Single,
    ) = PropertyDelegateProvider<Process, ReadOnlyProperty<Process, SignalPort<MSG>>> { thisRef, property ->
        require(thisRef === this) { "port '${property.name}' must belong to its owner, $name" }
        val port = signalPort<MSG>(property.name, need, senders)
        ReadOnlyProperty { _, _ -> port }
    }

    /**
     * `val events by eventSource<Event>()`: an event source named after the property.
     */
    @JvmSynthetic
    protected fun <MSG : Any> eventSource() =
        PropertyDelegateProvider<Process, ReadOnlyProperty<Process, EventSource<MSG>>> { thisRef, property ->
            require(thisRef === this) { "source '${property.name}' must belong to its owner, $name" }
            val source = eventSource<MSG>(property.name)
            ReadOnlyProperty { _, _ -> source }
        }

    /**
     * `val pose by signalSource(Pose.ZERO)`: a signal source named after the property.
     */
    @JvmSynthetic
    protected fun <MSG : Any> signalSource(initial: MSG?) =
        PropertyDelegateProvider<Process, ReadOnlyProperty<Process, SignalSource<MSG>>> { thisRef, property ->
            require(thisRef === this) { "source '${property.name}' must belong to its owner, $name" }
            val source = signalSource(property.name, initial)
            ReadOnlyProperty { _, _ -> source }
        }

    override fun toString() = name
}
