package dev.frozenmilk.dairy.mercurial.processes

import dev.frozenmilk.dairy.mercurial.messaging.Port
import dev.frozenmilk.dairy.mercurial.messaging.Promise
import dev.frozenmilk.dairy.mercurial.messaging.Sink
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport

/**
 * Sequential code that may block: autos, scripted actions, request and reply.
 *
 * Its body runs top to bottom on a real thread, borrowed from the runtime's fiber pool
 * (the default) or created for it ([dedicated]).
 * A pooled fiber holds its thread for its whole life, blocked or not:
 * the pool only saves creating threads, it never runs two fibers on one thread.
 * Choose dedicated for fibers that need their own thread priority or rely on `ThreadLocal` state,
 * since user thread-locals aren't reset between pooled fibers.
 *
 * Every blocking call ([receive], [select], [sleep], [await]) applies control work and checks for
 * kills, and none throws a checked exception: a kill surfaces as [ProcessKilled].
 * In a long loop that doesn't block, call [checkpoint].
 *
 * When the body returns, the fiber exits [ExitReason.Normal] and [result] completes with its value.
 */
abstract class Fiber<R> @JvmOverloads constructor(
    name: String,
    scope: Scope = BuildWindow.current().scope,
    val dedicated: Boolean = false,
) : Process(name, scope) {
    /**
     * The body of a fiber spawned from a lambda: see [Scope.spawnFiber].
     */
    fun interface Body<R> {
        fun run(fiber: Fiber<R>): R
    }

    /**
     * The body of a fiber that returns nothing: see [Scope.spawnTask].
     */
    fun interface Task {
        fun run(fiber: Fiber<Unit>)
    }

    internal class Lambda<R>(
        name: String,
        scope: Scope,
        dedicated: Boolean,
        private val body: Body<R>,
    ) : Fiber<R>(name, scope, dedicated) {
        override fun run(): R = body.run(this)
    }

    /**
     * Completes with the body's return value, or fails with whatever ended the fiber first.
     */
    val result: Promise<R> = Promise()

    /**
     * The fiber's body.
     */
    protected abstract fun run(): R

    private val time = scope.runtime.time
    private val lock = Any()

    // guarded by lock
    private var running = false

    @Volatile
    private var thread: Thread? = null

    @Volatile
    private var killing = false

    final override fun wake() {
        if (status !== Alive) return
        thread?.let(LockSupport::unpark)
    }

    final override fun onStart() = scope.runtime.fibers.start(this)

    /**
     * Also interrupts the fiber's thread while it runs this fiber,
     * which breaks raw blocking calls like `Thread.sleep` and most blocking I/O.
     */
    override fun kill() {
        killing = true
        super.kill()
        synchronized(lock) { if (running) thread?.interrupt() }
    }

    override fun onExit(reason: ExitReason) {
        if (!result.isDone) {
            val _ = result.fail(
                if (reason is ExitReason.Failed) reason.error
                else ProcessExited(this, reason)
            )
        }
    }

    @JvmSynthetic
    internal fun runOn(fiberThread: FiberThread) {
        synchronized(lock) {
            thread = fiberThread
            running = true
        }
        fiberThread.fiber = this
        var reason: ExitReason = ExitReason.Normal
        try {
            checkpoint()
            val value = run()
            val _ = result.complete(value)
        } catch (_: ProcessKilled) {
            reason = ExitReason.Killed
        } catch (_: InterruptedException) {
            // on a fiber's thread an interrupt only ever means kill
            reason = ExitReason.Killed
        } catch (t: Throwable) {
            reason = if (killing) ExitReason.Killed else ExitReason.Failed(t)
        } finally {
            try {
                exitInternal(reason)
            } finally {
                synchronized(lock) {
                    running = false
                    thread = null
                }
                fiberThread.fiber = null
                // an interrupt that arrived before running went false was meant for this fiber
                val _ = Thread.interrupted()
            }
        }
    }

    //
    // blocking
    //

    /**
     * Applies control work, and throws [ProcessKilled] if this fiber has been killed.
     * Every blocking call does this; call it yourself in long loops that don't block.
     */
    fun checkpoint() {
        checkInContext("checkpoint")
        applyControlInternal()
        if (exited) throw ProcessKilled("$name was killed")
    }

    /**
     * Waits until [poll] returns something or [deadline] passes,
     * with only the sinks in [mask] (and the control sink) waking this fiber.
     *
     * Interest is written before polling, and a sender stores before reading interest,
     * so a message arriving between the poll and the park still unparks it.
     */
    private inline fun <T : Any> waitUntil(mask: Long, deadline: Long, poll: () -> T?): T? {
        checkInContext("block")
        val _ = updateInterest(mask)
        try {
            while (true) {
                checkpoint()
                val got = poll()
                if (got !== null) return got
                if (time.nanos() >= deadline) return null
                time.parkUntil(this, deadline)
                if (Thread.interrupted()) checkpoint()
            }
        } finally {
            val _ = updateInterest(0L)
        }
    }

    /**
     * [millis] from now, saturating: a timeout too long to represent (`Double.MAX_VALUE`,
     * infinity) waits forever instead of overflowing into the past.
     */
    private fun deadlineAfter(millis: Double): Long {
        val now = time.nanos()
        val nanos = millis * 1_000_000.0
        if (nanos.isNaN() || nanos <= 0.0) return now
        if (nanos >= (Long.MAX_VALUE - now).toDouble()) return Long.MAX_VALUE
        return now + Math.round(nanos)
    }

    private fun requireOwn(sink: Sink<*>) =
        require(sink.owner === this) { "$name can only receive from its own sinks" }

    /**
     * Waits for the next message on [sink].
     */
    fun <MSG : Any> receive(sink: Sink<MSG>): MSG {
        requireOwn(sink)
        return waitUntil(1L shl sink.slot, Long.MAX_VALUE) { sink.poll() }!!
    }

    /**
     * Waits up to [timeoutMillis] for the next message on [sink].
     *
     * @return the message, or null on timeout
     */
    fun <MSG : Any> receive(sink: Sink<MSG>, timeoutMillis: Double): MSG? {
        requireOwn(sink)
        return waitUntil(1L shl sink.slot, deadlineAfter(timeoutMillis)) { sink.poll() }
    }

    fun <MSG : Any> receive(port: Port<MSG>): MSG = receive(port.sink)

    fun <MSG : Any> receive(port: Port<MSG>, timeoutMillis: Double): MSG? = receive(port.sink, timeoutMillis)

    /**
     * Waits up to [timeoutMillis] for any of [sinks] to hold a message, without taking it.
     *
     * @return the first sink holding a message, or null on timeout
     */
    fun select(timeoutMillis: Double, vararg sinks: Sink<*>): Sink<*>? {
        var mask = 0L
        for (sink in sinks) {
            requireOwn(sink)
            mask = mask or (1L shl sink.slot)
        }
        return waitUntil(mask, deadlineAfter(timeoutMillis)) { sinks.firstOrNull { it.isNotEmpty() } }
    }

    /**
     * [select], for ports.
     */
    fun select(timeoutMillis: Double, vararg ports: Port<*>): Port<*>? {
        val ready = select(timeoutMillis, *Array(ports.size) { ports[it].sink }) ?: return null
        return ports.first { it.sink === ready }
    }

    fun sleep(millis: Double) = sleepUntil(deadlineAfter(millis))

    /**
     * Sleeps until [deadline], in the runtime's time source's nanoseconds.
     */
    fun sleepUntil(deadline: Long) {
        val _ = waitUntil<Unit>(0L, deadline) { null }
    }

    /**
     * Waits for [promise] to complete.
     *
     * @return its value
     * @throws dev.frozenmilk.dairy.mercurial.messaging.PromiseFailed if it failed
     */
    fun <T> await(promise: Promise<T>): T {
        if (!promise.isDone) {
            promise.whenDone { wake() }
            val _ = waitUntil(0L, Long.MAX_VALUE) { if (promise.isDone) Unit else null }
        }
        return promise.get()
    }

    /**
     * Waits up to [timeoutMillis] for [promise] to complete.
     *
     * @return true if it completed
     */
    fun await(promise: Promise<*>, timeoutMillis: Double): Boolean {
        if (!promise.isDone) {
            promise.whenDone { wake() }
            val _ = waitUntil(0L, deadlineAfter(timeoutMillis)) { if (promise.isDone) Unit else null }
        }
        return promise.isDone
    }
}

