package dev.ide.ui.backend

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The AI coding agent: a streamed chat transcript over a tool-using agent (see docs/agentic-coding.md). The
 * UI observes [chatState] and [permissionRequest], sends user turns, and answers write-permission prompts.
 * A backend that wires no agent inherits [Unsupported].
 */
interface AgentService {
    /** The live chat transcript (messages, streaming reasoning, per-tool-call status). */
    val chatState: StateFlow<UiAgentChatState>

    /** A pending write-permission prompt in ASK_EACH mode, or null. */
    val permissionRequest: StateFlow<UiAgentPermissionRequest?>

    /** Multiple-choice questions the agent is waiting on (its `ask_user` tool), or null. */
    val questionRequest: StateFlow<UiAgentQuestionRequest?> get() = QUESTION_NONE

    /**
     * Answer the pending [questionRequest]: per question, the chosen option labels plus any text typed for "Other".
     * Null dismisses the questions; the agent is told and carries on with defaults.
     */
    fun answerQuestion(id: Int, answers: List<List<String>>?) {}

    /** Providers, the current selection/model, whether a key is configured, and the permission mode. */
    fun config(): UiAgentConfig

    /** Models available from the current provider (fetched via [refreshModels]); falls back to the provider's
     *  known models until a live list arrives. */
    val models: StateFlow<List<UiAgentModel>>

    /** Fetch the current provider's model list with the configured key. */
    fun refreshModels()

    /** Set the active model (persisted). */
    fun setModel(model: String)

    /** Set how hard the current model thinks, one of [UiAgentConfig.effortLevels]; blank leaves it to the provider. */
    fun setReasoningEffort(level: String) {}

    /** Replace the models to move on to, in order, when the chosen one cannot answer (a limit, an outage). */
    fun setFallbacks(fallbacks: List<UiAgentFallback>) {}

    /** The models [providerId] offers this account, for picking a fallback. */
    suspend fun modelsOf(providerId: String): List<UiAgentModel> = emptyList()

    /** The current provider's starred models, pinned to the top of the model picker. */
    fun favoriteModels(): Set<String> = emptySet()

    /** Star or unstar [model] for the current provider (persisted). */
    fun setModelFavorite(model: String, favorite: Boolean) {}

    /** The current provider's most recently chosen models, newest first (recorded by [setModel]). */
    fun recentModels(): List<String> = emptyList()

    /** Choose the active provider (a built-in id, or "gateway" for the custom OpenAI-compatible entry). */
    fun selectProvider(id: String)

    /** Store the API key for [providerId] (a built-in id or "gateway"). Blank clears it. */
    fun setProviderKey(providerId: String, key: String)

    /** Store [providerId]'s backup keys, in the order they are tried after the main key. Blank entries are dropped. */
    fun setProviderBackupKeys(providerId: String, keys: List<String>) {}

    /** Configure the custom OpenAI-compatible gateway (base URL + model name, and an optional extra CA
     *  certificate PEM to trust for an endpoint behind a private/regional CA — blank = system trust only). */
    fun setGateway(baseUrl: String, model: String, caCert: String)

    /**
     * The models the custom gateway reports serving, read with its saved base URL, key and certificate. Null
     * when the list could not be read: no base URL yet, the endpoint is unreachable, or it has no model list.
     */
    suspend fun fetchGatewayModels(): List<UiAgentModel>? = null

    /** Whether this backend can run "Sign in with OpenRouter" (a browser sign-in that returns a key). */
    fun openRouterSignInSupported(): Boolean = false

    /** Where the current OpenRouter sign-in stands. */
    val openRouterSignIn: StateFlow<UiOpenRouterSignIn> get() = OPEN_ROUTER_SIGN_IN_IDLE

    /**
     * Start an OpenRouter sign-in and return the URL to open in the browser, or null when it could not start (the
     * reason is in [openRouterSignIn]). On success the key is saved, OpenRouter is selected, and an account with
     * no credits is moved onto a free model.
     */
    fun beginOpenRouterSignIn(): String? = null

    /** Abandon a pending OpenRouter sign-in. */
    fun cancelOpenRouterSignIn() {}

    // --- Connections: MCP servers and skills the agent can use ---

