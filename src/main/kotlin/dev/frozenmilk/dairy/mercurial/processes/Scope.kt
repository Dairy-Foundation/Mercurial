package dev.frozenmilk.dairy.mercurial.processes

import dev.frozenmilk.dairy.mercurial.messaging.AddSub
import dev.frozenmilk.dairy.mercurial.messaging.Down
import dev.frozenmilk.dairy.mercurial.messaging.EventPort
import dev.frozenmilk.dairy.mercurial.messaging.EventSource
import dev.frozenmilk.dairy.mercurial.messaging.Port
import dev.frozenmilk.dairy.mercurial.messaging.RemoveSub
import dev.frozenmilk.dairy.mercurial.messaging.SignalPort
import dev.frozenmilk.dairy.mercurial.messaging.SignalSource
import dev.frozenmilk.dairy.mercurial.messaging.Source
import dev.frozenmilk.dairy.mercurial.messaging.Subscription
import java.util.function.Supplier

/**
 * The lifetime unit: core, then main, then opmode scopes.
 * Building, connecting and closing happen here,
 * and it is the only place resources that outlive a single process are recorded (see [onClose]).
 *
 * The process list, children and ledger are behind one lock.
 * The scope never calls into a process while holding it.
 */
class Scope internal constructor(
    val name: String,
    val parent: Scope?,
    val runtime: Runtime,
    val dispatcher: ReactiveDispatcher,
    private val transient: Boolean,
) {
    enum class State {
        /**
         * Accepting processes and registrations.
         */
        Open,

        /**
         * Its processes have been asked to exit.
         */
        Closing,

        /**
         * Its ledger has been released.
         */
        Closed,
    }

    val clock: ClockDaemon
        get() = runtime.clock

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = Object()
    private var _state = State.Open
    private val processes = ArrayList<Process>()
    private val children = ArrayList<Scope>()
    private val registrations = ArrayList<Registration>()

    val state: State
        get() = synchronized(lock) { _state }

    /**
     * The number of processes that have been created in this scope and haven't exited.
     */
    val size: Int
        get() = synchronized(lock) { processes.size }

    //
    // children
    //

    /**
     * A child scope, closed before this one.
     */
    @JvmOverloads
    fun child(name: String, dispatcher: ReactiveDispatcher = this.dispatcher): Scope =
        newChild(name, dispatcher, transient = false)

    private fun newChild(name: String, dispatcher: ReactiveDispatcher, transient: Boolean): Scope =
        synchronized(lock) {
            check(_state === State.Open) { "scope '${this.name}' is $_state, and can't take new children" }
            runtime.watch(dispatcher)
            Scope(name, this, runtime, dispatcher, transient).also { children += it }
        }

    private fun removeChild(child: Scope) {
        synchronized(lock) { children.remove(child) }
    }

    //
    // building
    //

    /**
     * Runs [block] in a new [BuildWindow] for this scope.
     * When it returns, every required port of every process created in it is checked,
     * and then they all start.
     * If anything throws, everything created in it is exited, its registrations are released,
     * and the exception is rethrown.
     *
     * Works whether or not this scope already has running processes.
     */
    @IgnorableReturnValue
    fun <T> build(block: Supplier<T>): T {
        val window = BuildWindow(this)
        window.open()
        try {
            val result = block.get()
            check(state === State.Open) { "scope '$name' closed while it was being built" }
            window.complete()
            return result
        } catch (t: Throwable) {
            window.abandon()
            throw t
        } finally {
            window.close()
        }
    }

    /**
     * [build], for creating one process.
     */
    fun <P : Process> spawn(block: Supplier<P>): P = build(block)

    /**
     * Builds [block] in a new child scope of its own,
     * which closes itself (releasing its ledger) when its last process exits.
     */
    fun <P : Process> spawnScoped(name: String, block: Supplier<P>): P {
        val child = newChild(name, dispatcher, transient = true)
        try {
            return child.build(block)
        } finally {
            child.closeIfEmpty()
        }
    }

    /**
     * Spawns a fiber running [body] on a pooled thread.
     */
    @IgnorableReturnValue
    fun <R> spawnFiber(name: String, body: Fiber.Body<R>): Fiber<R> = spawnFiber(name, false, body)

    /**
     * Spawns a fiber running [body], on a thread of its own if [dedicated].
     */
    @IgnorableReturnValue
    fun <R> spawnFiber(name: String, dedicated: Boolean, body: Fiber.Body<R>): Fiber<R> =
        spawn { Fiber.Lambda(name, this, dedicated, body) }

    //
    // processes
    //

    @JvmSynthetic
    internal fun register(process: Process): Int = synchronized(lock) {
        check(_state === State.Open) { "scope '$name' is $_state, and can't accept new processes" }
        processes += process
        processes.size - 1
    }

    @JvmSynthetic
    internal fun exited(process: Process) {
        val finish = synchronized(lock) {
            val i = process.scopeIndex
            if (i >= 0) {
                // swap-back pop
                val last = processes.removeAt(processes.lastIndex)
                if (last !== process) {
                    processes[i] = last
                    last.scopeIndex = i
                }
                process.scopeIndex = -1
            }
            lock.notifyAll()
            if (processes.isNotEmpty()) false
            else when (_state) {
                State.Closing -> true
                State.Open -> transient.also { if (it) _state = State.Closing }
                State.Closed -> false
            }
        }
        if (finish) finishClose()
    }

    private fun closeIfEmpty() {
        val finish = synchronized(lock) {
            if (_state === State.Open && processes.isEmpty()) {
                _state = State.Closing
                true
            } else false
        }
        if (finish) finishClose()
    }

    //
    // connections
    //

    @IgnorableReturnValue
    fun <MSG : Any> connect(source: EventSource<MSG>, port: EventPort<MSG>) = connectAny(source, port)

    @IgnorableReturnValue
    fun <MSG : Any> connect(source: SignalSource<MSG>, port: EventPort<MSG>) = connectAny(source, port)

    @IgnorableReturnValue
    fun <MSG : Any> connect(source: SignalSource<MSG>, port: SignalPort<MSG>) = connectAny(source, port)

    /**
     * Safe from any thread.
     *
     * 1. Add to the port's list (throws if a single-sender port is taken).
     * 2. Ask the source's owner to attach it.
     * 3. If either owner has exited, undo: either their exit saw this, or we see their exit.
     */
    private fun <MSG : Any> connectAny(source: Source<MSG>, port: Port<MSG>): Subscription<MSG> {
        val subscription = Subscription(source, port)
        port.add(subscription)
        val owner = source.owner
        owner.sendControl(AddSub(subscription))
        if (owner.exited) subscription.removeFromPort()
        if (port.owner.exited) {
            subscription.removeFromPort()
            owner.sendControl(RemoveSub(subscription))
        }
        return subscription
    }

    /**
     * Sends a [Down] into [port] when [target] exits: exactly once, and straight away if it already has.
     * The port must accept multiple senders.
     */
    @IgnorableReturnValue
    fun monitor(target: Process, port: Port<Down>): Monitor = Monitor.start(target, port.sink)

    //
    // ledger
    //

    /**
     * Records [release] to run when this scope closes, after its processes have exited,
     * in reverse order of registration.
     * If this is called while this scope is being built and the build fails, it runs then.
     */
    @IgnorableReturnValue
    fun onClose(release: Runnable): Registration {
        val registration = Registration(this, release)
        val closed = synchronized(lock) {
            if (_state === State.Closed) true
            else {
                registrations += registration
                false
            }
        }
        if (closed) {
            registration.releaseFromScope()
            return registration
        }
        BuildWindow.currentOrNull()?.takeIf { it.scope === this }?.add(registration)
        return registration
    }

    @JvmSynthetic
    internal fun forget(registration: Registration) {
        synchronized(lock) { registrations.remove(registration) }
    }

    //
    // closing
    //

    /**
     * Asks every process to exit, closes children first,
     * waits up to [timeoutMillis] for them, then releases the ledger.
     *
     * Blocks, so don't call it from a reactive's turn: use [closeAsync] there.
     *
     * @return the processes still alive at the deadline. Their outputs are already ignored.
     */
    @JvmOverloads
    fun close(timeoutMillis: Long = 1000L): List<Process> {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        for (child in beginClose()) {
            val _ = child.close(remainingMillis(deadline))
        }
        synchronized(lock) {
            while (processes.isNotEmpty() && _state !== State.Closed) {
                val remaining = remainingMillis(deadline)
                if (remaining <= 0L) break
                lock.wait(remaining)
            }
        }
        finishClose()
        return synchronized(lock) { processes.toList() }
    }

    /**
     * Asks every process to exit and returns at once.
     * The ledger is released when the last one has exited.
     */
    fun closeAsync() {
        for (child in beginClose()) child.closeAsync()
        closeIfClosingAndEmpty()
    }

    private fun closeIfClosingAndEmpty() {
        val finish = synchronized(lock) { _state === State.Closing && processes.isEmpty() }
        if (finish) finishClose()
    }

    private fun remainingMillis(deadline: Long) = (deadline - System.nanoTime()) / 1_000_000L

    private fun beginClose(): List<Scope> {
        val toKill: List<Process>
        val kids: List<Scope>
        synchronized(lock) {
            if (_state === State.Open) _state = State.Closing
            toKill = processes.toList()
            kids = children.toList()
        }
        for (process in toKill) process.kill()
        return kids
    }

    private fun finishClose() {
        val toRelease = synchronized(lock) {
            if (_state === State.Closed) return
            _state = State.Closed
            lock.notifyAll()
            registrations.toList().also { registrations.clear() }
        }
        for (i in toRelease.indices.reversed()) toRelease[i].releaseFromScope()
        parent?.removeChild(this)
    }

    override fun toString() = name
}
