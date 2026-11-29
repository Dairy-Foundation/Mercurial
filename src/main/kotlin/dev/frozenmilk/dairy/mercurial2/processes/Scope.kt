package dev.frozenmilk.dairy.mercurial2.processes

import dev.frozenmilk.dairy.mercurial2.messaging.EventPort
import dev.frozenmilk.dairy.mercurial2.messaging.EventSource
import dev.frozenmilk.dairy.mercurial2.messaging.Port
import dev.frozenmilk.dairy.mercurial2.messaging.SignalPort
import dev.frozenmilk.dairy.mercurial2.messaging.SignalSource
import dev.frozenmilk.dairy.mercurial2.messaging.Source
import dev.frozenmilk.dairy.mercurial2.messaging.Subscription
import dev.frozenmilk.dairy.mercurial2.processes.Scope.State.*

class Scope internal constructor(val name: String, val parent: Scope?) {
    val generation: Int = TODO()

    enum class State {
        OPEN, STARTED, CLOSING, CLOSED
    }

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = Object()
    private var state = OPEN
    private val processes = ArrayList<Process>()
    private val children = ArrayList<Scope>()

    // TODO:
    // non-process resources that must be released when this is closed
    private val resources = ArrayList<Release>()

    // living sub-processes
    private var live = 0

    // TODO:
    //  generation
    //  register(process)
    //  release(process) -- clears up subscriptions, sinks, and devices
    //  dispatcher
    //  start -> starts all processes
    internal fun register(proc: Process): Int = synchronized(lock) {
        check(state === OPEN || state === STARTED) {
            "cannot register process ${proc.name} as scope $name is closing."
        }
        val i = processes.size
        processes += proc
        live++
        // start it ASAP
        if (state === STARTED) startLater(proc)
        return i
    }

    internal fun exited(proc: Process) = synchronized(lock) {
        val i = proc.scopeIndex
        // swap-back pop
        val last = processes.removeAt(processes.lastIndex)
        if (last !== proc) {
            processes[i] = last
            last.scopeIndex = i
        }
        if (--live == 0) lock.notifyAll()
    }

    fun start() {
        val toStart = synchronized(lock) {
            check(state === OPEN) { "scope $name has already started" }
            val missing = processes.flatMap { it.ports }
        }
    }

    fun <MSG : Any> connect(source: EventSource<MSG>, port: EventPort<MSG>) = _connect(source, port)
    fun <MSG : Any> connect(source: SignalSource<MSG>, port: EventPort<MSG>) =
        _connect(source, port)

    fun <MSG : Any> connect(source: SignalSource<MSG>, port: SignalPort<MSG>) =
        _connect(source, port)

    @Suppress("FunctionName")
    private fun <MSG : Any> _connect(source: Source<MSG>, port: Port<MSG>): Subscription<MSG> {
        val subscription = Subscription(source, port)
        source.owner.sendWork { source.subscribe(subscription) }
        port.subscribe(subscription)
        return subscription
    }
}
