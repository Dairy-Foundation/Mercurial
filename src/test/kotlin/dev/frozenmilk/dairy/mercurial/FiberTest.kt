package dev.frozenmilk.dairy.mercurial

import dev.frozenmilk.dairy.mercurial.messaging.Down
import dev.frozenmilk.dairy.mercurial.messaging.Port
import dev.frozenmilk.dairy.mercurial.messaging.Promise
import dev.frozenmilk.dairy.mercurial.messaging.PromiseFailed
import dev.frozenmilk.dairy.mercurial.processes.ExitReason
import dev.frozenmilk.dairy.mercurial.processes.Fiber
import dev.frozenmilk.dairy.mercurial.processes.ProcessExited
import dev.frozenmilk.dairy.mercurial.processes.Reactive
import dev.frozenmilk.dairy.mercurial.processes.Runtime
import dev.frozenmilk.dairy.mercurial.processes.Scope
import dev.frozenmilk.dairy.mercurial.processes.Timing
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

private fun eventually(timeoutMillis: Long = 2000, what: String, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMillis
    while (!condition()) {
        if (System.currentTimeMillis() > deadline) fail("timed out waiting for $what")
        Thread.sleep(1)
    }
}

/** Receives numbers on a port, adds them up, and returns the total when it gets a zero. */
class Adder : Fiber<Int>("adder") {
    val numbers = eventPort<Int>("numbers", Port.Need.Optional, Port.Senders.Multiple)
    val totals = eventSource<Int>("totals")

    override fun run(): Int {
        var total = 0
        while (true) {
            val n = receive(numbers)
            if (n == 0) return total
            total += n
            publish(totals, total)
        }
    }
}

/** Feeds an adder from its own code: a reactive with a source. */
class Feeder : Reactive("feeder") {
    val out = eventSource<Int>("out")
    fun feed(vararg values: Int) = sendWork { values.forEach { publish(out, it) } }
}

class Totals : Reactive("totals") {
    val input = eventPort<Int>("input", Port.Need.Optional)
    val seen: MutableList<Int> = Collections.synchronizedList(ArrayList())

    init {
        listen(input) { seen += it }
    }
}

/** Answers questions, and fails one on purpose. */
class Oracle : Reactive("oracle") {
    var asked = 0
    fun answer() = ask { ++asked }
    fun broken() = ask<Int> { throw IllegalArgumentException("no") }
    fun stall(millis: Long) = sendWork { Thread.sleep(millis) }
    fun failNow() = sendWork { throw IllegalStateException("oracle failed on purpose") }
}

class Waiter(private val oracle: Oracle) : Reactive("waiter") {
    val results: MutableList<Any> = Collections.synchronizedList(ArrayList())
    fun waitForAnswer() = sendWork {
        onComplete(oracle.answer()) { p -> results += Thread.currentThread().name to p.get() }
    }
}

class Partner(name: String) : Reactive(name) {
    fun linkTo(other: Reactive) = sendWork { link(other) }
    fun fail() = sendWork { throw IllegalStateException("partner failed") }
}

class Downs : Reactive("downs") {
    val downs = eventPort<Down>("downs", Port.Need.Optional, Port.Senders.Multiple)
    val seen: MutableList<Down> = Collections.synchronizedList(ArrayList())

    init {
        listen(downs) { seen += it }
    }
}

class Ticker : Reactive("ticker") {
    val runs = AtomicInteger()
    fun start(periodMillis: Double) = sendWork { val _ = every(periodMillis) { runs.incrementAndGet() } }
    fun block(millis: Long) = sendWork { Thread.sleep(millis) }
}

class FiberTest {
    private lateinit var runtime: Runtime
    private lateinit var scope: Scope
    private val reports: MutableList<String> = Collections.synchronizedList(ArrayList())

    @Before
    fun setUp() {
        runtime = Runtime(
            "test",
            workerThreads = 2,
            reporter = { message, _ -> reports += message },
            timing = Timing(stuckNanos = 30_000_000L),
        )
        scope = runtime.root.child("test")
    }

