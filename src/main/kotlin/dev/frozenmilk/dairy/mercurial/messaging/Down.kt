package dev.frozenmilk.dairy.mercurial.messaging

import dev.frozenmilk.dairy.mercurial.processes.ExitReason
import dev.frozenmilk.dairy.mercurial.processes.Process

data class Down(val process: Process, val reason: ExitReason)
