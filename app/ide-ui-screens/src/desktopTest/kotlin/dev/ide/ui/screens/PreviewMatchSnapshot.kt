package dev.ide.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ide.ui.ComposePreviewHost
import dev.ide.ui.StubBackend
import dev.ide.ui.backend.MatchService
import dev.ide.ui.backend.UiComposePreview
import dev.ide.ui.backend.UiMatchLeague
import dev.ide.ui.backend.UiMatchOutcome
import dev.ide.ui.backend.UiMatchPhase
import dev.ide.ui.backend.UiMatchSide
import dev.ide.ui.backend.UiMatchStanding
import dev.ide.ui.backend.UiMatchState
import dev.ide.ui.backend.UiMatchTarget
import dev.ide.ui.editor.preview.PreviewIssue
import dev.ide.ui.theme.CodeAssistTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Preview Match rendered off-screen at phone size, one PNG per stage, dropped at [OUT_DIR]. The round is the real
 * thing end to end apart from the interpreter: two panes draw, are read back as pixels and scored, and that
 * score is what the bar shows. A stand-in host draws the target and a half-finished attempt as real composables.
 */
@OptIn(ExperimentalComposeUiApi::class)
class PreviewMatchSnapshot {

    private val reference = "// TARGET\nfun Target() {}"
    private val scaffold = """
        // Recreate the target. The text and colours are here; the layout is yours.
        val accent = Color(0xFF3F51B5)

        @Preview(widthDp = 360, heightDp = 320)
        @Composable
        fun Attempt() {
            Column(Modifier.padding(24.dp)) {
                Text("Ada Lovelace")
                Text("Mathematician")
            }
        }
    """.trimIndent()

    private class Host : ComposePreviewHost {
        @Composable
        override fun Preview(path: String, preview: UiComposePreview, text: String, dark: Boolean, onProblems: (List<PreviewIssue>) -> Unit, onBusy: (Boolean) -> Unit, modifier: Modifier) = Unit

        @Composable
        override fun LessonPreview(code: String, dark: Boolean, onProblems: (List<PreviewIssue>) -> Unit, onBusy: (Boolean) -> Unit, modifier: Modifier) {
            val whole = "TARGET" in code
            val accent = Color(0xFF3F51B5)
            Column(modifier.background(Color.White).padding(24.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (whole) Box(Modifier.size(56.dp).clip(CircleShape).background(accent))
                    Column(Modifier.padding(start = if (whole) 16.dp else 0.dp)) {
                        Text("Ada Lovelace", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color(0xFF1B1B1F))
                        Text("Mathematician", fontSize = 14.sp, color = Color(0xFF5F5F66))
                    }
                }
                Box(Modifier.padding(top = 20.dp).fillMaxWidth().height(96.dp).clip(RoundedCornerShape(16.dp)).background(Color(0xFFE8EAF6)))
                if (whole) {
                    Button(onClick = {}, colors = ButtonDefaults.buttonColors(containerColor = accent), modifier = Modifier.padding(top = 20.dp).fillMaxWidth()) { Text("Follow") }
                }
            }
        }
    }

    private inner class Server : MatchService {
        var waiting = false
        var finished = false
        var lost = false
        private val started = System.currentTimeMillis() - 95_000
        private fun round(mine: Int) = UiMatchState(
            phase = if (finished) UiMatchPhase.FINISHED else UiMatchPhase.RUNNING,
            matchId = "m1", serverNowMs = System.currentTimeMillis(), startsAtMs = started, endsAtMs = started + 240_000,
            target = UiMatchTarget("profile-card", "Profile card", 2, reference, scaffold, widthDp = 360, heightDp = 320),
            you = UiMatchSide(handle = "you", percent = if (finished && lost) 71 else mine, rating = if (lost) 1092 else 1089, ratingAfter = if (finished) (if (lost) 1081 else 1101) else null),
            opponent = UiMatchSide(
                handle = "mira", displayName = "Mira", percent = if (finished) (if (lost) 96 else 71) else 48, rating = 1100, ratingAfter = if (finished) (if (lost) 1111 else 1088) else null,
                source = if (finished) "@Composable\nfun Attempt() {\n    Column(Modifier.padding(24.dp)) {\n        Row { Avatar(); Name() }\n        Card()\n    }\n}" else null,
            ),
            outcome = if (!finished) null else if (lost) UiMatchOutcome.OPPONENT else UiMatchOutcome.YOU,
        )
        override fun matchesAvailable() = true
        override suspend fun warmUp() = true
        override suspend fun standing(league: UiMatchLeague) = UiMatchStanding(league, rating = 1024, played = 7, won = 4, targets = 5)
        override suspend fun join(league: UiMatchLeague, ghost: Boolean) =
            if (waiting) UiMatchState(phase = UiMatchPhase.WAITING, serverNowMs = System.currentTimeMillis()) else round(0).copy(league = this.league)
        override suspend fun poll(matchId: String, percent: Int?, source: String?) = round(if (finished) 96 else percent ?: 0).copy(league = league)
        var league = UiMatchLeague.CLASSIC
        override suspend fun invite(league: UiMatchLeague) = UiMatchState(phase = UiMatchPhase.WAITING, serverNowMs = System.currentTimeMillis(), inviteCode = "KP7W3M")
    }

