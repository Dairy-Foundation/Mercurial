package dev.frozenmilk.dairy.mercurial2.messaging

import dev.frozenmilk.dairy.mercurial2.processes.Process
import java.util.concurrent.atomic.AtomicReference

/**
 * A single value thread safe channel
 *
 * Used to receive just the newest value (i.e. the head of the data stream)
 *
 * can also be queried
 */
class HEAD<MSG : Any> internal constructor(owner: Process) : SignalSink<MSG>(owner) {
    private val pending = AtomicReference<MSG?>()
    private var last: MSG? = null

    /**
     * sends a new value to the channel,
     * replaces the old one,
     * always succeeds
     */
    override fun send(message: MSG) {
        pending.set(message)
        if (listening) owner.wake()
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

    override fun query(): MSG? {
        pending.get()?.let { last = it }
        return last
    }
}
