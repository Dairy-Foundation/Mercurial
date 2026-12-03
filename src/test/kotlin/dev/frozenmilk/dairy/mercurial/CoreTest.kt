package dev.frozenmilk.dairy.mercurial

import dev.frozenmilk.dairy.mercurial.messaging.Down
import dev.frozenmilk.dairy.mercurial.messaging.Port
import dev.frozenmilk.dairy.mercurial.messaging.Source
import dev.frozenmilk.dairy.mercurial.processes.Adapter
import dev.frozenmilk.dairy.mercurial.processes.ClockDaemon
import dev.frozenmilk.dairy.mercurial.processes.ExitReason
import dev.frozenmilk.dairy.mercurial.processes.Host
import dev.frozenmilk.dairy.mercurial.processes.Reactive
import dev.frozenmilk.dairy.mercurial.processes.Runtime
import dev.frozenmilk.dairy.mercurial.processes.Scope
import dev.frozenmilk.dairy.mercurial.processes.StateMachine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private fun eventually(timeoutMillis: Long = 2000, what: String, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMillis
    while (!condition()) {
        if (System.currentTimeMillis() > deadline) fail("timed out waiting for $what")
        Thread.sleep(1)
    }
}

/** Counts messages, and detects turns that overlap. */
class Counter : Reactive("counter") {
    val count = AtomicInteger()
    val overlaps = AtomicInteger()
    private val busy = AtomicBoolean()
    private var plain = 0 // deliberately unsynchronised: only correct if turns never overlap
    @Volatile
    var plainSeen = 0
    private val inbox = eventSink<Int>()

    init {
        listen(inbox) {
            if (!busy.compareAndSet(false, true)) overlaps.incrementAndGet()
            plain++
            plainSeen = plain
            count.incrementAndGet()
            busy.set(false)
        }
    }

    fun send(i: Int) = inbox.send(i)
}

class Publisher : Reactive("publisher") {
    val out = eventSource<Int>("out")
    val latest = signalSource("latest", "initial")
    val firstSubscribers = AtomicInteger()
    val lastSubscribers = AtomicInteger()

    fun emit(v: Int) = sendWork {
        publish(out, v)
        publish(latest, "v$v")
    }

    override fun onFirstSubscriber(source: Source<*>) {
        if (source === out) firstSubscribers.incrementAndGet()
    }

    override fun onLastSubscriber(source: Source<*>) {
        if (source === out) lastSubscribers.incrementAndGet()
    }
}

class Subscriber(
    name: String = "subscriber",
    optional: Port.Optional = Port.Optional.Required,
    senders: Port.Senders = Port.Senders.Single,
) : Reactive(name) {
    val input = eventPort<Int>("input", optional, senders)
    val latest = signalPort<String>("latest", Port.Optional.Optional)
    val received: MutableList<Int> = Collections.synchronizedList(ArrayList())
    val latestSeen: MutableList<String> = Collections.synchronizedList(ArrayList())

    init {
        listen(input) { received += it }
        listen(latest) { latestSeen += it }
    }
}

class Watcher : Reactive("watcher") {
    val downs = eventPort<Down>("downs", Port.Optional.Optional, Port.Senders.Multiple)
    val seen: MutableList<Down> = Collections.synchronizedList(ArrayList())

    init {
        listen(downs) { seen += it }
    }
}

class Switcher : StateMachine("switcher") {
    private val inbox = eventSink<String>()
    val log: MutableList<String> = Collections.synchronizedList(ArrayList())
    val labels = LabelLog().also { scope.connect(currentMode, it.port) }

    inner class A : Mode("a") {
        override fun enter(from: Mode?) {
            on(inbox) {
                log += "a:$it"
                if (it == "go") switchTo(B())
            }
        }
    }

    inner class B : Mode("b") {
        override fun enter(from: Mode?) {
            on(inbox) { log += "b:$it" }
        }
    }

    override fun initial(): Mode = A()

    fun send(vararg messages: String) = sendWork { messages.forEach(inbox::send) }
}

/** Collects a state machine's mode labels. */
class LabelLog : Reactive("labels") {
    val port = signalPort<String>("labels", Port.Optional.Optional)
    val seen: MutableList<String> = Collections.synchronizedList(ArrayList())

    init {
        listen(port) { seen += it }
    }
}

class Ticks : Reactive("ticks") {
    val ticks = eventPort<ClockDaemon.Tick>("ticks", Port.Optional.Optional)
    val count = AtomicInteger()

