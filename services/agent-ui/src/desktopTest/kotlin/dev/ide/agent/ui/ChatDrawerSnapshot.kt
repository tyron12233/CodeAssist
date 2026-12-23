package dev.ide.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import dev.ide.ui.StubBackend
import dev.ide.ui.backend.AgentService
import dev.ide.ui.backend.UiAgentChatState
import dev.ide.ui.backend.UiAgentConfig
import dev.ide.ui.backend.UiAgentMessage
import dev.ide.ui.backend.UiAgentModel
import dev.ide.ui.backend.UiAgentPermissionDecision
import dev.ide.ui.backend.UiAgentPermissionMode
import dev.ide.ui.backend.UiAgentPermissionRequest
import dev.ide.ui.backend.UiAgentProvider
import dev.ide.ui.backend.UiAgentRole
import dev.ide.ui.backend.UiAgentSegment
import dev.ide.ui.backend.UiAgentToolCall
import dev.ide.ui.backend.UiAgentToolStatus
import dev.ide.ui.backend.UiAgentUsage
import dev.ide.ui.theme.CodeAssistTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.onGloballyPositioned

/**
 * Off-screen PNGs of the chat drawer in both themes, so the Material 3 / Material You restyle can be
 * eyeballed without a device: tonal containers, the content-colour pairing on the user bubble, the error
 * container, and the filled send button. Not an assertion — it writes files for a human to look at.
 */
class ChatDrawerSnapshot {

    private fun transcript(): List<UiAgentMessage> = listOf(
        UiAgentMessage(1, UiAgentRole.USER, text = "Why is the preview blank for JetsnackTheme?"),
        UiAgentMessage(
            2, UiAgentRole.ASSISTANT,
            thinking = "Checking how the theme's CompositionLocals are declared.",
            toolCalls = listOf(
                UiAgentToolCall("a", "read Theme.kt", UiAgentToolStatus.OK, "48 lines"),
                UiAgentToolCall("b", "diagnostics Theme.kt", UiAgentToolStatus.OK, "No diagnostics."),
                UiAgentToolCall("c", "run_program :app", UiAgentToolStatus.RUNNING, "compiling"),
            ),
            text = "`staticCompositionLocalOf` in a top-level `val` gets a **fresh identity** per preview " +
                "process, so the theme reads its default rather than the value you provide.\n\n" +
                "- move the local into the theme object\n- or provide it at the preview root",
            usage = UiAgentUsage(input = 1240, output = 380, cacheRead = 18400),
        ),
        UiAgentMessage(3, UiAgentRole.USER, text = "Apply the first fix."),
        UiAgentMessage(
            4, UiAgentRole.ASSISTANT,
            text = "Rate limit reached. Try again in 12s.", isError = true, canRetry = true,
        ),
    )

    private val change = dev.ide.ui.backend.UiAgentFileChange(
        "app/src/main/java/com/example/Theme.kt",
        "object Theme {\n    val colors = lightColors()\n    val shapes = Shapes()\n}\n",
        "object Theme {\n    val colors = lightColors()\n    val LocalColors = staticCompositionLocalOf { colors }\n    val shapes = Shapes()\n}\n",
    )

    /** The newer surfaces: attachments, undo, a diff, a rate-limit countdown, a model suggestion, the plan. */
    private fun featureState(): UiAgentChatState = UiAgentChatState(
        messages = listOf(
            UiAgentMessage(
                1, UiAgentRole.USER, text = "Why does @Theme.kt break the preview?",
                attachments = listOf(
                    dev.ide.ui.backend.UiAgentAttachment(dev.ide.ui.backend.UiAgentAttachmentKind.SELECTION, "Theme.kt:12-30"),
                    dev.ide.ui.backend.UiAgentAttachment(dev.ide.ui.backend.UiAgentAttachmentKind.IMAGE, "screenshot.png"),
                ),
                canUndo = true,
            ),
            UiAgentMessage(
                2, UiAgentRole.ASSISTANT,
                toolCalls = listOf(UiAgentToolCall("e", "edit Theme.kt", UiAgentToolStatus.OK, "Edited Theme.kt", listOf(change))),
                text = "Moved the local into the theme object.",
            ),
            UiAgentMessage(3, UiAgentRole.USER, text = "Now run it."),
            UiAgentMessage(
                6, UiAgentRole.ASSISTANT,
                modelSwitch = dev.ide.ui.backend.UiAgentModelSwitch("Claude Opus 5 (Anthropic)", "Gemini 3.8 Flash (Google)", "RATE_LIMIT"),
            ),
            UiAgentMessage(
                4, UiAgentRole.ASSISTANT, streaming = true,
                waitUntilMs = System.currentTimeMillis() + 42_000,
                waitReason = "Rate limited: 'gemini-3.8-flash' allows 10 requests per minute on this plan. Retrying when the limit resets (try 1 of 3).",
            ),
            UiAgentMessage(
                5, UiAgentRole.ASSISTANT, isError = true, canRetry = true, suggestedModel = "gemini-3.8-flash",
                text = "'gemini-2.5-pro' has no quota on your plan (its limit is 0), so every request to it is refused.",
            ),
        ),
        todos = listOf(
            dev.ide.ui.backend.UiAgentTodo("Find where the theme local is declared", dev.ide.ui.backend.UiAgentTodoStatus.DONE),
            dev.ide.ui.backend.UiAgentTodo("Move it into the theme object", dev.ide.ui.backend.UiAgentTodoStatus.IN_PROGRESS),
            dev.ide.ui.backend.UiAgentTodo("Run the preview again", dev.ide.ui.backend.UiAgentTodoStatus.PENDING),
        ),
        pendingAttachments = listOf(
            dev.ide.ui.backend.UiAgentAttachment(dev.ide.ui.backend.UiAgentAttachmentKind.FILE, "MainActivity.kt"),
        ),
    )

