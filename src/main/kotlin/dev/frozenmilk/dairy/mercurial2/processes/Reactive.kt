package dev.frozenmilk.dairy.mercurial2.processes

import dev.frozenmilk.dairy.mercurial2.messaging.EventPort
import dev.frozenmilk.dairy.mercurial2.messaging.EventSource
import dev.frozenmilk.dairy.mercurial2.messaging.Handler
import dev.frozenmilk.dairy.mercurial2.messaging.MPSC
import dev.frozenmilk.dairy.mercurial2.messaging.Port
import dev.frozenmilk.dairy.mercurial2.messaging.Port.Optional.Required
import dev.frozenmilk.dairy.mercurial2.messaging.Port.Senders.Single
import dev.frozenmilk.dairy.mercurial2.messaging.SignalPort
import dev.frozenmilk.dairy.mercurial2.messaging.SignalSource
import dev.frozenmilk.dairy.mercurial2.messaging.Sink
import dev.frozenmilk.dairy.mercurial2.messaging.Source
import dev.frozenmilk.dairy.mercurial2.processes.Reactive.SchedulingState.*
import java.util.concurrent.atomic.AtomicReference
import kotlin.properties.PropertyDelegateProvider
import kotlin.properties.ReadOnlyProperty

/**
 * A reactive process
 */
abstract class Reactive(name: String, scope: Scope) : Process(name, scope) {
    private companion object {
        /**
         * messages per sink per pass
         */
        const val BATCH_RATE = 8

        /**
         * Messages between slice and kill checks
         */
        const val CLOCK_RATE = 16
    }

    enum class SchedulingState { NEW, IDLE, SCHEDULED, RUNNING, DIRTY, EXITED }

    private val state = AtomicReference(NEW)

    // we can only have 64 sinks, so these are the accompanying handlers
    private val handlers = arrayOfNulls<Handler<Any>>(64)

    // sinks with listening handlers
    private var listenMask = 0L

    // TODO: remove
    // sinks that are interesting,
    // but do not have handlers
    // instead handled in a mode, for example
    private var watchMask = 0L

    // round-robin offset for the handler to try next
    private var roundRobinStart = 0

    // standard work channel
    private val work = MPSC<Runnable>(this)

    init {
        listen(work, Runnable::run)
    }

    //
    // lifecycle
    //

    private fun applyInterest() {
        if (updateInterest(listenMask or watchMask)) wake()
    }

    // TODO: can also be in context during the constructor
    override fun inContext(): Boolean = run {
        val worker = Thread.currentThread() as? ReactiveDispatcher.Worker
        worker !== null && worker.inContext(this)
    }

    override fun wake() {
        when (state.get()) {
            IDLE -> {
                if (state.compareAndSet(IDLE, SCHEDULED))
                    // TODO: dispatch this
                    TODO()
                    //scope.dispatcher.
            }
            RUNNING -> state.compareAndSet(RUNNING, DIRTY)
            else -> {}
        }
    }

    internal fun runUntil() : Boolean {
        // the number of remaining messages before we check the clock
        var clock = CLOCK_RATE
        while (true) {
            state.set(RUNNING)
            // TODO: set state to running, we reset to running every time
            //  if it was dirty, then we will discover so when we obtain a slot
            //  if it was not dirty, then we will return
            //  because we always send the message before calling wake()
            //  we know we can't get a race
            // TODO: find the next slot with a handler or return true
            val slot: Int = 0 // nextReady(always.mask or (mode?.table?.mask ?: 0L)) ?: return true
            // nothing here to see
            if (slot == -1) {
                afterMessages()
                return true
            }
            val sink = sink(slot)!!
            var n = 0
            while (n < BATCH_RATE) {
                // if the handler isn't there, move on
                val h = handlers[slot] ?: break
                val msg = sink.poll() ?: break
                h.handle(msg)
                // TODO:
                // pendingMode?.let { pendingMode = null; applyMode(it) }
                if (--clock == 0) {
                    if (System.nanoTime() >= deadline || killRequested) {
                        afterMessages()
                        return false
                    }
                    clock = CLOCK_RATE
                }
                n++
            }
        }
    }

