package dev.frozenmilk.dairy.mercurial2.messaging

import dev.frozenmilk.dairy.mercurial2.processes.ClockDaemon
import dev.frozenmilk.dairy.mercurial2.processes.Process
import java.util.concurrent.atomic.AtomicReference

/**
 * Receiver-owned storage for messages. Only the [owner] may receive from a sink.
 *
 * Sending always keeps the message (a sink never drops messages because its owner isn't
 * interested right now), then reads the owner's interest and wakes it if this sink's bit is set.
 * The store or claim comes before the volatile read of interest,
 * and the owner writes interest before checking newly interesting sinks,
 * so one side always sees the other and no wakeup is lost.
 *
 * Messages sent to a sink whose owner has exited are discarded.
 *
 * Users create [MPSCSink]s and [SignalSink]s through their process's factories.
 * Ports hide their sinks, which may be single-producer.
 */
sealed class Sink<MSG : Any>(val owner: Process) {
    @get:JvmSynthetic
    internal val slot: Int = owner.claimSink(this)

    /**
     * The port this sink sits behind, if any.
     */
    @JvmSynthetic
    internal var port: Port<MSG>? = null

    /**
     * Owner only. Takes the next message, or returns null if there is none.
     */
    abstract fun poll(): MSG?

    /**
     * Owner only. May also return [MPSC.NOT_READY], for a slot that has been claimed but not written yet.
     */
    @JvmSynthetic
    internal open fun pollInternal(): Any? = poll()

    /**
     * Owner only.
     */
    abstract fun isEmpty(): Boolean

    /**
     * Owner only.
     */
    fun isNotEmpty() = !isEmpty()

    /**
     * Sends a message to this sink.
     */
    abstract fun send(message: MSG)

    protected fun wakeIfInterested() {
        if (owner.interest and (1L shl slot) != 0L) owner.wake()
    }

    /**
     * Sends [message] to this sink after [waitMillis].
     */
    fun sendAfter(waitMillis: Double, message: MSG): ClockDaemon.Timer =
        owner.scope.clock.sendAfter(waitMillis, this, message)

    /**
     * Sends [message] to this sink every [periodMillis].
     */
    fun sendEvery(periodMillis: Double, message: MSG): ClockDaemon.Timer =
        owner.scope.clock.sendEvery(periodMillis, this, message)

    override fun toString() = "${owner.name}[$slot]"
}

/**
 * Keeps only the latest message.
 */
class SignalSink<MSG : Any> internal constructor(owner: Process) : Sink<MSG>(owner) {
    private val pending = AtomicReference<MSG?>()

    // owner-confined
    private var last: MSG? = null

    /**
     * Replaces any message that hasn't been received yet. Always succeeds.
     */
    override fun send(message: MSG) {
        if (owner.exited) return
        pending.set(message)
        wakeIfInterested()
    }

    override fun poll(): MSG? {
        val msg = pending.getAndSet(null) ?: return null
        last = msg
        return msg
    }

    override fun isEmpty() = pending.get() === null

    /**
     * Owner only. The latest message, whether or not it has been received.
     */
    fun query(): MSG? {
        pending.get()?.let { last = it }
        return last
    }
}

/**
 * Keeps every message, in order, from any number of producers.
 */
class MPSCSink<MSG : Any> internal constructor(owner: Process) : Sink<MSG>(owner) {
    private val mpsc = MPSC<MSG>()

    override fun send(message: MSG) {
        if (owner.exited) return
        // the claim is a CAS, so it is ordered before the read of interest
        mpsc.send(message)
        wakeIfInterested()
    }

    override fun poll(): MSG? = mpsc.poll()

    @JvmSynthetic
    override fun pollInternal(): Any? = mpsc.pollInternal()

    override fun isEmpty() = mpsc.isEmpty()
}

/**
 * Keeps every message, in order, from exactly one producer thread at a time.
 *
 * Only used behind ports that accept a single sender:
 * [Subscription.disconnect] only frees the port once the old sender has let go,
 * so two sources never send at once.
 */
internal class SPSCSink<MSG : Any>(owner: Process) : Sink<MSG>(owner) {
    private val spsc = SPSC<MSG>()

    override fun send(message: MSG) {
        if (owner.exited) return
        // SPSC publishes with a volatile store, so it is ordered before the read of interest
        spsc.send(message)
        wakeIfInterested()
    }

    override fun poll(): MSG? = spsc.poll()
    override fun isEmpty() = spsc.isEmpty()
}
