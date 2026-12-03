package dev.frozenmilk.dairy.mercurial2.messaging

import dev.frozenmilk.dairy.mercurial2.processes.Process
import java.util.Arrays
import kotlin.concurrent.Volatile

sealed class Source<MSG : Any>(val owner: Process, val name: String) {
    private var subscriptions = arrayOfNulls<Subscription<MSG>>(4)
    private var size = 0
    @Volatile
    var open = owner.alive
        private set

    init {
        owner.sendControl(Adopt(this))
    }

    internal fun attach(subscription: Subscription<MSG>): Boolean {
        if (!open) return false
        if (!subscription.active) return false
        val wasEmpty = size == 0
        // double to fit
        if (size == subscriptions.size) subscriptions = subscriptions.copyOf(size * 2)
        subscriptions[size++] = subscription
        onAdded(subscription)
        return wasEmpty
    }

    internal open fun deliverAll(message: MSG): Boolean {
        var i = 0
        while (i < size) {
            val s = subscriptions[i]!!
            if (!s.active) {
                // swap-back pop
                subscriptions[i] = subscriptions[--size]
                subscriptions[size] = null
                continue
            }
            s.port.sink.send(message)
            i++
        }
        return size == 0
    }

    protected open fun onAdded(subscription: Subscription<MSG>) {}

    @JvmSynthetic
    internal fun close() {
        open = false
        var i = 0
        while (i < size) {
            val s = subscriptions[i]!!
            s.deactivate()
            i++
        }
        Arrays.fill(subscriptions, null)
    }

    override fun toString() = name
}

open class SignalSource<MSG : Any> @JvmOverloads constructor(
    owner: Process,
    name: String,
    initial: MSG? = null,
) : Source<MSG>(owner, name) {
    private var latest = initial
    final override fun deliverAll(message: MSG) : Boolean {
        latest = message
        return super.deliverAll(message)
    }

    final override fun onAdded(subscription: Subscription<MSG>) {
        subscription.port.sink.send(latest ?: return)
    }
}

open class EventSource<MSG : Any>(owner: Process, name: String) : Source<MSG>(owner, name)
