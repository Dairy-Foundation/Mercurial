package dev.frozenmilk.dairy.mercurial2.messaging

import java.util.concurrent.atomic.AtomicLong

// TODO: remove
// generally these should be tiny in ftc,
// we add extra space to avoid checking the head / tail too often
class BoundedSPSC<T : Any>(capacity: Int = 256) {
    init {
        require(capacity > 1 && capacity and (capacity - 1) == 0) {
            "capacity must be a power of 2"
        }
    }
    private val mask = (capacity - 1).toLong()
    private val capacity = capacity.toLong()
    private val buf = arrayOfNulls<Any>(capacity)

    // TODO: pad these fields
    // head and tail do the ordering for us
    private val tail = AtomicLong()
    private val head = AtomicLong()

    // these are fields only used by the producer,
    // the tail that the producer is at,
    // we don't need to worry about checking the actual tail
    private var producerTail = 0L
    // the last value for head that the producer remembers
    private var headCache = 0L

    /**
     * send a message into the channel,
     * the message must not be null.
     */
    fun send(msg: T) : Boolean {
        val t = producerTail
        // if the tail is capacity ahead of the head, then we could be out of space
        if (t - headCache == capacity) {
            // update the last value of the head
            headCache = head.get()
            // if we are still out of space, then we are actually full
            if (t - headCache == capacity) return false
        }
        // the mask + power of 2 makes this an extra fast modulo
        buf[(t and mask).toInt()] = msg
        // update the tail positions
        producerTail = t + 1
        tail.lazySet(t + 1)
        return true
    }

    // these are fields only used by the consumer,
    // the head that the consumer is at,
    // we don't need to worry about checking the actual head
    private var consumerHead = 0L
    // the last value for tail that the consumer remembers
    private var tailCache = 0L

    /**
     * takes a message from the channel
     *
     * if the channel is empty, returns null
     *
     * @return the next value from the channel
     */
    @Suppress("UNCHECKED_CAST")
    fun poll(): T? {
        val h = consumerHead
        // if the head has reached the tail, we could be empty
        if (h == tailCache) {
            // update the last value of the tail
            tailCache = tail.get()
            // if we are empty, return null
            if (h == tailCache) return null
        }
        // the mask + power of 2 makes this an extra fast modulo
        val i = (h and mask).toInt()
        val value = buf[i]
        buf[i] = null
        // update the tail positions
        consumerHead = h + 1
        head.lazySet(h + 1)
        return value as T
    }

    /**
     * looks at the next value from the channel,
     * without removing it
     *
     * if the channel is empty, returns null
     *
     * @return the next value from the channel
     */
    @Suppress("UNCHECKED_CAST")
    fun peek(): T? {
        val h = consumerHead
        // if the head has reached the tail, we could be empty
        if (h == tailCache) {
            // update the last value of the tail
            tailCache = tail.get()
            // if we are empty, return null
            if (h == tailCache) return null
        }
        // the mask + power of 2 makes this an extra fast modulo
        val i = (h and mask).toInt()
        return buf[i] as T
    }
}
