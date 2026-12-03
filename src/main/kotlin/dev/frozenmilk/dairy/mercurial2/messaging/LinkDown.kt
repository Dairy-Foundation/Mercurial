package dev.frozenmilk.dairy.mercurial2.messaging

import dev.frozenmilk.dairy.mercurial2.processes.ExitReason
import dev.frozenmilk.dairy.mercurial2.processes.Process

internal data class LinkDown(val process: Process, val reason: ExitReason) : ControlMessage()
