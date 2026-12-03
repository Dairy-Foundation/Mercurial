package dev.frozenmilk.dairy.mercurial2.processes

import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.Volatile

abstract class Adapter @JvmOverloads constructor(
    name: String,
    scope: Scope = BuildWindow.current.scope,
    val host: Host,
) : Process(name, scope) {
    @JvmSynthetic
    internal var hostIndex = -1

    @Volatile
    var pending = false
        @JvmSynthetic
        internal set

    open fun setup() {}

    /**
     * @return the next deadline, with Long.MAX_VALUE to wait for a call to wake(). Returning now runs again asap.
     */
    abstract fun step(now: Long): Long

    open fun teardown() {}

    override fun wake() {
        pending = true
        host.dirty = true
        if (host.parked) LockSupport.unpark(host.thread)
    }
}
