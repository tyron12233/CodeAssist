package dev.ide.ui.screens

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.ComposePreviewHost
import dev.ide.ui.backend.EditorService
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiCompletionResult
import dev.ide.ui.backend.UiDiagnostic
import dev.ide.ui.backend.UiMatchLeague
import dev.ide.ui.backend.UiMatchOutcome
import dev.ide.ui.backend.UiMatchSide
import dev.ide.ui.backend.UiMatchState
import dev.ide.ui.components.CircularProgressIndicator
import dev.ide.ui.editor.CodeEditor
import dev.ide.ui.editor.CodeLanguage
import dev.ide.ui.editor.core.EditorSession
import dev.ide.ui.editor.folding.FoldRegion
import dev.ide.ui.editor.preview.match.MatchCapture
import dev.ide.ui.editor.preview.match.MatchPreviewPane
import dev.ide.ui.editor.preview.match.PreviewMatchResult
import dev.ide.ui.editor.preview.match.PreviewMatchScore
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.back
import dev.ide.ui.generated.resources.match_again
import dev.ide.ui.generated.resources.match_leave_body
import dev.ide.ui.generated.resources.match_leave_confirm
import dev.ide.ui.generated.resources.match_leave_stay
import dev.ide.ui.generated.resources.match_leave_title
import dev.ide.ui.generated.resources.match_ai_hint
import dev.ide.ui.generated.resources.match_ai_send
import dev.ide.ui.generated.resources.match_ai_undo
import dev.ide.ui.generated.resources.match_ai_working
import dev.ide.ui.generated.resources.match_cancel
import dev.ide.ui.generated.resources.match_draw_title
import dev.ide.ui.generated.resources.match_find
import dev.ide.ui.generated.resources.match_hold_compare
import dev.ide.ui.generated.resources.match_hold_overlay
import dev.ide.ui.generated.resources.match_hold_peek
import dev.ide.ui.generated.resources.match_ghost
import dev.ide.ui.generated.resources.match_lost_title
import dev.ide.ui.generated.resources.match_no_targets
import dev.ide.ui.generated.resources.match_opponent
import dev.ide.ui.generated.resources.match_played
import dev.ide.ui.generated.resources.match_rating
import dev.ide.ui.generated.resources.match_rating_change
import dev.ide.ui.generated.resources.match_result_scores
import dev.ide.ui.generated.resources.match_retry
import dev.ide.ui.generated.resources.match_searching
import dev.ide.ui.generated.resources.match_searching_detail
import dev.ide.ui.generated.resources.match_sign_in
import dev.ide.ui.generated.resources.match_starts_in
import dev.ide.ui.generated.resources.match_study
import dev.ide.ui.generated.resources.match_tagline
import dev.ide.ui.generated.resources.match_target
import dev.ide.ui.generated.resources.match_their_code
import dev.ide.ui.generated.resources.match_title
import dev.ide.ui.generated.resources.match_unsupported
import dev.ide.ui.generated.resources.match_warming
import dev.ide.ui.generated.resources.match_warming_detail
import dev.ide.ui.generated.resources.match_won
import dev.ide.ui.generated.resources.match_won_title
import dev.ide.ui.generated.resources.match_you
import dev.ide.ui.generated.resources.match_yours
import dev.ide.ui.icons.CaSymbols
import dev.ide.ui.platform.nowMillis
import dev.ide.ui.platform.PlatformBackHandler
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Ide
import dev.ide.ui.theme.Symbol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/**
 * Preview Match: the lobby, the search, the round and its result, on one screen.
 *
 * The round is two previews side by side, the player's and the target's, both drawn by [host] from source: the
 * target's reference and the player's attempt. Each hands back its pixels, the two are scored against each
 * other, and that percentage is what [PreviewMatchState] reports to the other side. Nothing here knows who the
 * opponent is beyond the bar it draws for them.
 */
