package dev.frozenmilk.dairy.mercurial2.processes

/**
 * The span of code in which processes, ports and registrations may be created for a [scope].
 *
 * Opened by [Scope.build] (and [Scope.spawn]) on the calling thread.
 * Nothing created in a window starts until the window completes,
 * so no process can run before every constructor has finished,
 * and while it is open the window's thread is the owner context of every process created in it.
 *
 * If the window's code throws, or a required port is left unconnected,
 * everything created in the window is exited and every registration made in it is released.
 */
class BuildWindow internal constructor(val scope: Scope) {
    val thread: Thread = Thread.currentThread()
    private val outer: BuildWindow? = local.get()
    private val processes = ArrayList<Process>()
    private val registrations = ArrayList<Registration>()

    @JvmSynthetic
    internal fun add(process: Process) {
        processes += process
    }

    @JvmSynthetic
    internal fun add(registration: Registration) {
        registrations += registration
    }

    @JvmSynthetic
    internal fun open() = local.set(this)

    @JvmSynthetic
    internal fun close() {
        if (outer === null) local.remove()
        else local.set(outer)
    }

    /**
     * Checks every required port, then starts everything.
     */
    @JvmSynthetic
    internal fun complete() {
        for (process in processes) process.checkPorts()
        for (process in processes) process.start()
        processes.clear()
        registrations.clear()
    }

    /**
     * Exits everything created in this window, newest first, and releases its registrations.
     */
    @JvmSynthetic
    internal fun abandon() {
        for (i in processes.indices.reversed()) processes[i].abandon()
        for (i in registrations.indices.reversed()) registrations[i].release()
        processes.clear()
        registrations.clear()
    }

    companion object {
        private val local = ThreadLocal<BuildWindow?>()

        /**
         * The window open on this thread, or null.
         */
        @JvmStatic
        fun currentOrNull(): BuildWindow? = local.get()

        /**
         * The window open on this thread.
         *
         * @throws IllegalStateException if there is none
         */
        @JvmStatic
        fun current(): BuildWindow = local.get() ?: throw IllegalStateException(
            "processes, ports and registrations can only be created while a scope is being built: " +
                    "inside scope.build { }, scope.spawn { }, or an opmode's build"
        )
    }
}
