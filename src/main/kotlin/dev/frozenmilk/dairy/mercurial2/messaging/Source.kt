package dev.frozenmilk.dairy.mercurial2.messaging

import dev.frozenmilk.dairy.mercurial2.processes.Reactive

sealed class Source<MSG : Any>(val owner: Reactive, val name: String) {
    private var subscriptions = arrayOfNulls<Subscription<MSG>>(4)
    private var size = 0

    internal fun subscribe(subscription: Subscription<MSG>) {
        if (!subscription.active) return
        // double to fit
        if (size == subscriptions.size) subscriptions = subscriptions.copyOf(size * 2)
        subscriptions[size++] = subscription
        onAdded(subscription)
    }

    internal open fun deliverAll(message: MSG) {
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
    }

    protected open fun onAdded(subscription: Subscription<MSG>) {}

    override fun toString() = name
}

class SignalSource<MSG : Any>(
    owner: Reactive,
    name: String,
    private var initial: MSG,
) : Source<MSG>(owner, name) {
    override fun deliverAll(message: MSG) {
        initial = message
        super.deliverAll(message)
    }

    override fun onAdded(subscription: Subscription<MSG>) {
        subscription.port.sink.send(initial)
    }
}

class EventSource<MSG : Any>(owner: Reactive, name: String) : Source<MSG>(owner, name)