@Composable
fun PreviewMatchScreen(
    backend: IdeBackend,
    host: ComposePreviewHost?,
    signedIn: Boolean,
    onSignIn: () -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
    /** An invite code the app was opened with (a tapped `codeassist://match/<code>`): joined once the lobby is ready. */
    inviteCode: String? = null,
    onInviteHandled: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val state = remember(backend) { PreviewMatchState(backend.matches, scope, ::nowMillis) }
    LaunchedEffect(state, signedIn) { state.open() }
    // Leaving the screen leaves the queue; a round already running simply runs out on the server.
    DisposableEffect(state) { onDispose { state.cancel() } }
    PreviewMatchContent(state, backend, host, signedIn, onSignIn, onExit, modifier, inviteCode, onInviteHandled)
}

/** The screen over a [state] someone else owns: the entry point above, and a snapshot that scripts one. */
@Composable
internal fun PreviewMatchContent(
    state: PreviewMatchState,
    backend: IdeBackend,
    host: ComposePreviewHost?,
    signedIn: Boolean,
    onSignIn: () -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
    inviteCode: String? = null,
    onInviteHandled: () -> Unit = {},
) {
    // The attempt's text, kept here so a search can hand the state a way to read the latest of it.
    var attempt by remember { mutableStateOf("") }
    // A tapped invite waits for the warm-up (and a sign-in, if one is needed) and is then used exactly once.
    LaunchedEffect(inviteCode, state.stage, signedIn) {
        val code = inviteCode ?: return@LaunchedEffect
        if (state.stage == MatchStage.LOBBY && signedIn && host != null && state.canSearch) {
            onInviteHandled()
            state.accept(code) { attempt }
        }
    }

    // Walking out of a live round cannot be undone: it runs out on the server with whatever was scored, and
    // there is no way back in. So both the arrow and the system back ask first, and only then.
    val inRound = state.stage == MatchStage.COUNTDOWN || state.stage == MatchStage.RUNNING
    var confirmLeave by remember { mutableStateOf(false) }
    PlatformBackHandler(enabled = inRound) { confirmLeave = true }
    if (confirmLeave && inRound) {
        ConfirmActionDialog(
            title = stringResource(Res.string.match_leave_title),
            body = stringResource(Res.string.match_leave_body),
            confirmLabel = stringResource(Res.string.match_leave_confirm),
            dismissLabel = stringResource(Res.string.match_leave_stay),
            onConfirm = { confirmLeave = false; onExit() },
            onDismiss = { confirmLeave = false },
        )
    }

    Column(modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        MatchTopBar(state, onExit = { if (inRound) confirmLeave = true else onExit() })
        when (state.stage) {
            MatchStage.WARMING -> Waiting(stringResource(Res.string.match_warming), stringResource(Res.string.match_warming_detail))
            MatchStage.LOBBY -> MatchLobby(
                state, host != null, signedIn, onSignIn,
                onFind = { state.search { attempt } },
                onHost = { state.host { attempt } },
                onJoin = { code -> state.accept(code) { attempt } },
            )
            MatchStage.SEARCHING -> MatchSearching(state)
            MatchStage.COUNTDOWN, MatchStage.RUNNING, MatchStage.FINISHED ->
                if (host != null) Round(backend, host, state, onAttempt = { attempt = it })
        }
    }
}

