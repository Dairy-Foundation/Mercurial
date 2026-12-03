package dev.frozenmilk.dairy.mercurial.processes

import dev.frozenmilk.dairy.mercurial.messaging.EventSource
import dev.frozenmilk.dairy.mercurial.messaging.SignalSource
import java.util.function.Function

/**
 * A reactive with one signal input and one signal output: see [Scope.transform].
 */
internal class SignalTransform<I : Any, O : Any>(
    name: String,
    scope: Scope,
    source: SignalSource<I>,
    function: Function<I, O?>,
) : Reactive(name, scope) {
    val output: SignalSource<O> = signalSource("output", null)

    init {
        val _ = listen(source) { value -> function.apply(value)?.let { publish(output, it) } }
    }
}

/**
 * A reactive with one event input and one event output: see [Scope.transform].
 */
internal class EventTransform<I : Any, O : Any>(
    name: String,
    scope: Scope,
    source: EventSource<I>,
    function: Function<I, O?>,
) : Reactive(name, scope) {
    val output: EventSource<O> = eventSource("output")

    init {
        val _ = listen(source) { value -> function.apply(value)?.let { publish(output, it) } }
    }
}
