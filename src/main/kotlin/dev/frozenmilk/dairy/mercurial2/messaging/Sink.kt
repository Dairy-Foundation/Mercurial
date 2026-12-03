package dev.frozenmilk.dairy.mercurial2.messaging

import dev.frozenmilk.dairy.mercurial2.processes.Process
import java.util.concurrent.atomic.AtomicReference

// TODO: should be able to decide if
//  messages are dropped while owner not listening
//  for signals, that means also clearing the query value
//  tbh i think it makes most sense to drop events while not interested
sealed class Sink<MSG : Any>(val owner: Process) : SinkOrPort<MSG> {
    val slot = owner.claimSink(this)

    protected val listening
        get() = owner.interest and (1L shl slot) != 0L

    /**
     * takes a message from the channel
     *
     * if the channel is empty, returns null
     *
     * @return the next value from the channel
     */
    abstract fun poll(): MSG?

    /**
     * @return the channel is empty
     */
    abstract fun isEmpty(): Boolean

    /**
     * @return the channel is not empty
     */
    fun isNotEmpty() = !isEmpty()

    /**
     * Sends a message to the sink
     */
    abstract fun send(message: MSG)

    fun sendAfter(waitMillis: Double, message: MSG) = owner.scope.clock.sendAfter(
        waitMillis = waitMillis,
        sink = this,
        message = message,
    )

    fun sendEvery(periodMillis: Double, message: MSG) = owner.scope.clock.sendEvery(
        periodMillis = periodMillis,
        sink = this,
        message = message,
    )
}

class SignalSink<MSG : Any>(owner: Process) : Sink<MSG>(owner) {
    private val pending = AtomicReference<MSG?>()
    private var last: MSG? = null

    /**
     * sends a new value to the channel,
     * replaces the old one,
     * always succeeds
     */
    override fun send(message: MSG) {
        if (listening) {
            pending.set(message)
            owner.wake()
        }
    }

    /**
     * gets and clears the message from the channel
     */
    override fun poll(): MSG? {
        val msg = pending.getAndSet(null) ?: return null
        last = msg
        return msg
    }

    override fun isEmpty() = pending.get() === null

    fun query(): MSG? {
        pending.get()?.let { last = it }
        return last
    }
}

class MPSCSink<MSG : Any>(owner: Process) : Sink<MSG>(owner) {
    private val mpsc = MPSC<MSG>()
    override fun poll(): MSG? = mpsc.poll()
    override fun isEmpty() = mpsc.isEmpty()
    override fun send(message: MSG) {
        if (listening) {
            mpsc.send(message)
            owner.wake()
        }
    }
}

class SPSCSink<MSG : Any>(owner: Process) : Sink<MSG>(owner) {
    private val spsc = SPSC<MSG>()
    override fun poll(): MSG? = spsc.poll()
    override fun isEmpty() = spsc.isEmpty()
    override fun send(message: MSG) {
        if (listening) {
            spsc.send(message)
            owner.wake()
        }
    }
}
