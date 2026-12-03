package dev.frozenmilk.dairy.mercurial.processes

import dev.frozenmilk.dairy.mercurial.messaging.Down
import dev.frozenmilk.dairy.mercurial.messaging.EventPort
import dev.frozenmilk.dairy.mercurial.messaging.EventSource
import dev.frozenmilk.dairy.mercurial.messaging.Port
import dev.frozenmilk.dairy.mercurial.messaging.SignalPort
import dev.frozenmilk.dairy.mercurial.messaging.SignalSource
import dev.frozenmilk.dairy.mercurial.messaging.Source
import dev.frozenmilk.dairy.mercurial.messaging.Subscription
import dev.frozenmilk.dairy.mercurial.messaging.connect
import java.util.function.Function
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
        synchronized(lock) {
            check(_state === State.Open) { "scope '${this.name}' is $_state, and can't take new children" }
            runtime.watch(dispatcher)
            Scope(name, this, runtime, dispatcher).also { children += it }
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
     *
     * @return what [block] returned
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
     * [build], for a block that returns nothing: `scope.build(() -> { new A(); new B(); })`.
     */
    fun build(block: Runnable) {
        val _ = build(Supplier { block.run() })
    }

    /**
     * [build], for Kotlin: `scope.build { Lift() }`.
     */
    @JvmSynthetic
    @IgnorableReturnValue
    fun <T> build(block: () -> T): T = build(Supplier(block))

    /**
     * Spawns a fiber running [body] on a pooled thread, and returns it.
     * [Fiber.result] completes with what [body] returns.
     */
    @JvmOverloads
    @IgnorableReturnValue
    fun <R> spawnFiber(name: String, dedicated: Boolean = false, body: Fiber.Body<R>): Fiber<R> =
        build { Fiber.Lambda(name, this, dedicated, body) }

    /**
     * [spawnFiber], for Kotlin: `scope.spawnFiber("score") { f -> f.sleep(200.0) }`.
     */
    @JvmSynthetic
    @IgnorableReturnValue
    fun <R> spawnFiber(name: String, dedicated: Boolean = false, body: (Fiber<R>) -> R): Fiber<R> =
        spawnFiber(name, dedicated, Fiber.Body(body))

    /**
     * Spawns a fiber that returns nothing, on a pooled thread (or its own if [dedicated]).
     * For Java, where a [spawnFiber] body would have to `return null`.
     */
    @JvmOverloads
    @IgnorableReturnValue
    fun spawnTask(name: String, dedicated: Boolean = false, task: Fiber.Task): Fiber<Unit> =
        spawnFiber(name, dedicated, Fiber.Body { task.run(it) })

    //
    // derived sources
    //

    /**
     * A reactive that applies [function] to every value [source] publishes, publishing each result
     * on the returned source. Returning null drops that value, so it filters as well as maps.
     *
     * Created in the build currently open for this scope, or in a build of its own.
     * [function] runs on the transform's own turn: keep it fast and free of shared state.
     * If it throws, the transform fails like any process.
     */
    fun <I : Any, O : Any> transform(name: String, source: SignalSource<I>, function: Function<I, O?>): SignalSource<O> =
        inBuild { SignalTransform(name, this, source, function) }.output

    /**
     * [transform], for every event [source] publishes.
     */
    fun <I : Any, O : Any> transform(name: String, source: EventSource<I>, function: Function<I, O?>): EventSource<O> =
        inBuild { EventTransform(name, this, source, function) }.output

    private fun <T> inBuild(block: () -> T): T =
        if (BuildWindow.currentOrNull()?.scope === this) block()
        else build(block)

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
            processes.isEmpty() && _state === State.Closing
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
     */
    private fun <MSG : Any> connectAny(source: Source<MSG>, port: Port<MSG>): Subscription<MSG> =
        connect(source, port.sink)

    /**
     * Sends a [Down] into [port] when [target] exits: exactly once, and straight away if it already has.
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
