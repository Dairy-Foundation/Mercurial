package dev.frozenmilk.dairy.mercurial.processes

import dev.frozenmilk.dairy.mercurial.messaging.EventSource
import dev.frozenmilk.dairy.mercurial.messaging.Handler
import dev.frozenmilk.dairy.mercurial.messaging.MPSC
import dev.frozenmilk.dairy.mercurial.messaging.MPSCSink
import dev.frozenmilk.dairy.mercurial.messaging.Port
import dev.frozenmilk.dairy.mercurial.messaging.Promise
import dev.frozenmilk.dairy.mercurial.messaging.SignalSource
import dev.frozenmilk.dairy.mercurial.messaging.Sink
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Consumer
import java.util.function.Supplier

/**
 * A process that runs short turns on a shared [ReactiveDispatcher] whenever a sink it handles
 * receives a message.
 *
 * Handlers can be added and removed at any time from its own code ([listen], [unlisten]).
 * The drain loop looks up the handler for every message,
 * so a change made by one handler applies to the very next message.
 *
 * A turn: apply control work, run deferred actions, then round-robin over handled sinks,
 * up to [BATCH] messages each per pass, until they're all empty or the timeslice runs out,
 * then [afterTurn].
 */
abstract class Reactive @JvmOverloads constructor(
    name: String,
    scope: Scope = BuildWindow.current().scope,
) : Process(name, scope) {
    private companion object {
        /**
         * Messages per sink per pass.
         */
        const val BATCH = 8

        /**
         * Messages and passes between reading the clock.
         */
        const val CLOCK_CHECK = 16

        const val IDLE = 0
        const val SCHEDULED = 1
        const val RUNNING = 2
        const val DIRTY = 3
    }

    private val dispatcher = scope.dispatcher
    private val state = AtomicInteger(IDLE)
    private var counted = false

    // owner-confined
    private val handlers = arrayOfNulls<Handler<Any>>(64)
    private var handledMask = 0L
    private var roundRobin = 0
    private val deferred = ArrayDeque<Runnable>()

    private val work: MPSCSink<Runnable> = eventSink()

    /**
     * Slow-turn bookkeeping, touched only by the worker that just finished one of this process's turns.
     */
    @JvmSynthetic
    internal val slowTurns = SlowTurns()

    init {
        dispatcher.increment()
        counted = true
        listen(work, Runnable::run)
    }

    //
    // scheduling
    //

    final override fun wake() {
        if (status !== Alive) return
        while (true) {
            when (state.get()) {
                IDLE -> if (state.compareAndSet(IDLE, SCHEDULED)) {
                    dispatcher.dispatch(this)
                    return
                }

                RUNNING -> if (state.compareAndSet(RUNNING, DIRTY)) return
                // scheduled or dirty: a turn is already coming
                else -> return
            }
        }
    }

    final override fun onStart() = wake()

    override fun onExit(reason: ExitReason) {
        if (counted) {
            counted = false
            dispatcher.decrement()
        }
        failUnanswered(this, work, reason)
    }

    /**
     * What overrun reports call this process. [StateMachine] adds its current mode.
     */
    open fun describe(): String = name

    /**
     * Runs one turn on the calling worker.
     *
     * @return true if the timeslice ran out with work left, and this must be requeued
     */
    @JvmSynthetic
    internal fun runTurn(sliceEnd: Long): Boolean {
        var budget = CLOCK_CHECK
        var afterTurnDone = false
        while (true) {
            // messages are always stored before wake() is called,
            // so resetting dirty here can't lose one: the scan below will find it
            state.set(RUNNING)
            applyControlInternal()
            if (exited) return false
            runDeferred()
            if (exited) return false

            val slot = nextReady()
            if (slot < 0) {
                if (!afterTurnDone) {
                    afterTurnDone = true
                    afterTurn()
                    runDeferred()
                    if (exited) return false
                    // afterTurn may have sent something to this process
                    continue
                }
                if (state.compareAndSet(RUNNING, IDLE)) return false
                // woken while finishing
                continue
            }

            val sink = sinkAt(slot)!!
            var n = 0
            while (n < BATCH) {
                val handler = handlers[slot] ?: break
                val message = sink.pollInternal() ?: break
                // claimed but not written yet: move on, and come back
                if (message === MPSC.NOT_READY) break
                afterTurnDone = false
                handler.handle(message)
                runDeferred()
                if (exited) return false
                n++
                if (--budget <= 0) break
            }

            if (--budget <= 0) {
                budget = CLOCK_CHECK
                if (System.nanoTime() >= sliceEnd) {
                    afterTurn()
                    runDeferred()
                    if (exited) return false
                    state.set(SCHEDULED)
                    return true
                }
            }
        }
    }

    /**
     * The next handled sink with a message, starting after the last one served.
     * Visits each handled sink at most once.
     *
     * @return its slot, or -1
     */
    private fun nextReady(): Int {
        val start = roundRobin
        var rotated = java.lang.Long.rotateRight(handledMask, start)
        while (rotated != 0L) {
            val slot = (rotated.countTrailingZeroBits() + start) and 63
            rotated = rotated and (rotated - 1)
            if (sinkAt(slot)!!.isNotEmpty()) {
                roundRobin = (slot + 1) and 63
                return slot
            }
        }
        return -1
    }

    private fun runDeferred() {
        while (true) {
            val action = deferred.removeFirstOrNull() ?: return
            action.run()
            if (exited) return
        }
    }

    //
    // public api
    //

    /**
     * Runs [action] on this process's next turn. Safe from any thread.
     */
    fun sendWork(action: Runnable) {
        work.send(action)
    }

    /**
     * Runs [action] on this process after [delayMillis].
     */
    @IgnorableReturnValue
    fun after(delayMillis: Double, action: Runnable): ClockDaemon.Timer =
        scope.clock.sendAfter(delayMillis, work, action)

    /**
     * Runs [action] on this process every [periodMillis].
     * If this process falls behind, it accumulates one pending run, not a backlog.
     */
    @IgnorableReturnValue
    fun every(periodMillis: Double, action: Runnable): ClockDaemon.Timer =
        scope.clock.sendEvery(periodMillis, work, CoalescedAction(action))

    /**
     * Runs [question] on this process's next turn, and completes the returned promise with its result.
     * Safe from any thread. If [question] throws, the promise fails and this process carries on.
     * If this process has exited, or exits before answering, the promise fails with [ProcessExited].
     */
    fun <R> ask(question: Supplier<R>): Promise<R> = ask(this, work, question)

    /**
     * Owner context only. Runs [handler] on this process's turn once [promise] is done.
     */
    protected fun <T> onComplete(promise: Promise<T>, handler: Consumer<Promise<T>>) {
        checkInContext("wait for a promise")
        promise.whenDone { done -> sendWork { handler.accept(done) } }
    }

    /**
     * Runs at the end of every turn: when its sinks are empty, and when its timeslice runs out.
     * Use it for work that should happen once after a batch of messages.
     */
    protected open fun afterTurn() {}

    /**
     * Owner context only. Runs [action] right after the current handler returns,
     * before the next message; or, outside a handler, at the start of the next turn.
     */
    protected fun defer(action: Runnable) {
        checkInContext("defer")
        deferred.addLast(action)
    }

    //
    // handlers
    //

    /**
     * Owner context only. Handles every message on [sink] with [handler], replacing any handler it had.
     */
    protected fun <MSG : Any> listen(sink: Sink<MSG>, handler: Handler<MSG>) {
        checkInContext("listen")
        require(sink.owner === this) { "$name can only listen to its own sinks" }
        @Suppress("UNCHECKED_CAST")
        handlers[sink.slot] = handler as Handler<Any>
        handledMask = handledMask or (1L shl sink.slot)
        if (updateInterest(handledMask)) wake()
    }

    protected fun <MSG : Any> listen(port: Port<MSG>, handler: Handler<MSG>) {
        require(port.owner === this) { "$name can only listen to its own ports" }
        listen(port.sink, handler)
    }

    /**
     * Owner context only. Subscribes to [source], and handles every message it publishes from now on
     * with [handler], until [unlisten] or this process exits.
     *
     * @return the private sink the messages arrive on: pass it to [unlisten] to stop
     */
    @IgnorableReturnValue
    protected fun <MSG : Any> listen(source: EventSource<MSG>, handler: Handler<MSG>): Sink<MSG> {
        val sink = subscribe(source)
        listen(sink, handler)
        return sink
    }

    /**
     * Owner context only. Subscribes to [source], and handles its latest value with [handler]
     * (straight away, then on every change), until [unlisten] or this process exits.
     *
     * @return the private sink the values arrive on: pass it to [unlisten] to stop
     */
    @IgnorableReturnValue
    protected fun <MSG : Any> listen(source: SignalSource<MSG>, handler: Handler<MSG>): Sink<MSG> {
        val sink = subscribe(source)
        listen(sink, handler)
        return sink
    }

    /**
     * Owner context only. Stops handling [sink].
     * A sink from listening to a source is disconnected and released;
     * any other sink keeps its messages until it is handled again.
     */
    protected fun unlisten(sink: Sink<*>) {
        checkInContext("unlisten")
        require(sink.owner === this) { "$name can only unlisten its own sinks" }
        require(sink !== work) { "$name can't unlisten its work sink" }
        handlers[sink.slot] = null
        handledMask = handledMask and (1L shl sink.slot).inv()
        val _ = updateInterest(handledMask)
        if (isSubscribed(sink)) unsubscribe(sink)
    }

    protected fun unlisten(port: Port<*>) {
        require(port.owner === this) { "$name can only unlisten its own ports" }
        unlisten(port.sink)
    }

    protected fun isListening(sink: Sink<*>) = handledMask and (1L shl sink.slot) != 0L
    protected fun isListening(port: Port<*>) = isListening(port.sink)
}
