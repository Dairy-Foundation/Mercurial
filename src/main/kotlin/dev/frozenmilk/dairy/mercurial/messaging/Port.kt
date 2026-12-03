package dev.frozenmilk.dairy.mercurial.messaging

import dev.frozenmilk.dairy.mercurial.processes.Process

/**
 * A process's public input: a connect-only view of a sink it owns.
 *
 * The only thing other code can do with a port is connect a source to it
 * (see [dev.frozenmilk.dairy.mercurial.processes.Scope.connect]),
 * so nobody can send to the sink behind it by hand.
 *
 * The port keeps the subscriptions that target it, behind its own lock,
 * which is only taken by connecting, disconnecting, start checks and exits,
 * never by sending or receiving.
 */
sealed class Port<MSG : Any>(
    val name: String,
    val owner: Process,
    val optional: Optional,
    val senders: Senders,
) {
    @get:JvmSynthetic
    internal abstract val sink: Sink<MSG>

    // guarded by this
    private val subscriptions = ArrayList<Subscription<MSG>>(
        if (senders === Senders.Single) 1
        else 4
    )

    /**
     * The number of sources currently connected.
     */
    val senderCount: Int
        get() = synchronized(this) { subscriptions.size }

    @JvmSynthetic
    internal fun add(subscription: Subscription<MSG>) {
        synchronized(this) {
            check(senders !== Senders.Single || subscriptions.isEmpty()) {
                "port '$this' accepts a single sender, and already has one (or is still disconnecting it)"
            }
            subscriptions.add(subscription)
        }
    }

    /**
     * Idempotent.
     */
    @JvmSynthetic
    internal fun remove(subscription: Subscription<*>) {
        synchronized(this) { subscriptions.remove(subscription) }
    }

    /**
     * Owner context, as the owner exits: every source still sending here is told to stop.
     */
    @JvmSynthetic
    internal fun ownerExited() {
        val connected = synchronized(this) {
            val copy = subscriptions.toTypedArray()
            subscriptions.clear()
            copy
        }
        for (subscription in connected) subscription.source.owner.sendControl(RemoveSub(subscription))
    }

    @JvmSynthetic
    internal fun check() = synchronized(this) {
        check(optional !== Optional.Required || subscriptions.isNotEmpty()) {
            "port '$this' is required, but nothing is connected to it"
        }
    }

    override fun toString() = "${owner.name}.$name"

    enum class Optional {
        /**
         * At least one source must be connected before the process starts.
         */
        Required,

        /**
         * There is no minimum number of connected sources.
         */
        Optional,
    }

    enum class Senders {
        /**
         * At most one source may be connected at a time.
         */
        Single,

        /**
         * Any number of sources may be connected.
         */
        Multiple,
    }
}

/**
 * A port that keeps only the latest message.
 */
class SignalPort<MSG : Any> internal constructor(
    name: String,
    owner: Process,
    optional: Optional = Optional.Required,
    senders: Senders = Senders.Single,
) : Port<MSG>(name, owner, optional, senders) {
    override val sink = SignalSink<MSG>(owner).also { it.port = this }

    /**
     * Owner only. The latest message, whether or not it has been received.
     */
    fun query(): MSG? {
        owner.checkInContext("query port '$name'")
        return sink.query()
    }
}

/**
 * A port that keeps every message, in order.
 */
class EventPort<MSG : Any> internal constructor(
    name: String,
    owner: Process,
    optional: Optional = Optional.Required,
    senders: Senders = Senders.Single,
) : Port<MSG>(name, owner, optional, senders) {
    override val sink: Sink<MSG> = when (senders) {
        Senders.Single -> SPSCSink<MSG>(owner)
        Senders.Multiple -> MPSCSink<MSG>(owner)
    }.also { it.port = this }
}