@Composable
private fun MatchTopBar(state: PreviewMatchState, onExit: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(40.dp).clip(RoundedCornerShape(Ca.radius.pill)).clickable(onClick = onExit),
            contentAlignment = Alignment.Center,
        ) {
            Symbol(CaSymbols.arrowBack, contentDescription = stringResource(Res.string.back), size = 22.dp, tint = MaterialTheme.colorScheme.onSurface)
        }
        Text(
            state.match.target?.title?.takeIf { state.stage >= MatchStage.COUNTDOWN } ?: stringResource(Res.string.match_title),
            Modifier.weight(1f).padding(horizontal = 4.dp),
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        if (state.stage == MatchStage.RUNNING) {
            val left = rememberTicking { state.msLeft() }
            Text(
                clock(left),
                Modifier.clip(RoundedCornerShape(Ca.radius.pill)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                style = MaterialTheme.typography.labelLarge, fontFamily = FontFamily.Monospace,
                color = if (left <= 30_000) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/** A value read a few times a second while it is on screen, for a clock that counts down between heartbeats. */
@Composable
private fun rememberTicking(read: () -> Long): Long {
    var value by remember { mutableStateOf(read()) }
    LaunchedEffect(Unit) {
        while (true) { value = read(); delay(250) }
    }
    return value
}

private fun clock(ms: Long): String {
    val seconds = (ms + 999) / 1000
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}

@Composable
private fun Waiting(title: String, detail: String, action: @Composable () -> Unit = {}) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary, strokeWidth = 3.dp, modifier = Modifier.size(30.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
        Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        action()
    }
}

@Composable
private fun Round(backend: IdeBackend, host: ComposePreviewHost, state: PreviewMatchState, onAttempt: (String) -> Unit) {
    val match = state.match
    val target = match.target ?: return
    // One buffer per round, starting from the scaffold both players are given.
    val session = remember(match.matchId) { EditorSession(target.scaffold.trim(), CodeLanguage.Kotlin) }
    val editorBackend = remember(backend) { MatchEditorBackend(backend) }

    // The preview follows the buffer once typing pauses; the score follows the preview.
    var rendered by remember(match.matchId) { mutableStateOf(target.scaffold.trim()) }
    LaunchedEffect(match.matchId, session.textRevision) {
        delay(RENDER_AFTER_MS)
        rendered = session.doc.text
        onAttempt(rendered)
    }
    LaunchedEffect(match.matchId) { onAttempt(rendered) }
    // Fold the scaffold's imports away, so the editor opens on the code to write rather than twenty lines above it.
    LaunchedEffect(match.matchId) {
        // After the two previews have had the scratch to themselves for their first render.
        delay(2_500)
        val folds = runCatching { backend.learn.folds("kotlin-compose", session.doc.text) }.getOrDefault(emptyList())
        session.applyCodeFolds(folds.map { FoldRegion(it.startOffset, it.endOffset, it.placeholder, it.kind, it.collapsedByDefault) })
    }

    var targetShot by remember(match.matchId) { mutableStateOf<MatchCapture?>(null) }
    var attemptShot by remember(match.matchId) { mutableStateOf<MatchCapture?>(null) }
    var result by remember(match.matchId) { mutableStateOf<PreviewMatchResult?>(null) }
    // The target is only scored against once it has something on it and has stopped changing: its first frames
    // can be empty or half drawn, and an attempt compared with those is compared with nothing.
    var settledTarget by remember(match.matchId) { mutableStateOf<MatchCapture?>(null) }
    LaunchedEffect(targetShot) {
        val shot = targetShot
        // No picture of the target (it has not drawn, or the preview refused it): nothing may be scored.
        if (shot == null) { settledTarget = null; return@LaunchedEffect }
        if (!withContext(Dispatchers.Default) { PreviewMatchScore.hasContent(shot.frame) }) return@LaunchedEffect
        delay(TARGET_SETTLE_MS)
        settledTarget = shot
    }
    LaunchedEffect(settledTarget, attemptShot) {
        val t = settledTarget ?: return@LaunchedEffect
        val a = attemptShot ?: return@LaunchedEffect
        result = withContext(Dispatchers.Default) { PreviewMatchScore.score(t.frame, a.frame) }
    }
    // Reported when the score changes and again when the clock starts: the scaffold is usually scored during the
    // countdown, when nothing counts yet, and it would otherwise sit at zero until the first keystroke.
    LaunchedEffect(result, state.stage) { result?.let { state.report(it.percent) } }
    // The target is only on show while it is being studied or asked for: the round's room belongs to the editor.
    // Which of the two hold buttons is down, if either.
    var held by remember(match.matchId) { mutableStateOf<HoldMode?>(null) }
    val running = state.stage == MatchStage.RUNNING
    val comparing = held != null || state.stage == MatchStage.COUNTDOWN

    // What is wrong with the code is shown where the code is, as the editor's own squiggles, not in a line of
    // text above it that pushes the editor down every time an error comes and goes.
    LaunchedEffect(match.matchId, session.textRevision) {
        delay(RENDER_AFTER_MS)
        val src = session.doc.text
        // Without the "unused" kind: the scaffold imports everything a round could need, on purpose, and a
        // warning on line one for it is noise. By its message as well as its tag, because this route does not
        // carry the tag (the warning stayed on screen with the tag alone).
        session.applyAnalysis(runCatching { backend.learn.analyze("kotlin-compose", src) }.getOrDefault(emptyList()).filterNot { it.unused || it.message.startsWith("Unused import", ignoreCase = true) })
    }

    // Above the keyboard: on a phone it otherwise covers the whole editor, and the code being typed with it.
    Column(Modifier.fillMaxSize().imePadding()) {
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            // This side's bar shows the score as of now; the server's copy trails it by a heartbeat.
            MatchBar(stringResource(Res.string.match_you), if (running) state.percent else match.you.percent, match.winAt, MaterialTheme.colorScheme.primary)
            MatchBar(opponentName(match.opponent), match.opponent.percent, match.winAt, MaterialTheme.colorScheme.tertiary)
        }
        // The same two previews throughout: thumbnails while coding, the middle of the screen while a hold button
        // is down (side by side, or the target laid over yours). They stay composed in every arrangement, which
        // is what keeps them being scored. The hold buttons share the row, at its right, so they take no line
        // of their own.
        val arrangement = when {
            !comparing -> PaneArrangement.THUMBNAILS
            held == HoldMode.OVERLAY -> PaneArrangement.STACKED
            else -> PaneArrangement.SIDE_BY_SIDE
        }
        BoxWithConstraints(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)
                .then(if (comparing) Modifier.weight(1f) else Modifier.height(THUMBNAIL_HEIGHT)),
        ) {
            val roomy = maxWidth >= 560.dp
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Panes(arrangement, Modifier.weight(1f).fillMaxHeight()) {
                    PaneFrame(stringResource(Res.string.match_yours), labelled = arrangement == PaneArrangement.SIDE_BY_SIDE) {
                        MatchPreviewPane(
                            rendered, host, target.widthDp, target.heightDp,
                            // Code that does not render keeps the last score it had: a half-typed line is not a zero.
                            onCapture = { if (it != null) attemptShot = it },
                        )
                        if (held == HoldMode.DIFFERENCES) result?.let { DiffOverlay(it, Modifier.matchParentSize()) }
                    }
                    PaneFrame(
                        stringResource(Res.string.match_target), labelled = arrangement == PaneArrangement.SIDE_BY_SIDE,
                        // Laid over yours it is half see-through, so both can be read at once.
                        modifier = Modifier.graphicsLayer { alpha = if (arrangement == PaneArrangement.STACKED) 0.5f else 1f },
                    ) {
                        // The target never changes, so it is read back rarely once it has been captured.
                        MatchPreviewPane(
                            target.reference, host, target.widthDp, target.heightDp,
                            onCapture = { targetShot = it },
                            captureEveryMs = if (targetShot == null) 400 else 3_000,
                        )
                    }
                }
                if (running) HoldButtons(labelled = roomy, onHeld = { held = it })
            }
        }

        // The AI league's half of the screen: say what to build and the model rewrites the file. Hidden while a
        // hold button has the previews large, like the editor it sits on.
        if (running && !comparing && match.league == UiMatchLeague.AI) AskAiBar(backend, session)

        when (state.stage) {
            MatchStage.COUNTDOWN -> Countdown(state)
            MatchStage.FINISHED -> MatchResult(state, opponentName(state.match.opponent))
            else ->
                // Kept composed while comparing, at no height, so the buffer, the caret and the keyboard are as
                // they were when the finger lifts.
                Box(Modifier.fillMaxWidth().then(if (comparing) Modifier.height(0.dp) else Modifier.weight(1f)).background(Ide.colors.editorBg)) {
                    CodeEditor(path = "Attempt.kt", session = session, backend = editorBackend, modifier = Modifier.fillMaxSize(), completionAutoPopup = true)
                }
        }
    }
}