    /** The configured MCP servers (app-wide and this project's) with their live state, and the installed skills. */
    val connections: StateFlow<UiAgentConnections> get() = CONNECTIONS_NONE

    /** Re-read the config files and skill folders (after the user edited them outside the app). */
    fun refreshConnections() {}

    /**
     * Add or change an MCP server in [scope]'s config ([previousName] is its old name when it was renamed).
     * Returns why it could not be saved, or null.
     */
    fun saveMcpServer(config: UiMcpServerConfig, scope: UiMcpScope, previousName: String? = null): String? =
        "MCP servers are not available in this build."

    fun removeMcpServer(name: String, scope: UiMcpScope) {}

    fun setMcpServerEnabled(name: String, scope: UiMcpScope, enabled: Boolean) {}

    /** Approve a server that came from the project's own config file; until then it is not started. */
    fun trustMcpServer(name: String) {}

    fun reconnectMcpServer(name: String) {}

    /**
     * Start a browser sign-in for [name] and return the URL to open, or null when it could not start (the server's
     * row then carries the reason). The server reconnects by itself when the sign-in completes.
     */
    suspend fun beginMcpSignIn(name: String): String? = null

    fun cancelMcpSignIn() {}

    /** Forget [name]'s stored sign-in. */
    fun signOutMcpServer(name: String) {}

    /** Turn an installed skill off (or back on) for the agent. */
    fun setSkillEnabled(name: String, enabled: Boolean) {}

    /**
     * Create a new skill folder with a starter SKILL.md in [scope] and return the file's path (to open in the
     * editor), or null when it could not be created.
     */
    fun createSkill(name: String, scope: UiMcpScope): String? = null

    /** The selected provider's usage against its limits, or null before the first read (see [refreshUsageLimits]). */
    val usageLimits: StateFlow<UiAgentUsageLimits?> get() = USAGE_LIMITS_NONE

    /** Re-read [usageLimits] from the provider. Also done by the backend after every turn. */
    fun refreshUsageLimits() {}

    /** The CodeAssist Free AI wallet: whether the tier exists in this build, the sign-in, and the points. */
    val freeAi: StateFlow<UiFreeAiState> get() = FREE_AI_NONE

    /** Re-read [freeAi] from the server. Also done by the backend after every free-tier turn. */
    fun refreshFreeAi() {}

    /** Read the usage summary into [UiFreeAiState.usage], for the Usage sheet. */
    fun refreshFreeAiUsage() {}

    /** Send a user message; streams the agent's response into [chatState]. Queued
     *  [UiAgentChatState.pendingAttachments] go with it. */
    fun send(text: String)

    /** Queue an attachment for the next message. */
    fun attach(attachment: UiAgentAttachment) {}

    /** Drop the queued attachment at [index]. */
    fun detach(index: Int) {}

    /** Project files matching [query], for `@` mentions in the composer. */
    suspend fun mentionCandidates(query: String): List<UiAgentMention> = emptyList()

    /** The slash commands the composer offers. */
    fun commands(): List<UiAgentCommand> = emptyList()

    /** Run slash command [name] (without the `/`) with its [args]; false when it is not a command. */
    fun runCommand(name: String, args: String = ""): Boolean = false

    /** Saved conversations for this project, newest first. */
    fun sessions(): List<UiAgentSessionSummary> = emptyList()

    /** Reopen a saved conversation, transcript and model context both. */
    fun resumeSession(id: String) {}

    /** Delete a saved conversation. */
    fun deleteSession(id: String) {}

    /**
     * Start a conversation that creates a NEW app. Until the agent creates the project it has only the tools to
     * choose a template and create it (whatever project is open in the background is left alone); from then on the
     * same conversation goes on in the new project with every tool.
     */
    fun startNewApp() {}

    /** Saved conversations across every project, newest first (for the AI home tab). */
    fun recentChats(): List<UiAgentRecentChat> = emptyList()

    /** Revert the files the agent changed while answering user message [messageId], and every later message. */
    fun undoTurn(messageId: Long) {}

    /** Switch to [model] and re-run the last failed turn (the one-tap fix for a model the account can't use). */
    fun switchModelAndRetry(model: String) {
        setModel(model)
        retry()
    }

    /** Re-run the last turn after a failure (rate limit, network). No-op if there's nothing to retry. */
    fun retry()

