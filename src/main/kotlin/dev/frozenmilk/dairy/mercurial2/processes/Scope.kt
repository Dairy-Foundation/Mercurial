package dev.frozenmilk.dairy.mercurial2.processes

import dev.frozenmilk.dairy.mercurial2.messaging.AddSub
import dev.frozenmilk.dairy.mercurial2.messaging.EventPort
import dev.frozenmilk.dairy.mercurial2.messaging.EventSource
import dev.frozenmilk.dairy.mercurial2.messaging.Port
import dev.frozenmilk.dairy.mercurial2.messaging.SignalPort
import dev.frozenmilk.dairy.mercurial2.messaging.SignalSource
import dev.frozenmilk.dairy.mercurial2.messaging.Source
import dev.frozenmilk.dairy.mercurial2.messaging.Subscription
import dev.frozenmilk.dairy.mercurial2.processes.Scope.State.*

class Scope {
    val parent: Scope?
    val name: String
    val dispatcher: ReactiveDispatcher
    val clock: ClockDaemon
    // TODO:
    //val generation: Int = TODO()

    // nested scope constructor
    internal constructor(name: String) : this(BuildWindow.current.scope, name)

    // nested scope constructor
    internal constructor(parent: Scope, name: String) {
        this.parent = parent
        this.dispatcher = parent.dispatcher
        this.clock = parent.clock
        this.name = name;
    }

    // nested scope constructor
    internal constructor(parent: Scope, dispatcher: ReactiveDispatcher, name: String) {
        this.parent = parent
        this.dispatcher = dispatcher
        this.clock = parent.clock
        this.name = name;
    }

    // root scope constructor
    internal constructor(clock: ClockDaemon, dispatcher: ReactiveDispatcher, name: String) {
        this.parent = null
        this.clock = clock
        this.dispatcher = dispatcher
        this.name = name
    }

    enum class State {
        Alive,
        Dead,
    }

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = Object()
    private var _state = Alive
    private val processes = ArrayList<Process>()
    private val children = ArrayList<Scope>()

    @get:JvmName("state")
    val state
        get() = synchronized(lock) { _state }

    // TODO:
    // non-process resources that must be released when this is closed
    private val resources = ArrayList<Resource>()

    // living sub-processes
    private var live = 0

    internal fun register(proc: Process): Int = synchronized(lock) {
        dispatcher.increment()
        if (state === Dead) {
            proc._exit(ExitReason.Killed)
            return@synchronized -1
        }
        val i = processes.size
        processes += proc
        live++
        return i
    }

    internal fun exited(proc: Process) = synchronized(lock) {
        dispatcher.decrement()
        val i = proc.scopeIndex
        proc.scopeIndex = -1
        if (_state === Dead) {
            return@synchronized
        }
        // swap-back pop
        val last = processes.removeAt(processes.lastIndex)
        if (last !== proc) {
            processes[i] = last
            last.scopeIndex = i
        }
        if (--live == 0) kill()
    }

    fun <MSG : Any> connect(source: EventSource<MSG>, port: EventPort<MSG>) = _connect(source, port)
    fun <MSG : Any> connect(source: SignalSource<MSG>, port: EventPort<MSG>) =
        _connect(source, port)

    fun <MSG : Any> connect(source: SignalSource<MSG>, port: SignalPort<MSG>) =
        _connect(source, port)

    @Suppress("FunctionName")
    private fun <MSG : Any> _connect(source: Source<MSG>, port: Port<MSG>): Subscription<MSG> {
        val subscription = Subscription(source, port)
        source.owner.sendControl(AddSub(subscription))
        port.subscribe(subscription)
        return subscription
    }

    fun kill() {
        synchronized(lock) {
            _state = Dead
            processes.forEach { proc ->
                proc._exit(ExitReason.Killed)
                proc.scopeIndex = -1
            }
            processes.clear()
            live = 0
            resources.forEach { it.release.run() }
            resources.clear()
        }
    }
}