/**
 * The AI league's prompt line. What is typed goes to the model the player set up for the agent, together with the
 * file as it stands, and the answer replaces the file. The model is never shown the target, so the round is won
 * by describing a screen well. Undo puts back what was there before the last answer, because a model that
 * misunderstood can cost more than it gave.
 */
@Composable
private fun AskAiBar(backend: IdeBackend, session: EditorSession) {
    val scope = rememberCoroutineScope()
    var ask by remember(session) { mutableStateOf("") }
    var working by remember(session) { mutableStateOf(false) }
    var problem by remember(session) { mutableStateOf<String?>(null) }
    var before by remember(session) { mutableStateOf<String?>(null) }

    fun send() {
        val wanted = ask.trim()
        if (wanted.isEmpty() || working) return
        working = true
        problem = null
        scope.launch {
            val was = session.doc.text
            val answer = backend.matches.assist(was, wanted)
            working = false
            val code = answer.code
            if (code == null) { problem = answer.error; return@launch }
            before = was
            session.setText(code)
            ask = ""
        }
    }

    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = ask,
                onValueChange = { ask = it.take(MAX_ASK_CHARS) },
                modifier = Modifier.weight(1f),
                enabled = !working,
                singleLine = true,
                placeholder = { Text(stringResource(if (working) Res.string.match_ai_working else Res.string.match_ai_hint), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { send() }),
            )
            if (working) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary, strokeWidth = 3.dp, modifier = Modifier.size(24.dp))
            } else {
                before?.let { previous ->
                    TextButton(onClick = { session.setText(previous); before = null }) { Text(stringResource(Res.string.match_ai_undo), maxLines = 1) }
                }
                Button(onClick = ::send, enabled = ask.isNotBlank()) {
                    Symbol(CaSymbols.hub, contentDescription = null, size = 18.dp, filled = true)
                    Text(stringResource(Res.string.match_ai_send), Modifier.padding(start = 6.dp), maxLines = 1)
                }
            }
        }
        problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 2, overflow = TextOverflow.Ellipsis) }
    }
}

