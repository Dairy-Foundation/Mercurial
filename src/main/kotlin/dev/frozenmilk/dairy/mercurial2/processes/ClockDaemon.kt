package dev.frozenmilk.dairy.mercurial2.processes

import dev.frozenmilk.dairy.mercurial2.messaging.MPSC
import dev.frozenmilk.dairy.mercurial2.messaging.SignalSource
import dev.frozenmilk.dairy.mercurial2.messaging.Sink
import dev.frozenmilk.dairy.mercurial2.messaging.Source
import dev.frozenmilk.dairy.mercurial2.processes.ClockDaemon.Entry.Companion.deadline
import dev.frozenmilk.dairy.mercurial2.processes.ClockDaemon.Entry.Companion.fire
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.Volatile

class ClockDaemon(scope: Scope, val time: TimeSource) : Adapter(
    "clock", scope,
    Host(
        "clock-host",
        Thread.MAX_PRIORITY,
        time
    ),
) {

    data class Tick(val index: Long, val sample: Long, val now: Long, val missed: Long)

    companion object {
        private fun alignedNext(epoch: Long, now: Long, period: Long): Long {
            val elapsed = now - epoch
            val index = elapsed / period + 1
            return epoch + index * period
        }
    }

    internal sealed interface Entry {
        val cancelled: Boolean
        fun cancel()

        companion object {
            internal val Entry.deadline: Long
                get() = when (this) {
                    is Rate -> this.deadline
                    is SendAfter<*> -> this.deadline
                    is SendEvery<*> -> this.deadline
                }

            internal fun Entry.fire(clock: ClockDaemon, now: Long) {
                when (this) {
                    is Rate -> {
                        val index = (now - clock.epoch) / period
                        val missed = (index - lastIndex - 1).coerceAtLeast(0)
                        val tick = Tick(index, deadline, now, missed)
                        clock.publish(this, tick)
                        deadline = alignedNext(clock.epoch, now, period)
                    }

                    is SendAfter<*> -> {
                        destination.send(message)
                    }

                    is SendEvery<*> -> {
                        destination.send(message)
                        deadline = alignedNext(clock.epoch, now, period)
                    }
                }
            }
        }
    }

    // send a message after an amount of time
    class SendAfter<MSG : Any>(
        val deadline: Long,
        internal val destination: Sink<MSG>,
        val message: MSG,
    ) : Entry {
        @Volatile
        override var cancelled = false
            private set

        override fun cancel() {
            cancelled = true
        }
    }

    // send a message on a periodic frequency
    class SendEvery<MSG : Any>(
        val period: Long,
        internal val destination: Sink<MSG>,
        val message: MSG,
    ) : Entry {
        @JvmSynthetic
        internal var deadline = System.nanoTime() + period

        @Volatile
        override var cancelled = false
            private set

        override fun cancel() {
            cancelled = true
        }
    }

    // a periodic source
    class Rate(
        owner: Process,
        val period: Long,
    ) : SignalSource<Tick>(owner, "${period}ms-rate"), Entry {
        @JvmSynthetic
        internal var lastIndex = 0;

        @JvmSynthetic
        internal var deadline = System.nanoTime() + period

        @Volatile
        override var cancelled = false
            private set

        override fun cancel() {
            cancelled = true
        }
    }

    private val requests = MPSC<Entry>()
    private val rates = ConcurrentHashMap<Long, Rate>()
    private val epoch = time.nanos()

    @Volatile
    private var sleepingUntil = Long.MIN_VALUE

    private fun schedule(entry: Entry) {
        requests.send(entry)
        if (entry.deadline < sleepingUntil) wake()
    }

    fun <MSG : Any> sendAfter(waitMillis: Double, sink: Sink<MSG>, message: MSG): SendAfter<MSG> {
        val entry = SendAfter(System.nanoTime() + (waitMillis * 1000).toLong(), sink, message)
        schedule(entry)
        return entry
    }

    fun <MSG : Any> sendEvery(periodMillis: Double, sink: Sink<MSG>, message: MSG): SendEvery<MSG> {
        val entry = SendEvery((periodMillis * 1000).toLong(), sink, message)
        schedule(entry)
        return entry
    }

    fun rate(periodMillis: Double): SignalSource<Tick> = run {
        val periodNanos = (periodMillis * 1000).toLong()
        val rate = rates.computeIfAbsent(periodNanos) { period ->
            Rate(
                this,
                period,
            )
        }
        schedule(rate)
        rate
    }

    override fun onLastSubscriber(source: Source<*>) {
        if (source is Rate) rates.remove(source.period)
    }

    private val heap = PriorityQueue<Entry>(compareBy { it.deadline })

    override fun step(now: Long): Long {
        while (true) heap.add(requests.poll() ?: break)
        val now = time.nanos()
        while (true) {
            val top = heap.peek() ?: break
            if (top.cancelled) {
                heap.poll(); continue
            }
            if (top.deadline > now) break
            heap.poll()
            top.fire(this, now)
            if (top.deadline > now && !top.cancelled) heap.add(top)
        }
        val next = heap.peek()?.deadline ?: Long.MAX_VALUE
        sleepingUntil = next
        return if (requests.isEmpty()) next - time.nanos()
        else now
    }

    override fun teardown() {
        heap.clear()
    }
}

