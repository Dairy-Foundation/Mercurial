package dev.frozenmilk.dairy.mercurial2.messaging

import dev.frozenmilk.dairy.mercurial2.processes.Process

class SPSC<MSG : Any>(owner: Process) : EventSink<MSG>(owner)
