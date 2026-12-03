package dev.frozenmilk.dairy.mercurial.messaging

/**
 * One link from a [Source] to a sink: a [Port] that other code connected
 * ([dev.frozenmilk.dairy.mercurial.processes.Scope.connect]),
 * or a process's own dynamic input (`listen`, `subscribe`, a mode's `on`).
 *
 * Immutable: a subscription is live exactly while it is in its source's subscriber array.
 * Only the source's owner changes that array (through [AddSub] and [RemoveSub]),
 * and a port's list is changed under the port's lock,
 * so no flag needs to be shared between threads.
 */
class Subscription<MSG : Any> internal constructor(
    val source: Source<MSG>,
    @get:JvmSynthetic
    internal val target: Sink<MSG>,
) {
    /**
     * The port this delivers to, or null for a process's own dynamic input.
     */
    val port: Port<MSG>?
        get() = target.port

    /**
     * Ends this subscription. Safe from any thread, and safe to call more than once.
     *
     * The port is free for another sender at once.
     * Delivery stops when the source's owner next applies its control work,
     * at its next drain point or publish.
     */
    fun disconnect() {
        removeFromPort()
        // dropped if the owner has exited: its exit already removed this, or never attached it
        source.owner.sendControl(RemoveSub(this))
    }

    /**
     * Source owner context.
     *
     * @return true if the source had no subscribers before this one
     */
    @JvmSynthetic
    internal fun attach(): Boolean = source.attachLocal(this)

    /**
     * Source owner context.
     *
     * @return true if this was the source's last subscriber
     */
    @JvmSynthetic
    internal fun detach(): Boolean {
        val emptied = source.detachLocal(this)
        removeFromPort()
        return emptied
    }

    @JvmSynthetic
    internal fun removeFromPort() {
        target.port?.remove(this)
    }

    override fun toString() = "$source -> ${target.port ?: target}"
}

/**
 * Connects [source] to [target]. Safe from any thread.
 *
 * 1. Add to the port's list, if [target] is behind one (throws if a single-sender port is taken).
 * 2. Ask the source's owner to attach it.
 * 3. If either owner has exited, undo: either their exit saw this, or we see their exit.
 */
internal fun <MSG : Any> connect(source: Source<MSG>, target: Sink<MSG>): Subscription<MSG> {
    val subscription = Subscription(source, target)
    target.port?.add(subscription)
    val owner = source.owner
    owner.sendControl(AddSub(subscription))
    if (owner.exited) subscription.removeFromPort()
    if (target.owner.exited) subscription.disconnect()
    return subscription
}
