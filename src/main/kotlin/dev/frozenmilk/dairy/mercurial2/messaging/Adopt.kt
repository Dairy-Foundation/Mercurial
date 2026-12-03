package dev.frozenmilk.dairy.mercurial2.messaging

internal data class Adopt(val source: Source<*>) : ControlMessage()
