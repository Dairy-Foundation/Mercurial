package dev.frozenmilk.dairy.mercurial2.processes

interface TimeSource {
    fun nanos(): Long

    object Monotonic : TimeSource {
        override fun nanos() = System.nanoTime()
    }

    companion object {
        @JvmField
        val Monotonic = TimeSource.Monotonic
    }
}
