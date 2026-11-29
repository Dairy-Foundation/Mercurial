package dev.frozenmilk.dairy.mercurial2.messaging

import dev.frozenmilk.dairy.mercurial2.processes.Process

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
}

sealed class SignalSink<MSG : Any>(owner: Process) : Sink<MSG>(owner) {
    /**
     * gets the most recently received value without clearing it,
     * continues to remember this value even after being cleared
     */
    abstract fun query(): MSG?
}

sealed class EventSink<MSG : Any>(owner: Process) : Sink<MSG>(owner)