    init {
        listen(ticks) { count.incrementAndGet() }
    }
}

class Quiet(host: Host) : Adapter("quiet", host) {
    val tornDown = AtomicBoolean()
    override fun step(now: Long) = IDLE
    override fun teardown() = tornDown.set(true)
}

class Thrower(host: Host) : Adapter("thrower", host) {
    private var boom = false
    val tornDown = AtomicBoolean()
    override fun step(now: Long): Long {
        if (boom) throw IllegalStateException("boom")
        return IDLE
    }

    override fun teardown() = tornDown.set(true)
    fun explode() = sendWork { boom = true }
}

class CoreTest {
    private lateinit var runtime: Runtime
    private lateinit var scope: Scope

    @Before
    fun setUp() {
        runtime = Runtime("test", workerThreads = 4)
        scope = runtime.root.child("test")
    }

    @After
    fun tearDown() {
        assertTrue("stragglers", runtime.shutdown().isEmpty())
    }

    @Test
    fun noLostWakeupsAndNoOverlappingTurns() {
        val counter = scope.build { Counter() }
        val producers = 8
        val each = 20_000
        val threads = List(producers) { Thread { repeat(each) { counter.send(it) } }.apply { start() } }
        threads.forEach(Thread::join)
        eventually(5000, "every message") { counter.count.get() == producers * each }
        assertEquals(0, counter.overlaps.get())
        assertEquals(producers * each, counter.plainSeen)
    }

    @Test
    fun publishReachesConnectedPorts() {
        val (pub, sub) = scope.build {
            val pub = Publisher()
            val sub = Subscriber()
            scope.connect(pub.out, sub.input)
            scope.connect(pub.latest, sub.latest)
            pub to sub
        }
        eventually(what = "the initial signal") { sub.latestSeen.contains("initial") }
        eventually(what = "first subscriber") { pub.firstSubscribers.get() == 1 }
        repeat(100) { pub.emit(it) }
        eventually(what = "all events") { sub.received.size == 100 }
        assertEquals((0 until 100).toList(), sub.received.toList())
        eventually(what = "the latest signal") { sub.latestSeen.lastOrNull() == "v99" }
    }