    //
    // public api
    //

    fun sendWork(f: Runnable) {
        work.send(f)
    }

    open fun afterMessages() {}

    //
    // ports
    //

    protected fun <MSG : Any> signalPort(name: String) = SignalPort<MSG>(name, this)
    protected fun <MSG : Any> signalPort(name: String, optional: Port.Optional) =
        SignalPort<MSG>(name, this, optional = optional)

    protected fun <MSG : Any> signalPort(name: String, senders: Port.Senders) =
        SignalPort<MSG>(name, this, senders = senders)

    protected fun <MSG : Any> signalPort(
        name: String,
        optional: Port.Optional,
        senders: Port.Senders,
    ) = SignalPort<MSG>(name, this, optional = optional, senders = senders)

    @JvmSynthetic
    protected fun <MSG : Any> signalPort(
        optional: Port.Optional = Required,
        senders: Port.Senders = Single,
    ) = PropertyDelegateProvider { thisRef: Reactive, property ->
        require(thisRef === this) { "port must belong to its owner, $this" }
        val port = signalPort<MSG>(property.name, optional, senders)
        ReadOnlyProperty { _: Reactive, _ -> port }
    }

    protected fun <MSG : Any> eventPort(name: String) = EventPort<MSG>(name, this)
    protected fun <MSG : Any> eventPort(name: String, optional: Port.Optional) =
        EventPort<MSG>(name, this, optional = optional)

    protected fun <MSG : Any> eventPort(name: String, senders: Port.Senders) =
        EventPort<MSG>(name, this, senders = senders)

    protected fun <MSG : Any> eventPort(
        name: String,
        optional: Port.Optional,
        senders: Port.Senders,
    ) = EventPort<MSG>(name, this, optional = optional, senders = senders)

    @JvmSynthetic
    protected fun <MSG : Any> eventPort(
        optional: Port.Optional = Required,
        senders: Port.Senders = Single,
    ) = PropertyDelegateProvider { thisRef: Reactive, property ->
        require(thisRef === this) { "port must belong to its owner, $this" }
        val port = eventPort<MSG>(property.name, optional, senders)
        ReadOnlyProperty { _: Reactive, _ -> port }
    }

    //
    // listening
    //

    @Suppress("UNCHECKED_CAST")
    protected fun <MSG : Any> listen(sink: Sink<MSG>, handler: Handler<MSG>) {
        checkInContext("listen")
        require(sink.owner === this) { "$name can only listen to its own sinks" }
        val bit = 1L shl sink.slot
        handlers[sink.slot] = handler as Handler<Any>
        listenMask = listenMask or bit
        applyInterest()
    }

    @Suppress("UNCHECKED_CAST")
    protected fun <MSG : Any> listen(port: Port<MSG>, handler: Handler<MSG>) {
        checkInContext("listen")
        require(port.owner === this) { "$name can only listen to its own ports" }
        listen(port.sink, handler)
    }

    //
    // sources
    //

    protected fun <MSG : Any> signalSource(name: String, initial: MSG) = SignalSource(this, name, initial)

    @JvmSynthetic
    protected fun <MSG : Any> signalSource(initial: MSG) = PropertyDelegateProvider { thisRef: Reactive, property ->
        require(thisRef === this) { "source must belong to its owner, $this" }
        val source = signalSource(property.name, initial)
        ReadOnlyProperty { _: Reactive, _ -> source }
    }

    protected fun <MSG : Any> eventSource(name: String) = EventSource<MSG>(this, name)

    @JvmSynthetic
    protected fun <MSG : Any> eventSource() = PropertyDelegateProvider { thisRef: Reactive, property ->
        require(thisRef === this) { "source must belong to its owner, $this" }
        val source = eventSource<MSG>(property.name)
        ReadOnlyProperty { _: Reactive, _ -> source }
    }

    //
    // publishing
    //

    fun <MSG : Any> publish(source: Source<MSG>, event: MSG) {
        check(source.owner !== this || !inContext()) {
            "only process ${source.owner.name} may publish to ${source.name}, during its own turn"
        }
        source.deliverAll(event)
    }
}
