package dev.frozenmilk.dairy.mercurial.messaging

import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer

/**
 * A value that will be available later: the reply to an `ask`, or a fiber's result.
 *
 * Completed at most once, with a value or a failure. Safe to complete and read from any thread.
 * Waiting is done by the process types themselves:
 * a fiber `await`s it, a reactive is called back on its own turn with `onComplete`.
 */
class Promise<T> {
    private object Pending

    private class Failure(val error: Throwable)

    // Pending, Failure, or the value (null is a valid value)
    private val state = AtomicReference<Any?>(Pending)

    // guarded by this; null once completed
    private var callbacks: ArrayList<Consumer<Promise<T>>>? = ArrayList(1)

    val isDone: Boolean
        get() = state.get() !== Pending

    val isFailed: Boolean
        get() = state.get() is Failure

    /**
     * The failure, if it failed.
     */
    val error: Throwable?
        get() = (state.get() as? Failure)?.error

    /**
     * Completes with [value].
     *
     * @return false if it was already completed
     */
    @IgnorableReturnValue
    fun complete(value: T): Boolean = finish(value)

    /**
     * Fails with [error].
     *
     * @return false if it was already completed
     */
    @IgnorableReturnValue
    fun fail(error: Throwable): Boolean = finish(Failure(error))

    private fun finish(result: Any?): Boolean {
        if (!state.compareAndSet(Pending, result)) return false
        val toRun = synchronized(this) {
            val c = callbacks
            callbacks = null
            c
        }
        toRun?.forEach { it.accept(this) }
        return true
    }

    /**
     * The value if it completed, or throws its failure.
     *
     * @throws IllegalStateException if it isn't done yet
     * @throws PromiseFailed wrapping the failure
     */
    @Suppress("UNCHECKED_CAST")
    fun get(): T = when (val s = state.get()) {
        Pending -> throw IllegalStateException("promise isn't done yet")
        is Failure -> throw PromiseFailed(s.error)
        else -> s as T
    }

    /**
     * Runs [callback] once this is done: immediately on the calling thread if it already is,
     * otherwise on the thread that completes it. Keep it short and non-blocking.
     */
    @JvmSynthetic
    internal fun whenDone(callback: Consumer<Promise<T>>) {
        val added = synchronized(this) {
            val c = callbacks
            if (c === null) false
            else {
                c.add(callback)
                true
            }
        }
        if (!added) callback.accept(this)
    }

    override fun toString() = when (val s = state.get()) {
        Pending -> "Promise(pending)"
        is Failure -> "Promise(failed: ${s.error})"
        else -> "Promise($s)"
    }
}

/**
 * Thrown by [Promise.get] when the promise failed. The original failure is the cause.
 */
class PromiseFailed(cause: Throwable) : RuntimeException(cause.toString(), cause)