    @Test
    fun requiredPortMustBeConnected() {
        var sub: Subscriber? = null
        try {
            scope.build { Subscriber().also { sub = it } }
            fail("expected the build to fail")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!, e.message!!.contains("required"))
        }
        assertTrue(sub!!.exited)
        assertEquals(0, scope.size)
    }

    @Test
    fun processesOnlyExistInBuildWindows() {
        try {
            val _ = Counter()
            fail("expected construction to fail")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!, e.message!!.contains("being built"))
        }
    }

    @Test
    fun failedBuildReleasesItsRegistrations() {
        val released = AtomicBoolean()
        try {
            scope.build {
                scope.onClose { released.set(true) }
                throw RuntimeException("nope")
            }
        } catch (_: RuntimeException) {
        }
        assertTrue(released.get())
    }

    @Test
    fun singleSenderPortHandsOver() {
        val (a, b, sub) = scope.build {
            Triple(Publisher(), Publisher(), Subscriber(optional = Port.Optional.Optional))
        }
        val first = scope.connect(a.out, sub.input)
        try {
            scope.connect(b.out, sub.input)
            fail("expected the second connection to be refused")
        } catch (_: IllegalStateException) {
        }
        first.disconnect()
        eventually(what = "the old sender to let go") { sub.input.senderCount == 0 }
        eventually(what = "the old source to empty") { a.lastSubscribers.get() == 1 }
        scope.connect(b.out, sub.input)
        b.emit(7)
        eventually(what = "the new sender's message") { sub.received == listOf(7) }
    }

    @Test
    fun portOwnerExitEmptiesTheSource() {
        val (pub, sub) = scope.build {
            val pub = Publisher()
            val sub = Subscriber()
            scope.connect(pub.out, sub.input)
            pub to sub
        }
        eventually(what = "first subscriber") { pub.firstSubscribers.get() == 1 }
        sub.kill()
        eventually(what = "the subscriber to exit") { sub.exited }
        pub.emit(1) // publish applies control work first
        eventually(what = "the source to empty") { pub.lastSubscribers.get() == 1 }
    }

    @Test
    fun sourceOwnerExitEmptiesThePort() {
        val (pub, sub) = scope.build {
            val pub = Publisher()
            val sub = Subscriber()
            scope.connect(pub.out, sub.input)
            pub to sub
        }
        eventually(what = "first subscriber") { pub.firstSubscribers.get() == 1 }
        pub.kill()
        eventually(what = "the port to empty") { sub.input.senderCount == 0 }
    }

    @Test
    fun connectingToADeadSourceDoesNothing() {
        val (pub, sub) = scope.build { Publisher() to Subscriber(optional = Port.Optional.Optional) }
        pub.kill()
        eventually(what = "the publisher to exit") { pub.exited }
        scope.connect(pub.out, sub.input)
        assertEquals(0, sub.input.senderCount)
    }

    @Test
    fun killAndMonitor() {
        val (counter, watcher) = scope.build {
            val counter = Counter()
            val watcher = Watcher()
            scope.connect(counter.monitors, watcher.downs)
            counter to watcher
        }
        Thread { counter.kill() }.start()
        eventually(what = "the down") { watcher.seen.size == 1 }
        val down = watcher.seen.single()
        assertSame(counter, down.process)
        assertSame(ExitReason.Killed, down.reason)
    }

    @Test
    fun modeSwitchAppliesToTheNextMessage() {
        val machine = scope.build { Switcher() }
        machine.send("x", "go", "y", "z")
        eventually(what = "every message") { machine.log.size == 4 }
        assertEquals(listOf("a:x", "a:go", "b:y", "b:z"), machine.log.toList())
        // a signal port keeps only the latest label, so "a" may have been replaced before it was read
        eventually(what = "the final label") { machine.labels.seen.lastOrNull() == "b" }
    }

    @Test
    fun afterRunsOnTheProcess() {
        val counter = scope.build { Counter() }
        val ran = AtomicBoolean()
        val start = System.nanoTime()
        counter.after(20.0) { ran.set(true) }
        eventually(what = "the timer") { ran.get() }
        assertTrue((System.nanoTime() - start) >= 15_000_000L)
    }

    @Test
    fun ratesAreSharedAndGoDormant() {
        val clock = scope.clock
        assertSame(clock.rate(5.0), clock.rate(5.0))
        val ticks = scope.build { Ticks() }
        val subscription = scope.connect(clock.rate(5.0), ticks.ticks)
        eventually(what = "several ticks") { ticks.count.get() >= 5 }
        subscription.disconnect()
        Thread.sleep(30)
        val settled = ticks.count.get()
        Thread.sleep(50)
        assertEquals(settled, ticks.count.get())
    }

    @Test
    fun oneFailingAdapterEndsItsHost() {
        val host = Host("adapters")
        try {
            val (quiet, thrower) = scope.build { Quiet(host) to Thrower(host) }
            thrower.explode()
            eventually(what = "both to exit") { quiet.exited && thrower.exited }
            assertTrue(thrower.status is ExitReason.Failed)
            assertTrue(quiet.status is ExitReason.HostFailed)
            assertTrue(quiet.tornDown.get() && thrower.tornDown.get())
        } finally {
            host.shutdown()
        }
    }

    @Test
    fun killingAnAdapterTearsItDown() {
        val host = Host("adapters")
        try {
            val quiet = scope.build { Quiet(host) }
            Thread.sleep(10)
            quiet.kill()
            eventually(what = "the adapter to exit") { quiet.exited }
            assertSame(ExitReason.Killed, quiet.status)
            assertTrue(quiet.tornDown.get())
        } finally {
            host.shutdown()
        }
    }

    @Test
    fun closingAScopeReleasesItsLedgerInReverse() {
        val order: MutableList<Int> = Collections.synchronizedList(ArrayList())
        val child = scope.child("child")
        child.build {
            val _ = Counter()
            child.onClose { order += 1 }
            child.onClose { order += 2 }
        }
        assertTrue(child.close().isEmpty())
        assertEquals(listOf(2, 1), order.toList())
        assertEquals(Scope.State.Closed, child.state)
    }

    @Test
    fun spawnScopedClosesWhenItsProcessExits() {
        val released = AtomicBoolean()
        val counter = scope.spawnScoped("short") {
            BuildCounter(released)
        }
        counter.kill()
        eventually(what = "the scoped ledger") { released.get() }
    }
}

class BuildCounter(released: AtomicBoolean) : Reactive("short") {
    init {
        scope.onClose { released.set(true) }
    }
}
