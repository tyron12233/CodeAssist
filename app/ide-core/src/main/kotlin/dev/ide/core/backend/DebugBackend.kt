package dev.ide.core.backend

import dev.ide.core.BackendContext
import dev.ide.core.debug.Breakpoint
import dev.ide.core.debug.DebugState
import dev.ide.core.debug.DebugVariable
import dev.ide.debug.jdwp.Jdwp
import dev.ide.ui.backend.DebugService
import dev.ide.ui.backend.UiBreakpoint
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** [DebugService] over the open project's [dev.ide.core.debug.DebugSessions]. */
internal class DebugBackend(private val ctx: BackendContext) : DebugService {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private fun sessions() = ctx.services.debugSessions

    override fun supported(): Boolean = runCatching { ctx.services.canDebug }.getOrDefault(false)

    override val state: StateFlow<UiDebugState> = ctx.engineFlow(UiDebugState()) { s ->
        s.debugSessions.state.map { it.toUi() }.stateIn(scope, SharingStarted.Eagerly, s.debugSessions.state.value.toUi())
    }

    override fun setBreakpoints(breakpoints: Set<UiBreakpoint>) {
        val set = breakpoints.mapTo(HashSet()) { Breakpoint(it.path, it.line) }
        off { sessions().setBreakpoints(set) }
    }

    // Off the caller's thread, which is the UI's: each can be several round trips to the debugged VM, and waits
    // while a pause is being described. One at a time and in order, so two quick taps don't swap.
    override fun resume() = off { sessions().resume() }
    override fun stepOver() = off { sessions().step(Jdwp.STEP_OVER) }
    override fun stepInto() = off { sessions().step(Jdwp.STEP_INTO) }
    override fun stepOut() = off { sessions().step(Jdwp.STEP_OUT) }
    override fun pause() = off { sessions().pause() }
    override fun stop() = off { sessions().stop() }
    override fun selectFrame(index: Int) = off { sessions().selectFrame(index) }

    override suspend fun children(ref: Long): List<UiDebugVariable> =
        withContext(Dispatchers.IO) { sessions().children(ref).map { it.toUi() } }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val lane = Dispatchers.IO.limitedParallelism(1)

    private fun off(block: () -> Unit) {
        scope.launch(lane) { runCatching { block() } }
    }

    private fun DebugState.toUi() = UiDebugState(
        status = UiDebugStatus.valueOf(status.name),
        reason = reason?.let { UiPauseReason.valueOf(it.name) },
        threadName = threadName,
        frames = frames.map { UiDebugFrame(it.className, it.methodName, it.sourceFile, it.path, it.line) },
        selectedFrame = selectedFrame,
        variables = variables.map { it.toUi() },
        exception = exception,
    )

    private fun DebugVariable.toUi() = UiDebugVariable(name, type, value, ref)
}
