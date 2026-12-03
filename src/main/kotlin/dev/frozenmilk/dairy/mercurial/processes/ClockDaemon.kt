package dev.frozenmilk.dairy.mercurial.processes

import dev.frozenmilk.dairy.mercurial.messaging.MPSC
import dev.frozenmilk.dairy.mercurial.messaging.SignalSource
import dev.frozenmilk.dairy.mercurial.messaging.Sink
import dev.frozenmilk.dairy.mercurial.messaging.Source
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentHashMap

/**
 * Fires timers and rate ticks, on its own high-priority host.
 *
 * All times come from [time], so simulation can drive it.
 *
 * - [sendAfter] and [sendEvery] are timers: fixed-rate, missed periods skipped rather than replayed,
 *   and dropped lazily, when next due, once cancelled or once their destination's owner has exited.
 * - [rate] returns one shared source per period, callable from anywhere.
 *   A rate is only on the timer heap while it has subscribers,
 *   and ticks on multiples of its period counted from the clock's epoch,
 *   so its phase is stable across dormancy and related rates coincide.
 */
class ClockDaemon internal constructor(
    host: Host,
    val time: TimeSource,
    scope: Scope,
) : Adapter("clock", host, scope) {
    /**
     * @param index global tick index: (scheduled - epoch) / period
     * @param scheduled when this tick was due
     * @param now when it actually fired
     * @param missed ticks skipped since the previous one
     */
    data class Tick(val index: Long, val scheduled: Long, val now: Long, val missed: Long)

    /**
     * A one-shot or periodic send. [cancel] is safe from any thread.
     */
    class Timer internal constructor(
        @get:JvmSynthetic
        internal var deadline: Long,
        private val period: Long,
        private val destination: Sink<*>,
        private val message: Any,
    ) {
        @Volatile
        var cancelled = false
            private set

        fun cancel() {
            cancelled = true
        }

        /**
         * @return true to stay scheduled
         */
        @JvmSynthetic
        internal fun fire(now: Long): Boolean {
            if (cancelled || destination.owner.exited) return false
            // a coalescing message still waiting to run isn't sent again
            if (message !is Coalescing || message.tryQueue()) {
                @Suppress("UNCHECKED_CAST")
                (destination as Sink<Any>).send(message)
            }
            if (period == 0L) return false
            // fixed rate, skipping missed periods
            deadline += ((now - deadline) / period + 1) * period
            return true
        }
    }

    internal class Rate(clock: ClockDaemon, val period: Long) : SignalSource<Tick>(clock, "rate(${period}ns)") {
        // clock thread only
        var deadline = 0L
        var lastIndex = 0L
        var armed = false
        var queued = false
    }

    private val epoch = time.nanos()
    private val requests = MPSC<Timer>()
    private val rates = ConcurrentHashMap<Long, Rate>()

    // clock thread only
    private val heap = PriorityQueue<Any>(16) { a, b -> deadlineOf(a).compareTo(deadlineOf(b)) }

    /**
     * The deadline the clock will next wake for, so a new earlier timer can wake it.
     */
    @Volatile
    private var sleepingUntil = Long.MIN_VALUE

    private fun deadlineOf(entry: Any): Long = when (entry) {
        is Timer -> entry.deadline
        is Rate -> entry.deadline
        else -> throw IllegalStateException("unknown clock entry $entry")
    }

    private fun toNanos(millis: Double) = Math.round(millis * 1_000_000.0)

    /**
     * Any thread. The request is queued before reading [sleepingUntil];
     * the clock writes [sleepingUntil] before checking the queue. One side always sees the other.
     */
    private fun schedule(timer: Timer): Timer {
        requests.send(timer)
        if (timer.deadline < sleepingUntil) wake()
        return timer
    }

    /**
     * Sends [message] to [sink] once, after [waitMillis].
     */
    fun <MSG : Any> sendAfter(waitMillis: Double, sink: Sink<MSG>, message: MSG): Timer =
        schedule(Timer(time.nanos() + toNanos(waitMillis), 0L, sink, message))

    /**
     * Sends [message] to [sink] every [periodMillis], starting one period from now.
     */
    fun <MSG : Any> sendEvery(periodMillis: Double, sink: Sink<MSG>, message: MSG): Timer {
        val period = toNanos(periodMillis)
        require(period > 0L) { "a timer's period must be positive" }
        return schedule(Timer(time.nanos() + period, period, sink, message))
    }

    /**
     * The shared tick source for [periodMillis], rounded to whole microseconds.
     * Callable from any thread or context; never blocks.
     */
    fun rate(periodMillis: Double): SignalSource<Tick> {
        val period = Math.round(periodMillis * 1_000.0) * 1_000L
        require(period > 0L) { "a rate's period must be at least one microsecond" }
        return rates.computeIfAbsent(period) { Rate(this, it) }
    }

    override fun onFirstSubscriber(source: Source<*>) {
        if (source !is Rate || source.armed) return
        source.armed = true
        val index = (time.nanos() - epoch) / source.period + 1
        source.deadline = epoch + index * source.period
        source.lastIndex = index - 1
        if (!source.queued) {
            source.queued = true
            heap.add(source)
        }
    }

    override fun onLastSubscriber(source: Source<*>) {
        if (source !is Rate || !source.armed) return
        source.armed = false
        if (source.queued) {
            source.queued = false
            heap.remove(source)
        }
    }

    private fun fire(rate: Rate, now: Long) {
        val index = (now - epoch) / rate.period
        val missed = (index - rate.lastIndex - 1).coerceAtLeast(0L)
        rate.lastIndex = index
        rate.deadline = epoch + (index + 1) * rate.period
        // publishing applies control work first, which may disarm or rearm this rate
        publish(rate, Tick(index, epoch + index * rate.period, now, missed))
    }

    override fun step(now: Long): Long {
        while (true) heap.add(requests.poll() ?: break)
        val t = time.nanos()
        while (true) {
            val top = heap.peek() ?: break
            if (deadlineOf(top) > t) break
            heap.poll()
            when (top) {
                is Timer -> if (top.fire(t)) heap.add(top)
                is Rate -> {
                    top.queued = false
                    if (top.armed) fire(top, t)
                    if (top.armed && !top.queued) {
                        top.queued = true
                        heap.add(top)
                    }
                }
            }
        }
        val next = heap.peek()?.let(::deadlineOf) ?: IDLE
        sleepingUntil = next
        // a request that arrived after the drain above might be earlier than next
        return if (requests.isEmpty()) next else t
    }

    override fun onExit(reason: ExitReason) {
        super.onExit(reason)
        heap.clear()
    }
}
