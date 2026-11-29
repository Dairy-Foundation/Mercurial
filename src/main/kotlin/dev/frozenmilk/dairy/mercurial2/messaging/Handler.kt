package dev.frozenmilk.dairy.mercurial2.messaging

fun interface Handler<MSG : Any> {
    fun handle(message: MSG)
}