    /** Cancel the in-flight response. */
    fun stop()

    /** Clear the transcript and start a fresh conversation. */
    fun newSession()

    /** Set the write-permission mode (persisted). */
    fun setPermissionMode(mode: UiAgentPermissionMode)

    /** Answer a pending [permissionRequest]. */
    fun answerPermission(id: Int, decision: UiAgentPermissionDecision)

    /** Whether the backend hosts the local FTP asset server (the AI settings toggle + `ftp_server` tool). */
    fun ftpServerSupported(): Boolean = false

    /** Whether the local FTP asset server is currently running. */
    fun ftpServerEnabled(): Boolean = false

    /** Start or stop the local FTP asset server (persisted under `settings.ai.ftpServer`). */
    fun setFtpServerEnabled(enabled: Boolean) {}

    /**
     * The MCP server CodeAssist itself hosts, which gives another AI app (Claude Code, Claude Desktop) the agent's
     * tools over the open project. Off until the user turns it on: whoever reaches the port can edit the project.
     */
    val mcpHost: StateFlow<UiMcpHost> get() = MCP_HOST_NONE

    /** Start or stop the hosted MCP server now, and remember the choice (`settings.ai.mcpServer`). */
    fun setMcpHostEnabled(enabled: Boolean) {}

    /**
     * The hosted relay: a public address for [mcpHost]'s tools, so Claude on the web and on a phone (whose
     * connectors call from Anthropic's servers, and so cannot reach a device's loopback) can work on the open
     * project too. Needs a signed-in CodeAssist account.
     */
    val mcpRelay: StateFlow<UiMcpRelay> get() = MCP_RELAY_NONE

    /** Connect to or leave the relay now, and remember the choice. */
    fun setMcpRelayEnabled(enabled: Boolean) {}

    /** Replace the link with a new one. The old address stops working at once, wherever it was pasted. */
    fun resetMcpRelayLink() {}

    companion object {
        /**
         * The screen the agent UI contributes for connecting Claude to the IDE ([mcpHost] and [mcpRelay]), so
         * the shell's entry points (the editor menu, Settings, Home) and the plugin agree on the route.
         */
        const val SCREEN_USE_WITH_CLAUDE: String = "agent.claude"

        /** The agent UI's provider and key manager, reached from Settings (AI) and the chat. */
        const val SCREEN_PROVIDERS: String = "agent.providers"
    }

    /** A no-op agent for backends that wire none. */
    object Unsupported : AgentService {
        override val chatState: StateFlow<UiAgentChatState> =
            kotlinx.coroutines.flow.MutableStateFlow(UiAgentChatState())
        override val permissionRequest: StateFlow<UiAgentPermissionRequest?> =
            kotlinx.coroutines.flow.MutableStateFlow(null)
        override fun config(): UiAgentConfig = UiAgentConfig()
        override val models: StateFlow<List<UiAgentModel>> = kotlinx.coroutines.flow.MutableStateFlow(emptyList())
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

/** The state of "Sign in with OpenRouter" (see [AgentService.beginOpenRouterSignIn]). */
sealed interface UiOpenRouterSignIn {
    data object Idle : UiOpenRouterSignIn

    /** The browser is open; waiting for OpenRouter to send the user back. */
    data object Waiting : UiOpenRouterSignIn

    /** The key is saved. [freeModel] is the free model the account was moved onto, or null if it kept its own. */
    data class Connected(val freeModel: String?) : UiOpenRouterSignIn

    data class Failed(val message: String) : UiOpenRouterSignIn
}

private val OPEN_ROUTER_SIGN_IN_IDLE: StateFlow<UiOpenRouterSignIn> = MutableStateFlow(UiOpenRouterSignIn.Idle)

private val CONNECTIONS_NONE: StateFlow<UiAgentConnections> = MutableStateFlow(UiAgentConnections())

/** Where an MCP server or skill is configured: for every project, or for this one only. */
enum class UiMcpScope { APP, PROJECT }

enum class UiMcpTransport { HTTP, SSE, STDIO }

enum class UiMcpStatus {
    DISABLED,
    CONNECTING,
    CONNECTED,

    /** It wants a sign-in (or a token in its headers). */
    NEEDS_AUTH,
    FAILED,