    /**
     * A tool-heavy turn recorded step by step: prose, a batch of reads, more prose, an edit, the answer. With
     * [live] the turn is still running, its newest batch open with a call in flight.
     */
    private fun stepsState(live: Boolean): UiAgentChatState {
        val reads = listOf(
            UiAgentToolCall("r1", "read Theme.kt", UiAgentToolStatus.OK, "48 lines"),
            UiAgentToolCall("r2", "search staticCompositionLocalOf", UiAgentToolStatus.OK, "3 matches in 2 files"),
            UiAgentToolCall("r3", "diagnostics Theme.kt", UiAgentToolStatus.OK, "No diagnostics."),
        )
        val edits = listOf(
            UiAgentToolCall("e1", "edit Theme.kt", UiAgentToolStatus.OK, "Edited Theme.kt", listOf(change)),
            UiAgentToolCall(
                "e2", "run_program :app",
                if (live) UiAgentToolStatus.RUNNING else UiAgentToolStatus.OK,
                if (live) "compiling" else "Preview rendered",
            ),
        )
        val answer = "`staticCompositionLocalOf` in a top-level `val` gets a **fresh identity** per preview " +
            "process, so the theme read its default. The local now lives in the theme object."
        val segments = buildList {
            add(UiAgentSegment.Thinking("The preview reads the theme through a CompositionLocal; check where it is declared."))
            add(UiAgentSegment.Text("Let me look at how the theme is declared first."))
            add(UiAgentSegment.Tools(reads.map { it.id }))
            add(UiAgentSegment.Text("The local is a top-level `val`, so I'll move it into the theme object and re-run."))
            add(UiAgentSegment.Tools(edits.map { it.id }))
            if (!live) add(UiAgentSegment.Text(answer))
        }
        return UiAgentChatState(
            messages = listOf(
                UiAgentMessage(1, UiAgentRole.USER, text = "Why is the preview blank for JetsnackTheme? Fix it."),
                UiAgentMessage(
                    2, UiAgentRole.ASSISTANT,
                    text = segments.filterIsInstance<UiAgentSegment.Text>().joinToString("\n\n") { it.text },
                    toolCalls = reads + edits,
                    segments = segments,
                    streaming = live,
                    usage = if (live) null else UiAgentUsage(input = 2100, output = 640, cacheRead = 31200),
                ),
            ),
            busy = live,
        )
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderStepsDark() {
        snapshot("chat-steps-dark.png", dark = true) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                ChatDrawer(backend(stepsState(live = false)), onClose = {})
            }
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderStepsLiveLight() {
        snapshot("chat-steps-live-light.png", dark = false) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                ChatDrawer(backend(stepsState(live = true)), onClose = {})
            }
        }
    }

    /**
     * Opening the model picker from a tool window's header leaves the header a strip and the conversation in place.
     * The picker's dialog is an in-layout overlay; composed beside the chip it landed in the host header's row,
     * stretched that row to the drawer's full height and left the conversation none (a phone report, in Arabic,
     * of the header floating mid-drawer over an empty panel).
     */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun openingTheModelPickerFromAHostHeaderKeepsTheLayout() {
        var headerPx = 0
        var bodyPx = 0
        // 312dp: the phone drawer's width on a 360dp screen.
        val scene = ImageComposeScene(width = 624, height = 1600, density = Density(2f)) {
            CodeAssistTheme(dark = true) {
                val slots = dev.ide.ui.components.rememberToolWindowHeaderSlots()
                androidx.compose.foundation.layout.Column(Modifier.fillMaxSize()) {
                    Box(Modifier.onGloballyPositioned { headerPx = it.size.height }) {
                        dev.ide.ui.components.ToolWindowHeader("AI", slots.of("ai"), onHide = {})
                    }
                    Box(Modifier.weight(1f).fillMaxSize().onGloballyPositioned { bodyPx = it.size.height }) {
                        androidx.compose.runtime.CompositionLocalProvider(dev.ide.ui.components.LocalToolWindowHeader provides slots.of("ai")) {
                            ChatDrawer(backend(UiAgentChatState(messages = emptyList(), busy = false)), onClose = {})
                        }
                    }
                }
            }
        }
        try {
            for (frame in 0..20) scene.render(frame * 16_666_667L)
            assertTrue(headerPx in 1..160, "header before opening: $headerPx px")
            // The model chip sits just after the title, at the start of the header.
            val chip = Offset(120f, headerPx / 2f)
            scene.sendPointerEvent(PointerEventType.Press, chip)
            scene.sendPointerEvent(PointerEventType.Release, chip)
            for (frame in 21..60) scene.render(frame * 16_666_667L)
            assertTrue(headerPx in 1..160, "the picker stretched the header to $headerPx px")
            assertTrue(bodyPx > 1200, "the conversation was squeezed to $bodyPx px")
        } finally {
            scene.close()
        }
    }

    private fun backend(
        state: UiAgentChatState = UiAgentChatState(messages = transcript(), busy = false),
        permission: UiAgentPermissionRequest? = null,
        usage: dev.ide.ui.backend.UiAgentUsageLimits? = null,
        openRouter: Boolean = false,
    ): StubBackend = object : StubBackend() {
        override val agent: AgentService = object : AgentService {
            override val usageLimits: StateFlow<dev.ide.ui.backend.UiAgentUsageLimits?> = MutableStateFlow(usage)
            override fun openRouterSignInSupported() = openRouter
            override val chatState: StateFlow<UiAgentChatState> = MutableStateFlow(state)
            override val permissionRequest: StateFlow<UiAgentPermissionRequest?> = MutableStateFlow(permission)
            override val models: StateFlow<List<UiAgentModel>> =
                MutableStateFlow(listOf(UiAgentModel("claude-opus-5", "Claude Opus 5")))

            override fun config(): UiAgentConfig = UiAgentConfig(
                providers = listOf(
                    UiAgentProvider(
                        "anthropic", "Anthropic (Claude)",
                        listOf(UiAgentModel("claude-opus-5", "Claude Opus 5")), "claude-opus-5", "sk-live",
                        backupKeys = listOf("sk-backup-1", "sk-backup-2"),
                    ),
                    UiAgentProvider("openrouter", "OpenRouter", emptyList(), "qwen/qwen3-coder:free", ""),
                ),
                selectedProvider = if (openRouter) "openrouter" else "anthropic",
                model = "claude-opus-5",
                configured = true,
                mode = UiAgentPermissionMode.AUTO_ACCEPT,
                effortLevels = listOf("low", "medium", "high", "xhigh", "max"),
                effort = "xhigh",
                fallbacks = listOf(
                    dev.ide.ui.backend.UiAgentFallback("anthropic", "claude-opus-5"),
                    dev.ide.ui.backend.UiAgentFallback("openrouter", "qwen/qwen3-coder:free"),
                ),
            )

            override fun refreshModels() {}
            override fun setModel(model: String) {}
            override fun selectProvider(id: String) {}
            override fun setProviderKey(providerId: String, key: String) {}
            override fun setGateway(baseUrl: String, model: String, caCert: String) {}
            override fun send(text: String) {}
            override fun retry() {}
            override fun stop() {}
            override fun newSession() {}
            override fun setPermissionMode(mode: UiAgentPermissionMode) {}
            override fun answerPermission(id: Int, decision: UiAgentPermissionDecision) {}
        }
    }

    @Composable
    private fun Chat() {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
            ChatDrawer(backend(), onClose = {})
        }
    }

    /** The key manager and the write-permission guard, both of which used to be translucent glass. */
    @Composable
    private fun Sheet() {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
            AgentProvidersSheet(backend()) {}
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderFeaturesDark() {
        snapshot("chat-features-dark.png", dark = true) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                ChatDrawer(backend(featureState()), onClose = {})
            }
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderFeaturesLight() {
        snapshot("chat-features-light.png", dark = false) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                ChatDrawer(backend(featureState()), onClose = {})
            }
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderPermissionWithDiffDark() {
        val request = UiAgentPermissionRequest(1, "edit_file", "edit Theme.kt", "app/src/main/java/com/example/Theme.kt", listOf(change))
        snapshot("permission-diff-dark.png", dark = true) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                AgentPermissionDialog(backend(permission = request))
            }
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderProvidersSheetDark() {
        snapshot("providers-dark.png", dark = true) { Sheet() }
    }

    /** A free OpenRouter account most of the way through its day, with a spending cap as well. */
    private val nearLimit = dev.ide.ui.backend.UiAgentUsageLimits(
        providerName = "OpenRouter",
        reported = true,
        meters = listOf(
            dev.ide.ui.backend.UiUsageMeter(dev.ide.ui.backend.UiUsageMeterKind.FREE_REQUESTS, 43.0, 50.0, System.currentTimeMillis() + 5 * 3_600_000L + 12 * 60_000L),
            dev.ide.ui.backend.UiUsageMeter(dev.ide.ui.backend.UiUsageMeterKind.SPEND, 1.2, 5.0, System.currentTimeMillis() + 9 * 86_400_000L),
        ),
        spentTodayUsd = 0.0,
        spentMonthUsd = 1.2,
        usingFreeModel = true,
    )

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderUsageSheetDark() {
        snapshot("usage-dark.png", dark = true) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) { AgentUsageSheet(backend(usage = nearLimit)) {} }
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderUsageSheetLight() {
        snapshot("usage-light.png", dark = false) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) { AgentUsageSheet(backend(usage = nearLimit)) {} }
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderUsageWarningLight() {
        snapshot("usage-warning-light.png", dark = false) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) { ChatDrawer(backend(usage = nearLimit), onClose = {}) }
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderOpenRouterSignInLight() {
        snapshot("openrouter-signin-light.png", dark = false) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) { AgentProvidersSheet(backend(openRouter = true)) {} }
        }
    }

    /** OpenRouter's list is hundreds long; this stands in for it. */
    private val openRouterModels: List<UiAgentModel> = buildList {
        val vendors = listOf("anthropic" to "Anthropic", "openai" to "OpenAI", "google" to "Google", "qwen" to "Qwen", "meta-llama" to "Meta", "deepseek" to "DeepSeek", "mistralai" to "Mistral")
        vendors.forEach { (id, name) ->
            (1..30).forEach { i -> add(UiAgentModel("$id/model-$i", "$name: Model $i")) }
            add(UiAgentModel("$id/coder:free", "$name: Coder (free)"))
        }
        add(UiAgentModel("anthropic/claude-sonnet-5", "Anthropic: Claude Sonnet 5"))
        add(UiAgentModel("qwen/qwen3-coder:free", "Qwen: Qwen3 Coder (free)"))
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderModelPickerLight() {
        snapshot("model-picker-light.png", dark = false) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                ModelPickerDialog(
                    models = openRouterModels,
                    current = "qwen/qwen3-coder:free",
                    favorites = setOf("anthropic/claude-sonnet-5"),
                    recents = listOf("qwen/qwen3-coder:free", "deepseek/model-3"),
                    onPick = {}, onToggleFavorite = { _, _ -> }, onDismiss = {},
                )
            }
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderModelPickerDark() {
        snapshot("model-picker-dark.png", dark = true) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                ModelPickerDialog(
                    models = openRouterModels,
                    current = "qwen/qwen3-coder:free",
                    favorites = setOf("anthropic/claude-sonnet-5"),
                    recents = listOf("qwen/qwen3-coder:free", "deepseek/model-3"),
                    onPick = {}, onToggleFavorite = { _, _ -> }, onDismiss = {},
                )
            }
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderChatDark() {
        snapshot("chat-m3-dark.png", dark = true)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderChatLight() {
        snapshot("chat-m3-light.png", dark = false)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun snapshot(name: String, dark: Boolean, content: @Composable () -> Unit = { Chat() }) {
        // A real phone viewport (411 x 890 dp), so what falls below the fold is what a user would see.
        val scene = ImageComposeScene(width = 822, height = 1780, density = Density(2f)) {
            CodeAssistTheme(dark = dark) { content() }
        }
        try {
            var img = scene.render()
            for (frame in 1..80) img = scene.render(frame * 16_666_667L)
            val png = img.encodeToData(EncodedImageFormat.PNG)!!.bytes
            File(OUT_DIR).mkdirs()
            File("$OUT_DIR/$name").writeBytes(png)
            println("wrote $OUT_DIR/$name")
        } finally {
            scene.close()
        }
    }

    private companion object {
        val OUT_DIR: String = System.getenv("SNAPSHOT_DIR") ?: "build/snapshots"
    }
}
