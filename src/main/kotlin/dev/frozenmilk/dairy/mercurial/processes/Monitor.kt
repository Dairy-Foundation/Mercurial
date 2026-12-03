package dev.frozenmilk.dairy.mercurial.processes

import dev.frozenmilk.dairy.mercurial.messaging.Down
import dev.frozenmilk.dairy.mercurial.messaging.SPSCSink
import dev.frozenmilk.dairy.mercurial.messaging.Sink
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sends one [Down] to a sink when [target] exits.
 *
 * Kept on the target's watcher list, which the target takes once as it exits,
 * so the Down is delivered exactly once, even when monitoring starts as the target exits,
 * or after it has already exited.
 */
class Monitor private constructor(
    val target: Process,
    private val sink: Sink<Down>,
) {
    private val done = AtomicBoolean()

    /**
     * Stops monitoring. Safe from any thread. Does nothing if the Down was already sent.
     */
    fun cancel() {
        if (done.compareAndSet(false, true)) target.forget(this)
    }

    @JvmSynthetic
    internal fun deliver(reason: ExitReason) {
        if (done.compareAndSet(false, true)) sink.send(Down(target, reason))
    }

    override fun toString() = "monitor of ${target.name} into $sink"

    internal companion object {
        fun start(target: Process, sink: Sink<Down>): Monitor {
            // Downs from different targets arrive from different threads
            require(sink !is SPSCSink<*>) {
                "monitor into an event sink, a signal sink, or a port that accepts multiple senders"
            }
            val monitor = Monitor(target, sink)
            if (!target.watch(monitor)) monitor.deliver(target.status as ExitReason)
            return monitor
        }
    }
}

/**
 * One side of a link: notifies [partner] when its owner exits abnormally.
 */
internal class Link(val partner: Process) {
    lateinit var reverse: Link

    override fun toString() = "link to ${partner.name}"
}

/**
 * The reason a promise failed because the process that should have completed it exited first.
 */
class ProcessExited(val process: Process, val reason: ExitReason) :
    RuntimeException("${process.name} exited ($reason)")
