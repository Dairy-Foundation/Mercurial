package dev.frozenmilk.dairy.mercurial2.messaging

import dev.frozenmilk.dairy.mercurial2.processes.Process
import java.util.Arrays

sealed class Port<MSG : Any>(
    val name: String,
    val owner: Process,
    val optional: Optional,
    val senders: Senders,
) : SinkOrPort<MSG> {
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    protected val lock = Object()
    internal abstract val sink: Sink<MSG>
    private var subscriptions = arrayOfNulls<Subscription<MSG>>(
        if (senders === Senders.Single) 1
        else 4
    )
    private var size = 0

    private fun cleanSubscriptions() {
        var i = 0
        while (i < size) {
            val s = subscriptions[i]!!
            if (!s.active) {
                // swap-back pop
                subscriptions[i] = subscriptions[--size]
                subscriptions[size] = null
                continue
            }
            i++
        }
    }

    @JvmSynthetic
    internal fun subscribe(subscription: Subscription<MSG>) = synchronized(lock) {
        cleanSubscriptions()
        when (senders) {
            Senders.Single if subscriptions[0] === null -> {
                subscriptions[0] = subscription
                size = 1
            }
            Senders.Single -> throw IllegalStateException("port $name has a maximum of one sender")
            Senders.Multiple -> {
                if (size == subscriptions.size)
                    subscriptions = subscriptions.copyOf(size * 2)
                subscriptions[size++] = subscription
            }
        }
    }

    fun deactivateAll() = synchronized(lock) {
        var i = 0
        while (i < size) {
            subscriptions[i]?.deactivate()
            i++
        }
        Arrays.setAll(subscriptions, null)
        size = 0
    }

    enum class Optional {
        /**
         * There is a minimum of one source connected to this at all times.
         */
        Required,
        /**
         * There no minimum number of sources connected to this.
         */
        Optional,
    }

    enum class Senders {
        /**
         * There is a maximum of one source connected to this at all times.
         */
        Single,
        /**
         * There no maximum number of sources connected to this.
         */
        Multiple,
    }
}

class SignalPort<MSG : Any> internal constructor(
    name: String,
    owner: Process,
    optional: Optional = Optional.Required,
    senders: Senders = Senders.Single,
) : Port<MSG>(name, owner, optional, senders) {
    override val sink: SignalSink<MSG> = HEAD(owner)

    init {
        owner.claimPort(this)
    }

    fun query(): MSG = checkNotNull(sink.query()) {
        "Failed to query signal port $name. No source has been connected to this port."
    }
}

class EventPort<MSG : Any> internal constructor(
    name: String,
    owner: Process,
    optional: Optional = Optional.Required,
    senders: Senders = Senders.Single,
) : Port<MSG>(name, owner, optional, senders) {
    override val sink: EventSink<MSG> = when (senders) {
        Senders.Single -> SPSC(owner)
        Senders.Multiple -> MPSC(owner)
    }

    init {
        owner.claimPort(this)
    }
}
