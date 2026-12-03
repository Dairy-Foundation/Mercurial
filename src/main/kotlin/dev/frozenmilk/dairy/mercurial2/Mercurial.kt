package dev.frozenmilk.dairy.mercurial2

import dev.frozenmilk.dairy.mercurial2.processes.Process
import dev.frozenmilk.dairy.mercurial2.processes.ProcessThread

object Mercurial {
    /**
     * The process whose code is running on the calling thread, or null.
     */
    @get:JvmName("currentProcess")
    @JvmStatic
    val currentProcess: Process?
        get() = ProcessThread.current()
}
