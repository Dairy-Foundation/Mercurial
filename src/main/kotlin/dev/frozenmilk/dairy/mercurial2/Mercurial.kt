package dev.frozenmilk.dairy.mercurial2

import dev.frozenmilk.dairy.mercurial2.processes.Process
import dev.frozenmilk.dairy.mercurial2.messaging.MPSC

object Mercurial {
    private typealias JVMThread = java.lang.Thread

    class Thread(
        private val processes: MPSC<Process>,
    ) : JVMThread() {
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        private fun waitForProc() = synchronized(processes) { (processes as Object).wait() }

        // TODO: poll durations

        override fun run() {
            while (!this.isInterrupted) {
                val p = processes.poll()
                // bedtime until we have a process
                if (p === null) {
                    waitForProc()
                    continue
                }
                try {
                    // TODO: check status first,
                    p.loop()
                    processes.send(p)
                } catch (e : Throwable) {
                    TODO()
                }
            }
        }
    }
}
