package dev.frozenmilk.dairy.mercurial2.messaging

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReferenceArray

// TODO: remove
class BoundedMPSC<T : Any>(capacity: Int = 256) {
    init {
        require(capacity > 1 && capacity and (capacity - 1) == 0) {
            "capacity must be a power of 2"
        }
    }
    private val mask = (capacity - 1).toLong()
    private val capacity = capacity.toLong()
    private val buf = AtomicReferenceArray<Any>(capacity)

    private val tail = AtomicLong()
    private val head = AtomicLong()

    /**
     * send a message into the channel,
     * the message must not be null.
     *
     * if this returns false,
     * the channel was full and the message could not be sent
     *
     * @return if the message was successfully sent
     */
    fun send(msg: T) : Boolean {
        while (true) {
            val t = tail.get()
            // the buffer is full, return false
            if (t - head.get() >= capacity) return false
            // try to acquire this cell
            if (tail.compareAndSet(t, t + 1)) {
                // publish the value
                buf.lazySet((t and mask).toInt(), msg)
                return true
            }
            // if that failed, we need to re-try
        }
    }

    /**
     * takes a message from the channel
     *
     * if the channel is empty, returns null
     *
     * @return the next value from the channel
     */
    @Suppress("UNCHECKED_CAST")
    fun poll(): T? {
        val h = head.get()
        // the mask + power of 2 makes this an extra fast modulo
        val i = (h and mask).toInt()
        var value = buf.get(i)
        // no value at head right now
        if (value === null) {
            // channel is actually empty
            if (h == tail.get()) return null
            // we are waiting for the producer to finish publishing the value
            do { value = buf.get(i) } while (value === null)
        }
        // clear the entry
        buf.lazySet(i, null)
        // update the head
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
        val h = head.get()
        // the mask + power of 2 makes this an extra fast modulo
        val i = (h and mask).toInt()
        var value = buf.get(i)
        // no value at head right now
        if (value === null) {
            // channel is actually empty
            if (h == tail.get()) return null
            // we are waiting for the producer to finish publishing the value
            do { value = buf.get(i) } while (value === null)
        }
        return value as T
    }
}
