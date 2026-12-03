package dev.frozenmilk.dairy.mercurial2.processes

/**
 * A thread that runs process code: a dispatcher worker, an adapter host, or a fiber's thread.
 *
 * It is how [Process.inContext] knows which process is running,
 * and how custom process types plug into the same checks.
 */
interface ProcessThread {
    /**
     * The process whose code is running on this thread right now, or null between turns.
     */
    val currentProcess: Process?

    companion object {
        /**
         * The process running on the calling thread, or null.
         */
        @JvmStatic
        fun current(): Process? = (Thread.currentThread() as? ProcessThread)?.currentProcess
    }
}
