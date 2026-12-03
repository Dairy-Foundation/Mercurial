package dev.frozenmilk.dairy.mercurial

import dev.frozenmilk.dairy.mercurial.messaging.EventSource
import dev.frozenmilk.dairy.mercurial.messaging.Port
import dev.frozenmilk.dairy.mercurial.processes.Fiber
import dev.frozenmilk.dairy.mercurial.processes.Reactive
import dev.frozenmilk.dairy.mercurial.processes.Runtime
import dev.frozenmilk.dairy.mercurial.processes.Scope
import dev.frozenmilk.dairy.mercurial.processes.StateMachine
import org.junit.After
import org.junit.Assert.assertEquals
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

/** Lambda modes with a parameter: "up" moves to the next level, anything else is logged. */
class Levels : StateMachine("levels") {
    private val inbox = eventSink<String>()
    val log: MutableList<String> = Collections.synchronizedList(ArrayList())
    val exits = AtomicInteger()

    fun level(n: Int): Mode = mode("level$n") {
        on(inbox) { message ->
            if (message == "up") switchTo(level(n + 1))
            else log += "$n:$message"
        }
        onExit { exits.incrementAndGet() }
    }

    override fun initial() = level(0)

    fun send(vararg messages: String) = sendWork { messages.forEach(inbox::send) }
}

/** Subscribes to [numbers] only while watching. */
class Watching(private val numbers: EventSource<Int>) : StateMachine("watching") {
    val seen: MutableList<Int> = Collections.synchronizedList(ArrayList())
    val labels = LabelLog().also { scope.connect(currentMode, it.port) }

    private fun watching(): Mode = mode("watching") { on(numbers) { seen += it } }
    private fun idle(): Mode = mode("idle") {}

    override fun initial() = watching()

    fun stop() = switchTo(idle())
}

/** Subscribes and unsubscribes many times, which only works if slots are released. */
class Churn(private val numbers: EventSource<Int>) : Reactive("churn") {
    val done = AtomicBoolean()

    fun churn(times: Int) = sendWork {
        repeat(times) {
            val sink = listen(numbers) {}
            unlisten(sink)
        }
        done.set(true)
    }
}

/** Receives three numbers from a source it subscribes to itself. */
class Collector(private val numbers: EventSource<Int>) : Fiber<List<Int>>("collector") {
    override fun run(): List<Int> {
        val sink = subscribe(numbers)
        return List(3) { receive(sink) }
    }
}

class IntLog : Reactive("ints") {
    val port = signalPort<Int>("ints", Port.Need.Optional)
    val seen: MutableList<Int> = Collections.synchronizedList(ArrayList())

    init {
        listen(port) { seen += it }
    }
}

class ApiTest {
    private lateinit var runtime: Runtime
    private lateinit var scope: Scope

    @Before
    fun setUp() {
        runtime = Runtime("test", workerThreads = 2, reporter = { _, _ -> })
        scope = runtime.root.child("test")
    }

    @After
    fun tearDown() {
        assertTrue("stragglers", runtime.shutdown().isEmpty())
    }

    @Test
    fun lambdaModesTakeParameters() {
        val machine = scope.build { Levels() }
        machine.send("a", "up", "b", "up", "c")
        eventually(what = "every message") { machine.log.size == 3 }
        assertEquals(listOf("0:a", "1:b", "2:c"), machine.log.toList())
        assertEquals(2, machine.exits.get())
    }

    @Test
    fun modeSubscriptionsEndWithTheMode() {
        val (pub, machine) = scope.build {
            val pub = Publisher()
            pub to Watching(pub.out)
        }
        eventually(what = "the subscription") { pub.firstSubscribers.get() == 1 }
        pub.emit(1)
        eventually(what = "the first number") { machine.seen.toList() == listOf(1) }
        machine.stop()
        eventually(what = "the idle mode") { machine.labels.seen.lastOrNull() == "idle" }
        // publishing applies control work first, so the disconnect lands before this is delivered
        pub.emit(2)
        eventually(what = "the source to empty") { pub.lastSubscribers.get() == 1 }
        Thread.sleep(20)
        assertEquals(listOf(1), machine.seen.toList())
    }

    @Test
    fun transformsMapAndFilter() {
        val (pub, evens, lengths) = scope.build {
            val pub = Publisher()
            val evens = Totals()
            val lengths = IntLog()
            // created inside this build
            scope.connect(scope.transform("evens", pub.out) { if (it % 2 == 0) it * 10 else null }, evens.input)
            scope.connect(scope.transform("lengths", pub.latest) { it.length }, lengths.port)
            Triple(pub, evens, lengths)
        }
        // created outside any build: builds itself
        val doubled = scope.transform("doubled", pub.out) { it * 2 }
        val doubles = scope.build { Totals().also { scope.connect(doubled, it.input) } }
        eventually(what = "the transforms to subscribe") { pub.firstSubscribers.get() == 1 && doubles.input.senderCount == 1 }
        Thread.sleep(20)
        (1..6).forEach(pub::emit)
        eventually(what = "the even numbers") { evens.seen.toList() == listOf(20, 40, 60) }
        eventually(what = "the doubles") { doubles.seen.toList() == listOf(2, 4, 6, 8, 10, 12) }
        eventually(what = "the latest length") { lengths.seen.lastOrNull() == 2 }
        // "initial", then "v1" ... "v6"
        assertEquals(7, lengths.seen.first())
    }

    @Test
    fun listeningReleasesItsSlots() {
        val (pub, churn) = scope.build {
            val pub = Publisher()
            pub to Churn(pub.out)
        }
        churn.churn(200)
        eventually(what = "200 subscriptions") { churn.done.get() }
        assertTrue(churn.alive)
        pub.emit(1)
        eventually(what = "every subscription to end") { pub.lastSubscribers.get() >= 1 }
    }

    @Test
    fun fibersSubscribeToSources() {
        val (pub, collector) = scope.build {
            val pub = Publisher()
            pub to Collector(pub.out)
        }
        eventually(what = "the subscription") { pub.firstSubscribers.get() == 1 }
        (1..3).forEach(pub::emit)
        eventually(what = "the result") { collector.result.isDone }
        assertEquals(listOf(1, 2, 3), collector.result.get())
    }

    @Test
    fun kotlinBuildsAndTasks() {
        val ran = AtomicBoolean()
        scope.build {
            val _ = Levels()
        }
        val task = scope.spawnTask("task") { f ->
            f.sleep(5.0)
            ran.set(true)
        }
        eventually(what = "the task") { task.result.isDone }
        assertTrue(ran.get())
    }
}
