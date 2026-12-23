package dev.ide.core.services

import dev.ide.android.support.AndroidBuildSystem
import dev.ide.android.support.AndroidFacet
import dev.ide.android.support.AndroidVariants
import dev.ide.android.support.tools.AndroidAppLogRuntime
import dev.ide.android.support.tools.AndroidSdk
import dev.ide.android.support.tools.DebugKeystore
import dev.ide.android.support.tools.SigningConfig
import dev.ide.build.BUILD_PLUGIN_EP
import dev.ide.build.ANDROID_RUN_PARTICIPANT_EP
import dev.ide.build.BUILD_SYSTEM_EP
import dev.ide.build.BuildContext
import dev.ide.build.BuildControl
import dev.ide.build.BuildDiagnostic
import dev.ide.build.BuildEvent
import dev.ide.build.BuildGoal
import dev.ide.build.BuildLogEntry
import dev.ide.build.BuildLogLevel
import dev.ide.build.BuildRequest
import dev.ide.build.BuildSeverity
import dev.ide.build.BuildTopics
import dev.ide.build.CyclicTaskDependencyException
import dev.ide.build.KOTLIN_COMPILER_PLUGIN_EP
import dev.ide.lang.kotlin.compile.BUILTIN_KOTLIN_COMPILER_PLUGINS
import dev.ide.build.KotlinCompilerPlugin
import dev.ide.build.DebugRun
import dev.ide.build.RUN_TASK_PROVIDER_EP
import dev.ide.build.RunAction
import dev.ide.build.RunCapture
import dev.ide.build.RunEvent
import dev.ide.build.CLASS_TRANSFORM_EP
import dev.ide.build.ClassTransform
import dev.ide.build.SOURCE_GENERATOR_EP
import dev.ide.build.SourceGenerator
import dev.ide.build.TaskGraph
import dev.ide.build.VariantSelector
import dev.ide.build.engine.BuildCache
import dev.ide.build.engine.buildDir
import dev.ide.build.engine.DefaultBuildEnv
import dev.ide.build.engine.GuardCategory
import dev.ide.build.engine.Guards
import dev.ide.build.engine.PermissionBroker
import dev.ide.build.ProgramIo
import dev.ide.build.RunWindow
import dev.ide.build.engine.SimpleTaskContext
import dev.ide.build.engine.TaskExecutorImpl
import dev.ide.build.engine.TaskStatus
import dev.ide.build.engine.hasAndroidTestSources
import dev.ide.build.engine.hasTestSources
import dev.ide.build.engine.jarPath
import dev.ide.build.jvm.JavaBuildSystem
import dev.ide.build.jvm.test.TestProtocol
import dev.ide.build.jvm.test.TestSelector
import dev.ide.core.applog.AppLogEntry
import dev.ide.core.applog.AppLogLevel
import dev.ide.core.applog.AppLogSnapshot
import dev.ide.core.build.BuildFailureKind
import dev.ide.core.EngineContext
import dev.ide.core.perf.MEM_HEARTBEAT_EVERY_SAMPLES
import dev.ide.core.perf.MEM_SAMPLE_INTERVAL_MS
import dev.ide.core.perf.MemSample
import dev.ide.core.perf.PeakHeap
import dev.ide.core.sdk.BundledAndroidToolchain
import dev.ide.core.PermissionPolicy
import dev.ide.core.plugins.PluginProject
import dev.ide.lang.kotlin.compile.BundledKotlinStdlib
import dev.ide.lang.kotlin.compile.IncrementalKotlinCompiler
import dev.ide.model.ClasspathEntryKind
import dev.ide.model.ContentRole
import dev.ide.model.DependencyScope
import dev.ide.model.LibraryDependency
import dev.ide.model.LibraryKind
import dev.ide.model.LibraryRef
import dev.ide.model.Module
import dev.ide.model.event.ProjectModelListener
import dev.ide.model.event.ProjectModelTopics
import dev.ide.model.impl.rootPath
import dev.ide.model.module
import dev.ide.platform.Disposable
import dev.ide.platform.MessageBusConnection
import dev.ide.platform.log.Log
import dev.ide.ui.backend.AppLogLineUi
import dev.ide.ui.backend.AppLogUi
import dev.ide.ui.backend.BuildDiagnosticUi
import dev.ide.ui.backend.BuildLogLine
import dev.ide.ui.backend.BuildState
import dev.ide.ui.backend.BuildStepUi
import dev.ide.ui.backend.ConsoleChunk
import dev.ide.ui.backend.ConsoleChunkKind
import dev.ide.ui.backend.TestOutput
import dev.ide.ui.backend.RunConsoleUi
import dev.ide.ui.backend.RunGutter
import dev.ide.ui.backend.RunFrameUi
import dev.ide.ui.backend.RunPhase
import dev.ide.ui.backend.RunStatus
import dev.ide.ui.backend.RunTaskOption
import dev.ide.ui.backend.StepStatus
import dev.ide.ui.backend.UiLogLevel
import dev.ide.ui.backend.UiPermissionDecision
import dev.ide.ui.backend.UiPermissionRequest
import dev.ide.ui.backend.UiSeverity
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * WORKSPACE-scoped engine service: build + run orchestration — the native Java/Kotlin + Android build
 * systems, the live build/run state, the run-task list, interactive console I/O, and the run-sandbox
 * permission broker. Carved out of [dev.ide.core.IdeServices]; [dev.ide.core.build.InProcessBuildRunner] (the
 * in-process arm of [dev.ide.core.build.BuildRunner]) delegates here. Disposable: it cancels the current run's I/O
 * and clears the process-global sandbox broker on dispose. Build results land in the model + the build-state
 * flow, which the editor reads, so the rest of the engine stays decoupled. Reaches shared infrastructure
 * (model, compilers, classpath, ports) through [EngineContext].
 */
internal class BuildService(private val ctx: EngineContext) : Disposable, BuildControl {

    /** Phase-0 build heap-peak instrumentation; read by the analytics bridge to attach to build_result. */
    @Volatile
    internal var lastBuildPeak: MemSample? = null

    private val memLog = Log.logger("ide.mem")

    /** Background scope the build/run coroutine launches on; cancelled with the service (workspace close). */
    private val buildScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Plugin-facing build/run lifecycle events on the app bus (see BuildTopics). Guarded so a throwing
    // subscriber can never break a build/run; these fire on the build coroutine or the interpreter thread.
    private fun publishBuild(event: BuildEvent) = runCatching {
        ctx.platform.messageBus.syncPublisher(BuildTopics.BUILD).onBuildEvent(event)
    }

    private fun publishRun(event: RunEvent) =
        runCatching { ctx.platform.messageBus.syncPublisher(BuildTopics.RUN).onRunEvent(event) }

    // ---- build & run ----

    // Incremental state is per-output-dir, so the incremental wrapper stays workspace-scoped. The build's
    // `compileKotlin` task (lang-kotlin's KotlinCompileTask) drives this directly — Compose-plugin detection
    // and the boot classpath now live in that task, not in a port lambda here.
    private val incrementalKotlin = IncrementalKotlinCompiler(ctx.kotlinJvmCompiler)

    // Kotlin compiler plugins are contributed through the `platform.kotlinCompilerPlugin` EP and applied
    // per module by the build's compileKotlin tasks. Compose, serialization and Parcelize are contributed by the
    // kotlin-support built-in plugin, so switching that plugin off still turns them off. Only those BUNDLED ones
    // are applied: a contribution from any other plugin is ignored, since running a compiler plugin the app did
    // not ship means loading code it did not ship.
    private val kotlinCompilerPlugins: List<KotlinCompilerPlugin> =
        ctx.platform.extensions.extensions(KOTLIN_COMPILER_PLUGIN_EP).filter { it in BUILTIN_KOTLIN_COMPILER_PLUGINS }

    // Build-time source generators contributed through `platform.sourceGenerator` (a KSP runner, ViewBinding
    // emitter, …); the build runs them into a module's GENERATED root ahead of compilation. Empty until a
    // plugin contributes one, so the seam is wired but dormant today.
    private val sourceGenerators: List<SourceGenerator> =
        ctx.platform.extensions.extensions(SOURCE_GENERATOR_EP)

    // Bytecode rewrites contributed through `platform.classTransform`, applied to everything about to be
    // dexed. Empty until a plugin contributes one, so the seam is wired but dormant today.
    private val classTransforms: List<ClassTransform> =
        ctx.platform.extensions.extensions(CLASS_TRANSFORM_EP)

    // The native Java/Kotlin build system (`:jvm-build`): JavaPlugin wires each module's own compile task
    // (lang-jdt's JdtCompileTask, lang-kotlin's KotlinCompileTask), which drive ecj / K2 directly. The boot
    // classpath is resolved PER MODULE ([ctx.bootClasspathFor]: the core-Java platform for a console module,
    // the Android SDK for an android module, empty on desktop → host JRE) so a Java/Kotlin console app never
    // compiles against android.jar. Plus the incremental Kotlin compiler, compiler plugins, source generators.
    private val buildSystem = JavaBuildSystem(
        { ctx.bootClasspathFor(it) }, incrementalKotlin, kotlinCompilerPlugins, sourceGenerators,
        mainClassFor = { jarMainClass(it) },
    )

    /** The `Main-Class` for [module]'s packaged jar — the SAME entry point the Run action launches
     *  ([runnableMainFor]: the module-settings main-class override if set, else the first auto-detected main),
     *  so a built jar runs standalone exactly like Run does. Only a STATIC main can be a manifest `Main-Class`
     *  (an instance `main` needs the reflective launcher, so it's omitted). Null for a library / Android module
     *  → a plain library jar. Best-effort: a resolution failure just omits `Main-Class`. */
    private fun jarMainClass(module: Module): String? {
        if (!isConsoleRunModule(module)) return null
        return runCatching { runnableMainFor(module) }.getOrNull()
            ?.takeIf { !it.instance }?.mainClass
    }

    /**
     * The native Android build. On-device ([ctx.androidTools] non-null) it is the in-process wiring (D8/R8/
     * apksigner in-process, bundled native `aapt2`/`zipalign` from `nativeLibraryDir`, debug keystore from
     * assets). On the desktop it is the subprocess wiring over an installed SDK; without one, the in-process
     * wiring over the toolchain the desktop app bundles ([BundledAndroidToolchain]). Null when neither exists
     * (the UI then reports "install an SDK" for assemble tasks).
     */


    /** Resolves a build type's assigned signing keystore (its `signingConfig` id) to a [SigningConfig], or
     *  null to fall back to the debug keystore. Captured into the Android build system. */
    private val signingResolver: (Module, String) -> SigningConfig? = { module, buildType ->
        module.facets.get(AndroidFacet.KEY)?.buildType?.invoke(buildType)?.signingConfig?.let {
            ctx.keystoreRegistry.signingConfigFor(
                it
            )
        }
            // No keystore of its own: on a device, the user's own debug key (see DeviceDebugSigning).
            ?: ctx.androidTools?.let { DeviceDebugSigning.choose(it, module, buildType) }
    }

    /** The installed platform `android.jar` for a compileSdk, from the `android-<level>` SDK the IDE registers
     *  for it ([AndroidFacet.platformSdkName]); null leaves the module on the default Android SDK. */
    private val platformJarFor: (Int) -> Path? = { level ->
        ctx.store.workspace.sdkTable.byName(AndroidFacet.platformSdkName(level))
            ?.bootClasspath?.firstOrNull()?.let { Paths.get(it.path) }
    }

