package dev.frozenmilk.dairy.mercurial2.messaging

/**
 * One link from a [Source] to a [Port], returned by
 * [dev.frozenmilk.dairy.mercurial2.processes.Scope.connect].
 *
 * Immutable: a subscription is live exactly while it is in its source's subscriber array.
 * Only the source's owner changes that array (through [AddSub] and [RemoveSub]),
 * and the port's list is changed under the port's lock,
 * so no flag needs to be shared between threads.
 */
class Subscription<MSG : Any> internal constructor(
    val source: Source<MSG>,
    val port: Port<MSG>,
) {
    /**
     * Ends this subscription.
     *
     * Safe from any thread, and safe to call more than once.
     *
     * Asynchronous: it takes effect when the source's owner next applies its control work,
     * at its next drain point or publish.
     * Until then the port still counts this subscription,
     * so a port that accepts a single sender stays taken until the old sender has let go.
     */
    fun disconnect() {
        val owner = source.owner
        owner.sendControl(RemoveSub(this))
        // a dead owner never drains again:
        // its exit already removed this, or this was never attached
        if (owner.exited) removeFromPort()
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
    internal fun removeFromPort() = port.remove(this)

    override fun toString() = "$source -> $port"
}
