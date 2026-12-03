package dev.frozenmilk.dairy.mercurial2.processes

class BuildWindow internal constructor(val scope: Scope, val thread: Thread) {
    companion object {
        private val _current = ThreadLocal<BuildWindow?>()
        @get:JvmName("current")
        val current: BuildWindow
            get() = checkNotNull(_current.get()) {
                "Attempted to access the current build window when there is none"
            }
    }

    private val outer = _current.get()
    private val processes = ArrayList<Process>()

    init {
        _current.set(this)
    }

    fun complete() {
        processes.forEach(Process::check)
        processes.forEach(Process::start)
    }

    fun abandon() {
        processes.forEach { proc ->
            proc._exit(ExitReason.Killed)
        }
        // TODO release resources obtained in the window
    }
}
