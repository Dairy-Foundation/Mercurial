package dev.frozenmilk.dairy.mercurial.processes

sealed class ExitReason : Process.Status() {
    /**
     * Finished its work: a fiber whose body returned.
     * Unlike every other reason, a normal exit doesn't take linked processes down with it.
     */
    object Normal : ExitReason() {
        override fun toString() = "Normal"
    }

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
        val Normal = ExitReason.Normal

        @JvmField
        val Killed = ExitReason.Killed
    }
}