/** The longest request sent to the model: a description of a screen, not a document. */
private const val MAX_ASK_CHARS = 600

/** How tall the two previews are while the editor has the screen. */
private val THUMBNAIL_HEIGHT = 132.dp

/** What a hold shows: both previews large as they are, with what is off tinted, or one over the other. */
private enum class HoldMode { PEEK, DIFFERENCES, OVERLAY }

/** How the two previews are laid out. */
private enum class PaneArrangement { THUMBNAILS, SIDE_BY_SIDE, STACKED }

/**
 * The two previews ([content]'s first and second child) in one of three arrangements. One layout rather than a
 * Row here and a Box there, so that moving between arrangements only moves the previews: taking them out of one
 * container and into another would compose them afresh, and each would render its code again.
 */
@Composable
private fun Panes(arrangement: PaneArrangement, modifier: Modifier, content: @Composable () -> Unit) {
    Layout(content, modifier) { measurables, constraints ->
        val gap = 12.dp.roundToPx()
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val each = when (arrangement) {
            PaneArrangement.STACKED -> Constraints(maxWidth = width, maxHeight = height)
            else -> Constraints(maxWidth = ((width - gap) / 2).coerceAtLeast(0), maxHeight = height)
        }
        val placed = measurables.map { it.measure(each) }
        layout(width, height) {
            when (arrangement) {
                // Yours, then the target right beside it, at the left.
                PaneArrangement.THUMBNAILS -> { var x = 0; placed.forEach { it.place(x, 0); x += it.width + gap } }
                // A half of the room each.
                PaneArrangement.SIDE_BY_SIDE -> placed.forEachIndexed { i, p -> p.place(i * ((width - gap) / 2 + gap), 0) }
                // One on the other, centred.
                PaneArrangement.STACKED -> placed.forEach { it.place((width - it.width) / 2, 0) }
            }
        }
    }
}

/**
 * The hold controls, at the right of the previews where a thumb rests. [onHeld] names the one that is down, for
 * exactly as long as it is: holding, rather than toggling, keeps comparing a glance, and the code is back the
 * moment the finger lifts. [labelled] is off where there is only room for the icons.
 */
@Composable
private fun HoldButtons(labelled: Boolean, onHeld: (HoldMode?) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.End) {
        HoldButton(stringResource(Res.string.match_hold_peek), CaSymbols.visibility, HoldMode.PEEK, labelled, onHeld)
        HoldButton(stringResource(Res.string.match_hold_compare), CaSymbols.search, HoldMode.DIFFERENCES, labelled, onHeld)
        HoldButton(stringResource(Res.string.match_hold_overlay), CaSymbols.layers, HoldMode.OVERLAY, labelled, onHeld)
    }
}