    private fun shoot(
        name: String, server: Server, prepare: (PreviewMatchState) -> Unit,
        /** Frames to let run once the stage is reached, 40 ms each: how far into its animation the picture is taken. */
        settle: Int = 8,
        height: Int = 1784,
        until: (PreviewMatchState) -> Boolean,
    ): PreviewMatchState {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val state = PreviewMatchState(server, scope, now = System::currentTimeMillis, pollEveryMs = 250)
        val backend = object : StubBackend() { override val matches: MatchService = server }
        val scene = ImageComposeScene(width = 824, height = height, density = Density(2f)) {
            CodeAssistTheme(dark = true) {
                PreviewMatchContent(state, backend, Host(), signedIn = true, onSignIn = {}, onExit = {})
            }
        }
        try {
            state.open()
            var nanos = 0L
            fun frames(n: Int) = repeat(n) { scene.render(nanos); nanos += 40_000_000; Thread.sleep(40) }
            frames(10)
            prepare(state)
            // Long enough for both panes to be read back and scored, then until the stage being pictured.
            var waited = 0
            do { frames(10); waited++ } while (!until(state) && waited < 40)
            frames(settle)
            val png = scene.render(nanos).encodeToData(EncodedImageFormat.PNG)!!.bytes
            File(OUT_DIR).mkdirs()
            File(OUT_DIR, "$name.png").writeBytes(png)
            assertTrue(until(state), "$name never reached its stage (stage=${state.stage}, percent=${state.percent}, error=${state.error})")
            return state
        } finally {
            scene.close()
            scope.cancel()
        }
    }

    @Test
    fun renderEachStage() {
        shoot("match-1-lobby", Server(), prepare = {}) { it.stage == MatchStage.LOBBY }
        shoot("match-2-searching", Server().apply { waiting = true }, prepare = { it.search { "" } }) { it.stage == MatchStage.SEARCHING }
        val running = shoot("match-3-round", Server(), prepare = { it.search { "" } }) { it.stage == MatchStage.RUNNING && it.percent > 0 }
        // The stand-in attempt lacks the avatar and the button: scored for real, it must land mid-way.
        assertTrue(running.percent in 30..90, "the half-built attempt scored ${running.percent}")
        val server = Server()
        // Mid-reveal, with the confetti in the air, and again once everything has landed.
        shoot("match-4-result-reveal", Server().also { it.finished = true }, prepare = { it.search { "" } }, settle = 22) { it.stage == MatchStage.FINISHED }
        val done = shoot("match-5-result", server, prepare = { it.search { "" }; server.finished = true }, settle = 110) { it.stage == MatchStage.FINISHED }
        // The other way round: a loss, which has no confetti and its own words.
        shoot("match-6-result-lost", Server().also { it.finished = true; it.lost = true }, prepare = { it.search { "" } }, settle = 110) { it.stage == MatchStage.FINISHED }
        assertEquals(UiMatchOutcome.YOU, done.match.outcome)
        // Tall enough to show the whole lobby, with the friend card at its foot.
        shoot("match-7-lobby-friend", Server(), prepare = {}, height = 2500) { it.stage == MatchStage.LOBBY }
        val hosting = shoot("match-8-invite", Server(), prepare = { it.host { "" } }) { it.stage == MatchStage.SEARCHING && it.inviteCode != null }
        assertEquals("KP7W3M", hosting.inviteCode)
    }

    private companion object {
        const val OUT_DIR = "build/snapshots/preview-match"
    }
}
