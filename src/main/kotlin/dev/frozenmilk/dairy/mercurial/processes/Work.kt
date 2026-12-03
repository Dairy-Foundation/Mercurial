package dev.frozenmilk.dairy.mercurial.processes

import dev.frozenmilk.dairy.mercurial.messaging.MPSCSink
import dev.frozenmilk.dairy.mercurial.messaging.Promise
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Supplier

/**
 * A question for a process, answered on its own turn.
 * If the question throws, the asker's promise fails; the process carries on.
 */
internal class Asked<R>(
    private val question: Supplier<R>,
    val promise: Promise<R>,
) : Runnable {
    override fun run() {
        try {
            val _ = promise.complete(question.get())
        } catch (k: ProcessKilled) {
            val _ = promise.fail(k)
            throw k
        } catch (t: Throwable) {
            val _ = promise.fail(t)
        }
    }
}

/**
 * Sends [question] to run in [owner]'s context through its [work] sink.
 * If the owner has exited, or exits before answering, the promise fails with [ProcessExited].
 */
internal fun <R> ask(owner: Process, work: MPSCSink<Runnable>, question: Supplier<R>): Promise<R> {
    val promise = Promise<R>()
    work.send(Asked(question, promise))
    // the send is dropped once the owner has exited; its exit fails whatever it didn't answer
    val status = owner.status
    if (status is ExitReason) {
        val _ = promise.fail(ProcessExited(owner, status))
    }
    return promise
}

/**
 * Owner context, as the owner exits: fails every question it will never answer.
 */
internal fun failUnanswered(owner: Process, work: MPSCSink<Runnable>, reason: ExitReason) {
    while (true) {
        val action = work.poll() ?: return
        if (action is Asked<*>) {
            val _ = action.promise.fail(ProcessExited(owner, reason))
        }
    }
}

/**
 * Something a periodic timer sends that should never pile up:
 * the timer skips a send while the previous one hasn't run yet.
 */
internal interface Coalescing {
    /**
     * @return false if a previous send is still waiting to run
     */
    fun tryQueue(): Boolean
}

/**
 * A periodic action: a stalled process accumulates one pending run, not a backlog.
 */
internal class CoalescedAction(private val action: Runnable) : Runnable, Coalescing {
    private val queued = AtomicBoolean()

    override fun tryQueue() = queued.compareAndSet(false, true)

    override fun run() {
        queued.set(false)
        action.run()
    }
}
