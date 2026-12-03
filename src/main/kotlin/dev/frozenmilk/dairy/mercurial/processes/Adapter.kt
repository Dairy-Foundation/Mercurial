package dev.frozenmilk.dairy.mercurial.processes

import dev.frozenmilk.dairy.mercurial.messaging.MPSCSink
import dev.frozenmilk.dairy.mercurial.messaging.Port
import dev.frozenmilk.dairy.mercurial.messaging.Promise
import dev.frozenmilk.dairy.mercurial.messaging.Sink
import java.util.function.Supplier

/**
 * The edge between the process model and something the runtime doesn't control:
 * SDK hardware calls, a socket, a device, the passage of time.
 *
 * An adapter doesn't own a loop: its [host] calls [setup] once, then [step] whenever it is due
 * (by the deadline [step] returned) or woken, and [teardown] as it exits.
 * Every call happens on the host's thread, so the external resource needs no locking of its own.
 *
 * Before each step the host applies control work and runs commands sent with [sendWork].
 * Messages on other sinks don't wake an adapter unless it asks with [wakeOn],
 * so a paced adapter isn't stepped early by its inputs.
 */
abstract class Adapter @JvmOverloads constructor(
    name: String,
    val host: Host,
    scope: Scope = BuildWindow.current().scope,
) : Process(name, scope) {
    companion object {
        /**
         * Returned from [step] to wait for a wake, with no deadline.
         */
        const val IDLE = Long.MAX_VALUE
    }

    @JvmSynthetic
    internal var hostIndex = -1

    @Volatile
    @JvmSynthetic
    internal var pending = false

    @Volatile
    @JvmSynthetic
    internal var killing = false

    private var setUp = false

    private val work: MPSCSink<Runnable> = eventSink()
    private var wakeMask = 1L shl work.slot

    init {
        val _ = updateInterest(wakeMask)
    }

    /**
     * Called once on the host's thread, before the first step.
     */
    protected open fun setup() {}

    /**
     * Called on the host's thread when due or woken.
     *
     * @return the next deadline (in the host's time source's nanoseconds): [now] to run again as soon
     * as possible, a later time, or [IDLE] to wait for a wake
     */
    protected abstract fun step(now: Long): Long

    /**
     * Called once on the host's thread as this exits, for any reason, if [setup] was called.
     * Release external resources here.
     */
    protected open fun teardown() {}

    /**
     * Runs [action] on the host's thread before this adapter's next step. Safe from any thread.
     */
    fun sendWork(action: Runnable) {
        work.send(action)
    }

    /**
     * Runs [question] on the host's thread before this adapter's next step,
     * and completes the returned promise with its result. Safe from any thread.
     * If [question] throws, the promise fails and this adapter carries on.
     * If this adapter has exited, or exits before answering, the promise fails with [ProcessExited].
     */
    fun <R> ask(question: Supplier<R>): Promise<R> = ask(this, work, question)

    /**
     * Owner context only. Messages on [sink] wake this adapter, so it steps before its deadline.
     */
    protected fun wakeOn(sink: Sink<*>) {
        checkInContext("change what wakes it")
        require(sink.owner === this) { "$name can only wake on its own sinks" }
        wakeMask = wakeMask or (1L shl sink.slot)
        if (updateInterest(wakeMask)) wake()
    }

    protected fun wakeOn(port: Port<*>) = wakeOn(port.sink)

    protected fun stopWakingOn(sink: Sink<*>) {
        checkInContext("change what wakes it")
        require(sink !== work) { "$name always wakes for its work" }
        wakeMask = wakeMask and (1L shl sink.slot).inv()
        val _ = updateInterest(wakeMask)
    }

    protected fun stopWakingOn(port: Port<*>) = stopWakingOn(port.sink)

    override fun onSinkReleased(sink: Sink<*>) {
        wakeMask = wakeMask and (1L shl sink.slot).inv()
    }

    final override fun wake() {
        if (status !== Alive) return
        pending = true
        host.signal()
    }

    final override fun onStart() {
        scope.runtime.watch(host)
        host.join(this)
    }

    /**
     * Also interrupts this adapter's current step if it is blocked, which ends only this adapter.
     */
    override fun kill() {
        killing = true
        super.kill()
        host.interrupt(this)
    }

    override fun onExit(reason: ExitReason) {
        try {
            if (setUp) {
                setUp = false
                teardown()
            }
        } finally {
            failUnanswered(this, work, reason)
        }
    }

    @JvmSynthetic
    internal fun runSetup() {
        applyControlInternal()
        if (exited) return
        // set first, so a setup that throws partway is still torn down
        setUp = true
        setup()
    }

    @JvmSynthetic
    internal fun runStep(now: Long): Long {
        applyControlInternal()
        if (exited) return IDLE
        while (true) {
            val action = work.poll() ?: break
            action.run()
            if (exited) return IDLE
        }
        return step(now)
    }
}
