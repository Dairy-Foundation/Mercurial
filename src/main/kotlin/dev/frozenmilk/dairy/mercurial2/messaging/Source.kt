package dev.frozenmilk.dairy.mercurial2.messaging

import dev.frozenmilk.dairy.mercurial2.processes.Process

/**
 * A publisher. Only its [owner] may publish to it, from the owner's own context.
 *
 * Everything here is owner-confined:
 * the subscriber array only changes when the owner applies [AddSub] and [RemoveSub],
 * so publishing is a plain indexed loop with no locks, flags or allocation.
 *
 * A source joins its owner's list of sources when its first subscription is attached,
 * so the owner's exit can remove its subscriptions from their ports.
 * A source that was never connected has nothing to clean up.
 */
sealed class Source<MSG : Any>(val owner: Process, val name: String) {
    // owner-confined
    private var subscriptions = arrayOfNulls<Subscription<MSG>>(4)
    private var size = 0

    @JvmSynthetic
    internal var listed = false

    @JvmSynthetic
    internal var closed = false

    /**
     * Owner context only.
     */
    val subscriberCount: Int
        get() = size

    /**
     * @return true if this was the first subscriber
     */
    @JvmSynthetic
    internal fun attachLocal(subscription: Subscription<MSG>): Boolean {
        if (closed) {
            subscription.removeFromPort()
            return false
        }
        if (!listed) {
            owner.list(this)
            listed = true
        }
        val wasEmpty = size == 0
        // double to fit
        if (size == subscriptions.size) subscriptions = subscriptions.copyOf(size * 2)
        subscriptions[size++] = subscription
        onAdded(subscription)
        return wasEmpty
    }

    /**
     * @return true if this removed the last subscriber
     */
    @JvmSynthetic
    internal fun detachLocal(subscription: Subscription<MSG>): Boolean {
        var i = 0
        while (i < size) {
            if (subscriptions[i] === subscription) {
                // swap-back pop
                subscriptions[i] = subscriptions[--size]
                subscriptions[size] = null
                return size == 0
            }
            i++
        }
        return false
    }

    @JvmSynthetic
    internal open fun deliverAll(message: MSG) {
        var i = 0
        while (i < size) {
            subscriptions[i]!!.port.sink.send(message)
            i++
        }
    }

    /**
     * Removes every subscription from its port. Later [AddSub]s for this source are refused.
     */
    @JvmSynthetic
    internal fun closeLocal() {
        if (closed) return
        closed = true
        var i = 0
        while (i < size) {
            subscriptions[i]!!.removeFromPort()
            subscriptions[i] = null
            i++
        }
        size = 0
    }

    protected open fun onAdded(subscription: Subscription<MSG>) {}

    override fun toString() = "${owner.name}.$name"
}

/**
 * For values where only the most recent one matters to a subscriber.
 * A new subscriber receives the latest published value as soon as it is attached.
 *
 * The latest value is private to the owner: everyone else connects a sink or port to read it.
 */
open class SignalSource<MSG : Any> internal constructor(
    owner: Process,
    name: String,
    initial: MSG? = null,
) : Source<MSG>(owner, name) {
    // owner-confined
    private var latest = initial

    final override fun deliverAll(message: MSG) {
        latest = message
        super.deliverAll(message)
    }

    final override fun onAdded(subscription: Subscription<MSG>) {
        subscription.port.sink.send(latest ?: return)
    }
}

/**
 * Delivers every value to every subscriber.
 */
open class EventSource<MSG : Any> internal constructor(
    owner: Process,
    name: String,
) : Source<MSG>(owner, name)
