package dev.frozenmilk.dairy.mercurial.processes

/**
 * Thresholds for overrun detection. All in nanoseconds of real time ([System.nanoTime]).
 *
 * The defaults suit a 1 ms timeslice and a hardware cycle of a few milliseconds.
 * They are starting points, to be tuned from measurements on a Control Hub.
 */
class Timing @JvmOverloads constructor(
    /**
     * A turn longer than this is reported as a warning: once per process and mode,
     * then as a summary at most every [summaryNanos].
     */
    val slowTurnNanos: Long = 5_000_000L,
    /**
     * A turn longer than this is severe: reported every time, at most every [severeGapNanos] per process.
     */
    val severeTurnNanos: Long = 20_000_000L,
    val summaryNanos: Long = 1_000_000_000L,
    val severeGapNanos: Long = 250_000_000L,
    /**
     * How often the sampler checks workers and hosts.
     */
    val sampleNanos: Long = 10_000_000L,
    /**
     * If the sampler wakes this much later than planned, the whole system paused (GC or the OS):
     * that round isn't judged, and slow turns overlapping the pause aren't blamed on their process.
     */
    val pauseNanos: Long = 5_000_000L,
    /**
     * A turn or adapter step running this long is reported, with a stack trace.
     */
    val stuckNanos: Long = 50_000_000L,
    /**
     * A turn running this long gets its worker replaced.
     */
    val replaceNanos: Long = 100_000_000L,
    /**
     * Live fibers above this are reported (not refused): fibers are usually being started faster
     * than they finish.
     */
    val fiberSoftLimit: Int = 16,
)
