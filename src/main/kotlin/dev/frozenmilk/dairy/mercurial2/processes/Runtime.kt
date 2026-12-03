package dev.frozenmilk.dairy.mercurial2.processes

/**
 * The root of a process system: its dispatcher, its clock, and its root scope.
 */
class Runtime @JvmOverloads constructor(
    val name: String = "mercurial",
    workerThreads: Int = 2,
    reactiveCapacity: Int = 1024,
    val time: TimeSource = TimeSource.Monotonic,
    private val reporter: Reporter = Reporter.STDERR,
) {
    /**
     * Where failures that no process can handle are reported:
     * processes that fail, undos that throw, hosts that fail.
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

    val dispatcher = ReactiveDispatcher(name, workerThreads, reactiveCapacity)
    private val clockHost = Host("$name-clock", Thread.MAX_PRIORITY, time, reporter)

    /**
     * The root scope. Core services are built here, with the main and opmode scopes below it.
     */
    val root = Scope(name, null, this, dispatcher, transient = false)

    val clock: ClockDaemon = root.build { ClockDaemon(clockHost, time, root) }

    fun report(message: String, error: Throwable?) = reporter.report(message, error)

    /**
     * Closes the root scope, then stops the dispatcher and the clock's host.
     *
     * @return the processes still alive at the deadline
     */
    @JvmOverloads
    fun shutdown(timeoutMillis: Long = 1000L): List<Process> {
        val stragglers = root.close(timeoutMillis)
        dispatcher.shutdown()
        clockHost.shutdown()
        return stragglers
    }
}
