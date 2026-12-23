package dev.ide.core.debug

import dev.ide.build.DEBUGGER_EP
import dev.ide.build.DebugSession
import dev.ide.build.DebugState
import dev.ide.build.DebugStatus
import dev.ide.build.DebugVariable
import dev.ide.build.Debugger
import dev.ide.build.LineBreakpoint
import dev.ide.platform.ExtensionRegistry
import dev.ide.platform.log.Log
import dev.ide.ui.backend.RunGutter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A project's debuggers: the IDE's own for JVM programs ([jvm], used where [canDebugJvm]) and those plugins
 * register at [DEBUGGER_EP]. One session is current at a time, the one the last Debug run started, and the
 * breakpoints of the project go to whichever that is.
 */
class Debuggers(
    val jvm: DebugSessions,
    private val canDebugJvm: Boolean,
    private val extensions: ExtensionRegistry,
) {
    private val _session = MutableStateFlow<DebugSession>(jvm)

    /** The current session, whose own state is the one to show. */
    val session: StateFlow<DebugSession> = _session.asStateFlow()
    val current: DebugSession get() = _session.value

    @Volatile
    private var breakpoints: Set<LineBreakpoint> = emptySet()

    fun contributed(): List<Debugger> = extensions.extensions(DEBUGGER_EP)

    fun supported(): Boolean = canDebugJvm || contributed().isNotEmpty()

    fun canDebugFile(path: String): Boolean {
        val extension = path.substringAfterLast('/').substringAfterLast('.', "")
        if (canDebugJvm && extension in JVM_EXTENSIONS) return true
        return contributed().any { d -> asked(d) { extension in fileExtensions } }
    }

    /** Whether the Run row [taskId] has a debugged form. */
    fun canDebugTask(taskId: String): Boolean =
        if (RunGutter.isConsoleRun(taskId)) canDebugJvm else contributed().any { d -> asked(d) { canDebug(taskId) } }

    /** A plugin's debugger that throws has no say; it must not take the editor or the Run picker down with it. */
    private fun asked(debugger: Debugger, question: Debugger.() -> Boolean): Boolean = try {
        debugger.question()
    } catch (t: Throwable) {
        log.warn("debugger ${debugger.javaClass.name} failed", t)
        false
    }

    fun setBreakpoints(all: Set<LineBreakpoint>) {
        breakpoints = all
        // The JVM's sessions keep theirs between runs; any other session is given them when it starts.
        jvm.setBreakpoints(all)
        current.takeIf { it !== jvm }?.setBreakpoints(all)
    }

    /** A JVM program is about to be debugged. */
    fun useJvm() {
        _session.value = jvm
    }

    /** [session]'s program is about to start. */
    fun started(session: DebugSession) {
        session.setBreakpoints(breakpoints)
        _session.value = session
    }

    /** [session]'s run is over, whether or not it said so itself. */
    fun finished(session: DebugSession) {
        _session.compareAndSet(session, Finished)
    }

    private object Finished : DebugSession {
        override val state: StateFlow<DebugState> = MutableStateFlow(DebugState(DebugStatus.Ended))
        override fun setBreakpoints(breakpoints: Set<LineBreakpoint>) {}
        override fun resume() {}
        override fun stepOver() {}
        override fun stepInto() {}
        override fun stepOut() {}
        override fun pause() {}
        override fun stop() {}
        override fun selectFrame(index: Int) {}
        override suspend fun children(ref: Long): List<DebugVariable> = emptyList()
    }

    private companion object {
        val log = Log.logger("ide.debug")
        val JVM_EXTENSIONS = setOf("java", "kt")
    }
}