    @After
    fun tearDown() {
        assertTrue("stragglers", runtime.shutdown().isEmpty())
    }

    @Test
    fun fiberReceivesPublishesAndReturns() {
        val (adder, totals, feeder) = scope.build {
            val adder = Adder()
            val totals = Totals()
            val feeder = Feeder()
            scope.connect(adder.totals, totals.input)
            scope.connect(feeder.out, adder.numbers)
            Triple(adder, totals, feeder)
        }
        feeder.feed(1, 2, 3, 0)
        eventually(what = "the result") { adder.result.isDone }
        assertEquals(6, adder.result.get())
        assertEquals(ExitReason.Normal, adder.status)
        eventually(what = "the totals") { totals.seen.toList() == listOf(1, 3, 6) }
    }

    @Test
    fun lambdaFiberSleepsAndAwaits() {
        val oracle = scope.build { Oracle() }
        val fiber = scope.spawnFiber<Int>("asker") { f ->
            f.sleep(10.0)
            f.await(oracle.answer()) + f.await(oracle.answer())
        }
        eventually(what = "the fiber") { fiber.result.isDone }
        assertEquals(3, fiber.result.get())
    }

    @Test
    fun receiveTimesOut() {
        val fiber = scope.build {
            object : Fiber<String?>("timeout") {
                val inbox = eventSink<String>()
                override fun run() = receive(inbox, 20.0)
            }
        }
        eventually(what = "the fiber") { fiber.result.isDone }
        assertNull(fiber.result.get())
    }

    @Test
    fun killWakesABlockedFiber() {
        val fiber = scope.build { Adder() }
        Thread.sleep(20)
        val start = System.nanoTime()
        fiber.kill()
        // status flips first; the result is failed during the rest of the exit
        eventually(what = "the fiber to finish exiting") { fiber.result.isDone }
        assertSame(ExitReason.Killed, fiber.status)
        assertTrue((System.nanoTime() - start) < 100_000_000L)
        assertTrue(fiber.result.error is ProcessExited)
    }

    @Test
    fun killInterruptsRawBlockingAndDoesNotLeakToTheNextFiber() {
        val sleeper = scope.spawnFiber<Unit>("sleeper") { Thread.sleep(10_000) }
        Thread.sleep(20)
        sleeper.kill()
        eventually(what = "the sleeper to exit") { sleeper.exited }
        assertSame(ExitReason.Killed, sleeper.status)
        // the pool reuses the thread: the next fiber must not see a stale interrupt
        val next = scope.spawnFiber<Boolean>("next") { f ->
            f.sleep(20.0)
            Thread.currentThread().isInterrupted
        }
        eventually(what = "the next fiber") { next.result.isDone }
        assertEquals(false, next.result.get())
        assertSame(ExitReason.Normal, next.status)
    }

    @Test
    fun dedicatedFiberRunsOnItsOwnThread() {
        val fiber = scope.spawnFiber<String>("own", dedicated = true) { Thread.currentThread().name }
        eventually(what = "the fiber") { fiber.result.isDone }
        assertEquals("fiber:own", fiber.result.get())
    }

    @Test
    fun askFailuresGoToTheAsker() {
        val oracle = scope.build { Oracle() }
        val fiber = scope.spawnFiber("asker") { f ->
            try {
                val _ = f.await(oracle.broken())
                null
            } catch (e: PromiseFailed) {
                e.cause
            }
        }
        eventually(what = "the fiber") { fiber.result.isDone }
        assertTrue(fiber.result.get() is IllegalArgumentException)
        assertTrue(oracle.alive)
    }

    @Test
    fun askingAnExitedProcessFails() {
        val oracle = scope.build { Oracle() }
        oracle.kill()
        eventually(what = "the oracle to exit") { oracle.exited }
        val answer = oracle.answer()
        assertTrue(answer.isFailed)
        assertTrue(answer.error is ProcessExited)
    }

