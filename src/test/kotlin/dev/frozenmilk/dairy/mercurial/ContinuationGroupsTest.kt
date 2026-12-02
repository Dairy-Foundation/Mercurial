package dev.frozenmilk.dairy.mercurial

import dev.frozenmilk.dairy.mercurial.continuations.Continuation
import dev.frozenmilk.dairy.mercurial.continuations.Continuations.deadline
import dev.frozenmilk.dairy.mercurial.continuations.Continuations.exec
import dev.frozenmilk.dairy.mercurial.continuations.Continuations.expression
import dev.frozenmilk.dairy.mercurial.continuations.Continuations.parallel
import dev.frozenmilk.dairy.mercurial.continuations.Continuations.race
import dev.frozenmilk.dairy.mercurial.continuations.Continuations.spawn
import dev.frozenmilk.dairy.mercurial.continuations.Continuations.value
import dev.frozenmilk.dairy.mercurial.continuations.Continuations.waitUntil
import dev.frozenmilk.dairy.mercurial.processes.ExitReason
import dev.frozenmilk.dairy.mercurial.processes.Fiber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ContinuationGroupsTest {
    @Before
    fun initialise() = Mercurial.initialiseThread()

    private fun poll(count: Int = 100) = repeat(count) { Mercurial.scheduler.poll() }

    @Test
    fun parallelWaitsForEveryChild() {
        var firstRan = false
        var releaseSecond = false
        var secondRan = false
        var continued = false
        val group = parallel(
            exec { firstRan = true },
            waitUntil { releaseSecond }.thenExec { secondRan = true },
        ).thenExec { continued = true }.spawnable().spawn()

        poll()
        assertTrue(firstRan)
        assertFalse(secondRan)
        assertFalse(continued)

        releaseSecond = true
        poll()
        assertTrue(secondRan)
        assertTrue(continued)
        assertEquals(ExitReason.Normally, group.status)
    }

    @Test
    fun emptyParallelAndRaceContinue() {
        val groups = listOf(parallel(), race()).map { builder ->
            builder.then(value.o { "continued" }).spawnable().spawn()
        }

        poll()
        groups.forEach { assertEquals("continued", it.returnValue) }
    }

    @Test
    fun emptySpawnWritesAnEmptyTreeOverThePreviousResult() {
        val fiber = value.o { "previous result" }
            .then(spawn<Any?>()).spawnable().spawn()

        poll()
        assertNull(fiber.returnValue)
    }

    @Test
    fun deadlineWithoutCompanionsWaits() {
        var release = false
        val group = deadline(waitUntil { release })
            .then(value.o { "continued" }).spawnable().spawn()

        poll()
        assertTrue(group.status.alive)
        release = true
        poll()
        assertEquals("continued", group.returnValue)
    }

    @Test
    fun raceAndDeadlineInterruptTheRunningCompanion() {
        for (combine in listOf(::raceGroup, ::deadlineGroup)) {
            lateinit var companion: Fiber<*>
            var release = false
            val finishing = waitUntil { release }
            val running = exec { companion = Fiber.current }.then(waitUntil { false })
            val group = expression { combine(finishing, running) }.spawnable().spawn()

            poll()
            assertTrue(companion.status.alive)
            assertTrue(group.status.alive)
            release = true
            poll()
            assertEquals(ExitReason.Interrupt, companion.status)
            assertEquals(ExitReason.Normally, group.status)
        }
    }

    private fun raceGroup(first: Continuation.Builder<*>, second: Continuation.Builder<*>) =
        race(first, second)

    private fun deadlineGroup(first: Continuation.Builder<*>, second: Continuation.Builder<*>) =
        deadline(first, second)
}
