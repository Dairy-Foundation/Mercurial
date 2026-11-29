package dev.frozenmilk.dairy.mercurial2.processes

sealed class ExitReason {
    object Killed : ExitReason()
    class Failed(val error: Throwable) : ExitReason()
}
