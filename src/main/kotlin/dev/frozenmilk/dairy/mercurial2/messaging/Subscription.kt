package dev.frozenmilk.dairy.mercurial2.messaging

import kotlin.concurrent.Volatile

class Subscription<MSG : Any>(val source: Source<MSG>, val port: Port<MSG>) {
    @Volatile
    var active = true
        private set

    fun deactivate() {
        active = false
    }
}
