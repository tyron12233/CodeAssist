package dev.ide.jvm

import java.lang.ref.WeakReference

/**
 * The throwable each thread last saw leave interpreted code for platform code with nothing on the interpreted
 * side to contain it: a lambda proxy or a peer override that platform code called, in a VM whose host lets such
 * failures propagate (a console run). Platform code may catch it (a `FutureTask` keeps it for `get()`), or it
 * may escape the thread entirely; in the second case the host's uncaught-exception handler can ask [crossedOut]
 * whether the program threw it rather than the host itself.
 *
 * Weakly held, so a failure the platform swallowed does not keep the program's objects alive on a pool thread.
 */
object InterpretedEscapes {
    private val last = ThreadLocal<WeakReference<Throwable>>()

    internal fun record(t: Throwable) {
        last.set(WeakReference(t))
    }

    /** Whether [t], or a throwable in its cause chain, is the one that last left interpreted code on this thread. */
    fun crossedOut(t: Throwable): Boolean {
        val recorded = last.get()?.get() ?: return false
        var current: Throwable? = t
        var depth = 0
        while (current != null && depth++ < MAX_CAUSE_DEPTH) {
            if (current === recorded) return true
            current = current.cause
        }
        return false
    }

    private const val MAX_CAUSE_DEPTH = 16
}
