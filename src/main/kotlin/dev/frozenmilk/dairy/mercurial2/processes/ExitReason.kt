package dev.frozenmilk.dairy.mercurial2.processes

sealed class ExitReason : Process.Status() {
    /**
     * Killed, by [Process.kill], by its scope closing, or by abandoning the build it was created in.
     */
    object Killed : ExitReason() {
        override fun toString() = "Killed"
    }

    /**
     * Its own code threw [error].
     */
    class Failed(val error: Throwable) : ExitReason() {
        override fun toString() = "Failed($error)"
    }

    /**
     * Another adapter on the same host threw [error], which ends every adapter on that host.
     */
    class HostFailed(val culprit: String?, val error: Throwable) : ExitReason() {
        override fun toString() = "HostFailed($culprit: $error)"
    }

    companion object {
        @JvmField
        val Killed = ExitReason.Killed
    }
}