    @Test
    fun unansweredQuestionsFailWhenTheProcessExits() {
        val oracle = scope.build { Oracle() }
        oracle.stall(20)
        // fails the process before the question behind it can run
        oracle.failNow()
        val answer = oracle.answer()
        eventually(what = "the answer to fail") { answer.isDone }
        assertTrue(answer.error is ProcessExited)
        assertTrue(oracle.status is ExitReason.Failed)
    }

    @Test
    fun onCompleteRunsOnTheReactive() {
        val (oracle, waiter) = scope.build {
            val oracle = Oracle()
            oracle to Waiter(oracle)
        }
        waiter.waitForAnswer()
        eventually(what = "the callback") { waiter.results.size == 1 }
        val (thread, value) = waiter.results.single() as Pair<*, *>
        assertTrue((thread as String).contains("worker"))
        assertEquals(1, value)
        assertTrue(oracle.alive)
    }

    @Test
    fun monitorDeliversExactlyOnceEvenWhenAlreadyDead() {
        val (target, downs) = scope.build { Oracle() to Downs() }
        target.kill()
        eventually(what = "the target to exit") { target.exited }
        val _ = scope.monitor(target, downs.downs)
        eventually(what = "the down") { downs.seen.size == 1 }
        Thread.sleep(20)
        assertEquals(1, downs.seen.size)
        assertSame(ExitReason.Killed, downs.seen.single().reason)
    }

    @Test
    fun linksPropagateFailuresButNotNormalExits() {
        val (a, b) = scope.build { Partner("a") to Partner("b") }
        a.linkTo(b)
        Thread.sleep(20)
        a.fail()
        eventually(what = "b to follow a out") { b.exited }
        assertTrue(a.status is ExitReason.Failed)
        assertTrue(b.status is ExitReason.Failed)

        val c = scope.build { Partner("c") }
        val linked = scope.build { NormalLinker(c) }
        eventually(what = "the fiber to finish") { linked.exited }
        assertSame(ExitReason.Normal, linked.status)
        Thread.sleep(20)
        assertTrue(c.alive)
    }

    @Test
    fun slowTurnsAreReported() {
        val oracle = scope.build { Oracle() }
        oracle.stall(15)
        eventually(what = "a slow-turn report") { reports.any { it.contains("oracle ran") } }
    }

    @Test
    fun severeTurnsAreReported() {
        val oracle = scope.build { Oracle() }
        oracle.stall(25)
        eventually(what = "a severe-turn report") { reports.any { it.startsWith("severe: oracle") } }
    }

    @Test
    fun hugeTimeoutsWaitInsteadOfOverflowing() {
        val sleeper = scope.spawnFiber<Boolean>("sleeper") { fiber ->
            fiber.sleep(Double.MAX_VALUE)
            true
        }
        val waiter = scope.spawnFiber<Boolean>("waiter") { fiber ->
            fiber.await(Promise<Unit>(), Double.POSITIVE_INFINITY)
        }
        Thread.sleep(100)
        assertFalse(sleeper.exited)
        assertFalse(waiter.exited)
    }

    @Test
    fun stuckTurnsAreReportedWithoutBeingKilled() {
        val stuck = scope.build { Oracle() }
        stuck.stall(150)
        eventually(what = "the stuck report") { reports.any { it.startsWith("stuck: oracle") } }
        assertFalse(stuck.exited)
        // it carries on once the handler returns
        val answer = stuck.answer()
        eventually(what = "the answer after the stall") { answer.isDone }
    }

    @Test
    fun periodicRunsDoNotPileUp() {
        val ticker = scope.build { Ticker() }
        ticker.start(2.0)
        Thread.sleep(20)
        ticker.block(100)
        Thread.sleep(150)
        val before = ticker.runs.get()
        Thread.sleep(30)
        val after = ticker.runs.get()
        // without coalescing, ~50 queued runs would land at once after the block
        assertTrue("ran ${after - before} times in 30 ms", after - before < 25)
    }
}

/** Links to [other], then returns normally, which must not take [other] down. */
class NormalLinker(private val other: Reactive) : Fiber<Unit>("linker") {
    override fun run() {
        link(other)
        sleep(10.0)
    }
}
