package dev.frozenmilk.dairy.mercurial.messaging

fun interface Handler<MSG : Any> {
    fun handle(message: MSG)
}