/**
 * A thread that runs fibers, one at a time.
 */
class FiberThread internal constructor(runnable: Runnable?, name: String) : Thread(runnable, name), ProcessThread {
    @Volatile
    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var fiber: Fiber<*>? = null

    override val currentProcess: Process?
        get() = fiber
}

/**
 * The runtime's fiber threads: a cached pool that grows on demand and never makes a fiber wait,
 * since a bounded pool could deadlock with every thread holding a fiber waiting on a queued one.
 * Idle threads are kept for 30 seconds.
 */
internal class FiberPool(private val name: String, private val runtime: Runtime) {
    private val counter = AtomicInteger()
    private val live = AtomicInteger()
    private val warned = AtomicBoolean()

    private val executor = ThreadPoolExecutor(
        0, Int.MAX_VALUE, 30L, TimeUnit.SECONDS, SynchronousQueue(),
    ) { runnable ->
        FiberThread(runnable, "$name-fiber-pool-${counter.getAndIncrement()}").apply { isDaemon = true }
    }

    fun start(fiber: Fiber<*>) {
        val n = live.incrementAndGet()
        val limit = runtime.timing.fiberSoftLimit
        if (n > limit && warned.compareAndSet(false, true)) {
            runtime.report("$n fibers are alive (soft limit $limit): are fibers starting faster than they finish?", null)
        } else if (n <= limit / 2) warned.set(false)
        if (fiber.dedicated) {
            FiberThread({ run(fiber) }, "fiber:${fiber.name}").apply { isDaemon = true }.start()
        } else {
            executor.execute { run(fiber) }
        }
    }

    private fun run(fiber: Fiber<*>) {
        val thread = Thread.currentThread() as FiberThread
        val pooledName = thread.name
        if (!fiber.dedicated) thread.name = "fiber:${fiber.name}"
        try {
            fiber.runOn(thread)
        } finally {
            val _ = live.decrementAndGet()
            if (!fiber.dedicated) {
                thread.name = pooledName
                thread.priority = Thread.NORM_PRIORITY
            }
        }
    }

    fun shutdown() = executor.shutdown()
}
