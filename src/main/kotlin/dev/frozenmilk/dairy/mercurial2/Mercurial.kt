package dev.frozenmilk.dairy.mercurial2

import dev.frozenmilk.dairy.mercurial2.processes.Process
import dev.frozenmilk.dairy.mercurial2.messaging.MPSC
import dev.frozenmilk.dairy.mercurial2.processes.ReactiveDispatcher

object Mercurial {
    @get:JvmName("currentProcess")
    @JvmStatic
    val currentProcess: Process?
        get() = run {
            val worker = Thread.currentThread() as? ReactiveDispatcher.Worker
            if (worker !== null) worker.reactive
            else TODO()
        }
}
