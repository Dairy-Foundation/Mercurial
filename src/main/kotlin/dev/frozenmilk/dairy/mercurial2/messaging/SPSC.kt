package dev.frozenmilk.dairy.mercurial2.messaging

import java.util.concurrent.atomic.AtomicReferenceArray

class SPSC<MSG : Any>(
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

    private object JUMP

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
    private var pRing = AtomicReferenceArray<Any?>(initialCapacity + 1)

    private var pMask = initialCapacity - 1
    private var pIdx = 0L

    // cached upper limit on the index
    // always leaves one slot for JUMP
    private var pLimit = initialCapacity.toLong() - 1L

    /**
     * Sends a message into the channel
     */
    fun send(message: MSG) {
        val ring = pRing
        val mask = pMask
        val idx = pIdx
        if (idx >= pLimit) {
            // look well ahead: if that slot is free, every slot before it is too,
            // because the consumer frees slots in order
            val ahead = idx + maxOf(1, (mask + 1) shr 2)
            if (ring.get((ahead and mask.toLong()).toInt()) == null) {
                pLimit = ahead
            } else if (ring.get(((idx + 1) and mask.toLong()).toInt()) != null) {
                // the slot after this one is taken: the ring is full, grow it
                resize(ring, mask, idx, message)
                pIdx = idx + 1
                return
            }
        }
        // volatile, not lazySet: see the note on wake-ups
        ring.set((idx and mask.toLong()).toInt(), message)
        pIdx = idx + 1
    }

    private fun resize(old: AtomicReferenceArray<Any?>, oldMask: Int, idx: Long, msg: MSG) {
        val oldCap = oldMask + 1
        val newCap = if (oldCap < maxCapacity) oldCap shl 1 else oldCap
        val newMask = newCap - 1
        val next = AtomicReferenceArray<Any?>(newCap + 1)
        // the message goes into the new ring first
        next.lazySet((idx and newMask.toLong()).toInt(), msg)
        // then the link
        old.lazySet(oldCap, next)
        pRing = next
        pMask = newMask
        // every slot of the new ring is fresh
        pLimit = idx + newMask
        // publishing JUMP publishes the link and the message with it
        old.set((idx and oldMask.toLong()).toInt(), JUMP)
    }
    // consumer-private
    // the current ring we're consuming
    // consumer-private
    private var cRing = pRing
    private var cMask = pMask
    private var cIdx = 0L

    /**
     * the next unread message without consuming it,
     * following a JUMP if there is one,
     * or null if the channel is empty
     */
    private fun read(): Any? {
        var off = (cIdx and cMask.toLong()).toInt()
        var msg = cRing.get(off) ?: return null
        if (msg === JUMP) {
            @Suppress("UNCHECKED_CAST")
            cRing = cRing.get(cMask + 1) as AtomicReferenceArray<Any?>
            cMask = cRing.length() - 2
            off = (cIdx and cMask.toLong()).toInt()
            // written before the JUMP was published, so never null
            msg = cRing.get(off)!!
        }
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
    fun poll(): MSG? {
        val msg = read() ?: return null
        // release: hands the slot back to the producer
        cRing.lazySet((cIdx and cMask.toLong()).toInt(), null)
        cIdx += 1
        return msg as MSG
    }

    fun isEmpty() = read() === null
    fun isNotEmpty() = read() !== null
}
