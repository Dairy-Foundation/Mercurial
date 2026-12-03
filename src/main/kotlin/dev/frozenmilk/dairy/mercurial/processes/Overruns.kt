package dev.frozenmilk.dairy.mercurial.processes

import java.util.Locale
import java.util.WeakHashMap

private fun ms(nanos: Long) = String.format(Locale.ROOT, "%.1f ms", nanos / 1_000_000.0)

/**
 * Slow-turn bookkeeping for one reactive. Rare path, so it just synchronises.
 */
internal class SlowTurns {
    private val warned = HashSet<String>()
    private var count = 0
    private var worst = 0L
    private var windowStart = 0L
    // when the last severe turn was reported, if one has been
    private var lastSevere = 0L
    private var severeReported = false

    /**
     * @return a report to make now, or null
     */
    @Synchronized
    fun record(what: String, duration: Long, now: Long, timing: Timing, paused: Boolean): String? {
        count++
        if (duration > worst) worst = duration
        if (paused) {
            return if (warned.add("$what (paused)")) {
                windowStart = now
                "$what ran ${ms(duration)} in one turn, overlapping a system pause (GC or the OS), so it may not be at fault"
            } else summary(what, now, timing)
        }
        // (now - Long.MIN_VALUE would overflow, so the first severe turn is tracked separately)
        if (duration >= timing.severeTurnNanos && (!severeReported || now - lastSevere >= timing.severeGapNanos)) {
            severeReported = true
            lastSevere = now
            return "severe: $what ran ${ms(duration)} in one turn, holding up everything queued on its worker"
        }
        if (warned.add(what)) {
            windowStart = now
            return "slow turn: $what ran ${ms(duration)} in one turn (warning above ${ms(timing.slowTurnNanos)})"
        }
        return summary(what, now, timing)
    }

    private fun summary(what: String, now: Long, timing: Timing): String? {
        if (now - windowStart < timing.summaryNanos) return null
        val message = "$what: $count slow turns in the last ${ms(now - windowStart)}, worst ${ms(worst)}"
        count = 0
        worst = 0L
        windowStart = now
        return message
    }
}

/**
 * Slow-turn reports, and the record of system pauses the sampler has seen.
 */
internal class Overruns(private val runtime: Runtime, private val timing: Timing) {
    @Volatile
    private var pauseStart = 0L

    @Volatile
    private var pauseEnd = 0L

    fun pause(start: Long, end: Long) {
        pauseStart = start
        pauseEnd = end
    }

    /**
     * Called by a worker after every turn.
     */
    fun turnFinished(reactive: Reactive, start: Long, end: Long) {
        val duration = end - start
        if (duration < timing.slowTurnNanos) return
        val pauseEnd = pauseEnd
        val paused = pauseEnd != 0L && pauseEnd >= start && pauseStart <= end
        val message = reactive.slowTurns.record(reactive.describe(), duration, end, timing, paused) ?: return
        runtime.report(message, null)
    }
}

/**
 * Where a stuck thread is, captured from another thread.
 */
class StuckTrace internal constructor(thread: Thread) : Throwable("stack of ${thread.name}") {
    init {
        stackTrace = thread.stackTrace
    }
}

/**
 * A stuck handler can't report itself, so this adapter checks every worker and host each
 * [Timing.sampleNanos], on the clock's host.
 *
 * 1. If it woke more than [Timing.pauseNanos] late, the whole system paused: record it, judge nothing.
 * 2. A turn or step that has run [Timing.stuckNanos] is reported once, with its thread's stack.
 *
 * It only observes: it never kills or reschedules anything. Killing is the scope's job.
 */
internal class Sampler(
    host: Host,
    private val runtime: Runtime,
    scope: Scope,
) : Adapter("sampler", host, scope) {
    private class Seen {
        var reported = -1L
    }

    private val timing = runtime.timing
    private var planned = 0L

    // sampler thread only
    private val seen = WeakHashMap<Thread, Seen>()

    override fun setup() {
        planned = System.nanoTime() + timing.sampleNanos
    }

    override fun step(now: Long): Long {
        val t = System.nanoTime()
        if (t - planned > timing.pauseNanos) runtime.overruns.pause(planned, t)
        else sample(t)
        planned = t + timing.sampleNanos
        return now + timing.sampleNanos
    }

    private fun sample(t: Long) {
        for (dispatcher in runtime.dispatchers) {
            for (worker in dispatcher.workers) {
                val seq = worker.turnSeq
                val started = worker.turnStartedAt
                // a different turn started while we were reading
                if (started == 0L || worker.turnSeq != seq) continue
                val elapsed = t - started
                if (elapsed < timing.stuckNanos) continue
                val s = seen.getOrPut(worker) { Seen() }
                val what = (worker.currentProcess as? Reactive)?.describe() ?: worker.currentProcess?.name
                if (s.reported != seq) {
                    s.reported = seq
                    runtime.report("stuck: $what has been in one turn for ${ms(elapsed)} on ${worker.name}", StuckTrace(worker))
                }
            }
        }
        for (other in runtime.hosts) {
            // our own host can't be stuck while we're running on it
            if (other === host) continue
            val seq = other.stepSeq
            val started = other.stepStartedAt
            if (started == 0L || other.stepSeq != seq) continue
            val elapsed = t - started
            if (elapsed < timing.stuckNanos) continue
            val s = seen.getOrPut(other.thread) { Seen() }
            if (s.reported != seq) {
                s.reported = seq
                runtime.report(
                    "stuck: adapter ${other.runningAdapter?.name} has been in one step for ${ms(elapsed)} on host '${other.name}'",
                    StuckTrace(other.thread),
                )
            }
        }
    }
}
