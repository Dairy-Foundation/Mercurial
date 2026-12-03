package dev.frozenmilk.dairy.mercurial2.messaging

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.math.max

class MPSC<MSG : Any>(
    initialCapacity: Int = 256,
    private val maxCapacity: Int = 1 shl 20
) {
    init {
        require(initialCapacity > 1 && initialCapacity and (initialCapacity - 1) == 0) {
            "initial capacity must be a power of 2"
        }
        require(maxCapacity >= initialCapacity && maxCapacity and (maxCapacity - 1) == 0) {
            "max capacity must be at least as large as initial capacity and a power of 2"
        }
        require(maxCapacity <= 1 shl 30) {
            "max capacity must be at most ${1 shl 30}"
        }
    }

    private class Ring(val data: AtomicReferenceArray<Any?>, val start: Long) {
        val mask = (data.length() - 2)
        val cap get() = mask + 1
    }

    private object JUMP

    @Suppress("ClassName")
    object NOT_READY

    companion object {
        @JvmField
        val NOT_READY = MPSC.NOT_READY
    }

    //
    // design notes:
    // indexes are monotonically increasing
    // odd indexes are used to indicate that the ring is being resized
    //
    // each ring buffer has an extra space at the end called the link
    // when we resize a ring we leave the old in place,
    // for the consumer to keep working on
    // we set the producer index to be odd,
    // make and install a new ring,
    // set the link of the old ring to the new ring
    // and set the last slot of the old to JUMP
    // which instructs the consumer to jump to the linked new ring

    // producer-private
    @Volatile
    private var pRing = Ring(AtomicReferenceArray(initialCapacity + 1), 0)

    // monotonically increasing index
    private val pIdx = AtomicLong()

    // cached upper limit on the index
    // always leaves one slot for JUMP
    private val pLimit = AtomicLong(initialCapacity - 1L)

    /**
     * Sends a message into the channel
     */
    fun send(message: MSG) {
        while (true) {
            // acquire the current index
            val idx = pIdx.get()
            // if the index is odd,
            // then the ring is being resized,
            // wait
            if (idx and 1L != 0L) {
                Thread.yield()
                continue
            }
            val ring = pRing
            // the actual index
            val seq = idx shr 1
            // if the seq is at the limit then
            if (seq >= pLimit.get()) {
                // the upper index limit, leaving space for JUMP
                val limit = max(ring.start, cIdx.get()) + ring.mask
                // this ring is actually full, time to make a new one
                if (seq >= limit) {
                    // set the index to an odd number, we are resizing!
                    if (pIdx.compareAndSet(idx, idx + 1)) {
                        resize(ring, seq, idx, message)
                        // must return out of the loop
                        return
                    }
                    // someone else beat us to resizing...
                    continue
                }
                // set the new limit
                pLimit.lazySet(limit)
            }

            // claim slot, write data
            if (pIdx.compareAndSet(idx, idx + 2)) {
                ring.data.lazySet(
                    (seq and ring.mask.toLong()).toInt(),
                    message,
                )
                // must return out of the loop here
                return
            }
        }
    }

    private fun resize(old: Ring, seq: Long, idx: Long, msg: MSG) {
        // next power of 2 up
        val newCap = if (old.cap < maxCapacity) old.cap shl 1 else old.cap
        // new ring
        val next = Ring(AtomicReferenceArray(newCap + 1), seq)
        // set the first value in the new ring to the new element
        next.data.lazySet((seq and next.mask.toLong()).toInt(), msg)
        // set the link slot of the old ring to the next ring
        old.data.lazySet(old.cap, next.data)
        pRing = next
        // new upper limit
        pLimit.lazySet(seq + next.mask)
        // setting the index to an even number unlocks the other producers
        pIdx.lazySet(idx + 2)
        // tell the consumer to JUMP! to the linked new ring
        old.data.lazySet((seq and old.mask.toLong()).toInt(), JUMP)
    }

    // consumer-private
    // the current ring we're consuming
    private var cRing = pRing.data

    // monotonically increasing index
    private val cIdx = AtomicLong()
    private var cSeq = 0L
    private var cMask = initialCapacity - 1

    private fun read(): Any? {
        var seq = (cSeq and cMask.toLong()).toInt()
        var msg = cRing.get(seq)
        if (msg === null) {
            // an odd pIdx means a resizing producer has claimed (pIdx shr 1)
            return if (cSeq == (pIdx.get() + 1) shr 1) null else NOT_READY
        }
        // if its JUMP, we need to move to the next ring
        if (msg === JUMP) {
            // new ring
            @Suppress("UNCHECKED_CAST")
            cRing = cRing.get(cMask + 1) as AtomicReferenceArray<Any?>
            cMask = cRing.length() - 2
            seq = (cSeq and cMask.toLong()).toInt()
            // the msg will be valid
            msg = cRing.get(seq)
        }
        return msg
    }

    /**
     * takes a message from the channel
     *
     * if the channel is empty, returns null
     *
     * if the channel has a message coming in, returns NOT_READY
     *
     * @return the next value from the channel
     */
    fun pollInternal(): Any? {
        val msg = read()
        if (msg === null) return null
        if (msg === NOT_READY) return NOT_READY
        val seq = (cSeq and cMask.toLong()).toInt()
        // clear
        cRing.lazySet(seq, null)
        cSeq += 1L
        cIdx.lazySet(cSeq)
        return msg
    }

    /**
     * takes a message from the channel
     *
     * if the channel is empty, returns null
     *
     * @return the next value from the channel
     */
    @Suppress("UNCHECKED_CAST")
    fun poll(): MSG? = when (val msg = pollInternal()) {
        null -> null
        NOT_READY -> null
        else -> msg as MSG
    }

    fun isEmpty() = read() === null
    fun isNotEmpty() = read() !== null
}
