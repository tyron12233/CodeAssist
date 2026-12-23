package dev.ide.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.DebugService
import dev.ide.ui.backend.UiDebugFrame
import dev.ide.ui.backend.UiDebugState
import dev.ide.ui.backend.UiDebugStatus
import dev.ide.ui.backend.UiDebugVariable
import dev.ide.ui.backend.UiPauseReason
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.debug_ended
import dev.ide.ui.generated.resources.debug_frames
import dev.ide.ui.generated.resources.debug_idle
import dev.ide.ui.generated.resources.debug_no_source
import dev.ide.ui.generated.resources.debug_no_variables
import dev.ide.ui.generated.resources.debug_pause
import dev.ide.ui.generated.resources.debug_paused
import dev.ide.ui.generated.resources.debug_paused_breakpoint
import dev.ide.ui.generated.resources.debug_paused_exception
import dev.ide.ui.generated.resources.debug_paused_step
import dev.ide.ui.generated.resources.debug_resume
import dev.ide.ui.generated.resources.debug_running
import dev.ide.ui.generated.resources.debug_step_into
import dev.ide.ui.generated.resources.debug_step_out
import dev.ide.ui.generated.resources.debug_step_over
import dev.ide.ui.generated.resources.debug_variables
import dev.ide.ui.generated.resources.stop
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.itemsKeyed
import dev.ide.ui.theme.Ide
import org.jetbrains.compose.resources.stringResource

/**
 * The debugger's tab in the console: the session's status and its controls (resume or pause, step over, into and
 * out, stop), and while paused the thread's frames and the selected frame's variables, objects and arrays
 * expanding into their fields and elements.
 */
@Composable
fun DebugPanel(debug: DebugService, state: UiDebugState, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DebugToolbar(debug, state)
        state.exception?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = Ide.type.codeSmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        if (state.status != UiDebugStatus.Paused) {
            val note = when (state.status) {
                UiDebugStatus.Running -> Res.string.debug_running
                UiDebugStatus.Ended -> Res.string.debug_ended
                else -> Res.string.debug_idle
            }
            Text(stringResource(note), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodyMedium)
            return@Column
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            if (maxWidth >= 600.dp) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FramesList(debug, state, Modifier.weight(0.4f).fillMaxSize())
                    VariablesList(debug, state, Modifier.weight(0.6f).fillMaxSize())
                }
            } else {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FramesList(debug, state, Modifier.fillMaxWidth().heightIn(max = 132.dp))
                    VariablesList(debug, state, Modifier.fillMaxWidth().weight(1f))
                }
            }
        }
    }
}

@Composable
private fun DebugToolbar(debug: DebugService, state: UiDebugState) {
    val paused = state.status == UiDebugStatus.Paused
    val live = paused || state.status == UiDebugStatus.Running
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        val status = when {
            !paused -> null
            state.reason == UiPauseReason.Breakpoint -> Res.string.debug_paused_breakpoint
            state.reason == UiPauseReason.Step -> Res.string.debug_paused_step
            state.reason == UiPauseReason.Exception -> Res.string.debug_paused_exception
            else -> Res.string.debug_paused
        }
        Text(
            status?.let { stringResource(it) } ?: "",
            Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (paused) {
            IconButtonCa(CaIcons.play, stringResource(Res.string.debug_resume), debug::resume, tint = Ide.colors.success)
        } else {
            IconButtonCa(CaIcons.pause, stringResource(Res.string.debug_pause), { if (live) debug.pause() }, tint = if (live) null else MaterialTheme.colorScheme.outline)
        }
        val stepTint = if (paused) null else MaterialTheme.colorScheme.outline
        IconButtonCa(CaIcons.redo, stringResource(Res.string.debug_step_over), { if (paused) debug.stepOver() }, tint = stepTint)
        IconButtonCa(CaIcons.chevronDown, stringResource(Res.string.debug_step_into), { if (paused) debug.stepInto() }, tint = stepTint)
        IconButtonCa(CaIcons.chevronUp, stringResource(Res.string.debug_step_out), { if (paused) debug.stepOut() }, tint = stepTint)
        IconButtonCa(CaIcons.stop, stringResource(Res.string.stop), { if (live) debug.stop() }, tint = if (live) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline)
    }
}

@Composable
private fun FramesList(debug: DebugService, state: UiDebugState, modifier: Modifier) {
    Column(modifier) {
        SectionLabel(stringResource(Res.string.debug_frames))
        LazyColumn {
            itemsIndexed(state.frames) { index, frame ->
                FrameRow(frame, selected = index == state.selectedFrame) { debug.selectFrame(index) }
            }
        }
    }
}

@Composable
private fun FrameRow(frame: UiDebugFrame, selected: Boolean, onClick: () -> Unit) {
    val noSource = stringResource(Res.string.debug_no_source)
    val where = frame.sourceFile?.let { file -> frame.line?.let { "$file:$it" } ?: file } ?: noSource
    Row(
        Modifier.fillMaxWidth()
            .background(if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surface.copy(alpha = 0f))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            listOf(frame.methodName, frame.className.substringAfterLast('.')).filter { it.isNotEmpty() }.joinToString("  "),
            Modifier.weight(1f),
            style = Ide.type.codeSmall,
            color = if (frame.path != null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(where, style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.outline, maxLines = 1)
    }
}

@Composable
private fun VariablesList(debug: DebugService, state: UiDebugState, modifier: Modifier) {
    // Expanded rows by their path from the frame's variables, cleared when the paused state changes.
    val expanded = remember(state) { mutableStateMapOf<String, List<UiDebugVariable>?>() }
    Column(modifier) {
        SectionLabel(stringResource(Res.string.debug_variables))
        if (state.variables.isEmpty()) {
            Text(stringResource(Res.string.debug_no_variables), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(8.dp))
            return@Column
        }
        val rows = ArrayList<Triple<String, Int, UiDebugVariable>>()
        fun add(prefix: String, depth: Int, vars: List<UiDebugVariable>) {
            for (v in vars) {
                val key = "$prefix/${v.name}"
                rows += Triple(key, depth, v)
                expanded[key]?.let { add(key, depth + 1, it) }
            }
        }
        add("", 0, state.variables)
        LazyColumn {
            itemsKeyed(rows, key = { it.first }) { (key, depth, v) ->
                VariableRow(v, depth, open = key in expanded) {
                    if (key in expanded) expanded.remove(key) else expanded[key] = null
                }
                val ref = v.ref
                if (key in expanded && expanded[key] == null && ref != null) {
                    LaunchedEffect(key) { expanded[key] = runCatching { debug.children(ref) }.getOrDefault(emptyList()) }
                }
            }
        }
    }
}

@Composable
private fun VariableRow(v: UiDebugVariable, depth: Int, open: Boolean, onToggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .then(if (v.ref != null) Modifier.clickable(onClick = onToggle) else Modifier)
            .padding(start = (8 + depth * 14).dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(16.dp)) {
            if (v.ref != null) {
                Icon(if (open) CaIcons.caretDown else CaIcons.caretRight, null, Modifier.size(12.dp), tint = MaterialTheme.colorScheme.outline)
            }
        }
        Text(v.name, style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.primary, maxLines = 1)
        Text(" = ", style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.outline)
        Text(v.value, Modifier.weight(1f), style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (v.type.isNotEmpty()) {
            Spacer(Modifier.width(6.dp))
            Text(v.type, style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.outline, maxLines = 1)
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text.uppercase(),
        Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.outline,
    )
}
