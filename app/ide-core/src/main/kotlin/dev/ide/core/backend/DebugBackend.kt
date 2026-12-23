package dev.ide.core.backend

import dev.ide.build.DebugSession
import dev.ide.build.DebugState
import dev.ide.build.DebugVariable
import dev.ide.build.LineBreakpoint
import dev.ide.core.BackendContext
import dev.ide.ui.backend.DebugService
import dev.ide.ui.backend.UiBreakpoint
import dev.ide.ui.backend.UiBreakpointChange
import dev.ide.ui.backend.UiDebugFrame
import dev.ide.ui.backend.UiDebugState
import dev.ide.ui.backend.UiDebugStatus
import dev.ide.ui.backend.UiDebugVariable
import dev.ide.ui.backend.UiPauseReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** [DebugService] over the open project's [dev.ide.core.debug.Debuggers]. */
internal class DebugBackend(private val ctx: BackendContext) : DebugService {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private fun debuggers() = ctx.services.debuggers
    private fun session() = debuggers().current

    override fun supported(): Boolean = runCatching { debuggers().supported() }.getOrDefault(false)
    override fun canDebugFile(path: String): Boolean = runCatching { debuggers().canDebugFile(path) }.getOrDefault(false)
    override fun canDebugTask(taskId: String): Boolean = runCatching { debuggers().canDebugTask(taskId) }.getOrDefault(false)

    // One collector for the backend's life, following the project and its session: one started per project would
    // keep each closed project's engine in memory.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override val state: StateFlow<UiDebugState> = ctx.engineFlow<DebugSession?>(null) { it.debuggers.session }
        .flatMapLatest { it?.state ?: flowOf(DebugState()) }
        .map { it.toUi() }
        .stateIn(scope, SharingStarted.Eagerly, UiDebugState())

    override val breakpointChanges: StateFlow<List<UiBreakpointChange>> = ctx.engineFlow(emptyList()) { it.debugSessions.changes }
        .map { all -> all.map { UiBreakpointChange(it.seq, it.path, it.line, it.on) } }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    override fun setBreakpoints(breakpoints: Set<UiBreakpoint>) {
        val set = breakpoints.mapTo(HashSet()) { LineBreakpoint(it.path, it.line) }
        off { debuggers().setBreakpoints(set) }
    }

    // Off the caller's thread, which is the UI's: each can be several round trips to the debugged VM, and waits
    // while a pause is being described. One at a time and in order, so two quick taps don't swap.
    override fun resume() = off { session().resume() }
    override fun stepOver() = off { session().stepOver() }
    override fun stepInto() = off { session().stepInto() }
    override fun stepOut() = off { session().stepOut() }
    override fun pause() = off { session().pause() }
    override fun stop() = off { session().stop() }
    override fun selectFrame(index: Int) = off { session().selectFrame(index) }

    override suspend fun children(ref: Long): List<UiDebugVariable> =
        withContext(Dispatchers.IO) { session().children(ref).map { it.toUi() } }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val lane = Dispatchers.IO.limitedParallelism(1)

    private fun off(block: () -> Unit) {
        scope.launch(lane) { runCatching { block() } }
    }

    private fun DebugState.toUi() = UiDebugState(
        status = UiDebugStatus.valueOf(status.name),
        reason = reason?.let { UiPauseReason.valueOf(it.name) },
        threadName = threadName,
        frames = frames.map { UiDebugFrame(it.owner, it.function, it.sourceFile, it.path, it.line) },
        selectedFrame = selectedFrame,
        variables = variables.map { it.toUi() },
        exception = exception,
    )

    private fun DebugVariable.toUi() = UiDebugVariable(name, type, value, ref)
}
