package dev.frozenmilk.dairy.mercurial2.messaging

internal class AddSub<MSG : Any>(val subscription: Subscription<MSG>) : ControlMessage() {
    fun attach() = subscription.source.attach(subscription)
}