@Composable
private fun HoldButton(label: String, glyph: Char, mode: HoldMode, labelled: Boolean, onHeld: (HoldMode?) -> Unit) {
    var down by remember { mutableStateOf(false) }
    val primary = MaterialTheme.colorScheme.primary
    Row(
        Modifier.clip(RoundedCornerShape(Ca.radius.pill))
            .background(if (down) primary else primary.copy(alpha = 0.18f))
            .pointerInput(mode) {
                detectTapGestures(onPress = {
                    down = true; onHeld(mode)
                    try { tryAwaitRelease() } finally { down = false; onHeld(null) }
                })
            }
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val ink = if (down) MaterialTheme.colorScheme.onPrimary else primary
        Symbol(glyph, contentDescription = label, size = 18.dp, tint = ink, filled = down)
        if (labelled) Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = ink, maxLines = 1)
    }
}

@Composable
private fun opponentName(side: UiMatchSide): String {
    val name = side.displayName ?: side.handle ?: stringResource(Res.string.match_opponent)
    return if (side.isGhost) "$name · ${stringResource(Res.string.match_ghost)}" else name
}

/** One side's progress toward the winning percentage, which is marked on the track. */
@Composable
private fun MatchBar(name: String, percent: Int, winAt: Int, color: Color) {
    // The bar glides to each new score and the number counts along with it, so a jump reads as progress made.
    val shown by animateFloatAsState(percent.coerceIn(0, 100).toFloat(), tween(450, easing = FastOutSlowInEasing))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(name, Modifier.width(176.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val track = MaterialTheme.colorScheme.surfaceContainerHighest
        val mark = MaterialTheme.colorScheme.outline
        Canvas(Modifier.weight(1f).height(10.dp).clip(RoundedCornerShape(Ca.radius.pill))) {
            drawRect(track)
            drawRoundRect(color, size = Size(size.width * shown / 100f, size.height), cornerRadius = CornerRadius(size.height / 2))
            val x = size.width * winAt / 100f
            drawLine(mark, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2.dp.toPx())
        }
        Text("${shown.roundToInt()}%", Modifier.width(44.dp), style = MaterialTheme.typography.labelLarge, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.End)
    }
}

@Composable
private fun PaneFrame(label: String, labelled: Boolean, modifier: Modifier = Modifier, content: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // A thumbnail needs no caption: yours is the one that changes.
        if (labelled) Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.outline)
        val shape = RoundedCornerShape(Ca.radius.md)
        Box(Modifier.clip(shape).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape), content = content)
    }
}

/** Tints the cells of the attempt that differ from the target. */
@Composable
private fun DiffOverlay(result: PreviewMatchResult, modifier: Modifier) {
    val tint = MaterialTheme.colorScheme.error.copy(alpha = 0.38f)
    Canvas(modifier) {
        val w = size.width / result.columns
        val h = size.height / result.rows
        for (row in 0 until result.rows) for (col in 0 until result.columns) {
            if (result.mismatch[row * result.columns + col]) drawRect(tint, Offset(col * w, row * h), Size(w, h))
        }
    }
}

@Composable
private fun Countdown(state: PreviewMatchState) {
    val toStart = rememberTicking { state.msToStart() }
    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(Res.string.match_starts_in, ((toStart + 999) / 1000).coerceAtLeast(0).toInt()),
            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface,
        )
        Text(stringResource(Res.string.match_study), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

/** How long the target's picture must stay the same before it is trusted to score against. */
private const val TARGET_SETTLE_MS = 1_200L

/** How long typing must pause before the attempt is rendered again. */
private const val RENDER_AFTER_MS = 350L

/**
 * A standalone editor backend for the attempt: completion from the Compose scratch a round renders with, and no
 * project behind it (there may be none open). Analysis stays empty; the live preview is the feedback.
 */
private class MatchEditorBackend(private val real: IdeBackend) : IdeBackend by real {
    override val editor: EditorService = object : EditorService {
        override fun updateDocument(path: String, text: String) {}
        override fun saveFile(path: String, text: String) {}
        override suspend fun complete(path: String, text: String, offset: Int): UiCompletionResult =
            real.learn.complete("kotlin-compose", text, offset)
        override suspend fun analyze(path: String, text: String): List<UiDiagnostic> = emptyList()
    }
}
