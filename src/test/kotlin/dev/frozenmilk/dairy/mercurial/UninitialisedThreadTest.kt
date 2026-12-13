package dev.frozenmilk.dairy.mercurial

import dev.frozenmilk.dairy.mercurial.continuations.Continuations.exec
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Building continuations must not require [Mercurial.initialiseThread].
 *
 * Several Mercurial classes build continuations in their static initialisers
 * (e.g. Continuations.unreachable, Continuations.waitFor, Command.DEFAULT).
 * Reflective class scanners (e.g. FTControl Panels) call Class.forName on every class
 * from their own thread, which runs those initialisers on a thread that was never initialised.
 * If building throws there, the JVM marks the class as permanently failed, and every later use
 * fails with NoClassDefFoundError, even on properly initialised threads.
 */
class UninitialisedThreadTest {
    private fun onFreshThread(f: () -> Unit): Throwable? {
        var error: Throwable? = null
        val thread = Thread {
            try {
                f()
            } catch (e: Throwable) {
                error = e
            }
        }
        thread.start()
        thread.join()
        return error
    }

    @Test
    fun buildingOnAnUninitialisedThreadDoesNotThrow() {
        val error = onFreshThread {
            assertFalse(Mercurial.initialised)
            val _ = exec { }.thenExec { }
        }
        assertNull("building a continuation on an uninitialised thread threw: $error", error)
    }

    @Test
    fun readingStackTracesOnAnUninitialisedThreadDoesNotThrow() {
        val error = onFreshThread {
            assertFalse(Mercurial.initialised)
            val _ = Mercurial.stackTraces
        }
        assertNull("reading Mercurial.stackTraces on an uninitialised thread threw: $error", error)
    }
}
