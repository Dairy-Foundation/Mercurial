package dev.frozenmilk.dairy.mercurial2.processes

import java.util.concurrent.atomic.AtomicBoolean

/**
 * An entry in a scope's ledger: something to undo when the scope closes,
 * that no process naturally owns (a hardware claim, a registration with a long-lived service,
 * an override of a global setting).
 *
 * Released in reverse order when the scope closes, after its processes have exited.
 * [release] runs the undo early. Releasing more than once does nothing.
 */
class Registration internal constructor(
    private val scope: Scope,
    private val undo: Runnable,
) {
    private val done = AtomicBoolean()

    val released: Boolean
        get() = done.get()

    /**
     * Runs the undo now, and removes this from its scope's ledger.
     */
    fun release() {
        if (!done.compareAndSet(false, true)) return
        scope.forget(this)
        run()
    }

    /**
     * Called by the scope as it closes, which has already taken this off its ledger.
     */
    @JvmSynthetic
    internal fun releaseFromScope() {
        if (!done.compareAndSet(false, true)) return
        run()
    }

    private fun run() {
        try {
            undo.run()
        } catch (t: Throwable) {
            scope.runtime.report("releasing a registration in scope '${scope.name}' failed", t)
        }
    }
}