    private val androidBuild: AndroidBuildSystem? by lazy {
        // A content-addressed library-dex cache shared across every project (alongside the resolved-deps
        // cache), so a library jar is dexed once per machine, not once per project — the big win when many
        // projects share the same AndroidX/Compose jars. Falls back to the per-project workspace if the host
        // gave no shared dir (then it just survives cleans within the one project).
        val dexCache = (ctx.sharedCachesRoot ?: ctx.store.rootPath).resolve("caches").resolve("dex")
        ctx.androidTools?.let { t ->
            if (!Files.exists(t.androidJar) || !Files.exists(t.nativeLibDir)) return@lazy null
            val sdk =
                AndroidSdk.forDevice(t.androidJar, t.nativeLibDir).takeIf { it.hasNativeTools() }
                    ?: return@lazy null
            val signing = SigningConfig(
                t.debugKeystore,
                DebugKeystore.STORE_PASS,
                DebugKeystore.KEY_ALIAS,
                DebugKeystore.KEY_PASS
            )
            return@lazy AndroidBuildSystem.inProcess(
                sdk,
                signing,
                bootClasspath = ctx.compileBootClasspath,
                kotlin = incrementalKotlin,
                plugins = kotlinCompilerPlugins,
                generators = sourceGenerators,
                classTransforms = classTransforms,
                dexCacheRoot = dexCache,
                signingResolver = signingResolver,
                // On ART, run R8 in a forked VM with a bigger heap (self-falls-back to in-process if forking
                // isn't available). Null on devices that didn't wire it → unchanged in-process behavior.
                shrinker = t.r8Shrinker,
                // ...the dex merge (debug-path memory peak) in a forked VM too...
                mergeDexer = t.r8MergeDexer,
                // ...and the same forked D8 as the dexBuilder ARCHIVE dexer (it's an OffHeapArchiveDexer): a big
                // project jar / cold library archives off the app heap above the "Off-heap dexing threshold", and
                // cold libraries archive several at once. Small incremental archives still stay in-process.
                dexer = t.r8MergeDexer,
                // The "Dex merge batch size" setting (app-scoped); read per build via the host's provider.
                mergeChunk = t.mergeChunkProvider,
                // Debug-only IDE log bridge: when the host bundled the runtime jar AND the "Forward app logs"
                // setting is on, weave it into debug builds so the running app forwards its logs to the IDE.
                // Evaluated per build graph, so toggling the setting takes effect on the next build (no restart).
                appLogRuntime = {
                    t.appLogRuntimeJar?.takeIf { t.appLogEnabled() }?.let {
                        AndroidAppLogRuntime(
                            it,
                            AndroidAppLogRuntime.DEFAULT_PROVIDER_CLASS,
                            AndroidAppLogRuntime.DEFAULT_AUTHORITY_SUFFIX
                        )
                    }
                },
                platformFor = platformJarFor,
                // Libraries we dexed and published ahead of time (signed, one file per library version), so a new
                // project's first build downloads its Compose/AndroidX dex instead of dexing ~70 jars on the phone.
                // The jars the IDE adds to every user app itself (no Maven coordinate) come pre-dexed in the APK;
                // everything else is looked up in the repository.
                dexPack = dev.ide.android.support.pack.DexPackSource.chain(
                    dev.ide.android.support.pack.BundledDex(
                        listOfNotNull(
                            BundledKotlinStdlib.jar()?.let { j -> t.predexedJars["kotlin-stdlib"]?.let { j to it } },
                            t.appLogRuntimeJar?.let { j -> t.predexedJars["applog-runtime"]?.let { j to it } },
                        ).toMap(),
                    ),
                    dev.ide.android.support.pack.DexRepository.at(t.dexPackUrl),
                ),
            )
        }
        val installed = BundledAndroidToolchain.installed()
        if (installed != null) {
            val signing =
                DebugKeystore.getOrCreate(ctx.store.rootPath.resolve(".platform/debug.ks"), installed.keytool)
            return@lazy AndroidBuildSystem.subprocess(
                installed,
                signing,
                bootClasspath = ctx.compileBootClasspath,
                kotlin = incrementalKotlin,
                plugins = kotlinCompilerPlugins,
                generators = sourceGenerators,
                classTransforms = classTransforms,
                dexCacheRoot = dexCache,
                signingResolver = signingResolver,
                platformFor = platformJarFor,
            )
        }
        // No SDK on this machine: the desktop app's own android.jar + aapt2, with D8 and apksigner in-process
        // (the desktop launcher bundles both libraries), so a fresh install builds an APK with nothing to set up.
        val bundled = BundledAndroidToolchain.bundled() ?: return@lazy null
        val signing = BundledAndroidToolchain.debugKeystore()
            ?.let { SigningConfig(it, DebugKeystore.STORE_PASS, DebugKeystore.KEY_ALIAS, DebugKeystore.KEY_PASS) }
            ?: DebugKeystore.getOrCreate(ctx.store.rootPath.resolve(".platform/debug.ks"), bundled.keytool)
        AndroidBuildSystem.inProcess(
            bundled,
            signing,
            bootClasspath = ctx.compileBootClasspath,
            kotlin = incrementalKotlin,
            plugins = kotlinCompilerPlugins,
            generators = sourceGenerators,
            classTransforms = classTransforms,
            dexCacheRoot = dexCache,
            signingResolver = signingResolver,
            platformFor = platformJarFor,
            // A host that dexes slowly (a JVM that only interprets, which an iOS app embeds) asks for the
            // libraries we published already dexed, as a phone does, instead of dexing each one itself.
            dexPack = if (System.getProperty("codeassist.dexpack") == "true") {
                dev.ide.android.support.pack.DexRepository.at { dev.ide.android.support.pack.LibraryPack.DEFAULT_BASE_URL }
            } else null,
        )
    }

    /**
     * Background warm of the shared library-dex cache. Cold library dexing is the bulk of a first build (measured
     * on-device with a 51-library Compose app: ~35s of a ~45s build, against ~6s once the cache is warm), and it
     * needs nothing compiled first — so it can happen after a dependency resolution instead of while the user waits
     * on a build they just asked for.
     *
     * Driven off the model/library event stream, which is what a finished dependency resolution publishes on (see
     * `WorkspaceEventHub.librariesChanged`). Coalesced: a burst of commits arms one delayed job, each arming
     * cancelling the last, so opening a project warms once rather than per event.
     *
     * A real build always wins. The warm is cancelled when one starts, never begins while one is running, and stops
     * between libraries once one does — and because every library is banked to the shared cache as it completes, a
     * cancelled warm still leaves the next build less to do.
     */
    private var dexWarmJob: Job? = null

    private val dexWarmConnection: MessageBusConnection = ctx.store.bus.connect().also { conn ->
        // A throwing subscriber aborts the model commit that published the event (the bus rethrows), so this must
        // do nothing but arm a timer, and must not throw doing it.
        conn.subscribe(ProjectModelTopics.CHANGES, ProjectModelListener { runCatching { scheduleDexWarm(); scheduleDexPrefetch() } })
    }

    /**
     * Download-only counterpart of the warm: once a project's dependencies are known (a resolution finished, or the
     * project opened), install its libraries' prebuilt dex from the dex repository into the shared cache, so the
     * first build doesn't wait for the download. No D8, so none of the warm's cost; the "Download prebuilt
     * libraries" setting decides whether anything is fetched (the build system's repository source reads it). Skips
     * while a build runs: that build fetches what it needs itself.
     */
    private var dexPrefetchJob: Job? = null