    /** A local (command) server on a platform that cannot run one. */
    UNSUPPORTED,

    /** From the project's config file and not yet approved by the user, so not started. */
    UNTRUSTED,
}

/** A server as the user configures it; mirrors one entry of a `.mcp.json` `mcpServers` object. */
data class UiMcpServerConfig(
    val name: String,
    val transport: UiMcpTransport,
    val url: String = "",
    val headers: Map<String, String> = emptyMap(),
    val command: String = "",
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
)

data class UiMcpServer(
    val config: UiMcpServerConfig,
    val scope: UiMcpScope,
    val enabled: Boolean,
    val status: UiMcpStatus,
    val error: String? = null,
    /** The tools it offers (its own names), while connected. */
    val tools: List<String> = emptyList(),
    val signedIn: Boolean = false,
    /** A browser sign-in for it is waiting for the redirect. */
    val signInPending: Boolean = false,
    /** A project server with the same name hides an app-wide one; the hidden one is listed with this set. */
    val shadowed: Boolean = false,
)

data class UiAgentSkill(
    val name: String,
    val description: String,
    val scope: UiMcpScope,
    /** The skill's SKILL.md. */
    val path: String,
    val enabled: Boolean,
)

/**
 * The MCP server this app hosts for other AI apps (see [AgentService.mcpHost]). [url] is where a client on the
 * same machine reaches it; on a phone that is the phone's own loopback, reached from a computer by forwarding
 * [port] over adb. [error] says why turning it on did not start it (the port is usually taken).
 */
data class UiMcpHost(
    val supported: Boolean = false,
    val running: Boolean = false,
    val port: Int = 0,
    val url: String = "",
    val error: String? = null,
)

private val MCP_HOST_NONE: StateFlow<UiMcpHost> = MutableStateFlow(UiMcpHost())

/** Where the relay's connection stands. [REPLACED]: this account opened the same link in another CodeAssist. */
/** Appended to, never reordered: the remote backend sends it by ordinal. UNAVAILABLE: the relay server refused. */
enum class UiMcpRelayStatus { OFF, CONNECTING, CONNECTED, OFFLINE, SIGNED_OUT, IN_USE, REPLACED, UNAVAILABLE }

/**
 * The hosted relay (see [AgentService.mcpRelay]). [url] is the address to add to Claude as a custom connector
 * with no sign-in; it is a secret, since holding it is all it takes to use the link. Empty until turned on.
 */
data class UiMcpRelay(
    /** This build knows a relay to connect to. */
    val supported: Boolean = false,
    val signedIn: Boolean = false,
    val enabled: Boolean = false,
    val status: UiMcpRelayStatus = UiMcpRelayStatus.OFF,
    val url: String = "",
    /** Requests from Claude being answered right now: above zero, Claude is working on the project. */
    val inFlight: Int = 0,
)

private val MCP_RELAY_NONE: StateFlow<UiMcpRelay> = MutableStateFlow(UiMcpRelay())

data class UiAgentConnections(
    /** Whether this build can connect to MCP servers at all. */
    val mcpSupported: Boolean = false,
    /** Whether local (command) servers can run here: desktop only. */
    val stdioSupported: Boolean = false,
    val servers: List<UiMcpServer> = emptyList(),
    val skills: List<UiAgentSkill> = emptyList(),
    /** The folders skills are read from, to show the user where to put them. */
    val appSkillsDir: String? = null,
    val projectSkillsDir: String? = null,
    /** The config files servers are kept in. */
    val appConfigFile: String? = null,
    val projectConfigFile: String? = null,
    /** A project is open, so per-project servers and skills can be added. */
    val projectOpen: Boolean = false,
)

/**
 * The selected provider's usage against its limits, like Claude's usage meters. [reported] is false for a
 * provider that gives apps no way to read them (only OpenRouter does today), in which case [meters] is empty.
 */
data class UiAgentUsageLimits(
    val providerName: String,
    val reported: Boolean,
    val meters: List<UiUsageMeter> = emptyList(),
    val spentTodayUsd: Double? = null,
    val spentMonthUsd: Double? = null,
    /** Whether the selected model is a free one, so the free-request meter is the one that matters now. */
    val usingFreeModel: Boolean = false,
    /** Why the last read failed, or null. [meters] then hold the previous read, if any. */
    val error: String? = null,
)

/** One bar: [used] of [limit] (requests, or US dollars for [UiUsageMeterKind.SPEND]), resetting at [resetsAtMs]. */
data class UiUsageMeter(val kind: UiUsageMeterKind, val used: Double, val limit: Double, val resetsAtMs: Long?) {
    val fraction: Float get() = if (limit <= 0) 1f else (used / limit).toFloat().coerceIn(0f, 1f)
    val remaining: Double get() = (limit - used).coerceAtLeast(0.0)
}

enum class UiUsageMeterKind {
    /** Requests to free models today. */
    FREE_REQUESTS,

