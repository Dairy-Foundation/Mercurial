package dev.frozenmilk.dairy.mercurial.processes

import java.util.concurrent.CopyOnWriteArraySet

/**
 * The root of a process system: its dispatcher, its clock, its fiber pool, the overrun sampler,
 * and its root scope.
 */
class Runtime @JvmOverloads constructor(
    val name: String = "mercurial",
    workerThreads: Int = 2,
    reactiveCapacity: Int = 1024,
    val time: TimeSource = TimeSource.Monotonic,
    private val reporter: Reporter = Reporter.STDERR,
    val timing: Timing = Timing(),
) {
    /**
     * Where problems that no process can handle are reported:
     * processes that fail, undos that throw, hosts that fail, slow and stuck turns.
     */
    fun interface Reporter {
        fun report(message: String, error: Throwable?)

        companion object {
            @JvmField
            val STDERR = Reporter { message, error ->
                System.err.println("[mercurial] $message")
                error?.printStackTrace()
            }
        }
    }

    @get:JvmSynthetic
    internal val overruns = Overruns(this, timing)

    @get:JvmSynthetic
    internal val fibers = FiberPool(name, this)

    // watched by the sampler
    @get:JvmSynthetic
    internal val dispatchers = CopyOnWriteArraySet<ReactiveDispatcher>()

    @get:JvmSynthetic
    internal val hosts = CopyOnWriteArraySet<Host>()

    val dispatcher = ReactiveDispatcher(name, workerThreads, reactiveCapacity)
    private val clockHost = Host("$name-clock", Thread.MAX_PRIORITY, time, reporter)

    init {
        watch(dispatcher)
    }

    /**
     * The root scope. Core services are built here, with the main and opmode scopes below it.
     */
    val root = Scope(name, null, this, dispatcher, transient = false)

    val clock: ClockDaemon = root.build { ClockDaemon(clockHost, time, root) }

    init {
        val _ = root.build { Sampler(clockHost, this, root) }
    }

    fun report(message: String, error: Throwable?) = reporter.report(message, error)

    /**
     * Reports slow turns on [dispatcher], and lets the sampler watch and replace its workers.
     */
    @JvmSynthetic
    internal fun watch(dispatcher: ReactiveDispatcher) {
        if (dispatchers.add(dispatcher)) dispatcher.overruns = overruns
    }

    /**
     * Lets the sampler watch [host] for stuck steps.
     */
    @JvmSynthetic
    internal fun watch(host: Host) {
        val _ = hosts.add(host)
    }

    /**
     * Closes the root scope, then stops the dispatcher, the clock's host and the fiber pool.
     *
     * @return the processes still alive at the deadline
     */
    @JvmOverloads
    fun shutdown(timeoutMillis: Long = 1000L): List<Process> {
        val stragglers = root.close(timeoutMillis)
        dispatcher.shutdown()
        clockHost.shutdown()
        fibers.shutdown()
        return stragglers
    }
}