    private fun scheduleDexPrefetch() {
        val previous = dexPrefetchJob
        dexPrefetchJob = buildScope.launch {
            previous?.cancelAndJoin()
            delay(DEX_PREFETCH_DELAY_MS)      // coalesce a burst of model commits into one pass
            if (buildJob?.isActive == true || dev.ide.platform.BuildActivity.active.value) return@launch
            val android = androidBuild ?: return@launch
            // Best effort throughout. The project can close while this runs: then the workspace's services are
            // gone and a lookup throws (a 3.51.2 report). A cancel (a newer pass, a build, the close itself) ends
            // the loop instead of being swallowed per module.
            val modules = try {
                ctx.modules()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                memLog.info("dex prefetch skipped: $e")
                return@launch
            }
            for (module in modules) {
                ensureActive()
                if (dev.ide.platform.BuildActivity.active.value) return@launch
                val n = try {
                    if (module.facets.get(AndroidFacet.KEY)?.isApplication != true) continue
                    if (unresolvedBlocker(module) != null) continue
                    kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                        android.prefetchLibraryDex(
                            module, ctx.activeVariant(module),
                            log = { memLog.info("dex prefetch ${module.name}: $it") },
                            checkCanceled = { if (dev.ide.platform.BuildActivity.active.value) throw CancellationException("build started") },
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    memLog.info("dex prefetch ${module.name} failed: $e")
                    0
                }
                if (n > 0) memLog.info("dex prefetch: ${module.name} — $n library(ies) ready before the build")
            }
        }
    }

    init {
        // This service is created lazily (on the first build/run state read), which can land AFTER the project's
        // dependency resolution already published — so arm once here too, or the project-open warm, the one that
        // matters most, would wait for some later model change.
        runCatching { scheduleDexWarm() }
        runCatching { scheduleDexPrefetch() }
    }

    private val buildCache = BuildCache(ctx.store.rootPath.resolve(".platform/caches/build"))
    private val _buildState = MutableStateFlow(BuildState())
    val buildState: StateFlow<BuildState> get() = _buildState

    /** Logcat-style logs from the running debug app, mapped from the [dev.ide.core.applog.AppLogChannel] port's
     *  snapshot to the UI DTO. Empty flow off-device. Coalesced upstream (~10/s), so the per-emit list map is
     *  bounded by the channel's ring-buffer cap. */
    val appLog: StateFlow<AppLogUi> =
        (ctx.appLogChannel?.logs ?: MutableStateFlow(AppLogSnapshot())).map { it.toUi() }
            .stateIn(buildScope, SharingStarted.Eagerly, AppLogUi())

    /** Clear the app-log buffer (the Logcat tab's Clear action). */
    fun clearAppLog() {
        ctx.appLogChannel?.clear()
    }

    @Volatile
    private var buildCtx: SimpleTaskContext? = null

    @Volatile
    private var buildJob: Job? = null

    // ---- interactive console run (the full-screen Run terminal: program stdio + lifecycle) ----

    private val _runConsole = MutableStateFlow<RunConsoleUi?>(null)
    val runConsole: StateFlow<RunConsoleUi?> get() = _runConsole
    private val runConsoleSeq = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    private var currentRunIo: RunProgramIo? = null

    /** Set while a WINDOWED program is running: the way input on its frame reaches it. */
    private var currentRunWindow: RunWindow? = null

    /** Forward a pointer event on the run surface into a windowed program. Ignored for a console run. */
    fun sendRunPointer(action: Int, x: Float, y: Float) {
        currentRunWindow?.pointer(action, x, y)
    }

    /** Forward a scroll on the run surface into a windowed program. Ignored for a console run. */
    fun sendRunScroll(x: Float, y: Float, notches: Int) {
        currentRunWindow?.scroll(x, y, notches)
    }

    /** Forward a key event into a windowed program. Ignored for a console run. */
    fun sendRunKey(action: Int, keyCode: Int, keyChar: Char) {
        currentRunWindow?.key(action, keyCode, keyChar)
    }

    /** Tell a windowed program the size its window is being drawn at, so it paints at exactly that size
     *  instead of being scaled to fit. */
    fun setRunSurfaceSize(widthPx: Int, heightPx: Int) {
        currentRunWindow?.resize(widthPx, heightPx)
    }

    /** Feed a line of input to the running program (newline appended) and echo it into the transcript. */
    fun sendRunInput(text: String) {
        val io = currentRunIo ?: return
        if (_runConsole.value?.acceptsInput != true) return
        io.input.feed(text + "\n")
        appendConsoleChunk(ConsoleChunkKind.INPUT, text + "\n")
    }

    /** Signal end-of-input (EOF) to the running program's stdin. */
    fun closeRunInput() {
        currentRunIo?.input?.close()
        _runConsole.update { it?.copy(acceptsInput = false) }
    }

    /** Append to the run transcript, coalescing into the trailing same-[kind] chunk (bounded per chunk) and
     *  capping total size so a chatty program can't grow it without limit. */
    private fun appendConsoleChunk(kind: ConsoleChunkKind, text: String) {
        if (text.isEmpty()) return
        _runConsole.update { rc ->
            rc ?: return@update null
            val chunks = rc.transcript
            val last = chunks.lastOrNull()
            val merged =
                if (last != null && last.kind == kind && last.text.length < CONSOLE_CHUNK_MAX) {
                    chunks.dropLast(1) + ConsoleChunk(last.text + text, kind)
                } else {
                    chunks + ConsoleChunk(text, kind)
                }
            rc.copy(transcript = capTranscript(merged))
        }
    }

    private fun capTranscript(chunks: List<ConsoleChunk>): List<ConsoleChunk> {
        var total = chunks.sumOf { it.text.length }
        if (total <= CONSOLE_TRANSCRIPT_MAX) return chunks
        val out = ArrayDeque(chunks)
        while (total > CONSOLE_TRANSCRIPT_MAX && out.size > 1) total -= out.removeFirst().text.length
        if (total > CONSOLE_TRANSCRIPT_MAX && out.isNotEmpty()) {
            val head = out.removeFirst()
            out.addFirst(head.copy(text = head.text.takeLast(CONSOLE_TRANSCRIPT_MAX)))
        }
        out.addFirst(ConsoleChunk("…(earlier output truncated)…\n", ConsoleChunkKind.SYSTEM))
        return out.toList()
    }

    /** Drive the run console to Finished if the program lifecycle didn't already (e.g. a compile failure
     *  where the program never started, or a cancelled run). Also EOFs stdin and drops the per-run IO. */
    private fun finalizeRunConsole(succeeded: Boolean) {
        val prev = _runConsole.value
        _runConsole.update { rc ->
            if (rc == null || rc.phase == RunPhase.Finished) rc
            else rc.copy(
                phase = RunPhase.Finished,
                acceptsInput = false,
                exitCode = if (succeeded) 0 else null
            )
        }
        // Close out the run event only when the program had actually started (RunPhase.Running) but never
        // reported its own exit (a cancel/kill). A run that never started (compile failure, still Building)
        // gets no RunEvent at all, and a clean exit already published Finished from RunProgramIo.exited().
        if (prev != null && prev.phase == RunPhase.Running) {
            publishRun(RunEvent.Finished(prev.moduleName, exitCode = null, succeeded = succeeded))
        }
        currentRunIo?.input?.close()
        currentRunIo = null
        currentRunWindow = null
    }

    /** The host's [ProgramIo] for a console run: routes the program's output into [runConsole], provides a
     *  blocking stdin the UI feeds, and flips the lifecycle phase on start/exit. */
    private inner class RunProgramIo(
        private val sessionId: Int,
        private val moduleName: String,
        private val mainClass: String,
    ) : ProgramIo {
        val input = RunInputStream()
        override val stdin: InputStream get() = input
        override fun stdout(text: String) {
            if (_runConsole.value?.id == sessionId) appendConsoleChunk(
                ConsoleChunkKind.OUTPUT, text
            )
        }

        override fun stderr(text: String) {
            if (_runConsole.value?.id == sessionId) appendConsoleChunk(ConsoleChunkKind.ERROR, text)
        }

        override fun frame(path: String, width: Int, height: Int, seq: Long) {
            _runConsole.update {
                if (it?.id == sessionId) it.copy(frame = RunFrameUi(path, width, height, seq)) else it
            }
        }

        override fun windowed(window: RunWindow) {
            if (_runConsole.value?.id == sessionId) currentRunWindow = window
        }

        override fun started() {
            _runConsole.update {
                if (it?.id == sessionId) it.copy(
                    phase = RunPhase.Running, acceptsInput = true
                ) else it
            }
            publishRun(RunEvent.Started(moduleName, mainClass))
        }

        override fun exited(code: Int) {
            _runConsole.update {
                if (it?.id == sessionId) it.copy(
                    phase = RunPhase.Finished, acceptsInput = false, exitCode = code
                ) else it
            }
            if (_runConsole.value?.id == sessionId) appendConsoleChunk(
                ConsoleChunkKind.SYSTEM, "\nProcess finished with exit code $code\n"
            )
            publishRun(RunEvent.Finished(moduleName, exitCode = code, succeeded = code == 0))
        }
    }

    /**
     * Blocking standard input for a running program. The UI feeds lines via [feed]; reads block until input
     * arrives or the stream is [close]d. Closing latches end-of-input — every later read returns -1 — so the
     * program makes forward progress even if it swallows the cancellation interrupt.
     */
    private class RunInputStream : InputStream() {
        private val queue = java.util.concurrent.LinkedBlockingQueue<ByteArray>()

        @Volatile
        private var closed = false
        private var head: ByteArray? = null
        private var pos = 0

        fun feed(text: String) {
            if (closed) return
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (bytes.isNotEmpty()) queue.put(bytes)
        }

        override fun close() {
            closed = true
            queue.offer(ByteArray(0)) // wake a blocked take() so the read returns EOF
        }

        override fun read(): Int {
            val b = ensure() ?: return -1
            return b[pos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val cur = ensure() ?: return -1
            val n = minOf(len, cur.size - pos)
            System.arraycopy(cur, pos, b, off, n)
            pos += n
            return n
        }

        override fun available(): Int = head?.let { it.size - pos } ?: 0

        /** Return the chunk currently being read (blocking for one if needed), or null at end-of-input. */
        private fun ensure(): ByteArray? {
            while (head == null || pos >= head!!.size) {
                if (closed && queue.isEmpty()) return null
                val next = try {
                    queue.take()
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt(); return null
                }
                if (next.isEmpty()) {
                    if (closed) return null else continue
                }
                head = next; pos = 0
            }
            return head
        }
    }

    // ---- runtime permission guard (mediates the interpreted program's network/file/reflection/exec via the run bridge) ----

    private val _permissionRequest = MutableStateFlow<UiPermissionRequest?>(null)
    val permissionRequest: StateFlow<UiPermissionRequest?> get() = _permissionRequest

    /** Remembers run/always decisions (persisted per project); the pure, testable part of the guard. */
    private val permissionPolicy =
        PermissionPolicy(ctx.store.rootPath.resolve(".platform/permissions.properties"))
    private val promptLock = Any()

    @Volatile
    private var pendingAnswer: java.util.concurrent.ArrayBlockingQueue<UiPermissionDecision>? = null
    private val permissionIdSeq = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * The broker [Guards] consults from a running program's (instrumented) code. Fast-paths already-decided
     * categories via [permissionPolicy]; otherwise blocks that program's thread on a UI prompt and applies
     * the returned decision. One prompt at a time ([promptLock] serializes concurrent program threads).
     */
    private val permissionBroker = object : PermissionBroker {
        override fun check(category: GuardCategory, detail: String): Boolean {
            permissionPolicy.decided(category)?.let { return it }
            synchronized(promptLock) {
                permissionPolicy.decided(category)?.let { return it }
                val answer = java.util.concurrent.ArrayBlockingQueue<UiPermissionDecision>(1)
                pendingAnswer = answer
                _permissionRequest.value = UiPermissionRequest(
                    permissionIdSeq.incrementAndGet(), category.name.lowercase(), detail
                )
                val decision = try {
                    answer.take()
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt(); UiPermissionDecision.DENY
                }
                _permissionRequest.value = null
                pendingAnswer = null
                return permissionPolicy.apply(category, decision)
            }
        }
    }

    /** Answer the running program's pending permission prompt (from the UI). */
    fun answerPermission(id: Int, decision: UiPermissionDecision) {
        if (_permissionRequest.value?.id == id) pendingAnswer?.offer(decision)
    }

    /**
     * The build system for [moduleType]: the engine's own built-ins first (they are per-project and
     * context-heavy — held as fields, not extensions), then any plugin-contributed [BUILD_SYSTEM_EP] system.
     * Selection is by [dev.ide.build.BuildSystem.supports], so supporting a new module type is a plugin
     * registration rather than a host edit here.
     */
    internal fun buildSystemFor(moduleType: dev.ide.model.ModuleType): dev.ide.build.BuildSystem? =
        buildSystem.takeIf { it.supports(moduleType) } ?: androidBuild?.takeIf {
            it.supports(moduleType)
        } ?: ctx.platform.extensions.extensions(BUILD_SYSTEM_EP)
            .firstOrNull { it.supports(moduleType) }

    /**
     * The build system BOUND to [project]: a contributed [BUILD_SYSTEM_EP] system whose id matches
     * [dev.ide.model.Project.buildSystemId] owns that project's builds outright, ahead of the built-ins. This
     * is how a foreign build system takes over a project its importer claimed. Null when nothing is bound
     * (the usual case), and the per-module-type selection above applies instead.
     */
    internal fun buildSystemFor(project: dev.ide.model.Project): dev.ide.build.BuildSystem? =
        ctx.platform.extensions.extensions(BUILD_SYSTEM_EP)
            .lastOrNull { it.id == project.buildSystemId }

    /**
     * The per-graph [BuildContext]: the build logic plugins contributed to [BUILD_PLUGIN_EP] plus the host's
     * paths and per-module platform classpath. Read at graph time rather than cached, so a plugin enabled
     * after the project opened contributes to the next build.
     */
    private fun buildContext(): BuildContext = BuildContext(
        plugins = ctx.platform.extensions.extensions(BUILD_PLUGIN_EP),
        env = DefaultBuildEnv(ctx.workspaceRoot, ctx.sharedCachesRoot) { ctx.bootClasspathFor(it) },
        extensions = ctx.platform.extensions,
        // A graph is assembled before the run it belongs to starts, so there is no console to write to yet.
        // Held here and drained by [launch] into that run's log and Problems list, so a contributed plugin the
        // build system had to skip is visible where the user is already looking.
        onExtensionError = { extensionWarnings.add(it) },
        // So a contributed Run row can run what it built: an `InterpretExecTask` in a plugin's own graph gets
        // the same VM, sandbox and I/O plumbing the built-in console run uses.
        programInterpreter = ctx.programInterpreter,
    )

    /** The plugins' test runners, minus any that claim a kind the built-in runners own. */
    internal fun testProviders(): List<dev.ide.build.TestProvider> =
        ctx.platform.extensions.extensions(dev.ide.build.TEST_PROVIDER_EP)
            .filter { it.id.isNotBlank() && it.id != TestOutput.LOCAL && it.id != TestOutput.INSTRUMENTED && ':' !in it.id }

    /** Messages from [buildContext]'s error channel, awaiting the next [launch]. */
    private val extensionWarnings = java.util.Collections.synchronizedList(ArrayList<String>())

    /**
     * The executable form of a Run row the host itself doesn't own: one contributed by the project's bound
     * build system, or by a [RunTaskProvider]. Returns the name to label the build with and the action, or
     * null when nobody claims [id]. A contributor that throws while building its action is left to the
     * caller's handler, which reports it as a failed start rather than as an unknown task.
     */
    private fun contributedAction(id: String): Pair<String, RunAction>? {
        val context = buildContext()
        // A plugin's tests: `<provider id>:<module>[:<targets>]`, the shape a gutter mark and a re-run both use.
        for (provider in testProviders()) {
            if (!id.startsWith("${provider.id}:")) continue
            val rest = id.removePrefix("${provider.id}:")
            val module = ctx.modules().firstOrNull { it.name == rest.substringBefore(':') } ?: continue
            val targets = rest.substringAfter(':', "").split('\n').filter { it.isNotEmpty() }
            val project = ctx.projectOf(module) ?: continue
            provider.run(module, targets, project, context)?.let { return module.name to it }
        }
        for (project in ctx.store.workspace.projects) {
            val system = buildSystemFor(project) ?: continue
            val spec = project.runTasksSafely(system).firstOrNull { it.id == id } ?: continue
            system.actionFor(spec, project, context)?.let { return project.name to it }
        }
        for (provider in ctx.platform.extensions.extensions(RUN_TASK_PROVIDER_EP)) {
            for (module in ctx.modules()) {
                val spec = provider.tasksFor(module).firstOrNull { it.id == id } ?: continue
                val project = ctx.projectOf(module) ?: continue
                provider.actionFor(spec, project, module, context)?.let { return module.name to it }
            }
        }
        return null
    }

    /** The debugged form of the contributed Run row [id] and the module it is for, or null when no plugin debugs it. */
    private fun contributedDebug(id: String): Pair<String, DebugRun>? {
        val context = buildContext()
        for (debugger in ctx.debuggers.contributed()) {
            if (!debugger.canDebug(id)) continue
            for (module in ctx.modules()) {
                val project = ctx.projectOf(module) ?: continue
                debugger.debug(id, project, module, context)?.let { return module.name to it }
            }
        }
        return null
    }

    /** A contributed build system's rows, never letting a broken extension break the Run picker. */
    private fun dev.ide.model.Project.runTasksSafely(system: dev.ide.build.BuildSystem) =
        runCatching { system.runTasks(this) }.getOrDefault(emptyList())

    /** Tasks the UI's Run picker offers: a `run` for each runnable console (Java/Kotlin) module + Android
     *  `assemble<Variant>`. A module is runnable when its Run configuration names a main class, or one is
     *  auto-detected in its sources (see [runnableMainFor]). */
    fun runTasks(): List<RunTaskOption> = buildList {
        // Console (Java/Kotlin) modules: a `run` when a main is found, plus a `build` (assemble the jar) that
        // every such module offers — so a library module (no main) is still buildable from the Run picker.
        for (m in ctx.modules()) {
            if (!isConsoleRunModule(m)) continue
            // A plugin's module type (a Dart package) that no build system builds offers its own rows through
            // RUN_TASK_PROVIDER_EP; a Build row here would only fail with "no build system supports it".
            if (buildSystemFor(m.type) == null && ctx.projectOf(m)?.let { buildSystemFor(it) } == null) continue
            if (runnableMainFor(m) != null) add(
                RunTaskOption(
                    "run:${m.name}", "Run ${m.name}", "run"
                )
            )
            add(RunTaskOption("build:${m.name}", "Build ${m.name}", "build"))
        }
        // Every module with tests can run them: a console module on its own output, an Android one against its
        // active variant.
        for (m in ctx.modules()) {
            if (hasTestSources(m)) add(RunTaskOption("test:${m.name}", "Test ${m.name}", "test"))
            for (provider in testProviders()) {
                if (runCatching { provider.appliesTo(m) }.getOrDefault(false)) {
                    add(RunTaskOption("${provider.id}:${m.name}", "${provider.displayName} · ${m.name}", "test"))
                }
            }
            // Instrumented tests need a device the IDE drives over adb, so only where the installer can.
            if (m.type.id == "android-app" && ctx.apkInstaller?.runsInstrumentation == true && hasAndroidTestSources(m)) {
                add(RunTaskOption("${TestOutput.INSTRUMENTED}:${m.name}", "Instrumented tests · ${m.name}", "test"))
            }
        }
        for (m in ctx.modules().filter { it.type.id == "android-app" }) {
            for (v in AndroidVariants.compute(m)) {
                val cap = v.name.replaceFirstChar { it.uppercase() }
                // On device, the android Run builds + installs + launches. On desktop it does the same onto a
                // device over adb, one entry per connected device, and the assemble task stays beside them.
                val installer = ctx.apkInstaller
                // A plugin is tried in the sandbox IDE first: no install, no restart, and a crash there leaves
                // this IDE standing. Listed ahead of "Install plugin" so it is what Run does by default.
                if (PluginProject.isPluginModule(m) && pluginSandbox() != null) {
                    add(RunTaskOption("pluginSandbox:${m.name}:${v.name}", "Run plugin in sandbox $cap · ${m.name}", "android"))
                }
                if (installer != null) {
                    val action = if (PluginProject.isPluginModule(m)) "Install plugin" else "Run"
                    val targets = if (installer.choosesTarget) installer.targets() else emptyList()
                    if (targets.isEmpty()) add(
                        RunTaskOption("androidRun:${m.name}:${v.name}", "$action $cap · ${m.name}", "android")
                    )
                    for (t in targets) add(
                        RunTaskOption(
                            "androidRun:${m.name}:${v.name}:${t.id}", "$action $cap · ${m.name} · ${t.label}", "android",
                        )
                    )
                }
                if (installer == null || installer.choosesTarget) add(
                    RunTaskOption(
                        "assemble:${m.name}:${v.name}", "assemble$cap · ${m.name}", "android"
                    )
                )
                // The signed Android App Bundle (.aab) for Play upload — available on desktop and device.
                add(
                    RunTaskOption(
                        "bundle:${m.name}:${v.name}", "bundle$cap (.aab) · ${m.name}", "android"
                    )
                )
            }
        }
        // Android libraries package an .aar (per variant) — visible from Run like any other module's task. Not one a
        // tool generated under a hidden directory of the project (a Flutter plugin's Android library, copied into
        // `.dart_tool/`): it is built as part of the app that needs it, and nobody packages it on its own.
        for (m in ctx.modules().filter { it.type.id == "android-lib" && !isToolGenerated(it) }) {
            for (v in AndroidVariants.compute(m)) {
                val cap = v.name.replaceFirstChar { it.uppercase() }
                add(
                    RunTaskOption(
                        "assembleAar:${m.name}:${v.name}",
                        "assembleAar$cap (.aar) · ${m.name}",
                        "android"
                    )
                )
            }
        }
        // A contributed build system bound to a project lists its own tasks, so a foreign build system's
        // targets appear here and dispatch back to it through BuildSystem.actionFor.
        for (project in ctx.store.workspace.projects) {
            val system = buildSystemFor(project) ?: continue
            for (spec in project.runTasksSafely(system)) add(
                RunTaskOption(
                    spec.id, spec.label, spec.group
                )
            )
        }
        // Plugin-contributed run-task options (RUN_TASK_PROVIDER_EP), merged after the built-ins. An id with a
        // built-in prefix (build:/run:/assemble:) runs through the host's pipeline; any other id is dispatched
        // back to the provider's RunTaskProvider.actionFor.
        val providers = ctx.platform.extensions.extensions(RUN_TASK_PROVIDER_EP)
        for (m in ctx.modules()) {
            for (spec in providers.flatMap { it.tasksFor(m) }) add(
                RunTaskOption(
                    spec.id, spec.label, spec.group
                )
            )
        }
        // Last, so it never becomes what Run does by default.
        if (ctx.modules().isNotEmpty()) add(RunTaskOption(RunGutter.CLEAN_PROJECT, "Clean project", "build"))
    }

    /** A module a tool keeps under a hidden directory of the project (`.dart_tool/...`), not one the user made. */
    private fun isToolGenerated(module: dev.ide.model.Module): Boolean {
        val root = ctx.projectOf(module)?.rootDir?.path ?: return false
        val relative = runCatching { java.nio.file.Paths.get(root).relativize(java.nio.file.Paths.get(module.dir.path)) }.getOrNull()
            ?: return false
        return relative.any { it.toString().startsWith(".") }
    }

    /**
     * The token of the Run that [startTask] or [startBuild] is preparing, or 0. A Stop pressed during the
     * preparation clears it, and [launch] and [fail] then start nothing.
     */
    private val preparing = AtomicLong(0)
    private val prepareSeq = AtomicLong(0)

    /** The preparation running on this thread, if any, so its own [runTask] passes the already-Running guard. */
    private val preparingHere = ThreadLocal<Long?>()

    /**
     * [runTask] without blocking the caller, for the UI thread. Before the graph exists a Run saves the open
     * buffers, may add the Kotlin stdlib, detects the main class and builds the task graph, which creates the
     * signing keystore and probes the dexer. On a slow phone that held the main thread for 3 to 5 seconds per
     * tap (3.51.2 and 3.52.0 `main_stall` reports, the most common one with our own frames). The build shows as
     * Running at once, the work runs on [prepareThread], and Stop cancels it.
     */
    fun startTask(id: String) = startPrepared { runTask(id) }

    /** [runBuild] without blocking the caller. Picking the default task parses sources; see [startTask]. */
    fun startBuild() = startPrepared { runBuild() }

    private fun startPrepared(work: () -> Unit) {
        if (_buildState.value.status == RunStatus.Running) return ignoreWhileRunning()
        val token = prepareSeq.incrementAndGet()
        preparing.set(token)
        _buildState.value = BuildState(
            RunStatus.Running, "", emptyList(), listOf(logLine("Preparing the build…")), elapsedMs = 0
        )
        prepareThread.execute {
            if (preparing.get() != token) return@execute // stopped before it began
            preparingHere.set(token)
            try {
                work()
            } catch (e: Throwable) {
                Log.logger("ide.build").error("preparing the build failed", e)
                fail("Couldn't start the build: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                preparingHere.remove()
                // Neither launched nor failed: leave nothing showing Running that no build will ever finish.
                if (preparing.compareAndSet(token, 0)) fail("Couldn't start the build.")
            }
        }
    }

    /**
     * False when a Stop arrived while this thread was preparing the Run: the caller starts nothing. Otherwise
     * marks the preparation as used up, so a later Stop belongs to the build.
     */
    private fun claimPrepared(): Boolean {
        val token = preparingHere.get() ?: return true
        preparingHere.remove()
        return preparing.compareAndSet(token, 0)
    }

    private fun ignoreWhileRunning() {
        // Dropped, but never silently: in the remote (:build daemon) flow the UI has already shown an
        // optimistic Running for ITS request, and a silent drop here would leave it waiting forever on
        // deltas that never come.
        _buildState.update {
            it.copy(log = it.log + logLine("Run request ignored — a build is already running.", UiLogLevel.Warn))
        }
    }

    /** Run/assemble the task with [id] (from [runTasks]); streams progress into [buildState]. */
    fun runTask(id: String) {
        // A Run this service is preparing shows Running already; its own call passes.
        if (_buildState.value.status == RunStatus.Running && preparingHere.get() == null) return ignoreWhileRunning()
        ctx.flushOpenDocuments() // save unsaved editor buffers so the compiler sees the latest source
        runCatching { ctx.ensureKotlinStdlib() } // a newly-added .kt module needs the stdlib dep before it builds/runs
        // Graph construction + topological ordering run synchronously here; a misconfiguration (cyclic deps,
        // a duplicate task) must surface as a Failed build in the console, never crash the IDE.
        try {
            when {
                id == RunGutter.CLEAN_PROJECT -> cleanProject()

                RunGutter.isConsoleRun(if (RunGutter.isDebug(id)) RunGutter.runOf(id) else id) -> {
                    // run:<module> launches the module's configured or first-found main; run:<module>:<class>
                    // (an editor gutter mark) launches that class's. debug:<...> is the same run under the debugger.
                    val debug = RunGutter.isDebug(id)
                    val runId = if (debug) RunGutter.runOf(id) else id
                    val interpreter = if (debug) {
                        ctx.debugInterpreter ?: return fail("Debugging is not available here.")
                    } else ctx.programInterpreter
                    if (debug) ctx.debuggers.useJvm()
                    val moduleName = runId.removePrefix("run:").substringBefore(':')
                    val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return fail(
                        "No module '$moduleName'."
                    )
                    val target = RunGutter.mainClassOf(runId)?.let { cls ->
                        // The flag from detection when it knows the class; a static launch otherwise (the index
                        // can trail an edit, and the VM falls back to an instance main itself).
                        MainClassDetection.detect(ctx, module).firstOrNull { it.mainClass == cls } ?: RunTarget(cls, instance = false)
                    } ?: runnableMainFor(module)
                        ?: return fail("No runnable main() found for ${module.name}. Set one in Module Settings ▸ Run.")
                    val mainClass = target.mainClass
                    unresolvedBlocker(module)?.let { return fail(it) }
                    val project = ctx.projectOf(module)
                        ?: return fail("Internal error: no project for module '${module.name}'.")
                    // Start an interactive console session: program stdio + stdin flow through this ProgramIo
                    // into the full-screen Run terminal.
                    val sessionId = runConsoleSeq.incrementAndGet()
                    val io = RunProgramIo(sessionId, module.name, mainClass)
                    currentRunIo = io
                    _runConsole.value = RunConsoleUi(sessionId, module.name, mainClass)
                    // A Run interprets the program on the bytecode VM (both desktop and device): its compiled
                    // classpath is interpreted directly, so there is no dexing and no dynamic class loading. A
                    // Debug run starts it in a VM of its own under a JDWP agent instead (see DebugProgramInterpreter).
                    launch(
                        module.name, buildSystem.createInterpretRunGraph(
                            project,
                            module,
                            mainClass,
                            interpreter,
                            programIo = io,
                            instanceMain = target.instance
                        ), if (debug) "> Debug $mainClass" else "> Run $mainClass", onComplete = ::finalizeRunConsole
                    )
                }

                id.startsWith("${TestOutput.INSTRUMENTED}:") -> {
                    // androidTest:<module>[:<target>…]: build the app and its test APK, then run them on a device.
                    val (moduleName, targets) = TestOutput.parseTaskId(id)!!
                    val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return fail(
                        "No module '$moduleName'."
                    )
                    if (module.type.id != "android-app") return fail(
                        "Instrumented tests run inside an app; ${module.name} is not an Android application module."
                    )
                    unresolvedBlocker(module)?.let { return fail(it) }
                    val installer = ctx.apkInstaller?.takeIf { it.runsInstrumentation } ?: return fail(
                        "Instrumented tests (androidTest) run on a phone or emulator over adb, from the desktop IDE. " +
                            "Here, run the module's local tests (Test ${module.name})."
                    )
                    val android = androidBuild ?: return fail("Android SDK not found.")
                    val facet = module.facets.get(AndroidFacet.KEY)
                        ?: return fail("No Android package for '${module.name}'.")
                    val project = ctx.projectOf(module)
                        ?: return fail("Internal error: no project for module '${module.name}'.")
                    val variant = ctx.activeVariant(module)
                    val appId = AndroidVariants.select(module, variant)
                        ?.let { AndroidVariants.applicationId(facet, it) } ?: facet.namespace
                    // The runner selects classes and methods, not one run of a parameterized test.
                    val selected = targets.map { it.substringBefore('[') }.distinct()
                    val label = when {
                        selected.size > 1 -> "${selected.size} tests in ${module.name}"
                        selected.size == 1 -> selected.single().substringAfterLast('.').replace('#', '.')
                        else -> "Instrumented tests in ${module.name}"
                    }
                    val graph = android.createAndroidTestGraph(project, module, variant, buildContext())
                    val sessionId = runConsoleSeq.incrementAndGet()
                    val io = RunProgramIo(sessionId, module.name, label)
                    currentRunIo = io
                    _runConsole.value = RunConsoleUi(sessionId, module.name, label)
                    val args = if (selected.isEmpty()) emptyList() else listOf("class" to selected.joinToString(","))
                    launch(
                        module.name, graph, "> Instrumented tests $label · $variant", firstBuildDexBanner(module),
                        onComplete = ::finalizeRunConsole,
                    ) { log ->
                        io.started()
                        io.stdout(TestProtocol.record(TestOutput.RUN, message = TestOutput.INSTRUMENTED))
                        val results = InstrumentationResults(io::stdout)
                        val started = installer.runInstrumentation(
                            AndroidBuildSystem.signedApkPath(module, variant), appId,
                            AndroidBuildSystem.signedAndroidTestApkPath(module, variant), AndroidBuildSystem.testPackageOf(appId),
                            AndroidBuildSystem.DEFAULT_TEST_RUNNER, args, null, log, results::line,
                        )
                        val problem = results.finish()
                        problem?.let { io.stdout("\n$it\n") }
                        io.exited(if (!started || problem != null || results.failed > 0) 1 else 0)
                    }
                }

                id.startsWith("test:") -> {
                    // test:<module>[:<target>…], targets (newline-separated) being `classFqn` or `classFqn#method`
                    val (moduleName, targets) = TestOutput.parseTaskId(id)!!
                    val selectors = targets.map { t ->
                        if ('#' in t) TestSelector(t.substringBefore('#'), t.substringAfter('#')) else TestSelector(t)
                    }
                    val selector = when (selectors.size) {
                        0 -> TestSelector.ALL
                        1 -> selectors.single()
                        else -> TestSelector(anyOf = selectors)
                    }
                    val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return fail(
                        "No module '$moduleName'."
                    )
                    unresolvedBlocker(module)?.let { return fail(it) }
                    val project = ctx.projectOf(module)
                        ?: return fail("Internal error: no project for module '${module.name}'.")
                    val label = when {
                        selectors.size > 1 -> "${selectors.size} tests in ${module.name}"
                        selector.method != null -> "${selector.classFqn!!.substringAfterLast('.')}.${selector.method}"
                        selector.classFqn != null -> selector.classFqn!!.substringAfterLast('.')
                        else -> "Tests in ${module.name}"
                    }
                    // A test run is a console run whose program is the generated runner: its result records
                    // ride the same transcript, and the Run screen splits them out (TestOutput).
                    val sessionId = runConsoleSeq.incrementAndGet()
                    val io = RunProgramIo(sessionId, module.name, label)
                    currentRunIo = io
                    _runConsole.value = RunConsoleUi(sessionId, module.name, label)
                    // An Android module's local unit tests build against its active variant's output.
                    val graph = if (isConsoleRunModule(module)) {
                        buildSystem.createTestGraph(project, module, selector, ctx.programInterpreter, io)
                    } else {
                        val android = androidBuild ?: run {
                            finalizeRunConsole(succeeded = false)
                            return fail("Android SDK (platform + build-tools) not found — install one to run an Android module's tests.")
                        }
                        android.createTestGraph(project, module, ctx.activeVariant(module), selector, ctx.programInterpreter, io, buildContext())
                    }
                    launch(module.name, graph, "> Test $label", onComplete = ::finalizeRunConsole)
                }

                id.startsWith("assemble:") -> {
                    val parts = id.removePrefix("assemble:").split(":")
                    val module = ctx.modules().firstOrNull { it.name == parts[0] }
                        ?: return fail("No module '${parts[0]}'.")
                    val variant = parts.getOrNull(1) ?: ctx.activeVariant(module)
                    unresolvedBlocker(module)?.let { return fail(it) }
                    val android = androidBuild
                        ?: return fail("Android SDK (platform + build-tools) not found — install one to assemble Android modules.")
                    val project = ctx.projectOf(module)
                        ?: return fail("Internal error: no project for module '${module.name}'.")
                    val graph = android.createBuildGraph(
                        project,
                        BuildRequest(
                            listOf(module.id), VariantSelector(variant), BuildGoal.ASSEMBLE
                        ),
                        buildContext(),
                    )
                    launch(
                        module.name,
                        graph,
                        "> assemble $variant · ${module.name}",
                        firstBuildDexBanner(module, variant)
                    )
                }

                id.startsWith("bundle:") -> {
                    val parts = id.removePrefix("bundle:").split(":")
                    val module = ctx.modules().firstOrNull { it.name == parts[0] }
                        ?: return fail("No module '${parts[0]}'.")
                    val variant = parts.getOrNull(1) ?: ctx.activeVariant(module)
                    unresolvedBlocker(module)?.let { return fail(it) }
                    val android = androidBuild
                        ?: return fail("Android SDK (platform + build-tools) not found — install one to bundle Android modules.")
                    val project = ctx.projectOf(module)
                        ?: return fail("Internal error: no project for module '${module.name}'.")
                    val graph = android.createBuildGraph(
                        project,
                        BuildRequest(
                            listOf(module.id), VariantSelector(variant), BuildGoal.BUNDLE
                        ),
                        buildContext(),
                    )
                    val aab = AndroidBuildSystem.signedAabPath(module, variant)
                    launch(
                        module.name,
                        graph,
                        "> bundle $variant (.aab) · ${module.name}",
                        firstBuildDexBanner(module, variant)
                    ) { log -> log("Signed bundle: $aab") }
                }

                id.startsWith("assembleAar:") -> {
                    val parts = id.removePrefix("assembleAar:").split(":")
                    val module = ctx.modules().firstOrNull { it.name == parts[0] }
                        ?: return fail("No module '${parts[0]}'.")
                    val variant = parts.getOrNull(1) ?: ctx.activeVariant(module)
                    unresolvedBlocker(module)?.let { return fail(it) }
                    val android = androidBuild
                        ?: return fail("Android SDK (platform + build-tools) not found — install one to assemble Android modules.")
                    val project = ctx.projectOf(module)
                        ?: return fail("Internal error: no project for module '${module.name}'.")
                    val graph = android.createBuildGraph(
                        project,
                        BuildRequest(
                            listOf(module.id), VariantSelector(variant), BuildGoal.ASSEMBLE
                        ),
                        buildContext(),
                    )
                    val aar = AndroidBuildSystem.aarPath(module, variant)
                    launch(
                        module.name,
                        graph,
                        "> assembleAar $variant (.aar) · ${module.name}",
                        firstBuildDexBanner(module, variant)
                    ) { log -> log("Packaged AAR: $aar") }
                }

                // Prepare the layout preview: compile + dex (populate the shared library-dex cache) but stop
                // before packaging. The real-view preview no longer dexes libraries itself; this is the one-time
                // (per library set) build it prompts for. minSdk<21 has no per-lib shared buckets, but the debug
                // variant is what the preview loads, so DEX always targets debug.
                id.startsWith("prepareDex:") -> {
                    val parts = id.removePrefix("prepareDex:").split(":")
                    val module = ctx.modules().firstOrNull { it.name == parts[0] }
                        ?: return fail("No module '${parts[0]}'.")
                    val variant = parts.getOrNull(1) ?: ctx.activeVariant(module)
                    unresolvedBlocker(module)?.let { return fail(it) }
                    val android = androidBuild
                        ?: return fail("Android SDK (platform + build-tools) not found — install one to prepare the preview.")
                    val project = ctx.projectOf(module)
                        ?: return fail("Internal error: no project for module '${module.name}'.")
                    val graph = android.createBuildGraph(
                        project,
                        BuildRequest(listOf(module.id), VariantSelector(variant), BuildGoal.DEX),
                        buildContext(),
                    )
                    launch(
                        module.name,
                        graph,
                        "> prepare libraries (dex) $variant · ${module.name}",
                        firstBuildDexBanner(module)
                    ) { log ->
                        log("Libraries prepared — the layout preview can now render.")
                    }
                }

                // Compile a module's sources (no dex, no packaging) so the layout preview, which interprets the
                // compiled classes, shows the project's own views as they are now. Started by the preview when a
                // layout uses a project view whose source is newer than its classes.
                id.startsWith("compileViews:") -> {
                    val parts = id.removePrefix("compileViews:").split(":")
                    val module = ctx.modules().firstOrNull { it.name == parts[0] }
                        ?: return fail("No module '${parts[0]}'.")
                    val variant = parts.getOrNull(1) ?: ctx.activeVariant(module)
                    unresolvedBlocker(module)?.let { return fail(it) }
                    val android = androidBuild
                        ?: return fail("Android SDK (platform + build-tools) not found — install one to compile the preview's views.")
                    val project = ctx.projectOf(module)
                        ?: return fail("Internal error: no project for module '${module.name}'.")
                    val graph = android.createBuildGraph(
                        project,
                        BuildRequest(listOf(module.id), VariantSelector(variant), BuildGoal.COMPILE_ONLY),
                        buildContext(),
                    )
                    launch(module.name, graph, "> compile project views for the layout preview $variant · ${module.name}", null) { log ->
                        log("Project views compiled — the layout preview shows them as they are now.")
                    }
                }

                // Build (assemble the jar of) a plain Java/Kotlin module — a library has no `main`, so this is
                // the only way to build it from the Run picker.
                id.startsWith("build:") -> {
                    val moduleName = id.removePrefix("build:")
                    val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return fail(
                        "No module '$moduleName'."
                    )
                    unresolvedBlocker(module)?.let { return fail(it) }
                    val project = ctx.projectOf(module)
                        ?: return fail("Internal error: no project for module '${module.name}'.")
                    val bs = buildSystemFor(project) ?: buildSystemFor(module.type)
                    ?: return fail("No build system supports module type '${module.type.id}'.")
                    val graph = bs.createBuildGraph(
                        project,
                        BuildRequest(
                            listOf(module.id),
                            VariantSelector(ctx.activeVariant(module)),
                            BuildGoal.ASSEMBLE
                        ),
                        buildContext(),
                    )
                    launch(
                        module.name, graph, "> build ${module.name}"
                    ) { log -> log("Built: ${jarPath(module)}") }
                }

                id.startsWith("pluginSandbox:") -> {
                    val parts = id.removePrefix("pluginSandbox:").split(":", limit = 2)
                    val module = ctx.modules().firstOrNull { it.name == parts[0] }
                        ?: return fail("No module '${parts[0]}'.")
                    val variant = parts.getOrNull(1) ?: ctx.activeVariant(module)
                    unresolvedBlocker(module)?.let { return fail(it) }
                    val sandbox = pluginSandbox() ?: return fail("The plugin sandbox is only available on device.")
                    val android = androidBuild ?: return fail("Android SDK not found.")
                    val project = ctx.projectOf(module)
                        ?: return fail("Internal error: no project for module '${module.name}'.")
                    val graph = android.createBuildGraph(
                        project,
                        BuildRequest(listOf(module.id), VariantSelector(variant), BuildGoal.ASSEMBLE),
                        buildContext(),
                    )
                    val apk = AndroidBuildSystem.signedApkPath(module, variant)
                    launch(
                        module.name,
                        graph,
                        "> Run plugin in sandbox $variant · ${module.name}",
                        firstBuildDexBanner(module, variant)
                    ) { log ->
                        // The sandbox says what it did: started fresh, or reloaded the plugin in place.
                        sandbox.launch(apk, log)
                    }
                }

                id.startsWith("androidRun:") -> {
                    // module:variant[:target]. Limit 3, because a target can be a network adb serial
                    // (`192.168.1.5:5555`) with a colon of its own.
                    val parts = id.removePrefix("androidRun:").split(":", limit = 3)
                    val target = parts.getOrNull(2)
                    val module = ctx.modules().firstOrNull { it.name == parts[0] }
                        ?: return fail("No module '${parts[0]}'.")
                    val variant = parts.getOrNull(1) ?: ctx.activeVariant(module)
                    unresolvedBlocker(module)?.let { return fail(it) }
                    val installer =
                        ctx.apkInstaller ?: return fail("APK install is only available on device.")
                    val android = androidBuild ?: return fail("Android SDK not found.")
                    val facet = module.facets.get(AndroidFacet.KEY)
                        ?: return fail("No Android package for '${parts[0]}'.")
                    // Install + launch by the app's EFFECTIVE applicationId (namespace + flavor/build-type
                    // suffixes), not the bare namespace — that's what the installed app is + reports at runtime.
                    // App-log capture isn't started here: it's configured on project open (over all the project's
                    // app IDs), so logs are captured whether the app is launched from here OR the device launcher.
                    val launchPkg = AndroidVariants.select(module, variant)
                        ?.let { AndroidVariants.applicationId(facet, it) } ?: facet.namespace
                    val project = ctx.projectOf(module)
                        ?: return fail("Internal error: no project for module '${module.name}'.")
                    // Installed on this device when the installer has no other to pick: dex for it, not for the minSdk.
                    val request = BuildRequest(listOf(module.id), VariantSelector(variant), BuildGoal.ASSEMBLE)
                    val graph =
                        if (installer.choosesTarget) android.createBuildGraph(project, request, buildContext())
                        else android.createRunGraph(project, request, buildContext())
                    val apk = AndroidBuildSystem.signedApkPath(module, variant)
                    // A plugin module installs like any app, but what happens next is different: the IDE
                    // reads installed plugins once at startup, so the newly installed code is not live until
                    // the next launch. Say so at the point the user is looking, rather than leaving them to
                    // wonder why nothing changed.
                    val isPlugin = PluginProject.isPluginModule(module)
                    val label = if (isPlugin) "Install plugin" else "Run"
                    // A plugin can join the run (a Flutter app's hot reload): extras on the launch intent, then a
                    // session of its own in the Run console once the app is up. The first that answers takes part.
                    val participant = if (isPlugin) null else ctx.platform.extensions.extensions(ANDROID_RUN_PARTICIPANT_EP)
                        .firstNotNullOfOrNull { p -> runCatching { p.launchExtras(module, variant) }.getOrNull()?.let { p to it } }
                    val participantIo = participant?.let { (p, _) ->
                        val sessionId = runConsoleSeq.incrementAndGet()
                        RunProgramIo(sessionId, module.name, p.consoleTitle).also { io ->
                            currentRunIo = io
                            _runConsole.value = RunConsoleUi(sessionId, module.name, p.consoleTitle)
                        }
                    }
                    // On a successful build, install + launch (the OS shows its own install-confirmation).
                    launch(
                        module.name,
                        graph,
                        "> $label $variant · ${module.name}",
                        firstBuildDexBanner(module, variant),
                        onComplete = if (participantIo != null) ::finalizeRunConsole else null,
                    ) { log ->
                        val launched = installer.installAndLaunch(apk, launchPkg, target, participant?.second.orEmpty(), log)
                        if (participant != null && participantIo != null && launched) {
                            participant.first.afterLaunch(module, variant, participantIo, log)
                        }
                        if (isPlugin && launched) {
                            log("After installation, open Settings > Plugins to check the plugin status.")
                        }
                    }
                }

                // Not one of the host's own ids: hand it to whoever contributed it (a plugin build system for
                // this project, or a RunTaskProvider). Its graph runs through the same executor and console.
                else -> {
                    val debugged = if (RunGutter.isDebug(id)) {
                        contributedDebug(RunGutter.runOf(id)) ?: return fail("This can't be debugged.")
                    } else null
                    val session = debugged?.second?.session
                    val (label, action) = debugged?.let { it.first to it.second.action }
                        ?: contributedAction(id) ?: return fail("Unknown task: $id")
                    // A contributor running an interactive program asked for the Run console: open the same
                    // session a built-in console run gets and hand its I/O to the graph before it starts.
                    val console = action.console
                    if (console != null) {
                        val sessionId = runConsoleSeq.incrementAndGet()
                        val io = RunProgramIo(sessionId, label, console.title)
                        currentRunIo = io
                        _runConsole.value = RunConsoleUi(sessionId, label, console.title)
                        console.io = io
                    }
                    session?.let(ctx.debuggers::started)
                    launch(
                        label,
                        action.graph,
                        action.header,
                        action.banner,
                        onComplete = if (console == null && session == null) null else { succeeded ->
                            session?.let(ctx.debuggers::finished)
                            if (console != null) finalizeRunConsole(succeeded)
                        },
                        onSuccess = action.onSuccess
                    )
                }
            }
        } catch (e: CyclicTaskDependencyException) {
            fail("Build configuration error — cyclic task dependency: ${e.cycle.joinToString(" → ") { it.value }}")
        } catch (e: Throwable) {
            fail("Couldn't start the build: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** Run the default task (first of [runTasks]) — the plain Run button + existing callers. */
    override fun runBuild() {
        val first =
            runTasks().firstOrNull { it.id != RunGutter.CLEAN_PROJECT } ?: return fail("Nothing to run or assemble in this project.")
        runTask(first.id)
    }

    /**
     * The Clean project task: deletes every module's build directory and the task fingerprints, so the next
     * build runs every step again. Library downloads, the shared library dex cache and the indexes stay.
     *
     * A build directory is deleted only when it lies inside the project and holds none of the module's own
     * folders: a module whose output was pointed at its own directory keeps its sources.
     */
    private fun cleanProject() {
        if (!claimPrepared()) return
        val started = System.currentTimeMillis()
        val root = ctx.store.rootPath.toAbsolutePath().normalize()
        val lines = mutableListOf(logLine("> Clean project"))
        val targets = LinkedHashSet<Path>()
        for (module in ctx.modules()) {
            val dir = runCatching { buildDir(module).toAbsolutePath().normalize() }.getOrNull() ?: continue
            val owned = buildList {
                add(Paths.get(module.dir.path))
                // A generated or excluded root is the build's own output, so it may sit in the build directory.
                module.sourceSets.forEach { set ->
                    set.contentRoots
                        .filter { r -> ContentRole.GENERATED !in r.roles && ContentRole.EXCLUDED !in r.roles }
                        .forEach { add(Paths.get(it.dir.path)) }
                }
            }.map { it.toAbsolutePath().normalize() }
            if (!dir.startsWith(root) || dir == root || owned.any { it.startsWith(dir) }) {
                lines += logLine("Skipped ${root.relativize(dir)}: it holds the module's own files.", UiLogLevel.Warn)
                continue
            }
            targets.add(dir)
        }
        targets.add(root.resolve(".platform/caches/build"))
        var deleted = 0
        var bytes = 0L
        var failures = 0
        for (dir in targets) {
            if (!Files.isDirectory(dir)) continue
            val size = runCatching { treeSize(dir) }.getOrDefault(0L)
            val ok = runCatching { dir.toFile().deleteRecursively() }.getOrDefault(false)
            if (ok) {
                deleted++
                bytes += size
                lines += logLine("Deleted ${root.relativize(dir)}")
            } else {
                failures++
                lines += logLine("Couldn't delete all of ${root.relativize(dir)}", UiLogLevel.Error)
            }
        }
        lines += logLine(
            if (deleted == 0 && failures == 0) "Nothing to clean."
            else "Cleaned $deleted folder(s), ${formatBytes(bytes)} freed. The next build starts from scratch.",
        )
        // Appended to the Running state's log rather than replacing it: the `:build` daemon streams the log to
        // the IDE by count from the moment it sees Running, so a replaced, shorter log would lose its first lines.
        // No BuildEvent either: nothing was built, and plugins hear of builds, not of a clean.
        _buildState.update {
            it.copy(
                status = if (failures == 0) RunStatus.Succeeded else RunStatus.Failed,
                log = (if (it.status == RunStatus.Running) it.log else emptyList()) + lines,
                elapsedMs = System.currentTimeMillis() - started,
            )
        }
    }

    private fun treeSize(dir: Path): Long = Files.walk(dir).use { paths ->
        paths.filter { Files.isRegularFile(it) }.mapToLong { runCatching { Files.size(it) }.getOrDefault(0L) }.sum()
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> "%.1f MB".format(bytes / (1L shl 20).toDouble())
        bytes >= 1L shl 10 -> "%.0f KB".format(bytes / (1L shl 10).toDouble())
        else -> "$bytes B"
    }

    /**
     * Make kotlin-stdlib a resolvable dependency of every Kotlin module, sourced from the bundled jar (never
     * the host runtime; see [BundledKotlinStdlib]). Extracts the bundled stdlib to a stable workspace path,
     * registers it once as the `kotlin-stdlib` workspace library, and adds an `implementation` dependency to
     * each module that has `.kt` sources but doesn't already declare it, so the stdlib flows onto both the
     * compile and the run/dex classpaths through the normal classpath machinery (link and run). Idempotent;
     * a no-op for Java-only projects.
     */

    private fun fail(message: String) {
        if (!claimPrepared()) return // stopped while preparing: Stop already said so
        _buildState.value = BuildState(
            RunStatus.Failed,
            "",
            emptyList(),
            listOf(logLine(message, UiLogLevel.Error)),
            elapsedMs = 0
        )
        // A pre-start failure (bad config, missing tool) never produced a diagnostic, so bucket it accordingly.
        publishBuild(
            BuildEvent.Finished(
                module = "",
                succeeded = false,
                failureKind = BuildFailureKind.NO_DIAGNOSTIC,
                message = message
            )
        )
        finalizeRunConsole(succeeded = false) // unstick a run console if a run failed before its program started
    }

    /**
     * The first-build dex notice, or null. The shared library-dex cache (the dir [androidBuild] dexes into)
     * is empty on a machine's first Android build, so every library is dexed from scratch — the slow part of
     * a cold build. We reassure the user the next build reuses the cache, but only when there are enough
     * libraries that dexing is actually felt; a tiny app dexes fast and the notice would just be noise.
     *
     * A minified [variant] gets no notice: R8 dexes the whole app itself and never fills the library dex
     * cache, so the notice would claim a first build on every release build, and the next one is no faster.
     */
    private fun firstBuildDexBanner(module: Module, variant: String? = null): String? {
        if (variant != null && minifies(module, variant)) return null
        val depCount = runCatching {
            module.classpath(DependencyScope.RUNTIME_ONLY).entries.count { it.kind == ClasspathEntryKind.LIBRARY }
        }.getOrDefault(0)
        val notes = ArrayList<String>()
        val dexCache = (ctx.sharedCachesRoot ?: ctx.store.rootPath).resolve("caches").resolve("dex")
        if (depCount >= FIRST_BUILD_DEX_BANNER_THRESHOLD && !dexCacheHasEntries(dexCache)) {
            notes += "First build — dexing $depCount libraries from scratch (there's no dex cache yet), so this " + "build is slower than usual. The next build reuses the cached dex and will be much faster."
        }
        // Desugaring hint: below API 26, D8 must desugar every library on-device and the library dex cache is
        // keyed by the whole classpath, so a big (e.g. Compose) project re-dexes all its libraries whenever a
        // dependency changes. At minSdk 26+ desugaring is off and each library dexes once into a reusable
        // cross-project bucket. Surfaced once per build so the user can weigh raising minSdk.
        val minSdk = module.facets.get(AndroidFacet.KEY)?.minSdk
        if (minSdk != null && minSdk in 21..25 && depCount >= FIRST_BUILD_DEX_BANNER_THRESHOLD) {
            notes += "This module's minSdk is $minSdk. Below API 26, on-device dexing must desugar the whole " + "library classpath, which is significantly slower and re-dexes every library when dependencies " + "change. If your app can require API 26+, raising minSdk makes library dexing far faster and cacheable."
        }
        return notes.takeIf { it.isNotEmpty() }?.joinToString("\n\n")
    }

    /** Whether [variant] of [module] is built through R8 (`minifyEnabled`) rather than D8 library dexing. */
    private fun minifies(module: Module, variant: String): Boolean {
        val facet = module.facets.get(AndroidFacet.KEY) ?: return false
        val v = AndroidVariants.select(module, variant) ?: return false
        return facet.buildType(v.buildTypeName)?.minifyEnabled == true
    }

    /** Whether the shared dex cache already holds any dexed output (so a build isn't the cold first one). */
    private fun dexCacheHasEntries(dir: Path): Boolean = Files.isDirectory(dir) && runCatching {
        Files.walk(dir).use { s -> s.anyMatch { it.toString().endsWith(".dex") } }
    }.getOrDefault(false)

    /**
     * Arm the background library-dex warm (see [dexWarmJob]), replacing any previously armed one. Runs on the
     * publishing thread, so it stays a coroutine launch and nothing else: the opt-in check, the SDK probe behind
     * [androidBuild] and every filesystem touch happen inside the job, after the delay.
     *
     * The pref is read INSIDE the job rather than here. [ctx.projectPref] parses the project properties file, and
     * this is armed from every model change — most of which arrive in bursts while a build publishes — so reading
     * it on the publishing thread would charge every project a file read per change for a feature that is off by
     * default and would never run. Reading it late also means toggling the pref takes effect without a restart.
     */
    private fun scheduleDexWarm() {
        val previous = dexWarmJob
        dexWarmJob = buildScope.launch {
            previous?.cancelAndJoin()
            delay(DEX_WARM_DELAY_MS)          // let a burst of commits (and the resolution behind them) settle
            if (ctx.projectPref(DEX_WARM_PREF) != "true") return@launch
            if (buildJob?.isActive == true) return@launch
            try {
                warmLibraryDexCaches()
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                // Warming is best-effort: it makes a later build faster and can never make one incorrect, so a
                // failure here is a log line, not a user-visible error.
                memLog.info("dex warm: skipped (${t.message ?: t.javaClass.simpleName})")
            }
        }
    }

    /** Dex each Android module's not-yet-dexed libraries into the shared cache, newest interruption wins. */
    private suspend fun warmLibraryDexCaches() {
        val android = androidBuild ?: return
        val warmRoot = (ctx.sharedCachesRoot ?: ctx.store.rootPath).resolve("caches").resolve("dex-warm")
        for (module in ctx.modules()) {
            if (module.facets.get(AndroidFacet.KEY) == null) continue
            if (unresolvedBlocker(module) != null) continue      // its classpath isn't resolved yet; nothing to dex
            if (buildJob?.isActive == true) return               // a real build took over; it warms the cache itself
            val variant = ctx.activeVariant(module)
            val dexed = android.warmLibraryDexCache(
                module, variant, warmRoot.resolve(module.name),
                log = { memLog.info("dex warm ${module.name}: $it") },
                checkCanceled = {
                    if (buildJob?.isActive == true) throw kotlinx.coroutines.CancellationException("build started")
                },
            )
            if (dexed > 0) {
                memLog.info("dex warm: ${module.name} $variant — dexed $dexed library(ies) into the shared cache")
            }
        }
    }

    /** Stream [graph] execution into [buildState] (shared by run + assemble). [onSuccess] (e.g. install +
     *  launch an APK) runs after a successful build, receiving the console log appender. [onComplete] runs
     *  when the build finishes normally (success or failure, not cancellation), with the outcome. */
    /**
     * Report the build plugins skipped while assembling this graph, as WARNING diagnostics and log lines on
     * the run that is starting. Drained, so a message is reported once and does not follow later builds.
     */
    private fun drainExtensionWarnings(taskCtx: SimpleTaskContext) {
        val pending = synchronized(extensionWarnings) {
            if (extensionWarnings.isEmpty()) return
            extensionWarnings.toList().also { extensionWarnings.clear() }
        }
        for (message in pending) {
            taskCtx.buildLog.log(BuildLogEntry(message, BuildLogLevel.WARN))
            taskCtx.diagnostics.report(
                BuildDiagnostic(severity = BuildSeverity.WARNING, message = message, source = "build")
            )
        }
    }

    /**
     * Held from a prepared Run's claim until its [buildJob] exists, and by [stopBuild]: the preparation runs on
     * [prepareThread] and Stop on the UI thread, and a Stop landing between the two would cancel nothing and be
     * overwritten by the build's Running.
     */
    private val startLock = Any()

    private fun launch(
        moduleName: String,
        graph: TaskGraph,
        header: String,
        banner: String? = null,
        onComplete: ((succeeded: Boolean) -> Unit)? = null,
        onSuccess: (suspend (log: (String) -> Unit) -> Unit)? = null,
    ): Unit = synchronized(startLock) {
        if (!claimPrepared()) {
            finalizeRunConsole(succeeded = false) // close the console session this run opened
            return
        }
        launchClaimed(moduleName, graph, header, banner, onComplete, onSuccess)
    }

    private fun launchClaimed(
        moduleName: String,
        graph: TaskGraph,
        header: String,
        banner: String?,
        onComplete: ((succeeded: Boolean) -> Unit)?,
        onSuccess: (suspend (log: (String) -> Unit) -> Unit)?,
    ) {
        // A build the user asked for outranks the background dex warm: stop it so the two aren't competing for the
        // same cores, heap and dex cache. Cancellation lands between libraries, and the build's own dexing reuses
        // whatever the warm already banked.
        dexWarmJob?.cancel()
        val order = graph.topologicalLevels().flatten()
            .map { BuildStepUi(it.name.value, StepStatus.Pending) }
        _buildState.value = BuildState(
            RunStatus.Running,
            moduleName,
            order,
            listOf(logLine(header)),
            elapsedMs = 0,
            banner = banner
        )
        publishBuild(BuildEvent.Started(moduleName, order.map { it.name }))
        val start = System.currentTimeMillis()
        // Phase-0 build-process-isolation instrumentation (docs/build-process-isolation.md): track this
        // build/run's heap peak so we can see how close a build comes to the OOM ceiling and compare it
        // against the project-open peak — the comparison that justifies (or not) a separate build process.
        val peak = PeakHeap().also { it.record() }
        memLog.info("build '$header' start: ${MemSample.now().fmt()}")
        val ctx = SimpleTaskContext(
            onLog = { e -> _buildState.update { it.copy(log = it.log + e.toUi()) } },
            onDiagnostic = { d -> _buildState.update { it.copy(diagnostics = it.diagnostics + d.toUi()) } },
        )
        buildCtx = ctx
        // Anything a build plugin did wrong while this graph was being assembled, now that there is a console.
        drainExtensionWarnings(ctx)
        // Arm the run-time guard for this run: fresh per-run decisions + this engine's broker. Only the
        // interpreter run consults it (its bridge mediates sensitive calls); other graphs never touch it.
        permissionPolicy.resetRun(); _permissionRequest.value = null
        Guards.broker = permissionBroker
        // Tasks currently in-flight (maxParallel=2). The heap heartbeat names these so a process-killing OOM
        // leaves a logcat trail pinning which task was at the ceiling — the finally summary never runs then.
        val runningTasks = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val exec = TaskExecutorImpl(buildCache, onEvent = { name, status ->
            peak.record() // sample at each task-status change, in addition to the periodic sampler below
            // Log heap as each task STARTS so a clean build's timeline names the task that pegs the ceiling
            // (cold kotlinc vs D8 vs R8) — tells us whether process isolation alone suffices or the task's
            // own peak must also be cut. Phase-0 instrumentation; see docs/build-process-isolation.md.
            if (status == TaskStatus.Running) {
                runningTasks.add(name.value)
                memLog.info(
                    "task ${name.value}: ${
                        MemSample.now().fmt()
                    } (peak-so-far ${peak.peak().usedMb}MB)"
                )
            } else runningTasks.remove(name.value) // any terminal status clears it
            _buildState.update { st ->
                st.copy(steps = st.steps.map {
                    if (it.name == name.value) it.copy(
                        status = mapStatus(
                            status
                        )
                    ) else it
                })
            }
        })
        buildJob = buildScope.launch {
            val memSampler = launch {
                var ticks = 0
                while (isActive) {
                    peak.record()
                    // Periodic heartbeat (≈ every MEM_SAMPLE_INTERVAL_MS × MEM_HEARTBEAT_EVERY_SAMPLES ms):
                    // names the in-flight task(s) so a hard OOM that kills the process mid-task still leaves a
                    // logcat trail whose last `heap [...]` line pins the task at the ceiling and its heap.
                    if (ticks % MEM_HEARTBEAT_EVERY_SAMPLES == 0 && runningTasks.isNotEmpty()) {
                        memLog.info(
                            "heap [${runningTasks.joinToString(",")}]: ${
                                MemSample.now().fmt()
                            } (peak ${peak.peak().usedMb}MB)"
                        )
                    }
                    ticks++
                    delay(MEM_SAMPLE_INTERVAL_MS)
                }
            }
            val outcome = try {
                exec.execute(graph, ctx, maxParallel = 2)
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (e: Throwable) {
                // The executor reports per-task failures itself; this only catches anything that still escaped,
                // so the build never ends as a silent failure with an empty log.
                ctx.buildLog.log(
                    BuildLogEntry(
                        "Build failed: ${e.message ?: e.toString()}", BuildLogLevel.ERROR
                    )
                )
                null
            } finally {
                // Record the peak on every exit path (success / failure / cancel) so the build_result analytics
                // and the log reflect the build that just ran, never a stale prior peak.
                memSampler.cancel()
                lastBuildPeak = peak.peak()
                memLog.info("build '$header' peak: ${peak.peak().fmt()}")
            }
            Guards.broker = null
            _permissionRequest.value = null
            val succeeded = outcome?.succeeded == true
            // The build's own time, taken before the post-build step: installing can wait minutes on the user
            // (the "Install unknown apps" screen), and that read as a 13 minute build of up-to-date tasks.
            val elapsed = System.currentTimeMillis() - start
            // The line that tells the user how it went, in the shape every build tool closes with. Without
            // it a finished build just stops producing output and the verdict lives only in the header pill.
            _buildState.update { st ->
                st.copy(log = st.log + buildVerdict(succeeded, elapsed, st.diagnostics))
            }
            if (succeeded && onSuccess != null) {
                runCatching {
                    onSuccess { line ->
                        _buildState.update { st ->
                            st.copy(
                                log = st.log + logLine(
                                    line
                                )
                            )
                        }
                    }
                }.onFailure {
                    ctx.buildLog.log(
                        BuildLogEntry(
                            "post-build step failed: ${it.message}", BuildLogLevel.ERROR
                        )
                    )
                }
            }
            _buildState.update {
                it.copy(
                    status = if (succeeded) RunStatus.Succeeded else RunStatus.Failed,
                    elapsedMs = elapsed,
                )
            }
            val finalState = _buildState.value
            publishBuild(
                BuildEvent.Finished(
                    module = moduleName,
                    succeeded = succeeded,
                    failureKind = if (succeeded) null else BuildFailureKind.classify(
                        finalState.diagnostics, finalState.log
                    ),
                    message = if (succeeded) null else finalState.log.lastOrNull { it.level == UiLogLevel.Error }?.message,
                )
            )
            onComplete?.invoke(succeeded)
        }
    }

    /** Cancel an in-progress build/run. */
    override fun stopBuild(): Unit = synchronized(startLock) {
        val wasPreparing = preparing.getAndSet(0) != 0L
        buildCtx?.canceled = true
        currentRunIo?.input?.close() // EOF a program blocked reading stdin, before we interrupt its thread
        buildJob?.cancel()
        pendingAnswer?.offer(UiPermissionDecision.DENY) // unblock a program waiting on a permission prompt
        Guards.broker = null
        _permissionRequest.value = null
        finalizeRunConsole(succeeded = false) // the cancelled coroutine skips launch's onComplete
        // The cancelled build coroutine skips launch's completion block, so publish the terminal event here.
        val wasRunning = _buildState.value.status == RunStatus.Running
        _buildState.update {
            if (it.status == RunStatus.Running) it.copy(
                status = RunStatus.Failed, stopped = true, log = it.log + logLine("Stopped.", UiLogLevel.Warn)
            ) else it
        }
        if (wasRunning && !wasPreparing) {
            publishBuild(
                BuildEvent.Finished(
                    module = _buildState.value.moduleName,
                    succeeded = false,
                    failureKind = null,
                    message = "Stopped."
                )
            )
        }
    }

    /** A build-engine [BuildDiagnostic] → the UI DTO (paths/ids as plain strings for the surface-agnostic UI). */
    private fun BuildDiagnostic.toUi(): BuildDiagnosticUi = BuildDiagnosticUi(
        severity = when (severity) {
            BuildSeverity.ERROR -> UiSeverity.Error
            BuildSeverity.WARNING -> UiSeverity.Warning
            BuildSeverity.INFO -> UiSeverity.Info
        },
        message = message,
        kind = kind.id,
        source = source,
        file = location?.path,
        line = location?.line ?: -1,
        column = location?.column ?: -1,
        detail = detail,
        task = task?.value,
    )

    /** A host-side build-log line: stamps the current wall-clock time + a formatted label for the console. */
    private fun logLine(
        message: String, level: UiLogLevel = UiLogLevel.Info, task: String? = null
    ): BuildLogLine {
        val ms = System.currentTimeMillis()
        return BuildLogLine(message, level, task, buildLogTimeLabel(ms), ms)
    }

    /** A build-engine [BuildLogEntry] → the UI log row (level mapped, task as a string, time formatted). */
    private fun BuildLogEntry.toUi(): BuildLogLine {
        val ms = if (timestampMs != 0L) timestampMs else System.currentTimeMillis()
        val mapped = when (level) {
            BuildLogLevel.DEBUG -> UiLogLevel.Debug
            BuildLogLevel.INFO -> UiLogLevel.Info
            BuildLogLevel.WARN -> UiLogLevel.Warn
            BuildLogLevel.ERROR -> UiLogLevel.Error
        }
        return BuildLogLine(
            message, inferLevel(message, mapped), task?.value, buildLogTimeLabel(ms), ms
        )
    }

    /**
     * Last-resort level for an untyped INFO line, for output that reaches the console without having been
     * levelled at the source — a build plugin that only calls `ctx.logger()`, or a program's own stdout.
     *
     * Deliberately narrow: it matches only the prefixes a tool uses to *declare* a severity (kotlinc's
     * `e:`/`w:`, the GNU/aapt2 `error:`/`warning:`). It used to also flag any line merely *containing*
     * "error:" or "exception", or starting with "failed" — which painted stack frames, file paths with the
     * word "error" in them, and a task's own "…Exception handler…" chatter red. The build's own tools now
     * report their severity through `BuildLogEntry.level`, so guessing is the exception, not the rule.
     */
    private fun inferLevel(message: String, declared: UiLogLevel): UiLogLevel {
        if (declared != UiLogLevel.Info) return declared
        val l = message.trimStart().lowercase()
        return when {
            l.startsWith("e:") || l.startsWith("error:") -> UiLogLevel.Error
            l.startsWith("w:") || l.startsWith("warning:") -> UiLogLevel.Warn
            else -> UiLogLevel.Info
        }
    }

    /**
     * The build's closing line: `BUILD SUCCESSFUL in 12.4s`, or the failure with what it cost the user.
     * Counts come from the structured diagnostics, so they match the Problems tab exactly.
     */
    private fun buildVerdict(
        succeeded: Boolean,
        elapsedMs: Long,
        diagnostics: List<BuildDiagnosticUi>,
    ): BuildLogLine {
        val errors = diagnostics.count { it.severity == UiSeverity.Error }
        val warnings = diagnostics.count { it.severity == UiSeverity.Warning }
        val counts = listOfNotNull(
            errors.takeIf { it > 0 }?.let { "$it error${if (it == 1) "" else "s"}" },
            warnings.takeIf { it > 0 }?.let { "$it warning${if (it == 1) "" else "s"}" },
        ).joinToString(", ")
        val verdict = if (succeeded) "BUILD SUCCESSFUL" else "BUILD FAILED"
        val text = "$verdict in ${formatElapsed(elapsedMs)}" + if (counts.isEmpty()) "" else " — $counts"
        return logLine(text, if (succeeded) UiLogLevel.Info else UiLogLevel.Error)
    }

    /** `12.4s` / `2m 05s` — the same shape the `codeassist` CLI closes with. */
    private fun formatElapsed(ms: Long): String =
        if (ms < 60_000) "%.1fs".format(ms / 1000.0) else "%dm %02ds".format(ms / 60_000, ms % 60_000 / 1000)

    private fun AppLogSnapshot.toUi(): AppLogUi = AppLogUi(
        lines = entries.map { it.toUi() }, connected = connected, packageName = packageName
    )

    private fun AppLogEntry.toUi(): AppLogLineUi = AppLogLineUi(
        message = message,
        level = when (level) {
            AppLogLevel.VERBOSE, AppLogLevel.DEBUG -> UiLogLevel.Debug
            AppLogLevel.INFO -> UiLogLevel.Info
            AppLogLevel.WARN -> UiLogLevel.Warn
            AppLogLevel.ERROR -> UiLogLevel.Error
        },
        tag = tag,
        pid = pid,
        tid = tid,
        timeLabel = buildLogTimeLabel(timestampMs),
        timestampMs = timestampMs,
    )

    /** Local time-of-day label (HH:mm:ss.SSS) for a build-log line's epoch-millis timestamp. */
    private fun buildLogTimeLabel(ms: Long): String = runCatching {
        java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()).toLocalTime()
            .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss.SSS"))
    }.getOrDefault("")

    private fun mapStatus(status: TaskStatus): StepStatus = when (status) {
        TaskStatus.Running -> StepStatus.Running
        TaskStatus.Succeeded -> StepStatus.Done
        TaskStatus.UpToDate -> StepStatus.UpToDate
        TaskStatus.NoSource -> StepStatus.NoSource
        TaskStatus.Failed -> StepStatus.Failed
        TaskStatus.Blocked -> StepStatus.Skipped
    }

    /** A build-blocking message when [module] (or a module it depends on) has unresolved declared dependencies,
     *  else null. A build can't succeed against a missing classpath, so we refuse with a clear, actionable why. */
    /** The host's sandbox IDE for trying a plugin build, or null where there is none (desktop, tests). */
    private fun pluginSandbox(): dev.ide.core.PluginSandbox? =
        runCatching { ctx.store.workspace.serviceOrNull(dev.ide.core.PLUGIN_SANDBOX) }.getOrNull()

    private fun unresolvedBlocker(module: Module): String? {
        val bad = ctx.moduleBuildClosure(module)
            .flatMap { m -> ctx.dependencies.declaredUnresolved(m).map { m.name to it } }
        if (bad.isEmpty()) return null
        val lines = bad.joinToString("\n") { (mod, coord) -> "  • $coord  ($mod)" }
        val n = bad.size
        return "Can't build: $n declared ${if (n == 1) "dependency is" else "dependencies are"} unresolved.\n" + "$lines\nResolve them first: tap Retry on the dependency banner (check your internet connection), or open the Dependencies screen."
    }

    /** The entry point to launch for console [module]: the user-configured Run override if set (carrying the
     *  instance/static flag from a matching detected entry when known), else the first auto-detected entry
     *  point in its sources (Java mains before Kotlin). Null when neither exists. With [live], the sources are
     *  scanned on disk rather than via the index — for the programmatic run-and-capture path, whose sources are
     *  written straight to disk, so a stale index entry can't misname the class to launch. */
    private fun runnableMainFor(module: Module, live: Boolean = false): RunTarget? {
        val detected =
            if (live) MainClassDetection.detectLive(ctx, module) else MainClassDetection.detect(
                ctx, module
            )
        val override = ctx.mainClassOverride(module)
        if (override != null) return detected.firstOrNull { it.mainClass == override } ?: RunTarget(
            override, instance = false
        )
        return detected.firstOrNull()
    }

    /**
     * Compile [moduleName] and run its detected `main`, capturing stdout + exit code + compile-error
     * diagnostics — a self-contained, synchronous variant of [runTask] for programmatic callers (the Learn
     * exercise checker). It reuses the same interpreter run graph ([JavaBuildSystem.createInterpretRunGraph])
     * but with a buffering [ProgramIo] and does NOT touch the
     * interactive [buildState]/[runConsole] flows. [stdin] is fed to the program then EOF'd; the run is
     * bounded by [timeoutMs]. The run sandbox is auto-allowed for the duration so a lesson snippet never
     * blocks on a permission prompt.
     */
    override suspend fun runAndCapture(
        moduleName: String, stdin: String, timeoutMs: Long
    ): RunCapture {
        ctx.flushOpenDocuments()
        runCatching { ctx.ensureKotlinStdlib() }
        val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return RunCapture(
            false,
            false,
            "",
            null,
            listOf("No module '$moduleName'.")
        )
        // Detect the main from the just-flushed disk sources, not the index: this path writes the module's
        // sources directly (the Learn checker overwrites its `Main` per exercise), so the persisted index can
        // still name a since-deleted class ("Could not find or load main class com.example.app.Main").
        val target = runnableMainFor(module, live = true) ?: return RunCapture(
            false, false, "", null, listOf("No runnable main() found in ${module.name}.")
        )
        unresolvedBlocker(module)?.let { return RunCapture(false, false, "", null, listOf(it)) }
        val project = ctx.projectOf(module) ?: return RunCapture(
            false,
            false,
            "",
            null,
            listOf("No project for ${module.name}.")
        )

        val io = CaptureProgramIo(stdin)
        val graph = buildSystem.createInterpretRunGraph(
            project,
            module,
            target.mainClass,
            ctx.programInterpreter,
            programIo = io,
            instanceMain = target.instance
        )

        val diags = java.util.Collections.synchronizedList(mutableListOf<String>())
        val taskCtx = SimpleTaskContext(
            onDiagnostic = { d -> if (d.severity == BuildSeverity.ERROR) diags.add(diagLine(d)) },
        )
        val exec = TaskExecutorImpl(buildCache)
        val prevBroker = Guards.broker
        Guards.broker = AllowAllBroker
        val timedOut: Boolean
        try {
            timedOut = withContext(Dispatchers.IO) {
                withTimeoutOrNull(timeoutMs) {
                    exec.execute(
                        graph, taskCtx, maxParallel = 2
                    )
                } == null
            }
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Throwable) {
            Guards.broker = prevBroker
            io.close()
            return RunCapture(
                io.started, io.exited, io.output(), io.exitCode, diags + (e.message ?: e.toString())
            )
        } finally {
            if (Guards.broker === AllowAllBroker) Guards.broker = prevBroker
            io.close()
        }
        val extra =
            if (timedOut && !io.exited) listOf("The program didn't finish within ${timeoutMs / 1000}s.") else emptyList()
        return RunCapture(io.started, io.exited, io.output(), io.exitCode, diags + extra)
    }

    /** A build-engine diagnostic → a compact one-line message (with location when known). */
    private fun diagLine(d: BuildDiagnostic): String {
        val loc = d.location
        val where =
            loc?.let { "${Paths.get(it.path).fileName}${if (it.line > 0) ":${it.line}" else ""}: " }
                ?: ""
        return where + d.message
    }

    /** A [ProgramIo] that buffers stdout, feeds a canned [stdinText] then EOFs, and records lifecycle. */
    private class CaptureProgramIo(stdinText: String) : ProgramIo {
        private val buf = StringBuilder()
        private val stdinStream =
            java.io.ByteArrayInputStream(stdinText.toByteArray(Charsets.UTF_8))

        @Volatile
        var started = false; private set

        @Volatile
        var exited = false; private set

        @Volatile
        var exitCode: Int? = null; private set
        override val stdin: InputStream get() = stdinStream
        override fun stdout(text: String) {
            synchronized(buf) { if (buf.length < CAPTURE_MAX) buf.append(text) }
        }

        override fun started() {
            started = true
        }

        override fun exited(code: Int) {
            exited = true; exitCode = code
        }

        fun output(): String = synchronized(buf) { buf.toString() }
        fun close() {
            runCatching { stdinStream.close() }
        }
    }

    /** Allow every guarded call — a learning snippet the user typed runs in a trusted sandbox, never prompts. */
    private object AllowAllBroker : PermissionBroker {
        override fun check(category: GuardCategory, detail: String): Boolean = true
    }

    override fun dispose() {
        // Unblock any in-flight run (a program reading stdin / waiting on a permission prompt) and don't
        // leave this disposed engine's broker installed process-wide.
        currentRunIo?.input?.close()
        pendingAnswer?.offer(UiPermissionDecision.DENY)
        if (Guards.broker === permissionBroker) Guards.broker = null
        runCatching { dexWarmConnection.dispose() }
        buildScope.cancel()
    }

    private companion object {
        /** Below this many library deps, dexing is quick enough that the first-build notice is just noise. */
        private const val FIRST_BUILD_DEX_BANNER_THRESHOLD = 8

        /** Project pref that turns the background library-dex warm ON (`"true"`); OFF by default. It costs CPU
         *  after a dependency change, which a user on battery may not want to spend ahead of a build — and while
         *  it was on by default it doubled build times on projects where it overlapped a build, so it stays
         *  opt-in until the overlap is measured on a device rather than an emulator. */
        private const val DEX_WARM_PREF = "build.dexWarm"

        /** How long after the last model/library change the warm starts. Long enough that a project open (many
         *  commits, then the finished resolution) arms it once, and that a user who immediately hits Run gets the
         *  machine to themselves. */
        private const val DEX_WARM_DELAY_MS = 15_000L

        /** Short: the point of prefetching is to finish before a build the user may start right after resolving. */
        private const val DEX_PREFETCH_DELAY_MS = 2_000L

        /** Coalesce console output into chunks up to this size; cap the retained transcript so an interactive
         *  program's output is otherwise unbounded. */
        private const val CONSOLE_CHUNK_MAX = 8192
        private const val CONSOLE_TRANSCRIPT_MAX = 1_000_000

        /** Cap the captured stdout of a [runAndCapture] run (a lesson exercise) — plenty for teaching output. */
        private const val CAPTURE_MAX = 200_000
    }
}

/**
 * Where [BuildService.startTask] prepares a Run: one thread, so two taps keep their order, at normal priority,
 * since the user is waiting on it. Shared by every engine; it exits when idle.
 */
private val prepareThread: java.util.concurrent.ExecutorService = java.util.concurrent.ThreadPoolExecutor(
    1, 1, 30, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue(),
) { r -> Thread(r, "build-prepare").apply { isDaemon = true } }.apply { allowCoreThreadTimeOut(true) }