    /** Dollars spent against a spending cap. */
    SPEND,
}

private val USAGE_LIMITS_NONE: StateFlow<UiAgentUsageLimits?> = MutableStateFlow(null)

private val QUESTION_NONE: StateFlow<UiAgentQuestionRequest?> = MutableStateFlow(null)

/** Questions the agent asked together and is waiting on; answered with [AgentService.answerQuestion]. */
data class UiAgentQuestionRequest(val id: Int, val questions: List<UiAgentQuestion>)

data class UiAgentQuestion(
    val question: String,
    /** A very short label for the question, drawn as a chip. */
    val header: String,
    val options: List<UiAgentQuestionOption>,
    val multiSelect: Boolean,
)

data class UiAgentQuestionOption(val label: String, val description: String = "")

/**
 * The CodeAssist Free AI wallet as the chat shows it. One point is $0.001 of model usage. Points are spent from
 * today's free allowance first ([freePoints], resets at midnight UTC), then from [earnedPoints] (sign-up bonus
 * and watched ads, kept).
 */
data class UiFreeAiState(
    /** Whether this build can use the free tier at all (a Supabase config and sign-in exist). */
    val available: Boolean = false,
    val signedIn: Boolean = false,
    /** True while a read is in flight and nothing has been read yet. */
    val loading: Boolean = false,
    /** The account id; a rewarded ad carries it so the server can credit the right wallet. */
    val userId: String? = null,
    /** False when the tier is switched off or this month's budget is spent. */
    val enabled: Boolean = true,
    val points: Int = 0,
    val freePoints: Int = 0,
    val earnedPoints: Int = 0,
    val dailyFreePoints: Int = 0,
    val adPoints: Int = 0,
    val adsLeftToday: Int = 0,
    val adDailyCap: Int = 0,
    /** The last read's failure, for display; null when the last read worked. */
    val error: String? = null,
    /** What each model costs, for the model picker. Empty until the first wallet read. */
    val models: List<UiFreeAiModel> = emptyList(),
    /** The usage summary for the Usage sheet; null until [AgentService.refreshFreeAiUsage] has read it. */
    val usage: UiFreeAiUsage? = null,
)

/** The signed-in user's CodeAssist Free AI usage. Points are to one decimal. */
data class UiFreeAiUsage(
    val points: Double,
    val freePointsLeft: Double,
    val dailyFreePoints: Int,
    val dailyCapPoints: Int,
    val resetsAtMs: Long,
    val adPoints: Int,
    val adsToday: Int,
    val adDailyCap: Int,
    val spentToday: Double,
    val stepsToday: Int,
    val spentWeek: Double,
    val stepsWeek: Int,
    /** Last 7 days, most expensive model first: model id, points, steps. */
    val byModelWeek: List<Triple<String, Double, Int>> = emptyList(),
    val recent: List<UiFreeAiStep> = emptyList(),
)

/** One request to the model and what it cost. */
data class UiFreeAiStep(
    val atMs: Long,
    val model: String,
    val points: Double,
    val input: Int,
    val output: Int,
    val cacheRead: Int,
    val cacheWrite: Int,
    val webSearches: Int,
)

/** One CodeAssist Free AI model's price. [pointsPerStep] is per request to the model; a reply may take several. */
data class UiFreeAiModel(
    val id: String,
    val pointsPerStep: Double,
    /** The balance a request on this model needs before it may start. */
    val minPoints: Int,
    /** False when the budget guard has switched the model off for the rest of the month. */
    val available: Boolean,
)

private val FREE_AI_NONE: StateFlow<UiFreeAiState> = MutableStateFlow(UiFreeAiState())
