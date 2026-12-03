package dev.frozenmilk.dairy.mercurial2.processes

import dev.frozenmilk.dairy.mercurial2.messaging.ControlMessage

sealed class ExitReason : Process.Status() {
    object Killed : ExitReason()
    class Failed(val error: Throwable) : ExitReason()

    companion object {
        @JvmField
        val Killed = ExitReason.Killed
    }
}
