package dev.ide.core

import dev.ide.ui.backend.RunGutter
import dev.ide.ui.backend.keepBothName
import dev.ide.ui.backend.TestOutput
import dev.ide.analysis.ACTION_PROVIDER_EP
import dev.ide.analysis.ANALYZER_EP
import dev.ide.analysis.AnalysisEvent
import dev.ide.analysis.AnalysisProfile
import dev.ide.analysis.AnalysisTarget
import dev.ide.analysis.AnalysisTopics
import dev.ide.analysis.Analyzer
import dev.ide.analysis.AnalyzerId
import dev.ide.analysis.CaretSnapshot
import dev.ide.analysis.DIAGNOSTIC_PROVIDER_EP
import dev.ide.analysis.ProjectAnalysisScope
import dev.ide.analysis.QUICK_FIX_PROVIDER_EP
import dev.ide.analysis.WorkspaceEdit
import dev.ide.analysis.impl.AnalysisEngine
import dev.ide.analysis.impl.AnalysisEnvironment
import dev.ide.android.support.AndroidBuildConfigProvider
import dev.ide.android.support.AndroidBuildSystem
import dev.ide.android.support.AndroidFacet
import dev.ide.android.support.AndroidLibraries
import dev.ide.android.support.AndroidRClassProvider
import dev.ide.android.support.AndroidSupport
import dev.ide.android.support.AndroidVariants
import dev.ide.android.support.AndroidViewBindingProvider
import dev.ide.android.support.PreviewResourceLinker
import dev.ide.android.support.SampleAndroidProject
import dev.ide.android.support.apilevels.AndroidApiDatabase
import dev.ide.android.support.apilevels.JdkApiLevels
import dev.ide.android.support.docs.AndroidPlatformDocs
import dev.ide.android.support.index.AndroidResourceIndex
import dev.ide.android.support.index.ResourceDeclValue
import dev.ide.android.support.metadata.AndroidSdkMetadata
import dev.ide.android.support.metadata.AttrEntry
import dev.ide.android.support.metadata.AttrsXmlParser
import dev.ide.android.support.metadata.SdkMetadataCodec
import dev.ide.android.support.metadata.StyleableEntry
import dev.ide.android.support.preview.AndroidColor
import dev.ide.android.support.preview.ColorEntry
import dev.ide.android.support.preview.ColorResources
import dev.ide.android.support.preview.DrawablePreview
import dev.ide.android.support.preview.DrawablePreviewParser
import dev.ide.android.support.preview.DrawableResolver
import dev.ide.android.support.preview.ResolvedDrawable
import dev.ide.android.support.permissions.AndroidPermissionTable
import dev.ide.android.support.resources.AndroidManifestParser
import dev.ide.android.support.resources.AndroidResources
import dev.ide.android.support.resources.DrawableXmlCatalog
import dev.ide.android.support.resources.ResourceReferences
import dev.ide.android.support.resources.ResourceRepository
import dev.ide.android.support.resources.ResourceType
import dev.ide.android.support.tools.Aapt2Subprocess
import dev.ide.android.support.tools.AndroidSdk
import dev.ide.android.support.tools.KeystoreRegistry
import dev.ide.block.BLOCK_MAPPING_EP
import dev.ide.block.impl.JavaBlockMapping
import dev.ide.build.RunCapture
import dev.ide.build.ProgramInterpreter
import dev.ide.build.jvm.run.VmProgramInterpreter
import dev.ide.core.IdeServices.Companion.openStore
import dev.ide.core.actions.BuiltInActions
import dev.ide.core.services.orDefaultUnlessPreempted
import dev.ide.core.analysis.AnalyzerSourceDocs
import dev.ide.core.analysis.CompilationContexts
import dev.ide.core.analysis.IndexBackedSourceDocs
import dev.ide.core.analysis.ModuleAnalyzers
import dev.ide.core.analysis.PLAIN_TEXT_LANGUAGE
import dev.ide.core.analysis.PlainTextAnalyzer
import dev.ide.core.android.AndroidXmlContributor
import dev.ide.core.android.LayoutAttrInfo
import dev.ide.core.android.LayoutElementInfo
import dev.ide.core.android.LayoutSourceMapper
import dev.ide.core.android.ResourceCandidate
import dev.ide.core.applog.AppLogChannel
import dev.ide.core.applog.AppLogSnapshot
import dev.ide.core.applog.NoopAppLogChannel
import dev.ide.core.build.BuildRunner
import dev.ide.core.build.InProcessBuildRunner
import dev.ide.core.completion.BufferWordsContributor
import dev.ide.core.completion.CompletionEngine
import dev.ide.core.completion.CompletionOptions
import dev.ide.core.completion.CompletionStats
import dev.ide.core.completion.MemberUsageIndex
import dev.ide.core.completion.PostfixContributor
import dev.ide.core.gradle.GradleImport
import dev.ide.core.gradle.GradleKmp
import dev.ide.core.perf.MB_BYTES
import dev.ide.core.perf.MEM_SAMPLE_INTERVAL_MS
import dev.ide.core.perf.MemSample
import dev.ide.core.perf.PeakHeap
import dev.ide.core.project.SampleProject
import dev.ide.core.sdk.BundledAndroidToolchain
import dev.ide.core.sdk.SdkManagerService
import dev.ide.core.sdk.SwingApiStubs
import dev.ide.core.services.AndroidEditorFeatures
import dev.ide.core.services.AndroidResourceService
import dev.ide.core.services.ResourceSwatch
import dev.ide.core.services.BlockService
import dev.ide.core.services.BuildService
import dev.ide.core.services.ComposePreviewService
import dev.ide.core.services.DependencyService
import dev.ide.core.services.IconManagerService
import dev.ide.core.services.KotlinProgramLowering
import dev.ide.core.services.KotlinEditorService
import dev.ide.core.services.LanguageFeatureService
import dev.ide.core.services.ModuleService
import dev.ide.core.services.RefactorService
import dev.ide.core.services.AppRenameService
import dev.ide.core.services.SearchService
import dev.ide.core.services.SigningService
import dev.ide.core.settings.BuiltInSettingsPages
import dev.ide.core.sync.ExternalProjectMarker
import dev.ide.core.sync.ExternalRepositories
import dev.ide.core.sync.NoSyncProgress
import dev.ide.core.sync.ProjectSyncOutcome
import dev.ide.core.sync.ProjectSyncService
import dev.ide.core.sync.SyncSnapshot
import dev.ide.core.sync.SyncStamp
import dev.ide.core.sync.UnrecognizedProjectMarker
import dev.ide.core.templates.CalculatorSampleTemplate
import dev.ide.core.templates.JavaConsoleAppTemplate
import dev.ide.core.templates.JavaLibraryTemplate
import dev.ide.core.templates.NotesSampleTemplate
import dev.ide.core.templates.WeatherSampleTemplate
import dev.ide.decompiler.Decompiler
import dev.ide.decompiler.LibrarySources
import dev.ide.deps.ConflictPolicy
import dev.ide.index.ClassNameIndex
import dev.ide.index.ClassNameValue
import dev.ide.index.INDEX_EP
import dev.ide.index.IndexEvent
import dev.ide.index.IndexItemState
import dev.ide.index.IndexScope
import dev.ide.index.IndexService
import dev.ide.index.IndexTopics
import dev.ide.index.MemberValue
import dev.ide.index.exactAll
import dev.ide.index.impl.IndexServiceImpl
import dev.ide.lang.AnalysisResult
import dev.ide.lang.COMPILATION_CONTEXT_PROVIDER_EP
import dev.ide.lang.CacheInvalidation
import dev.ide.lang.CompilationContext
import dev.ide.lang.FILE_TYPE_EP
import dev.ide.lang.FileTypeMapping
import dev.ide.lang.JvmIndexScopeProvider
import dev.ide.lang.LANGUAGE_BACKEND_EP
import dev.ide.lang.LanguageBackend
import dev.ide.lang.LanguageId
import dev.ide.lang.ModuleCompilationContext
import dev.ide.lang.SourceAnalyzer
import dev.ide.lang.completion.COMPLETION_CONTRIBUTOR_EP
import dev.ide.lang.completion.CompletionContribution
import dev.ide.lang.completion.CompletionContributor
import dev.ide.lang.completion.CompletionParams
import dev.ide.lang.completion.CompletionResult
import dev.ide.lang.completion.CompletionTrigger
import dev.ide.lang.completion.TextEdit
import dev.ide.lang.dom.ParsedFile
import dev.ide.lang.dom.Severity
import dev.ide.lang.dom.TextRange
import dev.ide.lang.incremental.DocumentEdit
import dev.ide.lang.incremental.DocumentSnapshot
import dev.ide.lang.java.index.JavaClassLocatorIndex
import dev.ide.lang.java.index.JavaClassNamesIndex
import dev.ide.lang.java.index.JavaMainIndex
import dev.ide.lang.java.index.JavaMembersByOwnerIndex
import dev.ide.lang.java.index.JavaMembersIndex
import dev.ide.lang.java.index.JavaPackageTypesIndex
import dev.ide.lang.java.index.JavaPackagesIndex
import dev.ide.lang.java.index.JavaSourceAnnotationIndex
import dev.ide.lang.java.index.JavaSourceDocIndex
import dev.ide.lang.java.index.JavaSourceIndexer
import dev.ide.lang.java.index.JavaSourceSubtypeIndex
import dev.ide.lang.java.index.JavaSourceSymbolsIndex
import dev.ide.lang.jdt.compile.JdtBatchCompiler
import dev.ide.lang.jdt.synthetic.SyntheticJavaSource
import dev.ide.lang.kotlin.KotlinExplicitApiMode
import dev.ide.lang.kotlin.build.KotlinFacet
import dev.ide.lang.kotlin.KotlinLanguageBackend
import dev.ide.lang.kotlin.KotlinPackageRewrite
import dev.ide.lang.kotlin.KotlinSourceAnalyzer
import dev.ide.lang.kotlin.compile.BundledKotlinStdlib
import dev.ide.lang.kotlin.compile.KotlinCompilerBackend
import dev.ide.lang.kotlin.compile.KotlinJvmCompiler
import dev.ide.lang.kotlin.completion.KotlinPostfixTemplates
import dev.ide.lang.kotlin.index.BinaryAnnotationIndex
import dev.ide.lang.kotlin.index.BinarySubtypeIndex
import dev.ide.lang.kotlin.index.KotlinBuiltinCallableIndex
import dev.ide.lang.kotlin.index.KotlinBuiltinsIndex
import dev.ide.lang.kotlin.index.KotlinCallableIndex
import dev.ide.lang.kotlin.index.KotlinMainIndex
import dev.ide.lang.kotlin.index.KotlinPackageDeclIndex
import dev.ide.lang.kotlin.index.KotlinSourceAnnotationIndex
import dev.ide.lang.kotlin.index.KotlinSourceCallableIndex
import dev.ide.lang.kotlin.index.KotlinSourceDocIndex
import dev.ide.lang.kotlin.index.KotlinSourceSubtypeIndex
import dev.ide.lang.kotlin.index.KotlinTypeShapeIndex
import dev.ide.lang.kotlin.interp.ResolvedClass
import dev.ide.lang.kotlin.interp.ResolvedFunction
import dev.ide.lang.kotlin.synthetic.KotlinLightClasses
import dev.ide.lang.kotlin.synthetic.KotlinSyntheticClassProvider
import dev.ide.lang.resolve.ApiLevelContext
import dev.ide.lang.resolve.PermissionContext
import dev.ide.lang.resolve.SourceDocProvider
import dev.ide.lang.resolve.orElse
import dev.ide.lang.signature.SignatureHelp
import dev.ide.lang.signature.SignatureHelpRequest
import dev.ide.lang.signature.SignatureHelpTrigger
import dev.ide.lang.synthetic.SYNTHETIC_CLASS_EP
import dev.ide.lang.synthetic.SyntheticClass
import dev.ide.lang.synthetic.SyntheticClassContext
import dev.ide.lang.xml.XmlLanguageBackend
import dev.ide.lang.xml.XmlNode
import dev.ide.lang.dom.XmlNodeKinds
import dev.ide.lang.xml.XmlParsedFile
import dev.ide.lang.xml.XmlSourceAnalyzer
import dev.ide.lang.xml.formatting.XmlFormatOptions
import dev.ide.lang.xml.completion.XmlCompletion
import dev.ide.lang.xml.completion.XmlContextScanner
import dev.ide.lang.xml.edit.XmlAttributeInsert
import dev.ide.lang.xml.hints.XmlResourceValueResolver
import dev.ide.model.BuildSystemId
import dev.ide.model.ContentRole
import dev.ide.model.DependencyScope
import dev.ide.model.FacetCodecRegistry
import dev.ide.model.impl.StoreScaffold
import dev.ide.model.impl.rootPath
import dev.ide.plugin.editor.EditorDecorationContext
import dev.ide.plugin.editor.EditorDecorations
import dev.ide.plugin.impl.EditorDecorationCollector
import dev.ide.model.FileIconRegistry
import dev.ide.model.IconTarget
import dev.ide.model.LanguageLevel
import dev.ide.model.LibraryDependency
import dev.ide.model.LibraryKind
import dev.ide.model.LibraryRef
import dev.ide.model.MavenClasspath
import dev.ide.model.dedupeJarsForAndroidDex
import dev.ide.model.Module
import dev.ide.model.ModuleDependency
import dev.ide.model.ModuleId
import dev.ide.model.ModuleTypeRegistry
import dev.ide.model.PlatformKind
import dev.ide.model.Project
import dev.ide.model.ProjectTemplateRegistry
import dev.ide.model.ResourceConflict
import dev.ide.model.ResourceWrite
import dev.ide.model.SdkResolution
import dev.ide.model.contentRootsFor
import dev.ide.model.derivedOutputDirs
import dev.ide.model.impl.DefaultFileIconProvider
import dev.ide.core.kmp.KmpShapes
import dev.ide.core.kmp.KmpSwitch
import dev.ide.model.impl.ExternalModelApplier
import dev.ide.model.impl.ModelPersistence
import dev.ide.model.impl.ProjectModel
import dev.ide.model.impl.ProjectModelStore
import dev.ide.model.sync.ProjectImporter
import dev.ide.model.impl.SdkData
import dev.ide.model.impl.jdk.CorePlatformProvider
import dev.ide.model.impl.jdk.JdkSdkProvider
import dev.ide.model.module
import dev.ide.model.sync.ModelOwnership
import dev.ide.model.sync.SyncReason
import dev.ide.model.sync.SyncRequest
import dev.ide.model.sync.SyncSeverity
import dev.ide.model.template.ProjectTemplate
import dev.ide.model.template.TemplateArgs
import dev.ide.model.template.TemplateId
import dev.ide.platform.DeviceMemory
import dev.ide.platform.Disposable
import dev.ide.platform.EngineCanceledException
import dev.ide.platform.ExtensionRegistry
import dev.ide.platform.PluginId
import dev.ide.platform.SERVICE_EP
import dev.ide.platform.ServiceDescriptor
import dev.ide.platform.ServiceKey
import dev.ide.platform.ServiceScopeLevel
import dev.ide.platform.impl.PlatformCore
import dev.ide.platform.log.Log
import dev.ide.platform.settings.SETTINGS_PAGE_EP
import dev.ide.platform.settings.SettingsPage
import dev.ide.plugin.impl.ActionManager
import dev.ide.preview.LayoutPreviewResult
import dev.ide.preview.PlaceholderRenderer
import dev.ide.preview.RenderNode
import dev.ide.preview.ResourceQualifiers
import dev.ide.preview.impl.ProjectPreviewResources
import dev.ide.preview.impl.RealViewRequest
import dev.ide.preview.impl.RealViewResult
import dev.ide.preview.impl.RealViewRuntime
import dev.ide.ui.backend.IndexUiBuildStats
import dev.ide.ui.backend.IndexUiStatus
import dev.ide.ui.backend.IndexWorkItem
import dev.ide.ui.backend.IndexWorkState
import dev.ide.ui.backend.IndexerUiStat
import dev.ide.ui.backend.PreviewProgress
import dev.ide.vfs.VirtualFile
import dev.ide.vfs.local.fileFor
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.stream.Collectors
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import dev.ide.model.impl.open

/**
 * The UI-agnostic façade that wires the whole framework together: platform-core (extension registry,
 * message bus, model lock, activities), project-model-impl (the open workspace + its modules, SDK,
 * persistence), and lang-jdt (per-module analyzers + completion). The UI talks only to this.
 *
 * Each module gets one cached [SourceAnalyzer] built from a model-derived [ModuleCompilationContext],
 * so completion resolves the module's own code, the modules/projects it depends on, and the platform
 * (the workspace SDK) — all without touching the host process.
 */
/**
 * On-device Android build inputs supplied by the launcher (null on desktop): the bundled `android.jar`
 * (boot classpath + aapt2 `-I`), the app's `nativeLibraryDir` holding the extracted per-ABI
 * `libaapt2.so`/`libzipalign.so` prebuilts, and the debug keystore copied out of assets. Drives the
 * in-process Android build wiring in [IdeServices.androidBuild].
 */

/** A file above this size, or with a NUL byte in its first block, is treated as non-text: the editor shows
 *  a placeholder instead of loading it (see [dev.ide.core.backend.FileBackend.readFile]), and an editor
 *  overlay is never written back over it ([IdeServices.save]/[IdeServices.flushOpenDocuments]). Mirrors
 *  FileBackend's own MAX_TEXT_BYTES so the read and write sides agree on what "text" is. */
private const val MAX_EDITOR_TEXT_BYTES = 5_000_000L

class IdeServices private constructor(
    val platform: PlatformCore,
    val store: ProjectModelStore,
    /**
     * Where the resolved-dependency cache lives. Null → per-project (`<workspace>/.platform/...`); a host
     * passes a shared app-level dir (the projects-root parent) so every project reuses one another's
     * downloaded jars/AARs — a second project pulling the same Compose graph hits disk, not the network.
     */
    private val sharedCachesRoot: Path? = null,
    /** Headless BUILD-ONLY engine (the `:build` daemon): skip the editor cold-start (symbol index + the two
     *  Kotlin warm-ups) on open. A build needs only the model/classpath/compilers, so dropping that baseline
     *  frees heap for the dexer/R8 (the build's real memory ceiling). See docs/build-process-isolation.md. */
    private val buildOnly: Boolean = false,
    /** The application environment whose substrate this engine's per-project platform parents. App-level
     *  extension callbacks that fire outside any service scope (command actions, the synthetic-R provider, the
     *  XML resource host) resolve the open engine through [ApplicationEnvironment.activeEngine], which the
     *  backend points at this engine on project swap. */
    private val env: ApplicationEnvironment,
) : AutoCloseable {

    // Declared first, ahead of every init block and initializer below: a stored property declared later is
    // still null while those run, and these are read by [sourceRoots] / [apiLevelContext], which construction
    // can reach. (Moving a lazily computed value into a stored property declared mid-class is how
    // ProjectManager once lost its preferences.)
    private class CachedRoots(val generation: Int, val roots: List<Path>)

    /** [sourceRoots] per module, with the model revision each was read at. */
    private val sourceRootsMemo = ConcurrentHashMap<ModuleId, CachedRoots>()

    private class CachedApiLevelContext(val generation: Int, val at: Long, val value: ApiLevelContext?)

    /** The last [apiLevelContext] per module, with the model revision and time it was read at. */
    private val apiLevelContexts = ConcurrentHashMap<ModuleId, CachedApiLevelContext>()
    // The project-settings cache (see [cachedProjectSettings]), declared first: initializers below read settings.
    private val projectSettingsLock = Any()
    private var projectSettingsCache: java.util.Properties? = null
    private var projectSettingsStamp: List<Any?>? = null

    // Phase-0 build-process-isolation instrumentation (docs/build-process-isolation.md): the most recent
    // build/run and project-open heap peaks. [lastBuildPeak] is read by the analytics bridge to attach to
    // build_result; both are logged on the `ide.mem` tag for on-device inspection via the Logs viewer.
    // Declared FIRST so the cold-start coroutine (which logs via memLog) can never read it before init.
    @Volatile
    internal var lastOpenPeak: MemSample? = null
    private val memLog = Log.logger("ide.mem")
    private val decorationLog by lazy { Log.logger("ide.editorDecorations") }
    private val indexLog by lazy { Log.logger("index.repo") }

    // Platform ports resolved from the application service container the host ([ProjectManager]) registered
    // them on — not constructor-injected. Absent (desktop / a standalone test with no host) → null → the
    // in-process default. Declared early (before [indexService], which reads androidTools) so any init-time
    // reader sees the resolved value.
    private val androidTools: AndroidDeviceTools? = env.container.getServiceOrNull(ANDROID_DEVICE_TOOLS)
    // The console-run engine. A device host registers a VM interpreter whose peers are dexed (DexPeerFactory);
    // absent that (desktop / tests), fall back to the default in-process bytecode interpreter.
    private val programInterpreter: ProgramInterpreter =
        env.container.getServiceOrNull(PROGRAM_INTERPRETER) ?: VmProgramInterpreter()

    /** This project's debug sessions, and the console run that starts one (null where nothing can be debugged). */
    val debugSessions = dev.ide.core.debug.DebugSessions { modules().flatMap { sourceRoots(it) } }
    private val debugInterpreter: ProgramInterpreter? =
        (env.container.getServiceOrNull(DEBUG_LAUNCHER) ?: dev.ide.core.debug.JvmDebugLauncher.forThisJvm())
            ?.let { dev.ide.core.debug.DebugProgramInterpreter(it, debugSessions) }

    /** The debuggers this project's runs can use: the JVM one above, and plugins' own. */
    val debuggers = dev.ide.core.debug.Debuggers(debugSessions, debugInterpreter != null, platform.extensions)
    private val apkInstaller: ApkInstaller? = env.container.getServiceOrNull(APK_INSTALLER)
    private val appLogChannel: AppLogChannel? = env.container.getServiceOrNull(APP_LOG_CHANNEL)

    /** The host's Kotlin compiler backend (on device: the persistent forked VM). Absent → in-process. */
    private val kotlinCompilerBackend: KotlinCompilerBackend? =
        env.container.getServiceOrNull(KOTLIN_COMPILER_BACKEND)
            // A host that carries the compiler compiled ahead of time (an iOS app, whose JVM only interprets).
            ?: dev.ide.lang.kotlin.compile.KotlincNative.backend()
    private val realViewRuntime: RealViewRuntime? = env.container.getServiceOrNull(REAL_VIEW_RUNTIME)

    /** The build/run seam ([BuildRunner]): today an in-process runner; a future remote runner swaps in for
     *  the separate-process build (docs/build-process-isolation.md). [dev.ide.core.backend.BuildBackend]
     *  routes all build/run calls through this rather than calling the build methods directly. `by lazy`
     *  defers creation past construction so it never participates in field init-order. Public so the
     *  on-device build daemon (:ide-android BuildDaemonService) can drive a headless build through it. */
    val buildRunner: BuildRunner by lazy { InProcessBuildRunner(build, warm = ::warmKotlinCompiler) }

    // Language backends are contributed through the `platform.languageBackend` EP (registered ONCE, app-global,
    // in [registerStaticPlugins]) and selected per file by matching the file's LanguageId against each
    // backend's `languages`. Java (JDT) is registered first as the default; this is a QUERY of the (hierarchical)
    // registry, so it sees the app-global contributions.
    private val languageBackends: List<LanguageBackend> =
        platform.extensions.extensions(LANGUAGE_BACKEND_EP)

    /** The unified completion pipeline (language backend + cross-cutting + plugin contributors, ranked by
     *  weighers). Built-in contributors are registered app-global (see [registerStaticPlugins]); plugins add
     *  their own. This engine just queries the registry per request. */
    private val completionEngine: CompletionEngine = CompletionEngine(platform.extensions)

    /** Per-project completion-acceptance counters behind the app-global `platform.stats` weigher (which
     *  reaches them through [ApplicationEnvironment.activeEngine]). */
    val completionStats: CompletionStats by lazy {
        CompletionStats(store.rootPath.resolve(".platform/completion-stats.properties"))
    }

    /** Record that the user accepted the completion item labeled [label] (see [CompletionStats]). */
    fun noteCompletionAccepted(label: String) =
        completionStats.noteAccepted(CompletionStats.keyOf(label))

    /** The backend whose `languages` contains [language], or the first (Java/JDT) as a fallback. Only reached
     *  for a language some backend DOES claim: an unclaimed one is served by [PlainTextAnalyzer] (see
     *  [analyzerFor]), never by this fallback. */
    private fun backendFor(language: LanguageId): LanguageBackend =
        languageBackends.firstOrNull { language in it.languages } ?: languageBackends.first()

    /** Whether some registered [LanguageBackend] claims [language] (i.e. the file has real language services). */
    private fun hasLanguageBackend(language: LanguageId): Boolean =
        languageBackends.any { language in it.languages }

    /** Languages some registered [dev.ide.analysis.Analyzer] claims. A language can have inspections without
     *  having a backend: an `.aidl` file is a declaration whose diagnostics come from the AIDL compiler, not
     *  from parsing it into the shared DOM. Keeps such a file analysable while a plain `.txt` stays inert.
     *
     *  [DiagnosticProvider]s count for the same reason, and the languages they NAME only: a provider that
     *  claims none applies to every language (see [DiagnosticProvider.languages]) and must not drag plain
     *  text into analysis with it. Without this a language whose diagnostics come only from a compiler —
     *  which is the natural shape for one whose compiler is an external process, since a provider may
     *  suspend and an [dev.ide.analysis.Analyzer] may not — could never open the gate, and the provider
     *  would simply never run. */
    private val analyzedLanguages: Set<LanguageId> by lazy {
        val fromAnalyzers = platform.extensions.extensions(ANALYZER_EP).flatMap { it.languages }
        val fromProviders = platform.extensions.extensions(DIAGNOSTIC_PROVIDER_EP).flatMap { it.languages }
        // A declaration provider reads the same target, so a language it names needs the gate open too.
        val fromNavigation = platform.extensions.extensions(dev.ide.analysis.DECLARATION_PROVIDER_EP).flatMap { it.languages } +
            platform.extensions.extensions(dev.ide.analysis.NAVIGATION_PROVIDER_EP).flatMap { it.languages } +
            platform.extensions.extensions(dev.ide.analysis.REFERENCE_PROVIDER_EP).flatMap { it.languages } +
            platform.extensions.extensions(dev.ide.analysis.RENAME_PROVIDER_EP).flatMap { it.languages }
        (fromAnalyzers + fromProviders + fromNavigation).toHashSet()
    }

    /** File-name-suffix → [LanguageId] mappings contributed via [FILE_TYPE_EP] (built-ins in [BuiltInPlugins]),
     *  priority-sorted and cached. Every built-in plugin registers before any engine is built, so the lazy
     *  snapshot is complete. This replaces the old hardcoded extension `when`: a language's file association is
     *  now a registration, not an edit here. */
    private val fileTypeMappings: List<FileTypeMapping> by lazy {
        platform.extensions.extensions(FILE_TYPE_EP).sortedBy { it.order }
    }

    /** The language of [file] by its registered [FileTypeMapping], else [PLAIN_TEXT_LANGUAGE]. A mapping may
     *  target a language with no [LanguageBackend] (ProGuard, Markdown), and an unregistered file type (a
     *  `res/raw/` asset, a `.txt`/`.json`/`.csv`) maps to none at all: either way the file is edited as plain
     *  text ([PlainTextAnalyzer]) and never analysed as Java. */
    private fun languageFor(file: Path): LanguageId {
        val name = file.fileName?.toString() ?: return PLAIN_TEXT_LANGUAGE
        return fileTypeMappings.firstOrNull { it.matches(name) }?.language ?: PLAIN_TEXT_LANGUAGE
    }

    private fun isKotlin(file: Path): Boolean =
        file.fileName?.toString()?.let { it.endsWith(".kt") || it.endsWith(".kts") } == true

    private val docVersion = AtomicLong(0)

    // On a 32-bit ARM process, serialize ALL background index-scope work (the initial build launch, per-save
    // reindex, warm-ups) onto ONE thread so it never fans across the shared pool alongside the editor — part of
    // collapsing concurrent heap churn away from the `ide-engine` thread to stop provoking the 32-bit-ART
    // torn-reference SIGSEGV (see [dev.ide.platform.RuntimeInfo]). 64-bit / desktop keep one thread per core.
    // Either way they are lowered-priority threads ([BackgroundThreads]), not the shared Default pool, so the
    // index build yields the CPU to the UI thread and the GC on a slow phone instead of competing with them.
    private val indexDispatcher: CoroutineDispatcher =
        if (dev.ide.platform.RuntimeInfo.is32Bit) sharedIndexDispatcher1 else sharedIndexDispatcher
    private val indexScope = CoroutineScope(SupervisorJob() + indexDispatcher)

    /** The project-open index build, so work that must not overlap its memory peak can wait for it. */
    @Volatile
    private var openJob: Job? = null

    /** The shared library/SDK segment store (see [indexService]). */
    private val indexCacheRoot: Path = (sharedCachesRoot ?: store.rootPath).resolve("caches").resolve("index")

    /** Each content-keyed library `res/` folder of the last index scope, by its segment key. Read when a library
     *  resource declaration's portable path is turned into a file ([EngineContext.libraryResourceRoot]). */
    @Volatile private var libraryResourceRootsByKey: Map<String, Path> = emptyMap()

    /** The editor index's scope (library jars, library res folders and their content ids), for a publisher. */
    internal fun libraryIndexScope(): IndexScope = buildIndexScope()

    /** Each library jar and `res/` folder in [scope] that has a content id, to its segment key. */
    internal fun librarySegmentKeys(scope: IndexScope): Map<Path, String> =
        scope.stableJarIds.filterKeys { it in scope.libraryJars }.mapValues { dev.ide.core.index.LibraryIndexRepository.jarKey(it.value) } +
            scope.stableJarIds.filterKeys { it in scope.libraryResourceRoots }.mapValues { dev.ide.core.index.LibraryIndexRepository.resKey(it.value) } +
            scope.stableJarIds.filterKeys { it in scope.sourceArchives }.mapValues { dev.ide.core.index.LibraryIndexRepository.srcKey(it.value) }

    /** The index extensions this workspace runs (built-in and plugin-contributed), each with its version. */
    internal fun indexExtensions() = platform.extensions.extensions(INDEX_EP)

    /** Library jars' content ids, the path-free key of their index segments (cached beside the segments). */
    private val jarContentIds by lazy { dev.ide.core.index.JarContentIds(indexCacheRoot.resolve(".jar-ids")) }

    /** One index repository client per repository URL, so each remembers what it found missing. */
    private val indexRepositories = java.util.concurrent.ConcurrentHashMap<String, dev.ide.core.index.LibraryIndexRepository>()

    /**
     * Download the prebuilt index segments of [scope]'s library jars that this cache lacks, before the pass would
     * build them on the device. Only where the host allows prebuilt downloads (the "Download prebuilt libraries"
     * setting, on a device); a failure just leaves them to be built here.
     */
    private fun prefetchLibraryIndexes(scope: IndexScope) {
        val url = runCatching { androidTools?.dexPackUrl?.invoke() }.getOrNull() ?: return
        val indexes = platform.extensions.extensions(INDEX_EP).associate { it.id.value to it.version }
        indexRepositories.computeIfAbsent(url) { dev.ide.core.index.LibraryIndexRepository(baseUrl = it) }
            .fetch(librarySegmentKeys(scope), indexCacheRoot, indexes, log = { indexLog.info(it) },
                // Downloading (and unpacking) competes with a running build for a small device's CPU and network;
                // wait it out. The pass that needs the segments waits with it, capped (BuildActivity.MAX_WAIT_MS).
                beforeDownload = { kotlinx.coroutines.runBlocking { dev.ide.platform.BuildActivity.awaitIdle() } })
    }

    /** The workspace index (class names, packages, members, source symbols). Built in the background. The index
     *  extensions are contributed app-global (see [registerStaticPlugins]); this just queries them. */
    val indexService: IndexService = run {
        IndexServiceImpl(
            platform.extensions.extensions(INDEX_EP),
            // Static (SDK + library) segments are content-addressed (identical jars index to identical
            // segments), so share them across projects under the host's shared cache root (like the dex and
            // Maven caches) instead of re-indexing the same AndroidX/Compose/stdlib jars per project. The
            // in-memory source side stays per-project regardless of where this points.
            indexCacheRoot,
            // On-device (androidTools present) ART has a tight heap, so the index builds narrowly there. Its hot
            // block cache is the desktop size unless the device is low on memory: completion's class-name
            // queries thrash a smaller one, re-reading blocks from disk on every keystroke.
            blockCacheBytes = if (androidTools != null) {
                DeviceMemory.pick(
                    normal = IndexServiceImpl.DEFAULT_BLOCK_CACHE_BYTES,
                    low = IndexServiceImpl.CONSTRAINED_BLOCK_CACHE_BYTES,
                )
            } else IndexServiceImpl.DEFAULT_BLOCK_CACHE_BYTES,
            constrainedHeap = androidTools != null,
            // The source side IS per-project (not shareable), so persist its per-file partitions under the
            // project's own caches — a re-open then re-parses only the source files that changed since last time.
            sourceCacheRoot = store.rootPath.resolve(".platform/caches/source-index"),
            // 32-bit ARM ART: build on ONE thread so the index never allocates wide alongside the editor's
            // ide-engine thread (the 32-bit torn-reference SIGSEGV mitigation; see dev.ide.platform.RuntimeInfo).
            singleThreadedBuild = dev.ide.platform.RuntimeInfo.is32Bit,
            // Library source archives feed only parameter names and javadoc; build them after each pass so they
            // never hold up readiness or the next pass (they were the costliest artifacts in the field).
            deferSourceArchives = true,
            // A source root that is its module's own directory holds the build output too; keep it out of the index.
            excludedDirs = { excludedDirs() },
        )
    }

    /** Resolves a tree node to an icon id via the registered `platform.fileIcon` providers. */
    val fileIcons: FileIconRegistry = FileIconRegistry(platform.extensions)

    /** The icon id for [target] (default classifier + plugins), or null if no provider is registered. */
    fun iconFor(target: IconTarget): String? = fileIcons.resolve(target)

    private val _indexStatus = MutableStateFlow(IndexUiStatus())
    val indexStatus: StateFlow<IndexUiStatus> get() = _indexStatus

    /** The running debug app's forwarded logs (the [AppLogChannel] port; the empty no-op flow when unwired —
     *  desktop). Surfaced to the UI's "Logcat" console tab through [dev.ide.core.backend.BuildBackend]. */
    val appLogState: StateFlow<AppLogSnapshot> get() = (appLogChannel ?: NoopAppLogChannel).logs

    /** Clear the Logcat buffer (the tab's Clear action). Routed through the engine so it hits the one
     *  device-global channel regardless of build-process isolation. */
    fun clearAppLog() = (appLogChannel ?: NoopAppLogChannel).clear()

    /** (Re)configure app-log capture to accept the open project's Android app applicationIds (every variant),
     *  so a running debug app's forwarded logs are captured whether it was launched from the IDE's Run button
     *  OR straight from the device launcher — capture is no longer tied to a build/run. Called on project open
     *  and on every configuration change (an applicationId edit updates the accepted set). No-op with no channel
     *  wired (desktop) or on the headless :build engine (it never hosts the log sink). */
    private fun refreshAppLogWatch() {
        val channel = appLogChannel ?: return
        val ids = runCatching {
            modules().flatMapTo(linkedSetOf<String>()) { m ->
                if (m.facets.get(AndroidFacet.KEY) != null) AndroidVariants.candidateApplicationIds(m) else emptySet()
            }
        }.getOrDefault(emptySet())
        channel.watch(ids)
    }

    // Live stage of the real-view layout render (relink → render), for the floating status chip; null = idle.
    private val _realViewProgress = MutableStateFlow<PreviewProgress?>(null)
    val realViewProgress: StateFlow<PreviewProgress?> get() = _realViewProgress

    // The narrow shared-infrastructure view ([EngineContext]) handed to this engine's decomposed concern
    // services, so each one depends on the surface it needs rather than the whole engine. An inner object so
    // it can reach private helpers (projectOf/invalidateAnalyzers/resyncIndex) without widening their
    // visibility; the getters are lazy, so referencing later-declared fields (keystoreRegistry/sdkManager) is
    // fine — they resolve only when a service is first used, long after construction.
    private val engineContext: EngineContext = object : EngineContext {
        override val store get() = this@IdeServices.store
        override val platform get() = this@IdeServices.platform
        override val workspaceRoot get() = this@IdeServices.workspaceRoot
        override val sharedCachesRoot get() = this@IdeServices.sharedCachesRoot
        override val indexService get() = this@IdeServices.indexService
        override fun libraryResourceRoot(segmentKey: String) = libraryResourceRootsByKey[segmentKey]
        override val keystoreRegistry get() = this@IdeServices.keystoreRegistry
        override val sdkManager get() = this@IdeServices.sdkManager
        override val dependencies get() = this@IdeServices.dependencies
        override val kotlinJvmCompiler get() = this@IdeServices.kotlinJvmCompiler
        override val compileBootClasspath get() = this@IdeServices.compileBootClasspath
        override fun bootClasspathFor(module: Module) = this@IdeServices.bootClasspathFor(module)
        override val androidTools get() = this@IdeServices.androidTools
        override val programInterpreter get() = this@IdeServices.programInterpreter
        override val debugInterpreter get() = this@IdeServices.debugInterpreter
        override val debuggers get() = this@IdeServices.debuggers
        override val apkInstaller get() = this@IdeServices.apkInstaller
        override val appLogChannel get() = this@IdeServices.appLogChannel
        override fun modules() = this@IdeServices.modules()
        override fun projectOf(module: Module) = this@IdeServices.projectOf(module)
        override fun moduleRoot(module: Module) = this@IdeServices.moduleRoot(module)
        override fun moduleBuildClosure(module: Module) =
            this@IdeServices.moduleBuildClosure(module)

        override fun sourceRoots(module: Module) = this@IdeServices.sourceRoots(module)
        override fun treeRoots(module: Module) = this@IdeServices.treeRoots(module)
        override fun contentFilesUnder(root: Path) = this@IdeServices.contentFilesUnder(root)
        override fun overlayText(path: Path) = this@IdeServices.openDocuments[path]
        override fun openDocumentPaths(): Set<Path> = this@IdeServices.openDocuments.keys.toSet()
        override fun flushOpenDocuments() = this@IdeServices.flushOpenDocuments()
        override fun ensureKotlinStdlib() = this@IdeServices.ensureKotlinStdlib()
        override fun parse(file: Path, text: String) = this@IdeServices.parse(file, text)
        override fun buildAnalyzer(module: Module, language: LanguageId) =
            this@IdeServices.buildAnalyzer(module, language)

        override fun moduleForFile(file: Path) = this@IdeServices.moduleForFile(file)
        override fun moduleForEditableFile(file: Path) = this@IdeServices.moduleForEditableFile(file)
        override fun moduleForResourceFile(file: Path) = this@IdeServices.moduleForResourceFile(file)
        override fun analysisDisabled(file: Path) = this@IdeServices.analysisDisabled(file)
        override fun markAnalysisUnavailable(language: LanguageId) {
            this@IdeServices.analysisUnavailable.add(language)
        }

        override fun removeOverlay(path: Path): String? {
            val norm = path.toAbsolutePath().normalize()
            this@IdeServices.diskBaselines.remove(norm)
            return this@IdeServices.openDocuments.remove(norm).also { this@IdeServices.overlayChanged(norm) }
        }

        override fun projectJavaFiles() = this@IdeServices.projectJavaFiles()
        override fun projectKotlinFiles() = this@IdeServices.projectFilesEndingWith(".kt")
        override fun javaDeclarationAt(file: Path, text: String, offset: Int) = this@IdeServices.javaDeclarationAt(file, text, offset)
        override fun javaDeclarationsAt(file: Path, text: String, offsets: List<Int>) = this@IdeServices.javaDeclarationsAt(file, text, offsets)
        override fun pluginTarget(file: Path, text: String) = this@IdeServices.pluginTarget(file, text)
        override fun isValidJavaIdentifier(s: String) = this@IdeServices.isValidJavaIdentifier(s)
        override val composePreviewRunner get() = this@IdeServices.composePreviewRunner
        override fun analyzerFor(module: Module, language: LanguageId) =
            this@IdeServices.analyzerFor(module, language)

        override fun languageFor(file: Path) = this@IdeServices.languageFor(file)
        override fun updateDocument(file: Path, text: String) =
            this@IdeServices.updateDocument(file, text)

        override fun refreshParse(analyzer: SourceAnalyzer, file: Path, text: String) {
            analyzer.incrementalParser.parseFull(
                EditorDocument(store.vfs.fileFor(file), docVersion.incrementAndGet(), text)
            )
        }

        override fun resourceRepo(module: Module) = this@IdeServices.resourceRepo(module)
        override fun invalidateSyntheticClasses() = this@IdeServices.invalidateSyntheticClasses()
        override fun projectPref(key: String) = this@IdeServices.projectPref(key)
        override fun setProjectPref(key: String, value: String) =
            this@IdeServices.setProjectPref(key, value)

        override fun activeVariant(module: Module) = this@IdeServices.activeVariant(module)
        override fun listVariants(module: Module) = this@IdeServices.listVariants(module)
        override fun setActiveVariant(module: Module, variantName: String) =
            this@IdeServices.setActiveVariant(module, variantName)

        override fun invalidateAnalyzers() = this@IdeServices.invalidateAnalyzers()
        override fun resyncIndex() = this@IdeServices.resyncIndex(IndexPassTrigger.MODULE)
        override fun requestReanalysis(paths: Collection<Path>?) = this@IdeServices.requestReanalysis(paths)
        override val events get() = this@IdeServices.events
    }

    /** Callbacks fired (on the mutating thread) when the workspace CONFIGURATION changed (model commit,
     *  variant/settings/SDK change): a general seam for out-of-process consumers. Declared BEFORE [events]
     *  so a model commit during construction can never observe it uninitialized. */
    private val configurationListeners = CopyOnWriteArrayList<() -> Unit>()

    /** Callbacks fired (on the mutating thread) when a file changed under the UI rather than through it.
     *  Declared beside [configurationListeners], and BEFORE [events], for the same reason. */
    private val fileSystemListeners = CopyOnWriteArrayList<() -> Unit>()

    /**
     * The workspace change-notification spine (see [WorkspaceEventHub]). Every mutation this engine performs
     * publishes a typed event here, and the invalidation chains (analyzers/index/synthetics/overlays) run as
     * its subscribers, so in-process consumers and the out-of-process engines' hint fan-out observe one
     * ordered stream. The [WorkspaceEventHub.Reactions] impl is an inner object for the same reason
     * [engineContext] is: it reaches the private helpers without widening their visibility.
     */
    internal val events: WorkspaceEventHub =
        WorkspaceEventHub(store, object : WorkspaceEventHub.Reactions {
            override fun invalidateAnalyzers() = this@IdeServices.invalidateAnalyzers()
            override fun invalidateSyntheticClasses() =
                this@IdeServices.invalidateSyntheticClasses()

            override fun resyncIndex(reason: String) = this@IdeServices.resyncIndex(reason)
            override fun reindexSourceAsync(path: Path) {
                indexScope.launch {
                    runCatching {
                        val text = openDocuments[path] ?: path.readText()
                        indexService.reindexSource(path, text)
                        // A `.kt`/`.java` save may have added/removed a declaration (e.g. a `View` subclass) —
                        // refresh source-index snapshots (custom-view tag list). XML resource reindexes don't touch
                        // source declarations, so they skip the bump.
                        // A file only a plugin's index reads (`.swift`) declares nothing those snapshots hold.
                        val name = path.toString()
                        if (name.endsWith(".java") || name.endsWith(".kt") || name.endsWith(".kts")) {
                            bumpSourceIndexGeneration()
                        }
                        if (path.toString().endsWith(".java")) javaIndexGeneration.incrementAndGet()
                    }
                }
            }

            override fun dropJavaBindingCaches() {
                invalidateAnalyzerCaches(CacheInvalidation.BINDINGS)
            }

            override fun kotlinSourceChanged(path: Path) = this@IdeServices.kotlinSourceChanged(path)

            override fun dropOverlaysUnder(root: Path) = this@IdeServices.dropOverlaysUnder(root)
            override fun rekeyOverlays(from: Path, to: Path) =
                this@IdeServices.rekeyOverlays(from, to)

            override fun refreshOverlay(path: Path) = this@IdeServices.refreshOverlay(path)

            override fun isResourcePath(path: Path) = this@IdeServices.isResourcePath(path)
            override fun isPluginIndexedSource(path: Path): Boolean {
                val suffixes = (indexService as? IndexServiceImpl)?.extraSourceSuffixes ?: return false
                val name = path.fileName?.toString() ?: return false
                return suffixes.any { name.endsWith(it) }
            }
            override fun configurationChanged() {
                // Seam for out-of-process engines: configuration-change hints hang off here (a no-op until a
                // listener is attached).
                configurationListeners.forEach { runCatching { it() } }
            }

            override fun fileSystemChanged() {
                fileSystemListeners.forEach { runCatching { it() } }
            }
        })

    /** Register a configuration-change callback (deps/variant/SDK/settings); returns a [Disposable] that
     *  unregisters it. */
    fun addConfigurationListener(listener: () -> Unit): Disposable {
        configurationListeners.add(listener)
        return Disposable { configurationListeners.remove(listener) }
    }

    /** Register a callback for a file-system change the UI did not drive (see
     *  [WorkspaceEventHub.Reactions.fileSystemChanged]); returns a [Disposable] that unregisters it. */
    fun addFileSystemListener(listener: () -> Unit): Disposable {
        fileSystemListeners.add(listener)
        return Disposable { fileSystemListeners.remove(listener) }
    }

    /** WORKSPACE-scoped signing service (keystore registry + per-build-type assignment). */
    internal val signing: SigningService get() = store.workspaceContainer.getService(SIGNING_SERVICE)

    /** WORKSPACE-scoped symbol/member/full-text search service. */
    internal val search: SearchService get() = store.workspaceContainer.getService(SEARCH_SERVICE)

    /** WORKSPACE-scoped projectional (block) editor service. */
    internal val blocks: BlockService get() = store.workspaceContainer.getService(BLOCK_SERVICE)

    /** WORKSPACE-scoped action surface (resolves/invokes the contributed toolbar/menu/palette actions). */
    internal val actions: ActionManager get() = store.workspaceContainer.getService(ACTION_MANAGER)

    /** WORKSPACE-scoped editor decoration surface (collects the contributed ranges, gutter marks, inlays). */
    internal val decorationCollector: EditorDecorationCollector
        get() = store.workspaceContainer.getService(EDITOR_DECORATIONS)

    /** WORKSPACE-scoped dependency management (Maven add/resolve, platforms, local libs, repositories). */
    internal val dependencies: DependencyService
        get() = store.workspaceContainer.getService(
            DEPENDENCY_SERVICE
        )

    /** WORKSPACE-scoped module configuration + management (config, source sets/roots, build features, modules). */
    internal val moduleService: ModuleService
        get() = store.workspaceContainer.getService(
            MODULE_SERVICE
        )

    /** WORKSPACE-scoped build + run orchestration (the BuildRunner's in-process arm delegates here). */
    internal val build: BuildService get() = store.workspaceContainer.getService(BUILD_SERVICE)

    /** WORKSPACE-scoped editor language features (folding, formatting, breadcrumb, structure, quick-doc). */
    internal val languageFeatures: LanguageFeatureService
        get() = store.workspaceContainer.getService(LANGUAGE_FEATURE_SERVICE)

    /** WORKSPACE-scoped Android resource navigation + preview (go-to-def, drawable/color preview). */
    internal val resources: AndroidResourceService
        get() = store.workspaceContainer.getService(ANDROID_RESOURCE_SERVICE)

    /** Android Go to (declaration variants, usages, related files), Quick Doc, resource rename and gutter
     *  swatches, over one shared view of the project's resources and sources. */
    private val androidEditor by lazy {
        AndroidEditorFeatures(
            engineContext,
            sdkMetadata = ::sdkLayoutMetadata,
            customAttrs = { customAttrsMetadata(it) },
            // A desktop SDK's platform ships its resources beside android.jar; the device's bundled jar doesn't.
            frameworkResDir = { previewAndroidJar()?.parent?.resolve("data")?.resolve("res")?.takeIf { Files.isDirectory(it) } },
        )
    }

    /** WORKSPACE-scoped Java rename refactoring (prepare + apply across the project). */
    internal val refactor: RefactorService
        get() = store.workspaceContainer.getService(REFACTOR_SERVICE)

    /** WORKSPACE-scoped rename of an app's package and name across the workspace. */
    internal val appRename: AppRenameService
        get() = store.workspaceContainer.getService(APP_RENAME_SERVICE)

    /** WORKSPACE-scoped Kotlin editor queries (@Preview discovery, inheritor markers, go-to-implementation). */
    internal val kotlinEditor: KotlinEditorService
        get() = store.workspaceContainer.getService(KOTLIN_EDITOR_SERVICE)

    /** WORKSPACE-scoped Compose @Preview interpreter (lower / diagnostics / run / readiness). */
    internal val composePreview: ComposePreviewService
        get() = store.workspaceContainer.getService(COMPOSE_PREVIEW_SERVICE)

    /** WORKSPACE-scoped icon browsing, the drawable/mipmap catalogue, and asset writing. */
    internal val icons: IconManagerService
        get() = store.workspaceContainer.getService(ICON_MANAGER_SERVICE)

    /** WORKSPACE-scoped lowering for the plugin-facing interpreter. Reached from the APPLICATION-scoped
     *  `CODE_INTERPRETER` a plugin resolves, through [ApplicationEnvironment.activeEngine]: a plugin holds no
     *  project, so the published service follows whichever one is open. */
    internal val interpreterLowering: KotlinProgramLowering
        get() = store.workspaceContainer.getService(INTERPRETER_LOWERING)

    /** Set the Maven version-conflict policy (delegates to the dependency service). Kept here so the settings
     *  surface can reach it through the engine without depending on the service type. */
    fun setConflictPolicy(policy: ConflictPolicy) = dependencies.setConflictPolicy(policy)

    /** Compile [moduleName] and run its detected `main`, capturing stdout + exit code + compile diagnostics —
     *  the programmatic run used by the Learn exercise checker over a scratch project. Does not touch the
     *  interactive build/run console state. See [dev.ide.core.services.BuildService.runAndCapture]. */
    suspend fun runAndCapture(
        moduleName: String,
        stdin: String = "",
        timeoutMs: Long = 60_000
    ): RunCapture =
        build.runAndCapture(moduleName, stdin, timeoutMs)

    // Tracks the index's building flag so the plugin-facing INDEXING topic fires one Started/Finished per
    // build rather than on every progress tick. Declared before the init block that registers the observer
    // (observeStatus replays the current status synchronously). See [dev.ide.index.IndexTopics].
    private var lastIndexBuilding = false

    /** Publish an [IndexEvent]/[AnalysisEvent] on the app bus for plugin subscribers; guarded so a throwing
     *  subscriber can never break indexing/analysis. See [IndexTopics] and [AnalysisTopics]. */
    private fun publishIndex(event: IndexEvent) =
        runCatching { platform.messageBus.syncPublisher(IndexTopics.INDEXING).onIndexEvent(event) }

    private fun publishAnalysis(event: AnalysisEvent) =
        runCatching { platform.messageBus.syncPublisher(AnalysisTopics.ANALYSIS).onAnalysisEvent(event) }

    /** The application-wide message bus this engine publishes on (the per-project platform shares the app
     *  bus). The backend reaches it through here to publish editor/project lifecycle events. */
    internal val appBus: dev.ide.platform.MessageBus get() = platform.messageBus

    init {
        // Publish this engine's per-engine container services (the K2 compiler + this engine's EngineContext)
        // before anything resolves them. The reusable concern-service descriptors, the built-in actions, the
        // synthetic-R provider and the XML resource host are all registered ONCE, app-global (in
        // [registerStaticPlugins]), and resolve THIS engine via the scope / [ApplicationEnvironment.activeEngine].
        registerScopedServices()
        // Register the downloaded Android platforms before any analyzer resolves its module's SDK.
        if (!buildOnly) runCatching { syncPlatformSdks() }
        // Provision kotlin-stdlib as a real project dependency (bundled jar, never the host runtime) before
        // anything reads a Kotlin module's classpath.
        runCatching { ensureKotlinStdlib() }
        // App-log capture (the Logcat tab): tell the channel which app applicationIds this project can run, so a
        // running debug app is recognized whether launched from the IDE or the device launcher — decoupled from
        // the Run button. UI engine only; the headless :build daemon never hosts the sink. Re-run on any config
        // change (an applicationId/suffix edit changes the accepted set).
        if (!buildOnly) {
            runCatching { refreshAppLogWatch() }
            addConfigurationListener { runCatching { refreshAppLogWatch() }.getOrNull() }
        }
        indexService.observeStatus { s ->
            // Emit one INDEXING Started/Finished per build on the building→done edges (progress ticks in
            // between keep `building` true). observeStatus replays the current status synchronously, which is
            // building=false at open → no spurious event.
            if (s.building && !lastIndexBuilding) publishIndex(IndexEvent.Started)
            else if (!s.building && lastIndexBuilding) publishIndex(IndexEvent.Finished(s))
            lastIndexBuilding = s.building
            _indexStatus.value = IndexUiStatus(
                building = s.building,
                message = s.message,
                fraction = s.fraction,
                phase = s.phase,
                items = s.items.map { item ->
                    IndexWorkItem(
                        label = item.label,
                        state = when (item.state) {
                            IndexItemState.PENDING -> IndexWorkState.PENDING
                            IndexItemState.ACTIVE -> IndexWorkState.ACTIVE
                            IndexItemState.DONE -> IndexWorkState.DONE
                        },
                    )
                },
                processed = s.processed,
                total = s.total,
                breakdown = s.breakdown.map { IndexerUiStat(it.id, it.indexMs, it.entries) },
                stats = s.stats?.let {
                    IndexUiBuildStats(
                        libMs = it.libMs,
                        sourceMs = it.sourceMs,
                        artifacts = it.artifacts,
                        artifactsBuilt = it.artifactsBuilt,
                        artifactsReused = it.artifactsReused,
                        sourceFiles = it.sourceFiles,
                        sourceParsed = it.sourceParsed,
                    )
                },
            )
        }
        // Cold-start sequencing. The index build is the one heavy job project open always runs; nothing else
        // stands up with it. The Kotlin parser needs no environment (it is the vendored multiplatform parser),
        // and the Kotlin COMPILER is warmed only by whichever runner will actually compile, through
        // [warmKotlinCompiler], and then only after this index build. Stacking the compiler's retained
        // environment on the index build's peak is what once drove a tight device into the low-memory killer
        // mid-index.
        if (buildOnly) {
            // Headless build engine (the :build daemon): skip the editor index. A build uses only the
            // model/classpath/compilers, never the editor index, so that baseline is left free for the dexer/R8.
            memLog.info("build-only engine: skipping editor index")
        } else if (androidTools != null) {
            openJob = indexScope.launch(start = CoroutineStart.LAZY) {
                // Phase-0 build-process-isolation instrumentation (docs/build-process-isolation.md): track the
                // project-open memory peak so it can be compared against a build's peak.
                val openPeak = PeakHeap().also { it.record() }
                val sampler = launch {
                    while (isActive) {
                        openPeak.record(); delay(MEM_SAMPLE_INTERVAL_MS.milliseconds)
                    }
                }
                try {
                    memLog.info("project open (before index): ${MemSample.now().fmt()} tier=${DeviceMemory.tier}")
                    // Before the pass starts loading the disk: the editor asks this on the main thread.
                    projectSync.warm()
                    // The app's prebuilt segments for the jars it ships, unpacked once per app version, so this
                    // pass finds android.jar as a cache hit instead of indexing it on the phone.
                    PrebuiltIndexSegments.ensureInstalled(indexCacheRoot)
                    runIndexPass(IndexPassTrigger.OPEN)
                    memLog.info("after index build: ${MemSample.now().fmt()}")
                } finally {
                    sampler.cancel()
                    lastOpenPeak = openPeak.peak()
                    memLog.info("project-open peak: ${openPeak.peak().fmt()}")
                }
            }
        } else {
            openJob = indexScope.launch(start = CoroutineStart.LAZY) {
                projectSync.warm()
                runIndexPass(IndexPassTrigger.OPEN)
                memLog.info("after index build: ${MemSample.now().fmt()}")
            }
        }
        // The open job is created LAZY and started, with the event hub and the active-engine handoff, by the
        // `init` at the END of the class: see there.
    }

    /** Heap a new allocation could still claim before hitting the cap (`max - used`) — the headroom before an
     *  OutOfMemoryError. Used to decide whether a retained Kotlin warm-up fits without tipping a tight device
     *  toward the low-memory killer. A conservative proxy: the LMK trips on *system* memory, not our heap, but
     *  a smaller app heap also means less system pressure, and skipping a warm-up while our own heap is already
     *  tight is the safe call. */
    private fun freeHeapBytes(): Long {
        val rt = Runtime.getRuntime()
        return rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
    }

    /**
     * Warm the Kotlin compiler so the first Run does not pay its cold start. Called by the build runner of
     * the process that will compile (the in-process runner here, or the `:build` daemon for its own engine),
     * never speculatively at project open: a compiler warmed in a process that never compiles is only
     * retained heap. Waits for the project-open index build so the two peaks never stack, and does nothing
     * on a [DeviceMemory.isLow] device or a project without Kotlin sources.
     */
    fun warmKotlinCompiler() {
        if (DeviceMemory.isLow) {
            memLog.info("skipped Kotlin compiler warm-up (low-memory tier)")
            return
        }
        indexScope.launch {
            openJob?.join()
            if (!hasKotlinSources()) return@launch
            if (androidTools != null && freeHeapBytes() < COMPILER_WARMUP_MIN_FREE_BYTES) {
                memLog.warn("skipped Kotlin compiler warm-up (headroom ${MemSample.now().headroomMb}MB < ${COMPILER_WARMUP_MIN_FREE_BYTES / MB_BYTES}MB floor)")
                return@launch
            }
            runCatching { kotlinJvmCompiler.warmUp(compileBootClasspath) }
            memLog.info("after Kotlin compiler warm-up: ${MemSample.now().fmt()}")
        }
    }

    /** Suspends until the project-open index build has finished (at once when there is none). */
    suspend fun awaitOpenIndex() {
        openJob?.join()
    }

    /** Cheap check (bounded, short-circuiting) for any `.kt` under the project's source roots. */
    fun hasKotlinSources(): Boolean = runCatching {
        modules().any { m ->
            sourceRoots(m).any { root -> contentFilesUnder(root).any { it.fileName?.toString()?.endsWith(".kt") == true } }
        }
    }.getOrDefault(false)

    /**
     * Register this engine's PER-ENGINE container services. The application-scoped K2 compiler registers
     * idempotently on the shared application container (the next project reuses the warm one); this engine's
     * [EngineContext] is published on its own workspace container so the app-global service factories
     * (registered once in [registerStaticPlugins]) resolve the per-project engine through the scope.
     */
    private fun registerScopedServices() {
        // The host's compiler backend when it registered one (on device: the persistent forked VM, which
        // carries its own in-process fallback), else the app-scoped in-process K2 compiler with the host's
        // plugin loader — on device the injected D8/dex one (so a runtime Kotlin compiler plugin loads on
        // ART), else the desktop URLClassLoader default.
        // The factories registered on the APP container outlive this engine: they capture values, never `this`.
        val compilerBackend = kotlinCompilerBackend
        store.appContainer.registerServiceIfAbsent(KOTLIN_JVM_COMPILER) {
            compilerBackend ?: KotlinJvmCompiler()
        }
        // Publish this engine's [EngineContext] on its OWN workspace container, so the app-global service
        // factories (registered once on the app registry) resolve the per-project engine through the scope
        // (MODULE → WORKSPACE) instead of closure-capturing it. Just returns the already-built field — never
        // forces any other service's construction.
        store.workspaceContainer.registerService(ENGINE_CONTEXT) { this@IdeServices.engineContext }
    }

    /** The MODULE-scoped analyzer service key for [language]. */
    private fun buildIndexScope(): IndexScope {
        // Read the index roots through the neutral JvmIndexScopeProvider, not a concrete analyzer type, so the
        // scope survives swapping the .java editor backend (JDT ↔ IntelliJ-PSI); both analyzers implement it.
        val jdt = modules().map { analyzerFor(it) }.filterIsInstance<JvmIndexScopeProvider>()
        val libraryJars =
            (jdt.flatMap { it.classpathJarPaths } + listOfNotNull(BundledKotlinStdlib.jar())).distinct()
        val sourceArchives = jdt.flatMap { it.librarySourceArchives }.distinct()
        val libraryResourceRoots = modules().flatMap { m ->
            if (m.facets.get(AndroidFacet.KEY) != null) runCatching {
                AndroidResources.libraryResourceDirs(m, store.workspace)
            }.getOrDefault(emptyList())
            else emptyList()
        }.distinct()
        return buildScope(jdt, libraryJars, sourceArchives, libraryResourceRoots).also { scope ->
            libraryResourceRootsByKey = scope.libraryResourceRoots.mapNotNull { root ->
                scope.stableJarIds[root]?.let { dev.ide.core.index.LibraryIndexRepository.resKey(it) to root }
            }.toMap()
        }
    }

    private fun buildScope(
        jdt: List<JvmIndexScopeProvider>, libraryJars: List<Path>, sourceArchives: List<Path>, libraryResourceRoots: List<Path>,
    ): IndexScope {
        return IndexScope(
            sourceRoots = jdt.flatMap { it.sourceRootPaths }.distinct(),
            // The bundled kotlin-stdlib is always in scope (even for an editor-only Kotlin project that never
            // declared the dependency) so the Kotlin backend's callable/type-shape indexes carry `println`/
            // `listOf`/`String.trim`/… — the backend is a pure index consumer with no live stdlib jar scan.
            libraryJars = libraryJars,
            // Every jar is keyed by its CONTENT ([JarContentIds]), not its path and modified time: the bundled jars
            // are re-extracted from app assets (unstable mtime), the bundled kotlin-stdlib exists at more than one
            // path, and a segment built for the same jar anywhere (another project, the APK's prebuilt segments,
            // the index repository via [prefetchLibraryIndexes]) has to be the one looked up here.
            stableJarIds = (libraryJars.mapNotNull { p -> jarContentIds.idOf(p)?.let { p to it } } +
                // A Maven AAR's res/ folder is keyed by the AAR's content, like its jars (the same map keys both;
                // see IndexScope), so its segments are shared and can be prebuilt. Other res roots keep their key.
                libraryResourceRoots.mapNotNull { r -> aarOf(r)?.let { jarContentIds.idOf(it) }?.let { r to it } } +
                // A library's -sources.jar likewise (the source-doc index: parameter names and javadoc).
                sourceArchives.filter { Files.isRegularFile(it) }.mapNotNull { a -> jarContentIds.idOf(a)?.let { a to it } })
                .toMap().also { jarContentIds.flush() },
            jdkHome = jdt.firstNotNullOfOrNull { it.jdkHome },
            // Attached library/SDK SOURCE archives (incl. the downloaded JDK src.zip, folded in by the JDT
            // branch of analyzerFor) → the source-doc index: real param names + javadoc/KDoc.
            sourceArchives = sourceArchives,
            // Index res/ XML. The project's OWN + dependency-module res goes to the resident source side
            // (editable); immutable dependency/AAR res goes to disk segments ([libraryResourceRoots]) so a
            // Material/AndroidX resource set (a ~600 KB merged values.xml + hundreds of files) is parsed once
            // and read on demand rather than re-scanned into the heap every launch.
            resourceRoots = modules().flatMap { m ->
                if (m.facets.get(AndroidFacet.KEY) != null) runCatching {
                    AndroidResources.projectResourceDirs(
                        m, store.workspace
                    )
                }.getOrDefault(emptyList())
                else resourceRoots(m)
            }.distinct(),
            libraryResourceRoots = libraryResourceRoots,
        )
    }

    /** The `.aar` a dependency `res/` folder was exploded from (`<a>-<v>.aar` beside `<a>-<v>-exploded/res`). */
    private fun aarOf(res: Path): Path? {
        val exploded = res.parent ?: return null
        val name = exploded.fileName?.toString()?.takeIf { it.endsWith("-exploded") } ?: return null
        return exploded.resolveSibling(name.removeSuffix("-exploded") + ".aar").takeIf { Files.isRegularFile(it) }
    }

    /** How long a resync waits before starting, so a burst of commits (a reconcile loop) becomes one pass. */
    private val resyncDebounceMs = 200L

    /** A resync is scheduled and has not taken [indexSyncMutex] yet; requests meanwhile join it. */
    private val resyncPending = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Requests that joined the pending resync, reported as `index_perf.coalesced`. */
    private val resyncCoalesced = java.util.concurrent.atomic.AtomicInteger(0)

    // Serializes the background ensureUpToDate passes: the event hub triggers a re-sync per model commit,
    // so back-to-back triggers (a reconcile loop's per-module commits) must queue, not interleave. The
    // project-open pass takes it too, so a resync fired during open cannot run alongside it.
    private val indexSyncMutex = Mutex()

    // Replays the latest report, so a collector that subscribes after a fast project-open pass finished still
    // sees it (a collector dedupes by identity on re-subscribe).
    private val _indexPasses = MutableSharedFlow<IndexPassReport>(
        replay = 1, extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** One [IndexPassReport] per finished full index pass (open, resync, re-index), for the index analytics. */
    val indexPasses: SharedFlow<IndexPassReport> get() = _indexPasses

    /**
     * Run one full index pass for [trigger] and publish its [IndexPassReport]. Every full pass goes through
     * here, under [indexSyncMutex]. [invalidate] wipes this project's segments first (the "Re-index" action).
     * Never throws: a failed pass is reported with the failure status it ended on.
     */
    private suspend fun runIndexPass(trigger: String, invalidate: Boolean = false, onLocked: () -> Int = { 0 }) {
        val asked = System.nanoTime()
        indexSyncMutex.withLock {
            // From here on a new request must start a pass of its own: the scope below is read after this point.
            val coalesced = onLocked()
            val start = System.nanoTime()
            val scope = runCatching { buildIndexScope() }.getOrElse { return }
            val scoped = System.nanoTime()
            // Alongside the pass where memory allows, after it where it is tight (two peaks must not stack there).
            if (!DeviceMemory.isLow) prewarmResourceRepositories()
            runCatching {
                if (invalidate) indexService.invalidate()
                // Every pass, not only the project-open one, waits for the app's prebuilt segments to be fully
                // unpacked (once per app version; a marker check after that). A pass that started while they were
                // still being copied found some of android.jar's segments missing and rebuilt them on the phone
                // (~100 s on a 2 GB device). Synchronized, so a second engine in the process waits for the first.
                if (androidTools != null) PrebuiltIndexSegments.ensureInstalled(indexCacheRoot)
                prefetchLibraryIndexes(scope)
                indexService.ensureUpToDate(scope)
            }
            if (DeviceMemory.isLow) prewarmResourceRepositories()
            // After the pass, not beside it: the editor waits for the indexes, nothing waits for this.
            prewarmLayoutPreview()
            val end = System.nanoTime()
            val pass = (indexService as? IndexServiceImpl)?.lastPass
            val kinds = pass?.built.orEmpty().map { it to builtKind(it, store.rootPath, sharedCachesRoot) }
            _indexPasses.tryEmit(
                IndexPassReport(
                    trigger = trigger,
                    durationMs = (end - scoped) / 1_000_000,
                    scopeMs = (scoped - start) / 1_000_000,
                    queuedMs = (start - asked) / 1_000_000,
                    status = indexService.status,
                    ioConcurrency = pass?.ioConcurrency,
                    buildPermits = pass?.buildPermits,
                    built = kinds.groupingBy { it.second }.eachCount(),
                    rekeyed = kinds.filter { it.first.rekeyed }.groupingBy { it.second }.eachCount(),
                    libraryChanged = pass?.libraryChanged,
                    coalesced = coalesced,
                )
            )
        }
    }

    /** Re-invalidate and rebuild the workspace indexes from scratch (the UI's "Re-index" action). */
    fun reindex() {
        invalidateSyntheticClasses()
        indexScope.launch { runIndexPass(IndexPassTrigger.REINDEX, invalidate = true) }
    }

    /**
     * Re-sync the index to the current model WITHOUT the destructive full rebuild [reindex] does: [ensureUpToDate]
     * reopens unchanged artifacts' on-disk segments (cheap) and builds only new/changed ones, while segments for
     * removed dependencies fall out. Used for automatic model-change triggers — on device this is the difference
     * between reopening the android.jar segment and re-scanning its ~40k classes on every dependency/facet edit.
     */
    private fun resyncIndex(reason: String) {
        invalidateSyntheticClasses()
        // Coalesce: while a resync is waiting to start, further requests ride on it. It reads the scope only once
        // it holds the mutex, so it covers every change made before then. A reconcile loop's burst of per-module
        // commits used to queue one full pass per commit.
        if (!resyncPending.compareAndSet(false, true)) {
            resyncCoalesced.incrementAndGet()
            return
        }
        indexScope.launch {
            delay(resyncDebounceMs.milliseconds)
            runIndexPass(reason) {
                resyncPending.set(false)
                resyncCoalesced.getAndSet(0)
            }
            // A full resync may have added/removed source declarations — refresh source-index snapshots.
            bumpSourceIndexGeneration()
        }
    }

    // ---- SDK / toolchain manager (download Android SDK packages + JDK sources) ----

    /** Downloads Android SDK packages + JDK sources behind a progress flow. APPLICATION-scoped: one shared
     *  queue across every project (and the picker's hub), resolved from the shared application container —
     *  [ProjectManager] registers it; this engine registers it idempotently for the manager-less (test) path.
     *  This engine subscribes [sdkChangeSubscription] so a finished install re-attaches the new sources here. */
    val sdkManager: SdkManagerService
        get() = store.appContainer.let { c ->
            val root = store.rootPath
            val shared = sharedCachesRoot
            c.registerServiceIfAbsent(APP_SDK_MANAGER) { SdkManagerService(root, sharedRoot = shared) }
            c.getService(APP_SDK_MANAGER)
        }

    /** This engine's subscription to [sdkManager]'s change notifications (invalidate analyzers + reindex on a
     *  finished install). Held so [close] can unsubscribe it from the shared, longer-lived service. A build-only
     *  engine has no editor analyzers to refresh, so it doesn't subscribe (and doesn't build the SDK manager).
     *  Initialized as a property (not in [registerScopedServices]) so it runs after the engine's other fields. */
    private val sdkChangeSubscription: Disposable? =
        if (buildOnly) null else sdkManager.addChangeListener {
            runCatching { syncPlatformSdks() }
            events.librariesChanged()
        }

    /**
     * Mirror the installed Android platforms into the workspace SDK table as `android-<level>` entries, so a
     * module whose compileSdk has one resolves it ([AndroidFacet.preferredSdkName]) in the editor and the
     * build alike; without one it keeps the default Android SDK (the bundled `android.jar` on device). Each
     * entry carries the default Android SDK's extra boot jars (desugar stubs, the Swing API). Entries whose
     * platform is gone are dropped. Saved, so the separate build process reads the same table.
     */
    private fun syncPlatformSdks() {
        val current = store.data.sdks
        val primary = current.firstOrNull { it.kind == PlatformKind.ANDROID && !PLATFORM_SDK_NAME.matches(it.name) }
        val extras = primary?.bootClasspath?.drop(1) ?: emptyList()
        val platforms = sdkManager.installedPlatforms().map { (level, jar) ->
            SdkData(AndroidFacet.platformSdkName(level), listOf(jar.toString()) + extras, primary?.buildToolsPath, kind = PlatformKind.ANDROID)
        }
        val next = current.filterNot { PLATFORM_SDK_NAME.matches(it.name) } + platforms
        if (next == current) return
        store.replaceSdks(next)
        runCatching { store.save() }
    }

    /**
     * The compile bootclasspath. On-device ([androidTools] non-null) ecj has no readable JRE, so every compile
     * (and the analyzer + Kotlin warm-up) must be handed the bundled `android.jar` as the platform library; on
     * the desktop it is empty (the host JRE). Shared infrastructure: the build, the per-module analyzer, and
     * the Kotlin compiler warm-up all read it, so it stays engine-owned and is reached via [EngineContext].
     */
    val compileBootClasspath: List<Path> =
        if (androidTools != null) listOfNotNull(androidTools.androidJar) + androidTools.desugarStubs
        else BundledAndroidToolchain.bootClasspathWithoutHostJdk()

    /**
     * The compile boot classpath for a SINGLE module — its resolved platform SDK ([SdkResolution]) rather
     * than the one workspace-global [compileBootClasspath]. A `java-*`/`kotlin-*` module resolves the
     * core-Java platform (so `android.*` never reaches its compile/analysis), an `android-*` module the
     * Android SDK. Only existing **jar files** are kept: a modular JDK home (the desktop core-Java SDK's
     * boot entry) is a directory the batch compiler can't take as `-bootclasspath`, so it drops to empty and
     * the build falls back to the host JRE — byte-for-byte the pre-change desktop behavior.
     */
    fun bootClasspathFor(module: Module): List<Path> =
        (SdkResolution.sdkFor(store.workspace, module)?.bootClasspath ?: emptyList())
            .map { Paths.get(it.path) }
            .filter { Files.isRegularFile(it) }

    /**
     * Provision the bundled kotlin-stdlib as a real project dependency for every module with `.kt` sources
     * (never the host runtime). Project setup, not build execution: run at open so completion/index see the
     * stdlib, and again by a build before it compiles a newly-added Kotlin module. Reached by the build via
     * [EngineContext.ensureKotlinStdlib].
     */
    fun ensureKotlinStdlib() {
        provisionKotlinStdlib { moduleHasKotlin(it) }
    }

    /**
     * Whether Kotlin is set up for [module]: its compile classpath carries kotlin-stdlib, whether as the bundled
     * library [ensureKotlinStdlib] adds or as a declared (or transitive) dependency of the build. A Java module
     * that just got its first `.kt` file is not, until [configureKotlin] or the next build/open provisions it.
     */
    fun kotlinConfigured(module: Module): Boolean {
        if (module.dependencies.any { it is LibraryDependency && it.library.name == KOTLIN_STDLIB }) return true
        return runCatching {
            module.classpath(DependencyScope.IMPLEMENTATION).entries.any { it.root.name.startsWith(KOTLIN_STDLIB) }
        }.getOrDefault(false)
    }

    /** Set Kotlin up for [module] now: add the bundled kotlin-stdlib to it, as a build would. False when there is
     *  no stdlib to add (none bundled, none on the host). */
    fun configureKotlin(module: Module): Boolean {
        provisionKotlinStdlib { it.id == module.id }
        return modules().firstOrNull { it.id == module.id }?.let(::kotlinConfigured) == true
    }

    /** Make sure the `kotlin-stdlib` library exists and points at the bundled jar, and add it to every module
     *  [wanted] selects that doesn't depend on it yet. */
    private fun provisionKotlinStdlib(wanted: (Module) -> Boolean) {
        val libName = KOTLIN_STDLIB
        val kotlinModules = store.workspace.projects.flatMap { p -> p.modules.map { p to it } }
            .filter { (_, m) -> wanted(m) }
        if (kotlinModules.isEmpty()) return

        // Ensure the bundled jar is actually on disk AND the `kotlin-stdlib` library points at it. [extractTo]
        // is idempotent — it reuses a present current-version copy and RE-EXTRACTS a missing one — so a
        // `.platform` that was cleared, or a CodeAssist update that renamed the jar to a new version, heals
        // here instead of leaving a persisted classpath entry that dangles ("non-existent location:
        // …/kotlin-stdlib-<v>.jar"). A dangling entry silently drops the stdlib from the compile/dex classpaths
        // (the runtime `NoClassDefFoundError: kotlin/collections/CollectionsKt`); previously the library was
        // created ONLY when absent and never re-verified, so a since-deleted jar was never re-extracted.
        val existing = store.workspace.libraryTable.byName(libName)
        val platformDir = store.rootPath.resolve(".platform")
        val jar = BundledKotlinStdlib.extractTo(platformDir) ?: BundledKotlinStdlib.hostJar()
        if (jar != null) {
            val want = store.vfs.fileFor(jar)
            val healthy = existing != null && existing.classesRoots.map { it.path } == listOf(want.path) &&
                runCatching { Files.exists(Paths.get(want.path)) }.getOrDefault(false)
            if (!healthy) {
                store.workspace.libraryTable.create(libName).apply {
                    kind = LibraryKind.JAR
                    addClassesRoot(want)
                    commit()
                }
                // After an update that ships a newer Kotlin, the copy the library pointed at until now.
                if (jar.parent == platformDir) BundledKotlinStdlib.deleteOutdated(platformDir, jar)
            }
        } else if (existing == null) {
            return // no bundled resource, no host jar, and nothing declared yet → can't provision
        }
        // else: extraction unavailable but a library already exists — leave it untouched (don't clobber it).

        var changed = false
        for ((project, modules) in kotlinModules.groupBy({ it.first }, { it.second })) {
            val missing = modules.filter { m ->
                m.dependencies.none { it is LibraryDependency && it.library.name == libName }
            }
            if (missing.isEmpty()) continue
            project.beginModification().apply {
                missing.forEach {
                    module(it.id).addDependency(
                        LibraryDependency(LibraryRef(libName), DependencyScope.IMPLEMENTATION)
                    )
                }
                commit()
            }
            changed = true
        }
        if (changed) store.save()
    }

    /** Whether [module] carries any `.kt` source (so it needs the implicit kotlin-stdlib dependency). */
    private fun moduleHasKotlin(module: Module): Boolean =
        module.sourceSets.flatMap { it.contentRoots }
            .filter { ContentRole.SOURCE in it.roles || ContentRole.GENERATED in it.roles }
            .map { Paths.get(it.dir.path) }
            .any { root ->
                contentFilesUnder(root).any { it.toString().endsWith(".kt") }
            }

    /**
     * The Kotlin compiler that the build's codegen runs on. APPLICATION-scoped — one warm compiler shared
     * across every opened project (its environment/jar filesystem is reused build-to-build; the boot
     * classpath is passed per compile, so one instance serves all projects). Registered idempotently on the
     * shared application container in init.
     *
     * Normally `:lang-kotlin`'s in-process [KotlinJvmCompiler]. A host may register a
     * [KOTLIN_COMPILER_BACKEND] port instead: on device that is a persistent forked VM, whose heap is not
     * bound by the app's `dalvik.vm.heapsize` cap and whose working set is off the editor's heap.
     */
    private val kotlinJvmCompiler: KotlinCompilerBackend
        get() = store.appContainer.getService(
            KOTLIN_JVM_COMPILER
        )

    /**
     * The app-global signing-keystore registry (create/import/validate/assign): keystores + their secrets
     * live under the shared home dir, shared across projects and kept OUT of any project. APPLICATION-scoped
     * and reached from the shared application container, so it's a single registry across every project and
     * the picker's hub can drive it with no project open ([ProjectManager] registers it; this engine
     * registers it idempotently for the manager-less test path). Falls back to the project's `.platform`
     * when the host supplies no shared dir (tests).
     */
    val keystoreRegistry: KeystoreRegistry
        get() = store.appContainer.let { c ->
            val keystores = (sharedCachesRoot ?: store.rootPath.resolve(".platform")).resolve("keystores")
            c.registerServiceIfAbsent(APP_KEYSTORE_REGISTRY) { KeystoreRegistry(keystores) }
            c.getService(APP_KEYSTORE_REGISTRY)
        }

    private fun projectOf(module: Module): Project? =
        store.workspace.projects.firstOrNull { p -> p.modules.any { it.id == module.id } }

    /** [module] plus its transitive module-dependency closure (within its project) — the modules a build of
     *  [module] actually compiles/links against, so a dep module's unresolved library blocks it too. */
    private fun moduleBuildClosure(module: Module): List<Module> {
        val project = projectOf(module) ?: return listOf(module)
        val byId = project.modules.associateBy { it.id }
        val seen = LinkedHashSet<ModuleId>()
        val stack = ArrayDeque<Module>().apply { add(module) }
        while (stack.isNotEmpty()) {
            val m = stack.removeLast()
            if (!seen.add(m.id)) continue
            for (dep in m.dependencies.filterIsInstance<ModuleDependency>()) byId[dep.target]?.let {
                stack.add(
                    it
                )
            }
        }
        return seen.mapNotNull { byId[it] }
    }

    // Live editor buffers (absolute path -> text). Surfaced to the JDT analyzer as an in-memory overlay
    // (FQCN -> source) so completion resolves in-progress edits to dependency files without ever
    // touching disk — true working copies, not flushed buffers.
    private val openDocuments = ConcurrentHashMap<Path, String>()

    /**
     * Per overlay, the text it and the file on disk last agreed on: what the editor loaded, saved, or took from
     * disk. An overlay equal to its baseline holds no unsaved edit, so [flushOpenDocuments] leaves its file
     * alone, whatever the file now holds. Without it the flush wrote every overlay that differed from disk,
     * which put a stale tab's old text back over a file copied in from outside, and re-created a file deleted
     * from outside. An overlay with no baseline (registered by [updateDocument] alone) flushes as before.
     */
    private val diskBaselines = ConcurrentHashMap<Path, String>()

    /** Saved versions of the project's files, kept beside it (see [LocalHistory]). */
    val localHistory: LocalHistory by lazy { LocalHistory(store.rootPath.resolve(".platform/local-history"), store.rootPath) }

    /** [text] is both the overlay for [norm] and what its file holds. */
    private fun putInStep(norm: Path, text: String) {
        openDocuments[norm] = text
        diskBaselines[norm] = text
        overlayChanged(norm)
    }

    private val _reanalysisEpoch = MutableStateFlow(0)

    /**
     * Bumped each time something asked for the open files to be analyzed again ([requestReanalysis]). The editor
     * collects it and runs a pass over its tabs. A flow rather than a call into the UI because the engine holds
     * no reference to the editor, and a conflating one because several requests in a row need only one pass.
     */
    val reanalysisEpoch: StateFlow<Int> get() = _reanalysisEpoch

    /**
     * Ask the editor to re-analyze the open files among [paths], or all of them when [paths] is null. A request
     * naming no open file does nothing: a closed file shows no diagnostics, and is analyzed when it opens.
     * "Open" is what holds a live buffer here, which is every editor tab.
     */
    fun requestReanalysis(paths: Collection<Path>?) {
        if (paths != null && paths.none { openDocuments.containsKey(it.toAbsolutePath().normalize()) }) return
        _reanalysisEpoch.update { it + 1 }
    }

    /** Called by the editor on every change so cross-file analysis sees the latest text. */
    fun updateDocument(file: Path, text: String) {
        val norm = file.toAbsolutePath().normalize()
        val changed = openDocuments.put(norm, text) != text
        // An UNSAVED edit to a `res/` file must make the synthetic `R` (code `R.string.*`) reflect it before
        // save — drop the synthetic caches + nudge the live Java analyzers so the next analyze/complete
        // regenerates `R` from the now-buffer-aware resource repository (its fingerprint includes open res
        // buffers). Cheap cache-drops; the lazy repo rebuild is fingerprint-gated (only when content changed).
        if (changed && isResourcePath(norm)) invalidateResourceSynthetics()
        // An unsaved Kotlin edit reaches Java code through the light classes, and an unsaved Java edit reaches
        // Kotlin code through the buffer members, both read from this overlay.
        if (changed) overlayChanged(norm)
    }

    /**
     * The editor (re)loaded [file]'s buffer from disk: [text] is what the file holds, so the buffer has no
     * unsaved edit. The reload after an outside write must say so, or the overlay reads as edited and the next
     * build's flush writes it back over the file.
     */
    fun documentLoaded(file: Path, text: String) {
        updateDocument(file, text)
        diskBaselines[file.toAbsolutePath().normalize()] = text
    }

    /**
     * Re-read [file] into the overlay after a writer changed it on disk without going through [save].
     *
     * The overlay WINS over disk wherever it is consulted (the buffer-aware resource repository, the name
     * environments, the single-file re-index), so a write behind an open buffer would otherwise land on
     * disk and nowhere else, for as long as that buffer lives. Only refreshes a path that already HAS an
     * overlay: this must never make a file the editor never opened look open. Runs on the publishing
     * thread, so it stays one read of one file, skipped entirely for the editor's own saves (which carry
     * their text and are already in step).
     *
     * Takes disk even when the buffer had unsaved edits, unlike the UI's own re-sync, which leaves a
     * modified tab alone and flags it as changed on disk. The two are not in conflict: a writer that
     * bypassed the editor read DISK and wrote over it, so the unsaved edit is already gone from the file
     * either way, and the engine agreeing with what a build would compile is the better of two wrong
     * answers. The tab keeps showing the user's text, and their next keystroke pushes it back here.
     */
    fun refreshOverlay(file: Path) {
        val norm = file.toAbsolutePath().normalize()
        if (!openDocuments.containsKey(norm)) return
        // A binary/oversized file's overlay is the read-only placeholder FileBackend.readFile handed the
        // editor, not the file's bytes; re-reading it as text would put garbage where the placeholder was.
        if (isBinaryOnDisk(norm)) return
        val disk = runCatching { norm.readText() }.getOrNull() ?: return
        // replace(), not put(): the tab may have been closed between the containsKey and here, and this must
        // not resurrect an overlay for a file nothing has open.
        val previous = openDocuments.replace(norm, disk) ?: return
        diskBaselines[norm] = disk
        if (previous == disk) return
        if (isResourcePath(norm)) invalidateResourceSynthetics()
        overlayChanged(norm)
    }

    /**
     * The editor closed [file]'s tab: drop its overlay so analysis reads disk again.
     *
     * Without this the overlay outlives the tab for the whole session, and every later write to that file
     * from outside the editor is invisible behind text nothing is showing any more. Closing a modified tab
     * already discards the edit on the UI side, so keeping it here was divergence rather than a working
     * copy.
     */
    fun documentClosed(file: Path) {
        val norm = file.toAbsolutePath().normalize()
        diskBaselines.remove(norm)
        env.languageServers.documentClosed(norm)
        if (openDocuments.remove(norm) == null) return
        // Same reason as [updateDocument]: dropping a `res/` buffer changes what the synthetic `R` resolves,
        // and dropping a Kotlin buffer puts its light classes back on what disk holds.
        if (isResourcePath(norm)) invalidateResourceSynthetics()
        overlayChanged(norm)
    }

    /** Overlay-preferred current text: the live editor buffer if [file] is open, else its disk content. */
    fun readCurrentText(file: Path): String {
        val norm = file.toAbsolutePath().normalize()
        return openDocuments[norm] ?: norm.readText()
    }

    /**
     * Apply offset [edits] to [file], persisting to disk and the editor overlay together and firing one
     * batched mutation event (so the index, analyzers, and synthetic classes stay consistent). The general
     * form of [dev.ide.core.services.RefactorService]'s multi-file apply loop, used by the AI agent's edit
     * tools; the caller is responsible for permission gating.
     */
    fun applyDocumentEdits(file: Path, edits: List<DocumentEdit>) {
        val path = file.toAbsolutePath().normalize()
        val current = openDocuments[path] ?: runCatching { path.readText() }.getOrNull() ?: return
        val sb = StringBuilder(current)
        for (e in edits.sortedByDescending { it.offset }) {
            val s = e.offset.coerceIn(0, sb.length)
            val en = (e.offset + e.oldLength).coerceIn(s, sb.length)
            sb.replace(s, en, e.newText.toString())
        }
        val updated = sb.toString()
        updateDocument(path, updated)
        runCatching { path.parent?.let { Files.createDirectories(it) }; path.writeText(updated) }
            .onSuccess { diskBaselines[path] = updated }
        events.filesMutated(listOf(path), null)
    }

    /** Persist a single editor buffer to disk and keep it as the live overlay (it now equals disk). The
     *  invalidation chain (JDT binding-cache drop, res→R refresh, xml re-index, kt→facade refresh) runs as
     *  the [events] hub's [FileChanged][dev.ide.vfs.FileChanged] reaction, not inline here. */
    fun save(file: Path, text: String) {
        val path = file.toAbsolutePath().normalize()
        // A binary/oversized file opened in the editor is shown as a read-only placeholder (FileBackend
        // .readFile), so `text` here is that placeholder, not the file's real content. Writing it would
        // destroy the asset (an opened PNG becomes ~150 bytes of text). Leave such a file untouched.
        if (isBinaryOnDisk(path)) return
        openDocuments[path] = text
        overlayChanged(path)
        path.parent?.let { Files.createDirectories(it) }
        path.writeText(text)
        // What the save replaced, as last read or written, kept with the new text in local history.
        val before = diskBaselines.put(path, text)
        runCatching { localHistory.recordSave(path, before, text) }
        events.fileChanged(path, text)
    }

    /** A path under an Android `res/` tree — a change to it can change the synthetic R class. */
    private fun isResourcePath(path: Path): Boolean =
        path.toString().replace('\\', '/').contains("/res/")

    /**
     * Write live editor buffers to disk ("save all"). Completion runs off the in-memory overlay, but the
     * compiler reads sources from disk, so a build must flush first, or it compiles stale files. Only
     * writes when content actually changed. Public so the UI process can flush before a build runs in the
     * separate `:build` daemon — the daemon has no editor buffers of its own, so its own flush is a no-op and
     * it would otherwise compile whatever was last saved to disk (running stale code on an unsaved edit).
     *
     * Only a buffer with an unsaved edit (one that differs from its [diskBaselines] entry) is written. A clean
     * buffer that differs from disk means the FILE changed, from outside the IDE, and the file is newer.
     * An edited buffer still wins over an outside write: it is what the user sees and is building, and the tab
     * already flags that the two have diverged.
     */
    fun flushOpenDocuments() {
        for ((path, content) in openDocuments) {
            runCatching {
                if (diskBaselines[path] == content) return@runCatching
                // Same guard as save(): an opened binary/oversized file lives in the overlay as placeholder
                // text (its bytes never differ from that placeholder), so flushing it before a build would
                // overwrite the real bytes on disk. Skip it — this is the frequent PNG-corruption path.
                if (isBinaryOnDisk(path)) return@runCatching
                if (!Files.exists(path) || path.readText() != content) {
                    path.parent?.let { Files.createDirectories(it) }
                    path.writeText(content)
                }
                diskBaselines[path] = content
            }
        }
    }

    /**
     * True if [path] currently exists on disk as content the editor treats as non-text — a binary file (a
     * NUL byte within the first block) or one larger than [MAX_EDITOR_TEXT_BYTES]. This is the write-side
     * counterpart to [dev.ide.core.backend.FileBackend.readFile]'s binary sniff: a file that read-side
     * refuses to load as text must never be written back from an editor overlay. Errors sniff as "not
     * binary" so a genuine text file is never silently skipped.
     */
    private fun isBinaryOnDisk(path: Path): Boolean = runCatching {
        if (!Files.isRegularFile(path)) return@runCatching false
        if (Files.size(path) > MAX_EDITOR_TEXT_BYTES) return@runCatching true
        Files.newInputStream(path).use { ins ->
            val buf = ByteArray(8000)
            val n = ins.read(buf)
            n > 0 && (0 until n).any { buf[it].toInt() == 0 }
        }
    }.getOrDefault(false)

    // Synthetic classes (e.g. Android R) contributed via `platform.syntheticClass`, rendered to Java source and
    // merged into the overlay so they resolve for completion AND analysis like real types. Cached (the scan walks
    // resource dirs); invalidated when resources change (save/createFile/reindex). The Kotlin light classes are
    // NOT in here: they change with every Kotlin edit, so they are kept incrementally by [kotlinLightClasses].
    @Volatile
    private var syntheticCache: Map<String, CharArray>? = null

    private fun resourceSyntheticOverlay(): Map<String, CharArray> {
        syntheticCache?.let { return it }
        val providers = platform.extensions.extensions(SYNTHETIC_CLASS_EP)
            .filterNot { it is KotlinSyntheticClassProvider }
        if (providers.isEmpty()) return emptyMap<String, CharArray>().also { syntheticCache = it }
        val out = HashMap<String, CharArray>()
        for (m in modules()) {
            val ctx = object : SyntheticClassContext {
                override val module = m
                override val workspace = store.workspace
            }
            for (provider in providers) {
                val classes = runCatching { provider.classesFor(ctx) }.getOrDefault(emptyList())
                for (sc in classes) runCatching {
                    out[sc.fqName] = SyntheticJavaSource.emit(sc).toCharArray()
                }
            }
        }
        return out.also { syntheticCache = it }
    }

    /**
     * The Java-visible shapes of every module's Kotlin source, kept per file and read from the open buffer when
     * there is one, so Java code sees a Kotlin edit before it is saved and a save re-reads one file, not the
     * project. Bumping [kotlinLightGeneration] is what tells [syntheticOverlay] to look again; it stays a field
     * read while nothing changed, because the resolver asks for the overlay on every class lookup.
     */
    private val kotlinLightClasses = KotlinLightClasses()
    private val kotlinLightGeneration = AtomicLong()

    /** What [syntheticOverlay] last handed out, with the inputs it was built from. */
    private class SyntheticSnapshot(
        val resources: Map<String, CharArray>,
        val generation: Long,
        val kotlin: List<List<SyntheticClass>>,
        val map: Map<String, CharArray>,
    )

    @Volatile
    private var syntheticSnapshot: SyntheticSnapshot? = null
    private val syntheticLock = Any()

    /** fqName -> a light class and its Java text, so an unchanged class keeps the same array (the Java
     *  environment compares overlay entries by identity first, then by content). */
    private val lightClassSources = HashMap<String, Pair<SyntheticClass, CharArray>>()

    /**
     * Every synthetic class as FQN -> Java source: the resource-generated ones plus the Kotlin light classes
     * (a real Kotlin class wins over a generated one of the same name). Returns the SAME map instance until one
     * of them changes, and an edit that leaves every light class's shape alone (a function body) changes
     * nothing, so the Java environment keeps its caches.
     */
    internal fun syntheticOverlay(): Map<String, CharArray> {
        val resources = resourceSyntheticOverlay()
        val generation = kotlinLightGeneration.get()
        syntheticSnapshot?.let { if (it.resources === resources && it.generation == generation) return it.map }
        synchronized(syntheticLock) {
            val last = syntheticSnapshot
            if (last != null && last.resources === resources && last.generation == generation) return last.map
            val kotlin = kotlinLightClassLists()
            val map = if (last != null && last.resources === resources && last.kotlin.size == kotlin.size &&
                kotlin.indices.all { kotlin[it] === last.kotlin[it] }
            ) {
                last.map
            } else {
                val out = HashMap<String, CharArray>(resources)
                val live = HashSet<String>()
                for (classes in kotlin) for (sc in classes) {
                    val cached = lightClassSources[sc.fqName]
                    val chars = if (cached != null && (cached.first === sc || cached.first == sc)) cached.second
                    else runCatching { SyntheticJavaSource.emit(sc).toCharArray() }.getOrNull() ?: continue
                    lightClassSources[sc.fqName] = sc to chars
                    out[sc.fqName] = chars
                    live += sc.fqName
                }
                lightClassSources.keys.retainAll(live)
                out
            }
            return map.also { syntheticSnapshot = SyntheticSnapshot(resources, generation, kotlin, it) }
        }
    }

    /** Each module's Kotlin light classes, or nothing when the Kotlin provider isn't installed. */
    private fun kotlinLightClassLists(): List<List<SyntheticClass>> {
        if (platform.extensions.extensions(SYNTHETIC_CLASS_EP).none { it is KotlinSyntheticClassProvider }) {
            return emptyList()
        }
        val buffers = kotlinOverlay()
        return modules().map { m ->
            runCatching {
                kotlinLightClasses.classesFor(
                    m.id.value, KotlinSyntheticClassProvider.kotlinSourceRoots(m), buffers::get,
                )
            }.getOrDefault(emptyList())
        }
    }

    /** A Kotlin file changed on disk (save, outside write): its light classes are read again on next use. */
    private fun kotlinSourceChanged(path: Path) {
        kotlinLightClasses.invalidate(vfsPathKey(path.toAbsolutePath().normalize()))
        kotlinLightGeneration.incrementAndGet()
    }

    /**
     * [path], absolute and normalized already, as `VirtualFile.path` writes it: separated by `/` on every
     * host. `Path.toString` writes `\` on Windows, which is a key nothing keyed by a file's path holds: another
     * open file's unsaved Kotlin edits never reached completion, and a saved one kept its old light classes.
     */
    private fun vfsPathKey(path: Path): String = path.toString().replace(java.io.File.separatorChar, '/')

    private fun isKotlinPath(path: Path): Boolean =
        path.fileName?.toString()?.let { it.endsWith(".kt") || it.endsWith(".kts") } == true

    // Structured synthetic classes a KOTLIN file in a module should see (the Kotlin backend resolves them
    // directly, not via rendered Java source). Cached per module, swapped out (fresh list) on invalidation so
    // the symbol service — which caches by list identity — picks up resource changes.
    private val kotlinSyntheticCache = ConcurrentHashMap<String, List<SyntheticClass>>()

    /** The `R` classes [module]'s code can name: its own and one per library package, each holding what that
     *  package declares. For the fix that points a resource read through the wrong `R` at the right one. */
    internal fun rClassesFor(module: Module): List<SyntheticClass> =
        runCatching { kotlinSyntheticClasses(module) }.getOrDefault(emptyList()).filter { it.fqName.endsWith(".R") }

    /**
     * The synthetic ("light") classes a Kotlin file in [module] should resolve — Android `R`/`BuildConfig`,
     * ViewBinding, etc. — but NOT the Kotlin `<File>Kt` facades: those are Java-visible shapes of this
     * module's own Kotlin source, and a Kotlin file references its top-level declarations directly (seeing the
     * facade would be wrong and duplicate). Excludes the [KotlinSyntheticClassProvider] for exactly that reason.
     *
     * Covers [module]'s whole build closure, not just [module]: a dependency module's generated code — its
     * `<dep namespace>.R`, `BuildConfig`, ViewBinding classes — is on the consumer's compile classpath, and
     * with AGP's non-transitive R classes a consumer MUST name it (`com.example.feature.R.string.title`) to
     * read a library's resource. Contributed per module and deduped by FQ name with [module]'s own winning,
     * so two modules sharing a namespace can't shadow the one being edited. (The Java side gets the same
     * reach from [syntheticOverlay], which is workspace-wide.)
     */
    private fun kotlinSyntheticClasses(module: Module): List<SyntheticClass> =
        kotlinSyntheticCache.getOrPut(module.id.value) {
            val providers = platform.extensions.extensions(SYNTHETIC_CLASS_EP)
                .filterNot { it is KotlinSyntheticClassProvider }
            val byName = LinkedHashMap<String, SyntheticClass>()
            for (m in moduleBuildClosure(module)) {
                val ctx = object : SyntheticClassContext {
                    override val module = m
                    override val workspace = store.workspace
                }
                for (provider in providers) {
                    for (sc in runCatching { provider.classesFor(ctx) }.getOrDefault(emptyList())) {
                        byName.putIfAbsent(sc.fqName, sc)
                    }
                }
            }
            byName.values.toList()
        }

    /** Drop the cached synthetic classes so the next analyze/complete regenerates them (e.g. after a res edit),
     *  and list the Kotlin source roots again (files may have come or gone). */
    fun invalidateSyntheticClasses() {
        resFilesEpoch.incrementAndGet() // files may have come or gone under res/: re-walk before trusting the repo
        kotlinLightClasses.rescan()
        kotlinLightGeneration.incrementAndGet()
        invalidateResourceSynthetics()
    }

    /** Drop the resource-generated synthetic classes (R, BuildConfig, ViewBinding) only: what an edit under
     *  `res/` changes. Leaves the Kotlin light classes alone. */
    private fun invalidateResourceSynthetics() {
        // Drop the rendered synthetic R caches. The shared resource repository ([repoCache]) is NOT dropped
        // here: it is fingerprint-keyed on the res files, so a resource edit invalidates it on its own.
        syntheticCache = null; kotlinSyntheticCache.clear()
        // The lang-java analyzers hold a LIVE IntelliJ env whose facade caches the resolved synthetic `R` by
        // modification count — clearing the ide-core caches above regenerates the R SOURCE, but the Java env
        // keeps resolving the stale class until its PSI caches are dropped. Resource edits deliberately don't
        // dispose these analyzers (to keep the warm classpath env), so nudge each live one to drop its caches.
        // (The Kotlin symbol service re-reads the freshly-swapped synthetic list by identity, so it needs no
        // equivalent nudge.)
        invalidateAnalyzerCaches(CacheInvalidation.SYNTHETIC_CLASSES)
    }

    /** Tell every ALREADY-BUILT analyzer in every live module to drop what [reason] invalidates. Neutral by
     *  design: the host names the event, and each backend decides what that costs it, so a backend the host
     *  has never heard of participates exactly like the built-ins. Never builds an analyzer. */
    /**
     * Drop every cache this engine can rebuild on demand, because the system is short of memory: each live
     * analyzer's parse trees and resolution memos ([CacheInvalidation.MEMORY_PRESSURE]) and the engine's own
     * derived resource state (the parsed resource repositories, the rendered synthetic classes, the
     * custom-view factories). All are keyed on content fingerprints, so the next request recomputes exactly
     * what was there. Nothing the user has typed lives in any of them.
     */
    fun releaseMemory() {
        invalidateAnalyzerCaches(CacheInvalidation.MEMORY_PRESSURE)
        syntheticCache = null
        kotlinSyntheticCache.clear()
        repoCache.clear()
        resDiskFingerprints.clear()
        resourceModel.clear()
        runtimeLibsCache.clear()
        frameworkResCache.clear()
    }

    private fun invalidateAnalyzerCaches(reason: CacheInvalidation) {
        store.liveModuleContainers().forEach { it.peekService(MODULE_ANALYZERS)?.invalidateCaches(reason) }
    }

    /** One open `.java` buffer's overlay entry, kept until that buffer's text changes. */
    private class JavaOverlayEntry(val text: String, val fqcn: String?, val chars: CharArray)

    /** The overlay map last handed out, with the inputs it was built from. */
    private class JavaOverlaySnapshot(
        val synthetic: Map<String, CharArray>,
        val entries: List<JavaOverlayEntry>,
        val map: Map<String, CharArray>,
    )

    private val javaOverlayEntries = ConcurrentHashMap<Path, JavaOverlayEntry>()

    @Volatile
    private var javaOverlaySnapshot: JavaOverlaySnapshot? = null

    /**
     * The open `.java` buffers as an FQCN -> source overlay for the name environment, plus synthetic light
     * classes. The resolver asks for this on every class lookup, so the map is rebuilt only when a buffer's
     * text or the synthetic set changed; otherwise the same map, with the same arrays, is returned.
     */
    private fun overlay(): Map<String, CharArray> {
        val synthetic = syntheticOverlay()
        val entries = ArrayList<JavaOverlayEntry>()
        for ((path, content) in openDocuments) {
            if (!path.toString().endsWith(".java")) continue
            val entry = javaOverlayEntries[path]?.takeIf { it.text == content }
                ?: JavaOverlayEntry(content, fqcnOf(path, content), content.toCharArray())
                    .also { javaOverlayEntries[path] = it }
            entries += entry
        }
        javaOverlaySnapshot?.let { last ->
            if (last.synthetic === synthetic && last.entries.size == entries.size &&
                last.entries.indices.all { last.entries[it] === entries[it] }
            ) return last.map
        }
        javaOverlayEntries.keys.retainAll(openDocuments.keys)
        val map = HashMap<String, CharArray>(synthetic.size + entries.size)
        map.putAll(synthetic)
        for (e in entries) {
            // A real, open file overrides a synthetic of the same FQCN.
            map[e.fqcn ?: continue] = e.chars
        }
        javaOverlaySnapshot = JavaOverlaySnapshot(synthetic, entries, map)
        return map
    }

    /**
     * The open editor buffers for Kotlin source as a path → text overlay (keys match `VirtualFile.path`, i.e.
     * the absolute normalized path), for the Kotlin symbol model's cross-file freshness. A fresh snapshot per
     * call (NOT the live `openDocuments` map) so the model's content-diff in `setOverlay` works — handing back
     * the same mutable instance would always compare equal and never invalidate.
     */
    private fun kotlinOverlay(): Map<String, String> {
        val out = HashMap<String, String>()
        for ((path, content) in openDocuments) {
            val s = vfsPathKey(path)
            if (s.endsWith(".kt") || s.endsWith(".kts")) out[s] = content
        }
        return out
    }

    /** One open `.java` buffer's members by owner FQN, kept until that buffer's text changes. */
    private class JavaBufferEntry(val text: String, val members: Map<String, Collection<MemberValue>>)

    /** The members of every open `.java` buffer, merged; [version] moves only when they differ in value. */
    private class JavaBufferSnapshot(val generation: Long, val members: Map<String, List<MemberValue>>, val version: Long)

    private val javaBufferEntries = HashMap<Path, JavaBufferEntry>()
    private val javaBufferLock = Any()

    /** Bumped on every change to a `.java` overlay, so [javaBufferSnapshot] is a field read while none changed. */
    private val javaBufferGeneration = AtomicLong()

    @Volatile
    private var javaBufferSnapshot: JavaBufferSnapshot? = null

    /** Bumped after a saved `.java` file is re-indexed: the members the index serves for it may have changed. */
    private val javaIndexGeneration = AtomicLong()

    /**
     * The members declared by the open `.java` buffers. A buffer is parsed again only when its own text changed,
     * and the merged map keeps its [JavaBufferSnapshot.version] when the re-parse found the same members, which
     * is the case for any edit inside a method body.
     */
    private fun javaBufferSnapshot(): JavaBufferSnapshot {
        val generation = javaBufferGeneration.get()
        javaBufferSnapshot?.let { if (it.generation == generation) return it }
        synchronized(javaBufferLock) {
            val last = javaBufferSnapshot
            if (last != null && last.generation == generation) return last
            val openPaths = HashSet<Path>()
            var changed = false
            for ((path, content) in openDocuments) {
                if (!path.toString().endsWith(".java")) continue
                openPaths.add(path)
                val entry = javaBufferEntries[path]
                if (entry != null && (entry.text === content || entry.text == content)) continue
                val members = runCatching { JavaMembersByOwnerIndex.membersFor(JavaSourceIndexer.parse(content)) }
                    .getOrNull() ?: emptyMap()
                if (entry == null || entry.members != members) changed = true
                javaBufferEntries[path] = JavaBufferEntry(content, members)
            }
            if (javaBufferEntries.keys.retainAll(openPaths)) changed = true
            val snapshot = if (last != null && !changed) {
                JavaBufferSnapshot(generation, last.members, last.version)
            } else {
                val merged = HashMap<String, MutableList<MemberValue>>()
                for (entry in javaBufferEntries.values) {
                    entry.members.forEach { (owner, members) -> merged.getOrPut(owner) { ArrayList() }.addAll(members) }
                }
                JavaBufferSnapshot(generation, merged, (last?.version ?: 0L) + 1)
            }
            javaBufferSnapshot = snapshot
            return snapshot
        }
    }

    /**
     * Members of a currently-OPEN Java SOURCE class [fqn], parsed from its live editor buffer, so a Kotlin file
     * sees UNSAVED Java edits (a new method, a changed signature) — the save-driven `java.membersByOwner` index
     * only reflects saved files. Null when no open `.java` buffer declares [fqn]: the Kotlin backend then falls
     * back to the index. Reuses the ONE producer ([JavaMembersByOwnerIndex.membersFor], same shape encoding) so
     * live and saved members decode identically. Wired to [KotlinSourceAnalyzer.javaSourceMemberProvider].
     */
    private fun javaSourceBufferMembers(fqn: String): List<MemberValue>? = javaBufferSnapshot().members[fqn]

    /** Moves when a Java source class's members may have changed: an open buffer's members, or a re-indexed
     *  save. Wired to [KotlinSourceAnalyzer.javaSourceStamp]. */
    internal fun javaSourceStamp(): Long = javaBufferSnapshot().version * 1_000_003L + javaIndexGeneration.get()

    /** The overlay for [path] was set, changed or removed: tell whatever reads that kind of buffer to look again. */
    private fun overlayChanged(path: Path) {
        when {
            isKotlinPath(path) -> kotlinLightGeneration.incrementAndGet()
            path.toString().endsWith(".java") -> javaBufferGeneration.incrementAndGet()
        }
    }

    private fun fqcnOf(path: Path, text: String): String? {
        val cls =
            path.fileName.toString().removeSuffix(".java").takeIf { it.isNotEmpty() } ?: return null
        val pkg = PACKAGE_DECL.find(text)?.groupValues?.get(1)
        return if (pkg.isNullOrEmpty()) cls else "$pkg.$cls"
    }

    val workspaceRoot: Path get() = store.rootPath

    /** The user's live-template macro additions/overrides/disables for [languageId] (null = every language) —
     *  the global set overlaid by the project set, disabled entries kept (the completion contributor removes
     *  those). The shipped built-ins are NOT included (the language backends emit those). Read from the same
     *  files the customization backend writes ([EditorCustomizationStore.standard]); stateless + read-through. */
    fun userMacros(languageId: String?): List<dev.ide.core.customize.MacroDef> =
        dev.ide.core.customize.EditorCustomizationStore.standard(
            globalDir = { sharedCachesRoot },
            projectRoot = { workspaceRoot },
        ).userMacros(languageId)

    /** The model's current revision (bumped on every model commit). A separate-process build runner passes
     *  this to the daemon so it reloads `module.toml` from disk when the model changed since it last opened
     *  — without it, a build in `:build` keeps using the config frozen at the daemon's first open. */
    val modelGeneration: Int get() = store.generation

    // ---- settings (the Settings screen) -----------------------------------------------------------

    /** User-tunable completion knobs (max items + optional contributors); applied to the next [complete]. */
    @Volatile
    var completionOptions: CompletionOptions =
        CompletionOptions()

    /** Settings pages contributed by plugins (the built-in pages are assembled by the backend). */
    fun settingsPages(): List<SettingsPage> =
        platform.extensions.extensions(SETTINGS_PAGE_EP)

    /** Every registered analyzer — the inspection catalogue for the Analysis settings list. */
    fun registeredAnalyzers(): List<Analyzer> =
        platform.extensions.extensions(ANALYZER_EP)

    @Volatile
    private var inspectionProfileState: AnalysisProfile = loadInspectionProfile()

    /** The active inspection profile (enable/disable + severity overrides), persisted per project. */
    fun inspectionProfile(): AnalysisProfile = inspectionProfileState

    /**
     * Enable/disable inspection [id] and override its severity ([severity] null = no override, use the
     * analyzer default). Persists to `.platform/inspections.properties` and re-configures the live engine
     * (which re-publishes diagnostics for open files).
     */
    fun setInspection(
        id: AnalyzerId, enabled: Boolean, severity: Severity?
    ) {
        val cur = inspectionProfileState
        val disabled = cur.disabled.toMutableSet().apply { if (enabled) remove(id) else add(id) }
        val overrides = cur.severityOverrides.toMutableMap()
            .apply { if (severity != null) put(id, severity) else remove(id) }
        val next = AnalysisProfile(disabled, overrides)
        inspectionProfileState = next
        persistInspectionProfile(next)
        analysisEngine.configure(next)
        // Switching a check off or on ends its quarantine, if it had one.
        publishQuarantined()
    }

    private val autoDisabledState = MutableStateFlow<List<dev.ide.ui.backend.UiAutoDisabledInspection>>(emptyList())

    /**
     * The installed plugins' analyzers the engine switched off this session for being too slow or failing, oldest
     * first. Shown to the user, who otherwise just sees a check stop reporting; an entry goes away when it is
     * turned back on ([releaseQuarantinedAnalyzer]) or the user switches that check off or on.
     */
    val autoDisabledInspections: StateFlow<List<dev.ide.ui.backend.UiAutoDisabledInspection>> get() = autoDisabledState

    /** Put the switched-off analyzer [id] back to work. The caller re-runs analysis to bring its findings back. */
    fun releaseQuarantinedAnalyzer(id: AnalyzerId) {
        analysisEngine.releaseQuarantine(id)
        publishQuarantined()
    }

    private fun publishQuarantined() {
        val names = env.pluginCatalog.all.associate { it.id to it.name }
        autoDisabledState.value = analysisEngine.quarantinedAnalyzers.map { q ->
            dev.ide.ui.backend.UiAutoDisabledInspection(
                id = q.analyzer.value,
                displayName = q.displayName,
                pluginName = names[q.plugin.value] ?: q.plugin.value,
                slow = q.cause == dev.ide.analysis.impl.QuarantinedAnalyzer.Cause.SLOW,
                tookMs = q.tookMs,
                budgetMs = q.budgetMs,
                times = q.times,
            )
        }
    }

    private val projectSettingsFile: Path get() = store.rootPath.resolve(".platform/settings.properties")
    private val inspectionsFile: Path get() = store.rootPath.resolve(".platform/inspections.properties")

    /** Read a per-project generic-settings value (the store behind PROJECT-scoped settings pages). */
    fun projectPref(key: String): String? = cachedProjectSettings().getProperty(key)

    /**
     * Write a per-project generic-settings value. Readers see it at once. From the UI thread the file is written
     * in the background ([flushProjectPrefs] on [projectPrefsIo]): the file tree saves its expanded folders here
     * after every expand or collapse, and a settings toggle lands here too, and rewriting the file on main held it
     * for seconds on busy storage, as the app preferences did. A build flushes first, since the build process
     * reads this file.
     */
    fun setProjectPref(key: String, value: String) {
        synchronized(projectSettingsLock) {
            val props = java.util.Properties().apply { putAll(cachedProjectSettings()) }
            props.setProperty(key, value)
            projectSettingsCache = props
            projectPrefsDirty = true
        }
        if (!BackgroundThreads.onUiThread()) return flushProjectPrefs()
        if (projectPrefsFlushQueued.compareAndSet(false, true)) {
            try {
                projectPrefsIo.execute {
                    projectPrefsFlushQueued.set(false)
                    flushProjectPrefs()
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                projectPrefsFlushQueued.set(false)
                flushProjectPrefs()
            }
        }
    }

    /** True while a project setting written from the UI thread has not reached the file yet. */
    fun projectPrefsPending(): Boolean = projectPrefsDirty

    /** Write the project settings now if a change is waiting. Off the lock readers take, one writer at a time. */
    fun flushProjectPrefs() = synchronized(projectPrefsWriteLock) {
        val snapshot = synchronized(projectSettingsLock) {
            if (!projectPrefsDirty) return@synchronized null
            projectPrefsDirty = false
            projectSettingsCache?.let { java.util.Properties().apply { putAll(it) } }
        } ?: return@synchronized
        storeProps(projectSettingsFile, snapshot, "CodeAssist project settings")
        synchronized(projectSettingsLock) { projectSettingsStamp = fileStamp(projectSettingsFile) }
    }

    @Volatile
    private var projectPrefsDirty = false
    private val projectSettingsRecheckQueued = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Read the project settings now, on the calling thread, so the editor screen's first reads find them. */
    fun warmProjectSettings() {
        runCatching { cachedProjectSettings() }
    }
    private val projectPrefsFlushQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    private val projectPrefsWriteLock = Any()

    /** The file's id, modification time and size: what changes when this or another process rewrites it. */
    private fun fileStamp(file: Path): List<Any?>? = runCatching {
        val a = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes::class.java)
        listOf(a.fileKey(), a.lastModifiedTime().toMillis(), a.size())
    }.getOrNull()

    /**
     * The project settings as last read, re-read only when the file changed. Each project-scoped control on a
     * Settings page reads one key, and opening and parsing the file per key (often on shared storage, on the
     * UI thread) made those pages lag. The result is shared: callers must not mutate it.
     */
    private fun cachedProjectSettings(): java.util.Properties = synchronized(projectSettingsLock) {
        // A page reads its keys back to back: one stat answers for all of them, as the app prefs do.
        val now = System.nanoTime()
        projectSettingsCache?.takeIf { now - projectSettingsCheckedAt < PROJECT_SETTINGS_RECHECK_NS }?.let { return it }
        // A change still on its way to the file is newer than the file.
        projectSettingsCache?.takeIf { projectPrefsDirty }?.let { return it }
        // The UI thread never stats: it gets the cache, and the check runs in the background for the next read.
        projectSettingsCache?.takeIf { BackgroundThreads.onUiThread() }?.let { cached ->
            if (projectSettingsRecheckQueued.compareAndSet(false, true)) {
                runCatching {
                    projectPrefsIo.execute {
                        projectSettingsRecheckQueued.set(false)
                        synchronized(projectSettingsLock) { projectSettingsCheckedAt = 0L }
                        cachedProjectSettings()
                    }
                }.onFailure { projectSettingsRecheckQueued.set(false) }
            }
            return cached
        }
        val stamp = fileStamp(projectSettingsFile)
        projectSettingsCheckedAt = now
        projectSettingsCache?.takeIf { stamp == projectSettingsStamp }?.let { return it }
        return loadProps(projectSettingsFile).also { projectSettingsCache = it; projectSettingsStamp = stamp }
    }

    /** When the project settings file was last stat'ed, under [projectSettingsLock]. */
    private var projectSettingsCheckedAt = 0L

    // --- active build variant (per module) -----------------------------------------------------
    // The build variant the editor analyzes against and the build/run default targets. Persisted per
    // module in .platform/settings.properties; defaults to the module's default (debug-ish) variant.

    private fun variantPrefKey(module: Module) = "variant.${module.name}"

    /** The active build-variant name for [module] (its persisted choice, else the default variant, else "main"). */
    fun activeVariant(module: Module): String =
        projectPref(variantPrefKey(module))
            ?: AndroidVariants.defaultVariant(module)?.name
            ?: "main"

    /** All selectable build-variant names for [module] (empty for a non-Android module). */
    fun listVariants(module: Module): List<String> =
        AndroidVariants.compute(module).map { it.name }

    /** Select [variantName] as [module]'s active variant; re-analyzes + re-indexes if it changed (the hub's
     *  `variant.*` settings reaction; a variant switch changes the variant-filtered classpath). */
    fun setActiveVariant(module: Module, variantName: String) {
        if (activeVariant(module) == variantName) return
        setProjectPref(variantPrefKey(module), variantName)
        events.settingChanged(
            BuiltInSettingsPages.BUILD, variantPrefKey(module), projectScoped = true,
        )
    }

    /** [listVariants] by module name (the string-keyed backend surface). */
    fun listVariants(moduleName: String): List<String> =
        modules().firstOrNull { it.name == moduleName }?.let { listVariants(it) } ?: emptyList()

    /** The active variant for [moduleName], or null when the module is unknown or has no variants (non-Android). */
    fun activeVariant(moduleName: String): String? {
        val m = modules().firstOrNull { it.name == moduleName } ?: return null
        if (listVariants(m).isEmpty()) return null
        return activeVariant(m)
    }

    /** [setActiveVariant] by module name (no-op for an unknown module). */
    fun setActiveVariant(moduleName: String, variantName: String) {
        modules().firstOrNull { it.name == moduleName }?.let { setActiveVariant(it, variantName) }
    }

    /** The active variant's dependency config-name set for [module] (null = non-Android → no variant filter). */
    private fun activeConfigs(module: Module): Set<String>? =
        AndroidVariants.select(module, activeVariant(module))?.configurations

    private fun persistInspectionProfile(profile: AnalysisProfile) {
        // "<id>=off" disables; "<id>=<SEVERITY>" overrides; an enabled-default analyzer is simply omitted.
        val props = java.util.Properties()
        for (id in profile.disabled) props.setProperty(id.value, "off")
        for ((id, sev) in profile.severityOverrides) if (id !in profile.disabled) props.setProperty(
            id.value, sev.name
        )
        storeProps(inspectionsFile, props, "CodeAssist inspection profile")
    }

    private fun loadInspectionProfile(): AnalysisProfile {
        val props = loadProps(inspectionsFile)
        if (props.isEmpty) return AnalysisProfile.DEFAULT
        val disabled = mutableSetOf<AnalyzerId>()
        val overrides = mutableMapOf<AnalyzerId, Severity>()
        for (name in props.stringPropertyNames()) {
            val v = props.getProperty(name)
            if (v.equals("off", ignoreCase = true)) disabled.add(AnalyzerId(name))
            else runCatching { Severity.valueOf(v) }.getOrNull()
                ?.let { overrides[AnalyzerId(name)] = it }
        }
        return AnalysisProfile(disabled, overrides)
    }

    private val settingsLog by lazy { Log.logger("ide.settings") }

    /** Best-effort read: a settings file this process cannot read (an unreadable project tree) or one that is
     *  truncated/corrupt reads as EMPTY, so the caller falls back to defaults. A preference is never worth
     *  failing an operation over, let alone taking the process down. */
    private fun loadProps(file: Path): java.util.Properties = java.util.Properties().apply {
        runCatching { if (Files.exists(file)) Files.newInputStream(file).use { load(it) } }
            .onFailure { settingsLog.warn("Couldn't read ${file.fileName}; using defaults: ${it.javaClass.simpleName}") }
    }

    /** Best-effort write, for the same reason as [loadProps] — plus one from the field: a project on a tree
     *  the app may not write made every preference change (toggling an inspection, picking a build variant)
     *  throw `AccessDeniedException` out of the UI and kill the app. The setting still applies to this
     *  session; only its persistence is lost, and the user is told once, through the ERROR log. */
    private fun storeProps(file: Path, props: java.util.Properties, comment: String) {
        runCatching {
            Files.createDirectories(file.parent)
            Files.newOutputStream(file).use { props.store(it, comment) }
        }.onFailure {
            settingsLog.error("Couldn't save ${file.fileName}; the change applies to this session only", it)
        }
    }

    /**
     * Delete the project's regenerable caches under `.platform/caches` (language extension, custom-view,
     * preview, and build caches) — never source, settings, or the shared cross-project index store. Returns
     * a short human summary of the space freed.
     */
    fun clearProjectCaches(): String {
        val cachesRoot = store.rootPath.resolve(".platform/caches")
        var freed = 0L
        var removed = 0
        for (name in CLEARABLE_CACHE_DIRS) {
            val dir = cachesRoot.resolve(name)
            if (!Files.isDirectory(dir)) continue
            runCatching {
                Files.walk(dir).use { s ->
                    s.filter { Files.isRegularFile(it) }
                        .forEach { freed += runCatching { Files.size(it) }.getOrDefault(0L) }
                }
                Files.walk(dir).use { s ->
                    s.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
                removed++
            }
        }
        return if (removed == 0) "Caches already clear" else "Freed ${humanBytes(freed)}"
    }

    private fun humanBytes(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> "%.1f GB".format(bytes / 1e9)
        bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1e6)
        bytes >= 1_000 -> "%.0f KB".format(bytes / 1e3)
        else -> "$bytes B"
    }

    fun modules(): List<Module> = store.workspace.projects.flatMap { it.modules }

    /** Module display names — so a host can log/show them without depending on the model API. */
    fun moduleNames(): List<String> = modules().map { it.name }

    /** The project templates registered into this workspace's platform (the Create-Project gallery). */
    fun projectTemplates(): List<ProjectTemplate> =
        ProjectTemplateRegistry(platform.extensions).all()

    /** The model project's display name (e.g. "MyApp"), falling back to the workspace dir name. */
    fun projectDisplayName(): String =
        store.workspace.projects.firstOrNull()?.name ?: (workspaceRoot.fileName?.toString()
            ?: "workspace")

    /** WORKSPACE-scoped sync driver for a project whose model comes from a foreign build system. */
    internal val projectSync: ProjectSyncService
        get() = store.workspaceContainer.getService(PROJECT_SYNC_SERVICE)

    /** True when this project's model comes from a foreign build system's files (compatibility mode). */
    fun isCompatibilityMode(): Boolean = projectSync.isExternal()

    /**
     * The build system a compatibility-mode project is read from, as its importer names it ("Gradle", "Amper",
     * or a plugin's). A project only the marker still claims (its importer is gone) was a Gradle import.
     */
    fun compatibilityBuildSystemName(): String = projectSync.cachedImporter()?.displayName ?: "Gradle"

    /**
     * True when [convertToNative] can make this project native. Only a Gradle import: converting moves the
     * Gradle build files aside, and for another build system there is nothing to move, so its importer would
     * keep claiming the folder and put the project straight back in compatibility mode.
     */
    fun canConvertToNative(): Boolean {
        val importer = projectSync.importer()
        return if (importer != null) importer.id == BuildSystemId.GRADLE_COMPAT
        else projectSync.marker()?.importerId == BuildSystemId.GRADLE_COMPAT.value
    }

    /** The notes recorded at import/sync time (what the importer couldn't fully extract). */
    fun compatibilityNotes(): List<String> = projectSync.marker()?.notes ?: emptyList()

    /** True when a watched build file changed since the last sync, so the model is out of date. */
    fun isSyncStale(): Boolean = projectSync.isStale()

    /**
     * True when this project was adopted from a folder nothing recognized (see [adoptPlainFolderAt]) and
     * still has no modules, so it is open for editing but cannot be built.
     *
     * Both halves matter. The marker alone would keep accusing a project the user has since set up; the empty
     * module list alone would accuse a project whose modules were merely deleted.
     */
    fun isUnrecognizedProject(): Boolean =
        modules().isEmpty() && UnrecognizedProjectMarker.exists(workspaceRoot)

    /** Where an [isUnrecognizedProject] project's folder came from (a clone URL), or blank if not recorded. */
    fun unrecognizedProjectOrigin(): String =
        UnrecognizedProjectMarker.read(workspaceRoot)?.origin.orEmpty()

    /**
     * Re-read the build files still present at [workspaceRoot] into the OPEN model: add the modules they
     * declare, refresh each module's dependencies and facets from them, and drop the modules they no longer
     * declare. Model + persistence only; the caller re-resolves dependencies and re-indexes afterwards.
     */
    internal suspend fun syncFromBuildFiles(): ProjectSyncOutcome = projectSync.sync(SyncReason.MANUAL)

    /**
     * True when this project's importer syncs before builds ([dev.ide.model.sync.ProjectImporter.syncBeforeBuild]),
     * so a build should go through [syncBeforeBuildIfNeeded] first. Reads the remembered detection (see
     * [ProjectSyncService.cachedImporter]); whether a sync is actually due is [syncBeforeBuildIfNeeded]'s, off the main thread.
     */
    fun syncsBeforeBuild(): Boolean = runCatching { projectSync.cachedImporter()?.syncBeforeBuild == true }.getOrDefault(false)

    /**
     * Sync the project before a build when its importer asks for that and is out of date
     * ([dev.ide.model.sync.ProjectImporter.syncBeforeBuild]), then re-resolve dependencies and re-index when the
     * model changed, as a manual Sync does, so the build sees new modules with their libraries in place.
     * Returns the sync's outcome, or null when no sync was due. Must run in the IDE's process: the `:build`
     * daemon reads the model from disk and would not see a sync of its own copy.
     */
    internal suspend fun syncBeforeBuildIfNeeded(): ProjectSyncOutcome? {
        val importer = projectSync.importerToSyncBeforeBuild() ?: return null
        val outcome = projectSync.sync(SyncReason.BUILD_FILE_CHANGED)
        if (outcome.ok && outcome.modelChanged) {
            dependencies.retryDependencyResolution()
            reindex()
        }
        if (!outcome.ok) Log.logger("ide.sync").warn("sync before build (${importer.displayName}) failed: ${outcome.message}")
        return outcome
    }

    /**
     * The target this compatibility-mode project's Kotlin Multiplatform modules are imported for, or null
     * when no module could be imported as either Android or the JVM. Reads the build scripts.
     */
    fun kmpTargetChoice(): GradleKmp.Platform? =
        if (!isCompatibilityMode()) null else GradleImport.kmpTargetChoice(workspaceRoot)

    /**
     * The targets a NATIVE project's multiplatform modules record ([dev.ide.lang.kotlin.build.KotlinFacet.targets])
     * and the one they are shaped for, or null when there is nothing to switch between (or the project is a Gradle
     * import, whose choice is [kmpTargetChoice]).
     */
    internal fun nativeKmpChoice(): KmpSwitch.Choice? = if (isCompatibilityMode()) null else KmpSwitch.choice(store)

    /**
     * Reshape a native project's multiplatform modules for [target] from what their facets record (no build
     * scripts involved), then save. The caller re-resolves dependencies and re-indexes, as after a sync.
     */
    internal fun switchNativeKmpTarget(target: String): ProjectSyncOutcome {
        val level = modules().firstOrNull()?.languageLevel ?: LanguageLevel.JAVA_17
        val changed = KmpSwitch.switch(store, target, level)
        if (changed.isEmpty()) return ProjectSyncOutcome(true, "Already on $target.")
        invalidateAnalyzers()
        invalidateSyntheticClasses()
        return ProjectSyncOutcome(true, "Switched ${changed.joinToString()} to $target.", modelChanged = true)
    }

    /**
     * Import the multiplatform modules for [platform] from now on, and re-sync. The modules the switch
     * changes are rebuilt rather than refreshed: a refresh keeps a module's type, merges its source roots and
     * keeps its facets, so the old target's `androidMain` roots and `[android]` facet would survive it.
     */
    internal suspend fun switchKmpTarget(platform: GradleKmp.Platform): ProjectSyncOutcome {
        if (!isCompatibilityMode()) return switchNativeKmpTarget(if (platform == GradleKmp.Platform.ANDROID) KmpShapes.ANDROID else KmpShapes.JVM)
        fun shapes() = GradleImport.parse(workspaceRoot)?.modules.orEmpty()
            .associate { it.name to (it.kind to it.kmp?.platform) }
        val before = shapes()
        GradleKmp.setPreference(workspaceRoot, platform)
        val changed = shapes().filter { (name, shape) -> before[name] != shape }.keys
        return projectSync.sync(SyncReason.MANUAL, recreate = changed)
    }

    /** Convert this compatibility-mode project to a native CodeAssist project (see [GradleImport.convertToNative]).
     *  Pure disk operation — the model is already the source of truth, so nothing needs re-resolving. */
    internal fun convertToNative(): GradleImport.ConvertOutcome = GradleImport.convertToNative(workspaceRoot)

    /** Restore a converted project's Gradle build files and re-enter compatibility mode. */
    internal fun revertToGradle(): GradleImport.ConvertOutcome = GradleImport.revertToGradle(workspaceRoot)

    @Volatile private var excludedDirsMemo: Pair<Int, Set<Path>>? = null

    /**
     * The directories that hold derived output and are not project content, absolute and normalized: every
     * content root a module declares with [ContentRole.EXCLUDED] (`bin/`, `obj/`), and each module's own
     * `build/` directory. They only matter where one sits inside a source root, which happens when a root is
     * the module's own directory: a sweep then skips them ([contentFilesUnder]) and the tree draws them as output.
     */
    fun excludedDirs(): Set<Path> {
        val generation = store.generation
        excludedDirsMemo?.let { if (it.first == generation) return it.second }
        val out = modules().flatMapTo(HashSet()) { it.derivedOutputDirs() }
        excludedDirsMemo = generation to out
        return out
    }

    /** Every file under [root] that is project content: the walk skips [excludedDirs]. */
    fun contentFilesUnder(root: Path): List<Path> = dev.ide.model.contentFilesUnder(root, excludedDirs())

    fun sourceRoots(module: Module): List<Path> {
        // [moduleForFile] asks for every module's roots on each call, and the editor asks that per pass and per
        // lookup; resolving each content root re-normalized its path every time (~7 MB per 30 s of typing on a
        // device profile). Kept per module for the model revision it was read at, so a new root shows at once.
        val generation = store.generation
        sourceRootsMemo[module.id]?.let { if (it.generation == generation) return it.roots }
        val roots = module.sourceSets.flatMap { it.contentRoots }
            .filter { ContentRole.SOURCE in it.roles || ContentRole.GENERATED in it.roles }
            .map { Paths.get(it.dir.path) }
        sourceRootsMemo[module.id] = CachedRoots(generation, roots)
        return roots
    }


    /** Content roots to surface in the project tree — code, resources, and assets (so `res/` is editable). */
    fun treeRoots(module: Module): List<Path> {
        return module.sourceSets.flatMap { it.contentRoots }
            .filter { cr -> cr.roles.any(::surfacedInTree) }.map { Paths.get(it.dir.path) }
    }

    /**
     * The same surfaced roots as [treeRoots], but keeping each root's source-set name and [ContentRole]s
     * so the tree can pick a distinct icon (Java sources vs `res/` vs `assets/`) and know which roots are
     * package contexts (compactable + new-class targets).
     */
    fun treeRootsDetailed(module: Module): List<TreeRootInfo> {
        val declared = module.sourceSets.flatMap { ss ->
            ss.contentRoots.filter { cr -> cr.roles.any(::shownInTree) }
                .map { TreeRootInfo(Paths.get(it.dir.path), ss.name, it.roles) }
        }
        return declared + conventionJniLibRoots(module, declared)
    }

    /**
     * `src/<set>/jniLibs` folders an Android module never declared. A project made before 3.3 has no `jniLibs`
     * root in its model (the default source sets are only written when a module is added), yet the build
     * packages the folder by convention (`AndroidBuildSystem.jniLibRoots`), as AGP does. Showing it here keeps
     * the tree in step with the build: without it the folder was reachable only from the All Files view.
     * Android-ness is read from the model (a module with an Android `res` root), since ide-core does not
     * depend on the Android support module.
     */
    private fun conventionJniLibRoots(module: Module, declared: List<TreeRootInfo>): List<TreeRootInfo> {
        val android = module.sourceSets.any { ss -> ss.contentRoots.any { ContentRole.ANDROID_RES in it.roles } }
        if (!android) return emptyList()
        val moduleDir = moduleRoot(module) ?: return emptyList()
        val known = declared.mapTo(HashSet()) { it.path.toAbsolutePath().normalize() }
        return module.sourceSets.map { it.name }.distinct().mapNotNull { set ->
            val dir = moduleDir.resolve("src").resolve(set).resolve("jniLibs").toAbsolutePath().normalize()
            if (dir in known || !Files.isDirectory(dir)) null
            else TreeRootInfo(dir, set, setOf(ContentRole.JNI_LIBS))
        }
    }

    /**
     * The module's `AndroidManifest.xml` (from its [AndroidFacet]), or null for a non-Android module. It
     * sits above the source roots, so the tree surfaces it explicitly. Resolved relative to the module dir
     * (derived from the output dir's `build/classes` convention).
     */
    fun manifestPath(module: Module): Path? {
        val facet = module.facets.get(AndroidFacet.KEY) ?: return null
        return Paths.get(module.dir.path).resolve(facet.manifest)
    }

    /**
     * The module's root directory on disk, where its `module.toml` lives. Nullable only for the callers that
     * still treat it as fallible; the model answers it directly now, rather than deriving it from the
     * `<moduleRoot>/build/classes` output convention.
     */
    fun moduleRoot(module: Module): Path? = Paths.get(module.dir.path)

    /**
     * The dotted package a [dir] corresponds to — its path relative to the enclosing source root — or null
     * when [dir] isn't under any module's source root. Returns "" for a source root itself (default package).
     * Used to scaffold a `package` line when a new `.java`/`.kt`/`.aidl` file is created in the tree.
     *
     * `aidl/` roots count: AIDL is package-structured the same way, and its imports resolve through that
     * layout, so a new `.aidl` needs the same `package` line a Java file in the same position would get.
     */
    fun packageOf(dir: Path): String? {
        val d = dir.toAbsolutePath().normalize()
        for (m in modules()) for (root in sourceRoots(m) + aidlRoots(m)) {
            val r = root.toAbsolutePath().normalize()
            if (d == r) return ""
            if (d.startsWith(r)) return r.relativize(d).toString().replace('/', '.')
                .replace('\\', '.').trim('.')
        }
        return null
    }

    /** A module's `aidl/` content roots: package contexts for the tree and for [packageOf], but not
     *  compiled as Java/Kotlin sources, so they stay out of [sourceRoots]. */
    fun aidlRoots(module: Module): List<Path> = module.sourceSets.flatMap { it.contentRoots }
        .filter { ContentRole.AIDL in it.roles }
        .map { Paths.get(it.dir.path) }

    /**
     * The module that owns [file] (its source root is a prefix), or null if outside the project. A file a
     * language server serves is also owned outside the source roots: see [moduleForLanguageServerFile].
     */
    fun moduleForFile(file: Path): Module? {
        val target = file.toAbsolutePath().normalize()
        return modules().firstOrNull { module -> sourceRoots(module).any { target.startsWith(it) } }
            ?: moduleForLanguageServerFile(target)
    }

    /** Transitive subtypes of [superFqn] from the workspace subtype index (binary + Java/Kotlin source), for
     *  `new`-position completion. Bounded BFS (budget-capped, visited-guarded) over [dev.ide.index.SubtypeIndex];
     *  the index is keyed by simple name, so a same-named unrelated type may slip in (harmless for completion). */
    private fun javaSubtypesOf(superFqn: String): List<dev.ide.lang.java.completion.JavaCompletion.IndexedType> {
        val out = LinkedHashMap<String, dev.ide.lang.java.completion.JavaCompletion.IndexedType>()
        val seen = HashSet<String>().apply { add(superFqn) }
        val queue = ArrayDeque<String>().apply { add(superFqn) }
        var budget = 300
        while (queue.isNotEmpty() && budget-- > 0) {
            val key = dev.ide.index.SubtypeIndex.key(queue.removeFirst())
            for (id in dev.ide.index.SubtypeIndex.ALL) {
                val hits = runCatching { indexService.exact<dev.ide.index.SubtypeValue>(id, key) }.getOrNull() ?: emptySequence()
                for (v in hits) {
                    if (seen.add(v.fqn)) {
                        out[v.fqn] = dev.ide.lang.java.completion.JavaCompletion.IndexedType(v.fqn, v.kind)
                        queue.add(v.fqn)
                    }
                }
            }
        }
        return out.values.toList()
    }

    /** The per-(module, language) analyzer, resolved (and cached) as a MODULE-scoped service. A language no
     *  backend claims gets the [PlainTextAnalyzer], NOT the Java one: parsing e.g. a `res/raw/notes.txt` as
     *  Java reports its whole content as errors. */
    private fun analyzerFor(
        module: Module, language: LanguageId = LanguageId("java")
    ): SourceAnalyzer =
        if (hasLanguageBackend(language)) module.service(MODULE_ANALYZERS).analyzer(language) else PlainTextAnalyzer

    private val contextLog by lazy { Log.logger("ide.compilationContext") }

    /**
     * The analysis inputs for [module] in [language]: a [dev.ide.lang.CompilationContextProvider] that claims
     * the language if one answers, otherwise the model-derived JVM context.
     *
     * The provider seam exists because [ModuleCompilationContext] describes a module the only way the model
     * can on its own: a classpath, a platform SDK boot classpath, a Java language level. A plugin for a
     * language whose inputs are a virtualenv or an include path has to supply them itself, and a provider
     * that returns null (or throws) leaves the host's context in place.
     */
    private fun compilationContext(module: Module, language: LanguageId): CompilationContext {
        val variant = activeConfigs(module)
        return CompilationContexts.resolve(
            providers = platform.extensions.extensions(COMPILATION_CONTEXT_PROVIDER_EP),
            workspace = store.workspace,
            module = module,
            language = language,
            variant = variant,
            onError = { provider, t ->
                contextLog.warn(
                    "${provider::class.simpleName} failed for ${language.id}; using the model-derived context", t,
                )
            },
        ) { ModuleCompilationContext.create(store.workspace, module, variant) }
    }

    /**
     * The API-level check's inputs for the module [id] as the model holds it NOW (so editing minSdk in Module
     * Settings applies on the next analysis pass), or null when the table is not bundled.
     *
     * An Android module gets the minSdk check. Its table is the bundled one unless the module compiles against
     * a newer installed platform, whose own `api-versions.xml` then answers. A plain JVM module gets the JDK
     * table against its Java language level, reported as an error where the build enforces it (`--release` on
     * a desktop JDK) and as a warning on the device, whose build compiles against `android.jar`'s `java.*`.
     */
    private fun apiLevelContext(id: ModuleId): ApiLevelContext? {
        // The checks ask once per call they look at, so a pass asks hundreds of times. Rebuilding meant walking
        // the workspace for the module and mapping (and normalizing) every boot-classpath path each time, so
        // keep the answer for the model revision it was read at, re-reading at most every couple of seconds
        // (a platform installed under the same model revision still turns up).
        val now = System.nanoTime()
        val generation = store.generation
        apiLevelContexts[id]?.let { c -> if (c.generation == generation && now - c.at < PERMISSION_CONTEXT_TTL_NANOS) return c.value }
        val value = readApiLevelContext(id)
        apiLevelContexts[id] = CachedApiLevelContext(generation, now, value)
        return value
    }


    private fun readApiLevelContext(id: ModuleId): ApiLevelContext? {
        val module = store.workspace.projects.firstNotNullOfOrNull { p -> p.modules.firstOrNull { it.id == id } }
            ?: return null
        val facet = module.facets.get(AndroidFacet.KEY)
        if (facet == null) {
            if (module.type.platform == PlatformKind.ANDROID) return null
            val jdk = JdkApiLevels.bundled() ?: return null
            return ApiLevelContext.jdk(module.languageLevel.javaVersion, jdk, enforced = JdtBatchCompiler.releaseAvailable)
        }
        val platformJar = SdkResolution.sdkFor(store.workspace, module)?.bootClasspath?.firstOrNull()?.let { Paths.get(it.path) }
        val platformLevels = AndroidApiDatabase.forPlatform(platformJar) ?: return null
        // With core-library desugaring on, what the declared runtime backports is usable below its API level.
        val levels = if (!facet.coreLibraryDesugaringEnabled) platformLevels
        else dev.ide.android.support.AndroidLibraries.desugarLib(module)?.let {
            dev.ide.android.support.apilevels.DesugaredApiLevels.of(platformLevels, it.runtimeJar)
        } ?: platformLevels
        return ApiLevelContext.android(facet.minSdk, levels, jdkApiReference)
    }

    /** The JDK's API table for an Android module's context (one instance, so equal contexts stay equal). */
    private val jdkApiReference: () -> dev.ide.lang.resolve.PlatformApiLevels? = { JdkApiLevels.bundled() }

    /** The last [permissionContext] per module and when it was read, so a pass's many calls share one read. */
    private val permissionContexts = ConcurrentHashMap<ModuleId, Pair<Long, PermissionContext?>>()

    /** A manifest's declared permissions, kept until its size or modification time changes. */
    private val manifestPermissions = ConcurrentHashMap<Path, Triple<Long, Long, Set<String>>>()

    /**
     * The missing-permission check's inputs for the Android module [id], or null for any other module (or when
     * the table is not bundled). The declared permissions are what the merged manifest will hold: the module's
     * own, its Android library modules', and every AAR's on its classpath (a library may declare the permission
     * its API needs). Re-read at most every couple of seconds, since the check asks once per call it looks at.
     */
    /** The module [id]'s explicit API mode as its Kotlin facet holds it now (`kotlin { explicitApi() }`). */
    private fun explicitApiMode(id: ModuleId): KotlinExplicitApiMode {
        val module = store.workspace.projects.asSequence().flatMap { it.modules.asSequence() }.firstOrNull { it.id == id }
            ?: return KotlinExplicitApiMode.DISABLED
        return when (module.facets.get(KotlinFacet.KEY)?.explicitApi) {
            "strict" -> KotlinExplicitApiMode.STRICT
            "warning" -> KotlinExplicitApiMode.WARNING
            else -> KotlinExplicitApiMode.DISABLED
        }
    }

    private fun permissionContext(id: ModuleId): PermissionContext? {
        val now = System.nanoTime()
        permissionContexts[id]?.let { (at, ctx) -> if (now - at < PERMISSION_CONTEXT_TTL_NANOS) return ctx }
        val ctx = runCatching { readPermissionContext(id) }.getOrNull()
        permissionContexts[id] = now to ctx
        return ctx
    }

    private fun readPermissionContext(id: ModuleId): PermissionContext? {
        val modules = store.workspace.projects.flatMap { it.modules }
        val module = modules.firstOrNull { it.id == id } ?: return null
        val facet = module.facets.get(AndroidFacet.KEY) ?: return null
        val table = AndroidPermissionTable.bundled() ?: return null
        val declared = HashSet<String>()
        if (facet.isApplication) {
            val seen = HashSet<ModuleId>()
            fun addModule(m: dev.ide.model.Module) {
                if (!seen.add(m.id)) return
                val f = m.facets.get(AndroidFacet.KEY)
                if (f != null) moduleRoot(m)?.resolve(f.manifest)?.let { declared += permissionsIn(it) }
                for (dep in m.dependencies) {
                    val target = (dep as? ModuleDependency)?.target ?: continue
                    modules.firstOrNull { it.id == target }?.let(::addModule)
                }
            }
            addModule(module)
            // An exploded AAR keeps its manifest beside its classes.jar.
            for (entry in module.classpath(DependencyScope.IMPLEMENTATION).entries) {
                if (entry.root.name != "classes.jar") continue
                Paths.get(entry.root.path).resolveSibling("AndroidManifest.xml").let { declared += permissionsIn(it) }
            }
        }
        val levels = apiLevelContext(id)?.levels
        return PermissionContext(
            table, declared, facet.minSdk, facet.targetSdk, checkManifest = facet.isApplication,
            permissionLevel = { p ->
                p.takeIf { it.startsWith(PLATFORM_PERMISSION) }
                    ?.let { levels?.fieldLevel("android.Manifest\$permission", it.removePrefix(PLATFORM_PERMISSION))?.since }
            },
        )
    }

    private fun permissionsIn(manifest: Path): Set<String> {
        val attrs = runCatching { Files.readAttributes(manifest, java.nio.file.attribute.BasicFileAttributes::class.java) }
            .getOrNull() ?: return emptySet()
        val size = attrs.size()
        val modified = attrs.lastModifiedTime().toMillis()
        manifestPermissions[manifest]?.let { (s, m, perms) -> if (s == size && m == modified) return perms }
        val perms = AndroidManifestParser.parse(manifest)?.permissions?.toSet() ?: emptySet()
        manifestPermissions[manifest] = Triple(size, modified, perms)
        return perms
    }

    /**
     * The Android platform's bundled parameter names and javadoc, for an Android module: what its editors
     * show for framework and `java.*` APIs until real platform sources are attached. Empty elsewhere.
     */
    private fun platformDocs(module: Module): SourceDocProvider {
        val android = module.facets.get(AndroidFacet.KEY) != null || module.type.platform == PlatformKind.ANDROID
        if (!android) return SourceDocProvider.NONE
        return AndroidPlatformDocs.bundled((sharedCachesRoot ?: store.rootPath).resolve("caches"))
            ?: SourceDocProvider.NONE
    }

    /** Construct the analyzer for [module] in [language]. Invoked once by the module-scoped analyzer
     *  service factory; the module container caches and disposes the result. */
    private fun buildAnalyzer(module: Module, language: LanguageId): SourceAnalyzer =
        backendFor(language).createAnalyzer(compilationContext(module, language)).also {
            when (it) {
                is dev.ide.lang.java.JavaSourceAnalyzer -> {
                    // The IntelliJ-PSI Java backend (when `.java` is routed to it): give it the workspace index
                    // for unimported-type / auto-import completion + go-to-symbol, plus JDK/Android source
                    // archives for parameter names + javadoc (same composition as the JDT branch).
                    it.indexService = indexService
                    // Synthetic classes (Android R/BuildConfig, ViewBinding, …) + the open-buffer overlay, served
                    // by the env's injected element finder so the facade resolves them like real types. This is
                    // what the JDT backend gets via its own syntheticProvider/overlayProvider seams.
                    it.syntheticClassProvider = { kotlinSyntheticClasses(module) }
                    it.overlayProvider = ::overlay
                    // `new <caret>` subtype completion: a supertype FQN → its concrete implementations, via a
                    // bounded BFS over the subtype index (same index find-implementations uses).
                    it.subtypeIndexQuery = ::javaSubtypesOf
                    // The minSdk check and the "Added in API N" doc line, from the module's current facet.
                    it.apiContext = { apiLevelContext(module.id) }
                    it.permissionContext = { permissionContext(module.id) }
                    sdkManager.jdkSourceOverride()?.let { zip -> it.addSourceJars(listOf(zip)) }
                    module.facets.get(AndroidFacet.KEY)?.let { facet ->
                        sdkManager.androidSourcesDir(facet.compileSdk)?.let { dir -> it.addSourceDirs(listOf(dir)) }
                    }
                    // Docs + real parameter names for compiled classpath symbols: attached sources (index, then
                    // a live parse of this analyzer's roots), then the bundled Android docs.
                    it.sourceDocProvider = IndexBackedSourceDocs(indexService, AnalyzerSourceDocs(it))
                        .orElse(platformDocs(module))
                }

                is KotlinSourceAnalyzer -> {
                    // Java/Android interop via the shared `java.classNames` index (type-name completion);
                    // the classpath extension scan persists alongside the index caches.
                    // EXCEPTION — the hidden Learn Compose scratch (an `android-library` under `.scratch/`): its
                    // library composables (`Text`/`Column`/…) must resolve from the ClasspathReader scan, NOT the
                    // shared `KotlinCallableIndex`. That index reuses content-addressed segments that don't carry
                    // this throwaway module's AAR top-level callables, so `Text` resolved to 0 candidates and the
                    // `@Preview` never rendered. index=null routes `topLevelByName` through the (proven) scan.
                    val isScratch =
                        store.rootPath.toString().replace('\\', '/').contains("/.scratch/")
                    val scratchCompose = isScratch &&
                            module.facets.get(AndroidFacet.KEY) != null
                    it.indexService = if (scratchCompose) null else indexService
                    // Authoritative Android-ness so `androidx.*`/`android.*` TYPE names aren't wrongly hidden
                    // from completion (e.g. `Modifier`). Keyed on the `android-*` module TYPE as well as the
                    // facet: the type survives a project reload even when the `[android]` facet table wasn't
                    // decoded (e.g. the android-support plugin is disabled, so no facet codec is registered),
                    // so a Compose app never falls back to the "hide androidx" path. (Belt-and-suspenders: the
                    // analyzer also self-detects androidx on its own classpath, so this need not be exhaustive.)
                    it.isAndroidModule =
                        module.facets.get(AndroidFacet.KEY) != null || module.type.platform == PlatformKind.ANDROID
                    it.javaSourceLocator = { fqn, member -> javaSourceTarget(module, fqn, member) }
                    it.javaMemberLocator = { fqn, member, paramTypes -> javaSourceTarget(module, fqn, member, paramTypes) }
                    it.apiContext = { apiLevelContext(module.id) }
                    it.permissionContext = { permissionContext(module.id) }
                    it.explicitApiMode = { explicitApiMode(module.id) }
                    // Shared across projects, like the library index segments: an entry is one jar's scan, keyed
                    // by the jar's name, size and mtime and independent of the project, so every project that
                    // depends on a jar reuses the one scan instead of decoding it again into its own folder.
                    // With no shared root (the iOS embedded engine, a headless build) it stays in the project's own
                    // `.platform/caches`, out of the user's source tree.
                    it.extensionCacheDir = sharedCachesRoot?.resolve("caches")?.resolve("kotlin-ext")
                        ?: store.rootPath.resolve(".platform/caches/kotlin-ext")
                    // Lowered Compose-preview declarations persist across launches, so the first preview after
                    // a reopen decodes instead of re-running overload resolution over the reachable closure.
                    // Per-module subdir: two modules can see the same dependency source file with different
                    // classpaths, and their entries must not collide on the shared path-derived file name.
                    it.previewLoweringCacheDir =
                        store.rootPath.resolve(".platform/caches/preview-lowering/${module.id.value}")
                    // Synthetic "light" classes (Android R/BuildConfig, …), minus the Kotlin file facades.
                    it.syntheticClassProvider = { kotlinSyntheticClasses(module) }
                    // Real parameter names + javadoc/KDoc from attached sources: the persistent source-doc
                    // index, with a live parse over the module's source roots (project dirs + -sources.jars +
                    // JDK src.zip + Android sources) for what the index can't answer. Read through the neutral
                    // JvmIndexScopeProvider. This used to cast to JdtSourceAnalyzer, which stopped matching
                    // when the IntelliJ-PSI backend took over `.java`, silently leaving every Java parameter
                    // named `p0` in Kotlin (the index covers LIBRARY_SOURCE only, never project sources).
                    val liveFallback = (analyzerFor(module) as? JvmIndexScopeProvider)
                        ?.let { a -> AnalyzerSourceDocs(a) } ?: SourceDocProvider.NONE
                    it.sourceDocProvider = IndexBackedSourceDocs(indexService, liveFallback).orElse(platformDocs(module))
                    // Live editor buffers (path → text) so cross-file completion/resolution/diagnostics see
                    // unsaved edits in OTHER open .kt files before they're saved + reindexed.
                    it.liveOverlayProvider = ::kotlinOverlay
                    // Cross-LANGUAGE freshness: members of an open same-project Java class, parsed from its live
                    // buffer, so a Java edit reflects in a calling Kotlin file before save (the mirror of
                    // liveOverlayProvider for the .kt→.java direction).
                    it.javaSourceMemberProvider = ::javaSourceBufferMembers
                    it.javaSourceStamp = ::javaSourceStamp
                    // Editor support for a compiler plugin's generated members (kotlinx.serialization's
                    // `serializer()`): the contributed providers, or the built-ins when nothing is registered.
                    it.syntheticMemberProviders = {
                        platform.extensions.extensions(dev.ide.lang.kotlin.symbols.KOTLIN_SYNTHETIC_MEMBER_EP)
                            .ifEmpty { dev.ide.lang.kotlin.symbols.BUILTIN_KOTLIN_SYNTHETIC_MEMBER_PROVIDERS } +
                            // An installed plugin's providers arrive on the published point, adapted. Read per
                            // call (it is a lambda), so they follow the plugin set as it loads.
                            platform.extensions.extensions(dev.ide.lang.KOTLIN_GENERATED_MEMBER_EP)
                                .map { p -> dev.ide.lang.kotlin.symbols.PublishedGeneratedMembers(p) }
                    }
                }

                is XmlSourceAnalyzer -> {
                    // Inject the Android knowledge: layout metadata (SDK attrs.xml asset when present, else
                    // the curated catalog) + custom-view attributes (project/AAR attrs.xml, parsed once per
                    // analyzer) + resource candidates (name + value hint, straight from the incremental index)
                    // + framework `@android:` resource names (android.jar's android.R, scanned + cached).
                    // One bytecode scan feeds both: the custom-view tags AND the ancestry that lets a custom/
                    // library view inherit its base classes' app: attributes (+ AppCompat substitutions).
                    val scan = runCatching { customViewScan(module) }.getOrNull()
                    val srcScan = runCatching { sourceCustomViewScan() }.getOrNull()
                    // Library/AAR custom views (compiled) PLUS the project's own source View subclasses, and the
                    // merged ancestry (simple → super simple) that lets each inherit its framework superclass's
                    // android: attributes (android:text from Button, …), exactly as Android Studio does.
                    val customSupers =
                        (scan?.superNames ?: emptyMap()) + (srcScan?.superNames ?: emptyMap())
                    val custom =
                        runCatching { customAttrsMetadata(module, customSupers) }.getOrNull()
                    val androidXml = AndroidXmlContributor(
                        resources = { type -> resourceCandidatesFor(module, type) },
                        // Augment the framework hierarchy with the custom/library/source view ancestry, so a
                        // custom view (MaterialButton → AppCompatButton → Button, or a project MyButton → Button)
                        // inherits its framework superclass's android: attributes, exactly as Android Studio does.
                        layout = { sdkLayoutMetadata().withCustomHierarchy(customSupers) },
                        customAttrs = { custom },
                        // Library/AAR widgets are a snapshot (they change only on a dependency change, which rebuilds
                        // this analyzer); the project's own SOURCE `View` subclasses are re-queried LIVE (memoized by
                        // the source-index generation), so a class saved AFTER this analyzer was built shows up as a
                        // completion tag without disposing/rebuilding the analyzer.
                        customViews = {
                            ((scan?.widgets ?: emptyList()) + currentSourceCustomViewScan().widgets)
                                .distinctBy { it.tag }
                        },
                        frameworkResources = { type -> frameworkResources(type) },
                    )
                    it.contributors = listOf(androidXml)
                    // Parameter hints: when the caret is inside `="…"`, describe the attribute's accepted values
                    // (enum/flags/boolean/@refs) from the same Android schema completion uses.
                    it.valueHintProvider = { pos -> androidXml.describeValue(pos) }
                    // Inlay hints: resolve a local `@type/name` to its value straight from the resource index
                    // (the value field carried on each declaration); no repository, no per-keystroke parse.
                    it.inlayResourceResolver =
                        XmlResourceValueResolver { rClass, name ->
                            ResourceType.byRClass(rClass)?.let { resourceHintValue(it, name) }
                        }
                }
            }
            // NB: the module container owns disposal. An evicted/removed module's container disposes
            // its analyzer promptly so the cached library-jar handles (the Kotlin ClasspathReader's
            // ZipFiles, the JDT env cache) are released right away, not deferred to workspace close —
            // which on ART had surfaced as a flood of "A ZipFile failed to close" CloseGuard warnings.
        }

    /**
     * Drop every cached per-module analyzer. A dependency change on one module affects the compile
     * classpath of every module that depends on it (an exported (`api`) library flows downstream), so a
     * per-module eviction would leave dependents analyzing against a stale classpath. Disposing all module
     * containers releases every analyzer's library-jar handles immediately and rebuilds them lazily (and
     * against the current snapshot) on the next analyze/complete.
     */
    private fun invalidateAnalyzers() {
        store.disposeAllModuleContainers()
        // The preview caches' fingerprints track res/source FILES but not the dependency classpath, which
        // changes here (deps/SDK/facet/language-level edits) — so drop them to force a rebuild.
        repoCache.clear()
        resDiskFingerprints.clear() // the res dir set itself can change with the dependencies
        runtimeLibsCache.clear()
        // A dependency/facet change can add or drop library View subclasses (and the seed hierarchy), so the
        // source-view snapshot must recompute on next use, not just on a source save.
        bumpSourceIndexGeneration()
    }

    /**
     * The module that owns [file] for editing purposes — a source/generated root (Java), an Android `res/`
     * tree (XML resources), or the module's `AndroidManifest.xml`. Broader than [moduleForFile], which only
     * matches source roots, so XML files under `res/` and the manifest resolve to their module.
     */
    fun moduleForEditableFile(file: Path): Module? =
        moduleForFile(file) ?: moduleForResourceFile(file) ?: moduleForAidlFile(file) ?: moduleForManifestFile(file)

    /**
     * The module a file served by a language server is analysed under when no source root holds it: the
     * deepest module whose directory contains it, else the project's first module. A Dart package or a Python
     * script sits in no Java-shaped source root, and every editor pass is gated on a module, so without this
     * the server was asked (the off-engine prefetch is not gated) while the editor showed nothing. The module
     * only selects the analyzer; a language server's analyzer ignores it. Only for a language whose backend
     * IS the server, so a Java or Kotlin file outside the source roots stays unanalysed as before.
     */
    private fun moduleForLanguageServerFile(file: Path): Module? {
        if (languageServerFor(file)?.servesBackend != true) return null
        val target = file.toAbsolutePath().normalize()
        if (!target.startsWith(workspaceRoot.toAbsolutePath().normalize())) return null
        val all = modules()
        return all.filter { target.startsWith(Paths.get(it.dir.path).toAbsolutePath().normalize()) }
            .maxByOrNull { it.dir.path.length }
            ?: all.firstOrNull()
    }

    /** The module whose [AndroidFacet] manifest path is [file], or null. */
    private fun moduleForManifestFile(file: Path): Module? {
        val target = file.toAbsolutePath().normalize()
        return modules().firstOrNull { manifestPath(it)?.toAbsolutePath()?.normalize() == target }
    }

    /**
     * Completion for [text] (the live editor buffer) at [offset], bound to [file]'s module + language. Runs
     * through the unified [CompletionEngine]: the language backend (wrapped as a contributor), every
     * cross-cutting / plugin [CompletionContributor], and buffer-word completion are
     * merged and ranked in one pipeline — there is no privileged backend call here anymore. `suspend`
     * because a contributor may genuinely leave the worker mid-run (out-of-process work off the engine worker).
     */
    suspend fun complete(
        file: Path,
        text: String,
        offset: Int,
    ): CompletionResult {
        val lang = languageFor(file)
        val safeOffset = offset.coerceIn(0, text.length)
        val prefix = identifierPrefixBefore(text, safeOffset)
        val replaceRange = TextRange(safeOffset - prefix.length, safeOffset)
        val module = moduleForEditableFile(file)
        val analyzer = module?.let { analyzerFor(it, lang) }
        if (module != null) updateDocument(
            file, text
        ) // the live buffer joins the overlay the analyzer reads
        val snapshot = EditorDocument(store.vfs.fileFor(file), docVersion.incrementAndGet(), text)
        // A backend that throws mid-completion (e.g. the Kotlin parse host on ART) would otherwise propagate
        // out to the UI and surface as a silent empty popup with no trace. Log the cause (logcat/stderr) and
        // degrade to no suggestions, so one failing file can't disable completion and the failure is diagnosable.
        // Preemption is NOT a failure: a superseded request surfaces as EngineCanceledException and must
        // reach the host (which keeps the current popup) rather than degrade to an empty list that clobbers it.
        return try {
            // The LIVE snapshot's parse (not the cached lastByFile tree, which can lag the just-typed buffer)
            // backs `position`/`parsedFile` — the receiver-type-driven postfix contributor depends on it. It is
            // made on first use: the language's own contributor parses the buffer its own way, and most
            // keystrokes reach no contributor that reads the host's tree, so it would be a second parse of the
            // whole file per keystroke for nothing. parseFull reuses the cached parse when the text is unchanged.
            val params = CompletionParams.lazilyParsed(
                document = snapshot,
                offset = safeOffset,
                prefix = prefix,
                language = lang,
                trigger = CompletionTrigger.Explicit,
                replacementRange = replaceRange,
                parse = { analyzer?.let { runCatching { it.incrementalParser.parseFull(snapshot) }.getOrNull() } },
                typeResolver = analyzer?.let { a -> { node -> runCatching { a.resolveType(node) }.getOrNull() } },
                module = module,
            )
            completionEngine.complete(
                params,
                analyzer?.completionContributions() ?: emptyList(),
                completionOptions
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: EngineCanceledException) {
            throw e
        } catch (e: Throwable) {
            System.err.println("[IdeServices] completion failed for $file (${lang.id}): ${e.stackTraceToString()}")
            CompletionResult(emptyList(), false, replaceRange)
        }
    }

    /** The identifier-like prefix immediately before [offset] (letters/digits/`_`/`$`). */
    private fun identifierPrefixBefore(text: String, offset: Int): String {
        var i = offset.coerceIn(0, text.length)
        while (i > 0 && isWordChar(text[i - 1])) i--
        return text.substring(i, offset.coerceIn(0, text.length))
    }

    private fun isWordChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '$'

    /** Parameter-info / signature help at [offset] in [text] (the live buffer), bound to [file]'s module +
     *  language. Null when the file is outside the project, its backend has no signature-help service, or the
     *  caret isn't inside a resolvable call. */
    fun signatureHelp(
        file: Path, text: String, offset: Int
    ): SignatureHelp? {
        val module = moduleForEditableFile(file) ?: return null
        updateDocument(file, text) // the live buffer feeds the analyzer's overlay
        val analyzer = analyzerFor(module, languageFor(file))
        val service = analyzer.signatureHelp ?: return null
        val snapshot = EditorDocument(store.vfs.fileFor(file), docVersion.incrementAndGet(), text)
        val request = SignatureHelpRequest(
            snapshot, offset, SignatureHelpTrigger.CursorUpdate,
        )
        return runCatching { runSync { service.signatureHelp(request) } }.getOrNull()
    }

    /** Inlay hints for [text] (the live buffer) in `[startOffset, endOffset)`, bound to [file]'s module +
     *  language. Empty when the file is outside the project or its backend has no inlay-hint service. */
    fun inlayHints(
        file: Path, text: String, startOffset: Int, endOffset: Int
    ): List<dev.ide.lang.hints.InlayHint> {
        val module = moduleForEditableFile(file) ?: return emptyList()
        updateDocument(file, text) // the live buffer feeds the analyzer's overlay
        val analyzer = analyzerFor(module, languageFor(file))
        val service = analyzer.inlayHints ?: return emptyList()
        val vf = store.vfs.fileFor(file)
        // Refresh the analyzer's parse of the live buffer (the XML hint service reads the last parse; the JDT/
        // Kotlin services read their overlay, for which this reparse is a cheap no-op when text is unchanged).
        analyzer.incrementalParser.parseFull(EditorDocument(vf, docVersion.incrementAndGet(), text))
        return orDefaultUnlessPreempted(emptyList()) {
            runSync {
                service.hints(
                    vf, TextRange(startOffset, endOffset)
                )
            }
        }
    }

    /**
     * "N usages" after each type and function declared in `[startOffset, endOffset)` of [file]'s buffer
     * (IntelliJ's code vision), placed at the end of the declaration's line. Each count is a project-wide
     * search, so a count is kept for [USAGE_COUNT_TTL_MS] and at most [USAGE_COUNT_BATCH] new ones are found per
     * call; the rest arrive on the following passes. Off unless the setting is on (the caller checks).
     */
    fun usageCountHints(file: Path, text: String, startOffset: Int, endOffset: Int): List<dev.ide.lang.hints.InlayHint> {
        if (moduleForEditableFile(file) == null) return emptyList()
        val items = runCatching { fileStructure(file, text) }.getOrDefault(emptyList())
        val now = System.currentTimeMillis()
        val key = normPath(file).toString()
        var searched = 0
        val out = ArrayList<dev.ide.lang.hints.InlayHint>()
        for (item in items) {
            if (item.nameOffset !in startOffset..endOffset) continue
            when (item.kind) {
                dev.ide.lang.resolve.SymbolKind.CLASS, dev.ide.lang.resolve.SymbolKind.INTERFACE,
                dev.ide.lang.resolve.SymbolKind.ENUM, dev.ide.lang.resolve.SymbolKind.RECORD,
                dev.ide.lang.resolve.SymbolKind.METHOD,
                -> Unit
                else -> continue
            }
            val id = "$key#${item.depth}:${item.kind}:${item.name}"
            val known = usageCounts[id]?.takeIf { now - it.second < USAGE_COUNT_TTL_MS }
            val count = known?.first ?: run {
                if (searched >= USAGE_COUNT_BATCH) return@run null
                searched++
                runCatching { refactor.usages(file, text, item.nameOffset).size }.getOrNull()?.also { usageCounts[id] = it to now }
            } ?: continue
            val lineEnd = text.indexOf('\n', item.nameOffset).let { if (it < 0) text.length else it }
            val label = when (count) {
                0 -> "no usages"
                1 -> "1 usage"
                else -> "$count usages"
            }
            out += dev.ide.lang.hints.InlayHint(
                lineEnd, listOf(dev.ide.lang.hints.InlayHintPart(label)), dev.ide.lang.hints.InlayHintKind.OTHER, paddingLeft = true,
            )
        }
        return out
    }

    /** Usage counts by declaration (file, depth, kind and name), each with when it was found. */
    private val usageCounts = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Long>>()

    /** Type-aware semantic-highlight tokens for [text], bound to [file]'s module (empty if outside the project
     *  or the backend has no highlighter). Runs on the engine thread, like analysis/hints. */
    fun semanticTokens(file: Path, text: String): List<dev.ide.lang.highlight.SemanticToken> {
        val module = moduleForEditableFile(file) ?: return emptyList()
        updateDocument(file, text) // the live buffer feeds the analyzer's overlay
        val analyzer = analyzerFor(module, languageFor(file))
        val service = analyzer.semanticHighlighter ?: return emptyList()
        val vf = store.vfs.fileFor(file)
        // Refresh the analyzer's parse of the live buffer (the Kotlin highlighter reads the last parse).
        analyzer.incrementalParser.parseFull(EditorDocument(vf, docVersion.incrementAndGet(), text))
        return orDefaultUnlessPreempted(emptyList()) { runSync { service.highlight(vf) } }
    }

    /** Foldable regions for [file]'s live buffer — imports, type/function bodies, block comments. */
    fun codeFolds(file: Path, text: String): List<dev.ide.lang.folding.FoldRegion> =
        languageFeatures.codeFolds(file, text)

    /**
     * What the `platform.editorDecoration` plugins mark on [file]'s live buffer.
     *
     * Suspending rather than [runSync] like its neighbours: a provider is plugin code that may reach the
     * index or the network, so the caller's cancellation has to reach it. It is also not gated on a module,
     * unlike the analyzer-backed passes — a decorating plugin is not a language, and a file outside every
     * source root (a `library://` tab, a loose script) is exactly the kind of thing one might mark.
     */
    suspend fun editorDecorations(file: Path, text: String): EditorDecorations {
        val ctx = object : EditorDecorationContext {
            override val path: String = file.toString()
            override val text: String = text
            override val languageId: String? = languageFor(file).id.takeIf { it.isNotBlank() }
        }
        val collected = decorationCollector.collect(ctx) { providerId, error ->
            decorationLog.warn("editor decoration provider '$providerId' failed on $file", error)
        }
        val runs = runCatching { testGutterMarks(file, text) }.getOrDefault(emptyList()) +
            runCatching { mainGutterMarks(file, text) }.getOrDefault(emptyList())
        if (runs.isEmpty()) return collected
        return dev.ide.plugin.editor.EditorDecorations(collected.ranges, collected.gutter + runs, collected.inlays)
    }

    /**
     * Run marks beside each `main` in [file] when it sits in a main (not test) source root of a console module:
     * the same entry points the Run picker detects, each running its own class rather than the module's default.
     * A mark's action is that `run:` task, prefixed ([RunGutter.ACTION_PREFIX]) so the editor starts it as a run.
     */
    private fun mainGutterMarks(file: Path, text: String): List<dev.ide.plugin.editor.GutterMark> {
        val name = file.fileName?.toString() ?: return emptyList()
        if (!name.endsWith(".kt") && !name.endsWith(".java")) return emptyList()
        val target = file.toAbsolutePath().normalize()
        fun under(roots: List<Path>) = roots.any { target.startsWith(it.toAbsolutePath().normalize()) }
        val module = modules().firstOrNull { m ->
            dev.ide.core.services.isConsoleRunModule(m) && under(sourceRoots(m)) &&
                !under(dev.ide.build.engine.testSourceRootDirs(m))
        } ?: return emptyList()
        val hits = if (name.endsWith(".kt")) {
            dev.ide.lang.kotlin.index.KotlinMainScan.hits(name, text).map { it.fqn to it.offset }
        } else {
            dev.ide.lang.java.index.JavaMainScan.hits(text).map { it.fqn to it.offset }
        }
        if (hits.isEmpty()) return emptyList()
        val lineStarts = ArrayList<Int>().apply { add(0); text.forEachIndexed { i, c -> if (c == '\n') add(i + 1) } }
        return hits.map { (fqn, offset) ->
            val line = lineStarts.binarySearch(offset).let { if (it >= 0) it else -it - 2 }
            dev.ide.plugin.editor.GutterMark(
                line = line,
                iconId = "run",
                tint = dev.ide.plugin.editor.DecorationTint.Success,
                tooltip = "Run ${fqn.substringAfterLast('.').substringAfterLast('$')}",
                actionId = RunGutter.ACTION_PREFIX + RunGutter.mainTaskId(module.name, fqn),
                order = 100,
            )
        }
    }

    /**
     * Run marks for the tests in [file] when it sits in a test source root of a module that can run tests: one
     * on each test class (all its tests) and one on each test. A mark's action is the `test:` Run task itself,
     * prefixed so the editor knows to start it as a run ([TestOutput.GUTTER_ACTION_PREFIX]). An app's `androidTest`
     * file gets `androidTest:` marks, where instrumented tests can run (the desktop, over adb).
     */
    private fun testGutterMarks(file: Path, text: String): List<dev.ide.plugin.editor.GutterMark> {
        pluginTestGutterMarks(file, text).takeIf { it.isNotEmpty() }?.let { return it }
        val name = file.fileName?.toString() ?: return emptyList()
        if (!name.endsWith(".kt") && !name.endsWith(".java")) return emptyList()
        val target = file.toAbsolutePath().normalize()
        fun under(roots: List<Path>) = roots.any { target.startsWith(it.toAbsolutePath().normalize()) }
        var kind = TestOutput.LOCAL
        val module = modules().firstOrNull { m -> under(dev.ide.build.engine.testSourceRootDirs(m)) }
            ?: modules().firstOrNull { m ->
                m.type.id == "android-app" && apkInstaller?.runsInstrumentation == true &&
                    under(dev.ide.build.engine.androidTestSourceRootDirs(m))
            }?.also { kind = TestOutput.INSTRUMENTED }
            ?: return emptyList()
        val hits = if (name.endsWith(".kt")) {
            dev.ide.lang.kotlin.index.KotlinTestScan.scan(name, text).map { Triple(it.classFqn, it.method, it.offset) }
        } else {
            dev.ide.lang.java.index.JavaTestScan.scan(text).map { Triple(it.classFqn, it.method, it.offset) }
        }
        if (hits.isEmpty()) return emptyList()
        val lineStarts = ArrayList<Int>().apply { add(0); text.forEachIndexed { i, c -> if (c == '\n') add(i + 1) } }
        return hits.map { (cls, method, offset) ->
            val line = lineStarts.binarySearch(offset).let { if (it >= 0) it else -it - 2 }
            val taskId = TestOutput.taskId(module.name, listOf(TestOutput.target(cls, method)), kind)
            dev.ide.plugin.editor.GutterMark(
                line = line,
                iconId = "run",
                tint = dev.ide.plugin.editor.DecorationTint.Success,
                tooltip = if (method == null) "Run all tests in ${cls.substringAfterLast('.')}" else "Run $method",
                actionId = TestOutput.GUTTER_ACTION_PREFIX + taskId,
                order = 100,
            )
        }
    }

    /**
     * Run marks for a plugin language's tests ([dev.ide.build.TEST_PROVIDER_EP]): the providers for [file]'s
     * language name the tests in its live buffer, and each mark starts `<provider>:<module>:<target>`.
     */
    private fun pluginTestGutterMarks(file: Path, text: String): List<dev.ide.plugin.editor.GutterMark> {
        val language = languageFor(file)
        val providers = build.testProviders().filter { language in it.languages }
        if (providers.isEmpty()) return emptyList()
        val module = moduleForFile(file) ?: return emptyList()
        val lineStarts = ArrayList<Int>().apply { add(0); text.forEachIndexed { i, c -> if (c == '\n') add(i + 1) } }
        return providers.flatMap { provider ->
            runCatching { provider.tests(module, file.toString(), text) }
                .onFailure { navigationLog.warn("test provider '${provider.id}' failed on $file", it) }
                .getOrDefault(emptyList())
                .map { t ->
                    val line = lineStarts.binarySearch(t.offset.coerceIn(0, text.length)).let { if (it >= 0) it else -it - 2 }
                    dev.ide.plugin.editor.GutterMark(
                        line = line,
                        iconId = "run",
                        tint = dev.ide.plugin.editor.DecorationTint.Success,
                        tooltip = if (t.group) "Run all tests in ${t.name}" else "Run ${t.name}",
                        actionId = TestOutput.GUTTER_ACTION_PREFIX + "${provider.id}:${module.name}:${t.target}",
                        order = 100,
                    )
                }
        }
    }

    /** Reformat the whole live buffer of [file] to [style]; minimal edits, or empty if the language has no
     *  formatter / the buffer is already formatted / can't be safely formatted. */
    fun formatDocument(
        file: Path,
        text: String,
        style: dev.ide.lang.formatting.FormatStyle,
        xmlOptions: XmlFormatOptions = XmlFormatOptions(),
    ): List<DocumentEdit> = languageFeatures.formatDocument(file, text, style, xmlOptions)

    /** Reformat only the text overlapping `[start, end)` of [file]'s live buffer. */
    fun formatRange(
        file: Path,
        text: String,
        start: Int,
        end: Int,
        style: dev.ide.lang.formatting.FormatStyle,
        xmlOptions: XmlFormatOptions = XmlFormatOptions(),
    ): List<DocumentEdit> = languageFeatures.formatRange(file, text, start, end, style, xmlOptions)

    /** Reorder + de-duplicate + wildcard-collapse + drop-unused the imports of [file]'s live buffer; minimal
     *  edits, or empty when the language has no organizer / the imports are already optimal. */
    fun organizeImports(file: Path, text: String): List<DocumentEdit> =
        languageFeatures.organizeImports(file, text)

    /** Format the built-in code sample for [languageId] with [style] and return the result — for the Code
     *  Style screen's live preview. Module-independent: it builds a standalone formatter, so it works with no
     *  file open. Returns the sample unchanged if formatting fails. */
    fun formatStylePreview(
        languageId: String,
        style: dev.ide.lang.formatting.FormatStyle,
        xmlOptions: XmlFormatOptions = XmlFormatOptions(),
    ): String = languageFeatures.formatStylePreview(languageId, style, xmlOptions)

    /** Enclosing declarations (type/method names, outer→inner) at [offset] in [file]'s buffer — for the
     *  cursor-tracking breadcrumb. Empty if the file is outside the project or not JDT-backed. */
    fun breadcrumbAt(file: Path, text: String, offset: Int): List<String> =
        languageFeatures.breadcrumbAt(file, text, offset)

    /** The file's declarations (for the structure/outline view + sticky scroll headers), via the language
     *  analyzer's structure walk. Empty if the file is outside the project or the backend doesn't support it. */
    fun fileStructure(file: Path, text: String): List<dev.ide.lang.resolve.StructureItem> =
        languageFeatures.fileStructure(file, text)

    /** Quick documentation (signature + doc comment) for the symbol at [offset] in [file]'s buffer, or null.
     *  Resolves through the live overlay so cross-file references reach their declaration. */
    fun quickDocAt(file: Path, text: String, offset: Int): dev.ide.lang.resolve.QuickDocInfo? =
        // An Android attribute or resource (incl. `R.string.x` in code) first: the analyzer would only describe
        // the generated `R` field.
        androidEditor.quickDoc.quickDocAt(file, text, offset) ?: languageFeatures.quickDocAt(file, text, offset)

    /** Gutter color/drawable previews for the resource references in [file]'s buffer (res XML or code). */
    fun resourceSwatches(file: Path, text: String): List<ResourceSwatch> =
        androidEditor.swatches.swatches(file, text)

    /** Diagnostics for [text], bound to [file]'s module (empty if outside the project). */
    fun analyze(file: Path, text: String): AnalysisResult? {
        val module = moduleForFile(file) ?: return null
        val analyzer = analyzerFor(module, languageFor(file))
        val vf = store.vfs.fileFor(file)
        // Reuse the analyzer's incremental parser on the live buffer.
        analyzer.incrementalParser.parseFull(EditorDocument(vf, docVersion.incrementAndGet(), text))
        return runSync { analyzer.analyze(vf) }
    }

    /**
     * Parse [file]'s live buffer [text] into the neutral tolerant DOM — the same one the analyzer/completion
     * use — via the module's incremental parser. Null if [file] is outside the project. The shared parse
     * primitive ([EngineContext.parse]); the block projection service rides on it.
     */
    private fun parse(file: Path, text: String): ParsedFile? {
        val module = moduleForFile(file) ?: return null
        val analyzer = analyzerFor(module, languageFor(file))
        return analyzer.incrementalParser.parseFull(
            EditorDocument(
                store.vfs.fileFor(file), docVersion.incrementAndGet(), text
            )
        )
    }

    /**
     * The smallest node in [file]'s tolerant DOM that STRICTLY encloses the selection `[selStart, selEnd)` — one
     * step of the editor's "expand selection" (a walk UP the tree). Returns that node's range, or null when
     * [file] is outside the project, can't be parsed, or nothing larger encloses the selection. Same-range
     * wrapper nodes are skipped so each call advances by a real structural level; because it re-derives from the
     * passed selection, repeated invocations climb the tree one level at a time.
     */
    fun expandSelection(file: Path, text: String, selStart: Int, selEnd: Int): TextRange? {
        // A language whose backend is a server's parses to one text node here, so the server's selectionRange is
        // the only structure there is; a language with a native backend keeps its DOM walk below.
        // Not wrapped: a request that fails answers null by itself, and a cancel has to reach the caller.
        languageServerFor(file)?.takeIf { it.servesBackend }?.expandSelection(file.toAbsolutePath().normalize(), text, selStart, selEnd)?.let { return it }
        val parsed = parse(file, text) ?: return null
        return dev.ide.lang.dom.expandSelection(parsed, selStart, selEnd, text.length)
    }

    // ---- analysis (diagnostics) ----

    private val analysisEnvironment = IdeAnalysisEnvironment()

    /**
     * The diagnostics engine: one multi-language pipeline. Each language module contributes its own
     * analyzers / diagnostic providers / quick-fix + action providers onto the `platform.*` extension
     * points through its `*AnalysisSupport.register` hook (mirroring `AndroidSupport.register`); the engine
     * is assembled by *querying* the registry and dispatches each provider by the file's language (see the
     * `languages` filters in [dev.ide.analysis.impl.AnalysisEngine]). So adding a language's editor features
     * is a registration, not a host edit — and the host no longer contains any per-language analysis logic.
     */
    /** This engine's XML resource host (the per-project resource/index lookups the XML diagnostics need). The
     *  app-global XML analysis support delegates to the active engine's instance (see [registerActiveEnginePlugins]). */
    internal val xmlResourceHost: dev.ide.lang.xml.lint.XmlResourceHost by lazy { IdeXmlResourceHost() }

    /**
     * The analyzers contributed by plugins the user installed, mapped to the plugin each came from. The
     * engine runs these after its own, publishes them separately, and holds them to a time budget, so a
     * slow or broken third-party check degrades itself instead of the editor (see [AnalysisEngine]).
     *
     * Built-ins are deliberately absent: they are contributed by a plugin too (everything here is), but
     * they are the IDE, and the watchdog must never be able to switch the Kotlin or JDT analyzers off.
     */
    private fun externalAnalyzers(): Map<dev.ide.analysis.AnalyzerId, dev.ide.platform.PluginId> {
        val external = env.pluginCatalog.externalIds
        if (external.isEmpty()) return emptyMap()
        return platform.extensions.contributions(ANALYZER_EP)
            .filter { it.plugin.value in external }
            .associate { it.impl.id to it.plugin }
    }

    private val analysisEngine = run {
        // Every analyzer / diagnostic / quick-fix / action provider is now contributed app-global (the stateless
        // JDT + Kotlin support, and the XML support via the active engine — see [registerStaticPlugins]); this
        // just QUERIES the (hierarchical) registry, so it sees both app-global and any project-local providers.
        AnalysisEngine(
            analyzers = platform.extensions.extensions(ANALYZER_EP),
            quickFixProviders = platform.extensions.extensions(QUICK_FIX_PROVIDER_EP),
            diagnosticProviders = platform.extensions.extensions(DIAGNOSTIC_PROVIDER_EP),
            environment = analysisEnvironment,
            scope = indexScope,
            actionProviders = platform.extensions.extensions(ACTION_PROVIDER_EP),
            externalAnalyzers = externalAnalyzers(),
        ).also { engine ->
            // Apply the persisted per-project inspection profile (disabled checks + severity overrides).
            if (inspectionProfileState != AnalysisProfile.DEFAULT) engine.configure(
                inspectionProfileState
            )
            // Republish each file's freshly-merged diagnostics on the app bus for plugin subscribers. This is
            // the engine's single final-publish point (AnalysisEngine.notify → its listeners); the bus is a
            // pass-through, so a plugin sees exactly what the editor does. See [AnalysisTopics.ANALYSIS].
            engine.addListener { file, diagnostics -> publishAnalysis(AnalysisEvent(file.path, diagnostics)) }
            engine.addQuarantineListener { publishQuarantined() }
        }
    }

    // The analysis pipeline parses via JDT's DOM ASTParser, which on ART can reference JDK-9+ platform
    // classes absent from the runtime (e.g. java.lang.Runtime$Version, surfaced as a LinkageError, not a
    // catchable Exception). If that happens once, analysis is disabled rather than throwing on every edit.
    // On a JVM (desktop) this never trips. Completion is unaffected; it uses the low-level compiler path.
    //
    // Tracked PER LANGUAGE: now that one engine serves Java/Kotlin/XML, a LinkageError from one backend
    // (in practice only JDT's ASTParser) must disable *that* language alone — never silence the others.
    private val analysisUnavailable = ConcurrentHashMap.newKeySet<LanguageId>()

    /** Whether analysis for [file]'s language has been disabled by a prior unrecoverable error. */
    private fun analysisDisabled(file: Path): Boolean = languageFor(file) in analysisUnavailable

    /** Run the full pipeline (per-language analyzers + diagnostic providers, suppression + profile) over
     *  [file]'s live buffer. ONE engine serves Java/Kotlin/XML: the environment picks the analyzer by the
     *  file's language and each provider is dispatched by its declared `languages`, so there are no more
     *  per-language special cases here. `suspend` because a provider may genuinely leave the worker mid-run
     *  (out-of-process work off the engine worker). `moduleForEditableFile` (not `moduleForFile`) gates so
     *  XML resource files and the manifest — which sit outside the source roots — still analyze. */
    suspend fun analyzeDiagnostics(file: Path, text: String): List<dev.ide.analysis.Diagnostic> {
        if (analysisDisabled(file) || moduleForEditableFile(file) == null) return emptyList()
        updateDocument(file, text)
        return try {
            analysisEngine.analyzeNow(store.vfs.fileFor(file))
        } catch (e: LinkageError) {
            analysisUnavailable.add(languageFor(file))
            emptyList()
        }
    }

    /** Whether a project-wide analysis sweep ([analyzeProject]) would do anything: some enabled
     *  [dev.ide.analysis.ProjectAnalyzer] to run, or stale project findings to clear. */
    val hasProjectAnalysis: Boolean get() = analysisEngine.hasProjectWork

    /**
     * Run the project-tier analyzers once over every source file and publish their findings. The editor
     * calls this after a settled per-file pass, on the engine thread, because the sweep reaches the same
     * per-module analyzers the per-file pass does. Returns the paths whose diagnostics changed.
     */
    suspend fun analyzeProject(): List<String> =
        try {
            analysisEngine.analyzeProject().map { it.path }
        } catch (e: LinkageError) {
            emptyList()
        }

    // --- Compose preview (editor integration; see docs/compose-interpreter.md) ---

    /** Optional on-device Compose render host (set by :ide-android after bootstrap). When null, a preview
     *  "run" reports interpretability only. */
    @Volatile
    var composePreviewRunner: ComposePreviewRunner? = null

    /** The `@Preview @Composable` functions in [file]'s live buffer [text] — the editor's preview targets. */
    fun composePreviews(file: Path, text: String): List<dev.ide.lang.kotlin.interp.PreviewInfo> =
        kotlinEditor.composePreviews(file, text)

    /** Gutter inheritor ("implementations / is subclassed") markers for [file]'s live buffer — one per
     *  inheritable Kotlin type that has direct subtypes in the index. Empty for non-Kotlin files or before
     *  the subtype index has built. */
    fun inheritorMarkers(file: Path, text: String): List<dev.ide.lang.kotlin.InheritorMarker> =
        kotlinEditor.inheritorMarkers(file, text)

    /** Resolve an inheritor type [fqn] (from an [inheritorMarkers] target) to its source location for
     *  go-to-implementation, bound to [contextFile]'s module (whose source model spans its dependency
     *  modules). Null when [fqn] is classpath-only — no navigable project source. */
    fun implementationLocation(contextFile: Path, fqn: String): Pair<Path, Int>? =
        kotlinEditor.implementationLocation(contextFile, fqn)

    /**
     * Source go-to targets for the symbol at [offset] in [file]'s live buffer ([text]), for the requested
     * navigation [kind]. Code symbols come from the Kotlin analyzer; Android answers the rest: a resource's
     * every declaration, a class or attribute named in XML, Usages and Related files. A Declaration nothing
     * else resolves falls back to the resource repository (an unsaved, not yet indexed resource) and then to
     * plugin declarations. Empty when nothing applies.
     */
    fun navigationTargets(
        file: Path,
        text: String,
        offset: Int,
        kind: dev.ide.lang.kotlin.NavKind,
    ): List<dev.ide.lang.kotlin.NavTarget> {
        if (kind == dev.ide.lang.kotlin.NavKind.USAGES) {
            val usages = runCatching { refactor.usages(file, text, offset) }
                .onFailure { navigationLog.warn("find usages failed in $file", it) }.getOrNull().orEmpty()
            if (usages.isNotEmpty()) return usages.map { (path, range) -> usageNavTarget(path, range.start) }
        }
        if (kind == dev.ide.lang.kotlin.NavKind.CALLERS) return callerTargets(file, text, offset)
        if (kind == dev.ide.lang.kotlin.NavKind.TYPE_HIERARCHY) return typeHierarchyTargets(file, text, offset)
        val targets = kotlinEditor.navigationTargets(file, text, offset, kind)
        if (targets.isNotEmpty()) return targets
        val java = javaNavKind(kind)?.let { k ->
            javaAnalyzerFor(file)?.let { a -> javaNavTargets(file, a.navigationTargets(store.vfs.fileFor(file), text, offset, k)) }
        }.orEmpty()
        if (java.isNotEmpty()) return java
        val android = androidEditor.navigation.targets(file, text, offset, kind)
        if (android.isNotEmpty()) return android
        return when (kind) {
            dev.ide.lang.kotlin.NavKind.DECLARATION -> resourceDeclaration(file, text, offset) ?: pluginDeclarations(file, text, offset)
            dev.ide.lang.kotlin.NavKind.IMPLEMENTATION -> pluginNavigation(file, text, offset, dev.ide.analysis.NavigationKind.IMPLEMENTATION)
            dev.ide.lang.kotlin.NavKind.TYPE_DECLARATION -> pluginNavigation(file, text, offset, dev.ide.analysis.NavigationKind.TYPE_DECLARATION)
            else -> android
        }
    }

    /**
     * The navigation actions applicable at [offset] in [file]'s buffer — each with its precomputed source
     * targets — so the Go-to menu shows only what's usable. Declaration also covers an Android resource
     * reference (`@type/name` / `R.type.name`) when no code symbol resolves. In [dev.ide.lang.kotlin.NavKind]
     * order. Empty when nothing applies.
     */
    fun navigationOptions(
        file: Path,
        text: String,
        offset: Int,
    ): List<Pair<dev.ide.lang.kotlin.NavKind, List<dev.ide.lang.kotlin.NavTarget>>> {
        val opts = kotlinEditor.navigationOptions(file, text, offset).toMutableList()
        javaAnalyzerFor(file)?.navigationOptions(store.vfs.fileFor(file), text, offset)?.forEach { (k, targets) ->
            val mapped = javaNavTargets(file, targets)
            if (mapped.isNotEmpty()) opts.add(fromJavaNavKind(k) to mapped)
        }
        for ((kind, targets) in androidEditor.navigation.options(file, text, offset)) {
            if (opts.none { it.first == kind }) opts.add(kind to targets)
        }
        if (opts.none { it.first == dev.ide.lang.kotlin.NavKind.DECLARATION }) {
            resourceDeclaration(file, text, offset)?.let { opts.add(dev.ide.lang.kotlin.NavKind.DECLARATION to it) }
        }
        // The menu lists every declaration, so a plugin's join the built-in ones rather than waiting for there
        // to be none: a Java `native` method resolves to itself, and its C++ body is the one worth listing.
        val contributed = pluginDeclarations(file, text, offset)
        if (contributed.isNotEmpty()) {
            val i = opts.indexOfFirst { it.first == dev.ide.lang.kotlin.NavKind.DECLARATION }
            if (i < 0) opts.add(dev.ide.lang.kotlin.NavKind.DECLARATION to contributed)
            else opts[i] = opts[i].first to (opts[i].second + contributed).distinctBy { it.file.path to it.offset }
        }
        // Implementation and type declaration for a plugin's language, where no built-in answered.
        for ((navKind, pluginKind) in PLUGIN_NAV_KINDS) {
            if (opts.any { it.first == navKind }) continue
            val targets = pluginNavigation(file, text, offset, pluginKind)
            if (targets.isNotEmpty()) opts.add(navKind to targets)
        }
        return opts.sortedBy { it.first.ordinal }
    }

    /**
     * The read-only display for a compiled library class [fqn], resolved against [contextFile]'s module: its
     * ATTACHED SOURCE if present (`-sources.jar` / JDK `src.zip` / Android `sources/`), else a DECOMPILED view.
     * `forceJava` (the "Decompile to Java" action) always runs the Vineflower Java decompiler; otherwise the
     * natural language is used — a Kotlin class (`@kotlin.Metadata`) renders a declaration stub, a Java class
     * decompiles full-body. Blocking (reads jars, runs the decompiler); the backend hops to IO. Null when the
     * class isn't on the module classpath or the decompiler fails outright.
     */
    fun libraryContent(contextFile: Path, fqn: String, forceJava: Boolean): LibraryContent? {
        val module = moduleForFile(contextFile) ?: modules().firstOrNull() ?: return null
        // Search across EVERY module's classpath (+ each boot classpath + the bundled Kotlin stdlib), so a
        // library class resolves regardless of which module the caret's file belongs to — and so re-decompiling
        // from within a library tab (which has no real module context) still finds the class. [locate] scans
        // lazily and stops at the first hit, so a wider list only costs a jar open on a miss.
        val providers = modules().mapNotNull { analyzerFor(it) as? JvmIndexScopeProvider }
        val classpath = (providers.flatMap { it.classpathJarPaths } +
            modules().flatMap { bootClasspathFor(it) } + compileBootClasspath +
            listOfNotNull(BundledKotlinStdlib.jar())).distinct()
        val decompiler = Decompiler(classpath)
        val simple = fqn.substringAfterLast('.')

        fun java() = decompiler.javaSource(fqn)?.let { LibraryContent(fqn, "$simple.java", it, LibraryContentKind.DECOMPILED_JAVA) }
        fun kotlin() = decompiler.kotlinStub(fqn)?.let { LibraryContent(fqn, "$simple.kt", it, LibraryContentKind.DECOMPILED_KOTLIN) }
        // Kotlin BUILT-INS (List/Int/String — no `.class`) reconstruct from `.kotlin_builtins` via the module's
        // Kotlin analyzer, since the bytecode decompiler has nothing to read.
        fun builtin() = (analyzerFor(module, KotlinLanguageBackend.LANGUAGE_ID) as? KotlinSourceAnalyzer)
            ?.builtinStub(fqn)?.let { LibraryContent(fqn, "$simple.kt", it, LibraryContentKind.DECOMPILED_KOTLIN) }

        if (forceJava) return java() ?: builtin() ?: kotlin()

        // Attached source first (real source text, read-only).
        val archives = providers.flatMap { it.librarySourceArchives }.distinct()
        val (sourceDirs, sourceJars) = archives.partition { Files.isDirectory(it) }
        LibrarySources(sourceJars, sourceDirs).read(fqn)?.let { (name, text) ->
            return LibraryContent(fqn, name, text, LibraryContentKind.SOURCE)
        }
        // Else decompile in the class's natural language (a built-in has no bytecode → the stub; fall back).
        return if (decompiler.isKotlin(fqn)) kotlin() ?: builtin() ?: java()
        else builtin() ?: java() ?: kotlin()
    }

    private val navigationLog by lazy { Log.logger("ide.navigation") }

    /** A Find Usages row: `File.kt:line  the line's code`, landing on [offset] in [path]. */
    /**
     * The type at [offset] with its supertypes above it and its subtypes below, as one list whose labels are
     * indented by depth (IntelliJ's Type Hierarchy, flattened for the Go-to results). Composed from the Super
     * and Implementations lookups, asked again at each project type found; a library type is listed but not
     * expanded, and both directions are bounded so a widely implemented interface stays a short answer.
     */
    private fun typeHierarchyTargets(file: Path, text: String, offset: Int): List<dev.ide.lang.kotlin.NavTarget> {
        val self = navigationTargets(file, text, offset, dev.ide.lang.kotlin.NavKind.DECLARATION)
            .firstOrNull { it.kind in TYPE_TARGET_KINDS }
            ?: declaredTypeAt(file, text, offset)
            ?: return emptyList()
        fun step(of: dev.ide.lang.kotlin.NavTarget, kind: dev.ide.lang.kotlin.NavKind): List<dev.ide.lang.kotlin.NavTarget> {
            if (of.file.path.startsWith("library://")) return emptyList()
            val path = runCatching { Paths.get(of.file.path) }.getOrNull() ?: return emptyList()
            val source = openDocuments[path.toAbsolutePath().normalize()] ?: runCatching { path.readText() }.getOrNull() ?: return emptyList()
            return runCatching { navigationTargets(path, source, typeNameOffset(source, of), kind) }.getOrDefault(emptyList())
                .filter { it.kind in TYPE_TARGET_KINDS || it.kind == "library" }
        }
        fun key(t: dev.ide.lang.kotlin.NavTarget) = t.file.path to t.offset

        // Supertypes, nearest first, each level once.
        val levels = ArrayList<List<dev.ide.lang.kotlin.NavTarget>>()
        val seen = hashSetOf(key(self))
        var frontier = listOf(self)
        while (levels.size < HIERARCHY_MAX_SUPER_DEPTH) {
            val next = frontier.flatMap { step(it, dev.ide.lang.kotlin.NavKind.SUPER) }.filter { seen.add(key(it)) }
            if (next.isEmpty()) break
            levels += next
            frontier = next
        }
        val out = ArrayList<dev.ide.lang.kotlin.NavTarget>()
        fun row(t: dev.ide.lang.kotlin.NavTarget, depth: Int, marker: String = "") =
            out.add(t.copy(label = "  ".repeat(depth) + marker + t.label))
        levels.asReversed().forEachIndexed { depth, level -> level.forEach { row(it, depth) } }
        val selfDepth = levels.size
        row(self, selfDepth, "\u25CF ")
        fun subtypes(of: dev.ide.lang.kotlin.NavTarget, depth: Int) {
            if (depth - selfDepth > HIERARCHY_MAX_SUB_DEPTH) return
            for (sub in step(of, dev.ide.lang.kotlin.NavKind.IMPLEMENTATION)) {
                if (out.size >= HIERARCHY_MAX_ROWS || !seen.add(key(sub))) continue
                row(sub, depth)
                subtypes(sub, depth + 1)
            }
        }
        subtypes(self, selfDepth + 1)
        return out
    }

    /** The type declared at [offset], when the caret is on a declaration's own name (which resolves to nothing). */
    private fun declaredTypeAt(file: Path, text: String, offset: Int): dev.ide.lang.kotlin.NavTarget? {
        val item = runCatching { fileStructure(file, text) }.getOrDefault(emptyList()).firstOrNull {
            offset >= it.nameOffset && offset <= it.nameOffset + it.name.length && when (it.kind) {
                dev.ide.lang.resolve.SymbolKind.CLASS, dev.ide.lang.resolve.SymbolKind.INTERFACE,
                dev.ide.lang.resolve.SymbolKind.ENUM, dev.ide.lang.resolve.SymbolKind.RECORD,
                dev.ide.lang.resolve.SymbolKind.ANNOTATION_TYPE,
                -> true
                else -> false
            }
        } ?: return null
        return dev.ide.lang.kotlin.NavTarget(store.vfs.fileFor(file), item.nameOffset, item.name, item.kind.name.lowercase())
    }

    /**
     * Where to ask about the type [target] names: its name, which is what the lookups key on. A target may
     * point at the start of the declaration (its modifiers), so the name is found from there.
     */
    private fun typeNameOffset(source: String, target: dev.ide.lang.kotlin.NavTarget): Int {
        val name = target.label.trim().substringBefore(' ').substringBefore('<').substringAfterLast('.')
        if (name.isEmpty()) return target.offset
        val at = source.indexOf(name, target.offset.coerceIn(0, source.length))
        return if (at >= 0 && at - target.offset < 400) at else target.offset
    }

    /**
     * The call sites of the function at [offset], each named after the function it is called from (one
     * level of IntelliJ's Call Hierarchy; following a result and asking again walks further up). Built on the
     * usages search, keeping the usages that sit inside a function body: an import or a declaration that
     * mentions the name is not a caller.
     */
    private fun callerTargets(file: Path, text: String, offset: Int): List<dev.ide.lang.kotlin.NavTarget> {
        val usages = runCatching { refactor.usages(file, text, offset) }
            .onFailure { navigationLog.warn("call hierarchy failed in $file", it) }.getOrNull().orEmpty()
        val structures = HashMap<Path, List<dev.ide.lang.resolve.StructureItem>>()
        val texts = HashMap<Path, String>()
        return usages.mapNotNull { (path, range) ->
            val source = texts.getOrPut(path) {
                openDocuments[path.toAbsolutePath().normalize()] ?: runCatching { path.readText() }.getOrNull().orEmpty()
            }
            val items = structures.getOrPut(path) { runCatching { fileStructure(path, source) }.getOrDefault(emptyList()) }
            val caller = enclosingCallable(items, range.start) ?: return@mapNotNull null
            val line = source.substring(0, range.start.coerceIn(0, source.length)).count { it == '\n' } + 1
            dev.ide.lang.kotlin.NavTarget(store.vfs.fileFor(path), range.start, "$caller  ${path.fileName}:$line", "method")
        }
    }

    /**
     * The function or constructor whose body holds [offset], as `Owner.name`, or null when [offset] is not
     * inside one or is the name of the declaration itself. [items] are a file's structure in document order.
     */
    private fun enclosingCallable(items: List<dev.ide.lang.resolve.StructureItem>, offset: Int): String? {
        var callable: dev.ide.lang.resolve.StructureItem? = null
        var owner: dev.ide.lang.resolve.StructureItem? = null
        for (item in items) {
            if (item.nameOffset > offset || item.endOffset < offset) continue
            when (item.kind) {
                dev.ide.lang.resolve.SymbolKind.METHOD, dev.ide.lang.resolve.SymbolKind.CONSTRUCTOR -> callable = item
                dev.ide.lang.resolve.SymbolKind.CLASS, dev.ide.lang.resolve.SymbolKind.INTERFACE,
                dev.ide.lang.resolve.SymbolKind.ENUM, dev.ide.lang.resolve.SymbolKind.RECORD,
                -> { owner = item; callable = null }
                else -> {}
            }
        }
        val found = callable ?: return null
        if (offset < found.nameOffset + found.name.length) return null
        return if (owner != null && owner.depth < found.depth) "${owner.name}.${found.name}" else found.name
    }

    private fun usageNavTarget(path: Path, offset: Int): dev.ide.lang.kotlin.NavTarget {
        val text = openDocuments[path.toAbsolutePath().normalize()] ?: runCatching { path.readText() }.getOrNull().orEmpty()
        val at = offset.coerceIn(0, text.length)
        val line = text.substring(0, at).count { it == '\n' } + 1
        val lineStart = text.lastIndexOf('\n', at - 1) + 1
        val lineEnd = text.indexOf('\n', at).let { if (it < 0) text.length else it }
        val snippet = text.substring(lineStart, lineEnd).trim().let { if (it.length > 70) it.take(67) + "..." else it }
        return dev.ide.lang.kotlin.NavTarget(store.vfs.fileFor(path), at, "${path.fileName}:$line  $snippet", "usage")
    }

    /** The Java analyzer of [file]'s module, for a `.java` file in one. */
    private fun javaAnalyzerFor(file: Path): dev.ide.lang.java.JavaSourceAnalyzer? {
        if (!file.toString().endsWith(".java")) return null
        val module = moduleForEditableFile(file) ?: return null
        return analyzerFor(module) as? dev.ide.lang.java.JavaSourceAnalyzer
    }

    private fun javaNavKind(kind: dev.ide.lang.kotlin.NavKind): dev.ide.lang.java.navigate.JavaNavKind? = when (kind) {
        dev.ide.lang.kotlin.NavKind.DECLARATION -> dev.ide.lang.java.navigate.JavaNavKind.DECLARATION
        dev.ide.lang.kotlin.NavKind.IMPLEMENTATION -> dev.ide.lang.java.navigate.JavaNavKind.IMPLEMENTATION
        dev.ide.lang.kotlin.NavKind.TYPE_DECLARATION -> dev.ide.lang.java.navigate.JavaNavKind.TYPE_DECLARATION
        dev.ide.lang.kotlin.NavKind.SUPER -> dev.ide.lang.java.navigate.JavaNavKind.SUPER
        else -> null
    }

    private fun fromJavaNavKind(kind: dev.ide.lang.java.navigate.JavaNavKind): dev.ide.lang.kotlin.NavKind = when (kind) {
        dev.ide.lang.java.navigate.JavaNavKind.DECLARATION -> dev.ide.lang.kotlin.NavKind.DECLARATION
        dev.ide.lang.java.navigate.JavaNavKind.IMPLEMENTATION -> dev.ide.lang.kotlin.NavKind.IMPLEMENTATION
        dev.ide.lang.java.navigate.JavaNavKind.TYPE_DECLARATION -> dev.ide.lang.kotlin.NavKind.TYPE_DECLARATION
        dev.ide.lang.java.navigate.JavaNavKind.SUPER -> dev.ide.lang.kotlin.NavKind.SUPER
    }

    /**
     * Java go-to targets as editor destinations. A class with no file in the Java environment is either an open
     * `.java` buffer (opened at the same offset, since it was resolved from that buffer's text) or a Kotlin light
     * class (opened at the Kotlin declaration it renders). Anything else generated, like Android `R`, is dropped
     * here, which lets a Declaration fall through to the resource lookup.
     */
    private fun javaNavTargets(
        from: Path?,
        targets: List<dev.ide.lang.java.navigate.JavaNavTarget>,
    ): List<dev.ide.lang.kotlin.NavTarget> = targets.mapNotNull { t ->
        val (path, offset) = when (val loc = t.location) {
            is dev.ide.lang.java.navigate.JavaNavLocation.ThisFile -> (from ?: return@mapNotNull null) to loc.offset
            is dev.ide.lang.java.navigate.JavaNavLocation.SourceFile -> Paths.get(loc.path) to loc.offset
            is dev.ide.lang.java.navigate.JavaNavLocation.Library -> return@mapNotNull dev.ide.lang.kotlin.NavTarget(
                dev.ide.lang.kotlin.LibraryFile(dev.ide.lang.kotlin.libraryPath(loc.classFqn, loc.member)), 0, t.label, t.kind,
            )
            is dev.ide.lang.java.navigate.JavaNavLocation.Generated ->
                openJavaBufferDeclaring(loc.topLevelFqn)?.let { it to loc.offset }
                    ?: kotlinLightClassLocation(loc.classFqn, loc.member, loc.paramCount, loc.paramTypes)
                    ?: return@mapNotNull null
        }
        dev.ide.lang.kotlin.NavTarget(store.vfs.fileFor(path), offset, t.label, t.kind)
    }

    /** A Kotlin file's go-to into the project's Java source: the class [fqn] or its [member], resolved by the
     *  Java analyzer of [module]. */
    private fun javaSourceTarget(
        module: Module, fqn: String, member: String?, paramTypes: List<String>? = null,
    ): dev.ide.lang.kotlin.NavTarget? {
        val java = analyzerFor(module) as? dev.ide.lang.java.JavaSourceAnalyzer ?: return null
        val target = runCatching { java.declarationOf(fqn, member, paramTypes) }.getOrNull() ?: return null
        return javaNavTargets(null, listOf(target)).firstOrNull()
    }

    /**
     * Where the symbol a reference at [offset] in Java [file] resolves to is declared (file, name offset), through
     * Java's go-to-declaration: a Java declaration, or a Kotlin one reached through its light class. Null when it
     * resolves to nothing or to a library.
     */
    /** [javaDeclarationAt] for several [offsets] in [file], over one parse of [text]. */
    internal fun javaDeclarationsAt(file: Path, text: String, offsets: List<Int>): List<Pair<Path, Int>?> {
        if (offsets.isEmpty()) return emptyList()
        val java = javaAnalyzerFor(file) ?: return offsets.map { null }
        val all = runCatching {
            java.navigationTargetsAt(store.vfs.fileFor(file), text, offsets, dev.ide.lang.java.navigate.JavaNavKind.DECLARATION)
        }.getOrNull() ?: return offsets.map { null }
        return all.map { raw ->
            javaNavTargets(file, raw).firstOrNull { it.kind != "library" }
                ?.let { t -> Paths.get(t.file.path).toAbsolutePath().normalize() to t.offset }
        }
    }

    internal fun javaDeclarationAt(file: Path, text: String, offset: Int): Pair<Path, Int>? {
        val java = javaAnalyzerFor(file) ?: return null
        val raw = runCatching {
            java.navigationTargets(store.vfs.fileFor(file), text, offset, dev.ide.lang.java.navigate.JavaNavKind.DECLARATION)
        }.getOrNull() ?: return null
        val t = javaNavTargets(file, raw).firstOrNull { it.kind != "library" } ?: return null
        return Paths.get(t.file.path).toAbsolutePath().normalize() to t.offset
    }

    /** The open `.java` buffer whose top-level class is [fqn]. */
    private fun openJavaBufferDeclaring(fqn: String): Path? =
        javaOverlayEntries.entries.firstOrNull { (path, e) -> e.fqcn == fqn && openDocuments.containsKey(path) }?.key

    /** Where the Kotlin declaration rendered as light class [classFqn]'s [member] is. */
    private fun kotlinLightClassLocation(
        classFqn: String, member: String?, paramCount: Int? = null, paramTypes: List<String>? = null,
    ): Pair<Path, Int>? {
        val path = Paths.get(kotlinLightClasses.fileDeclaring(classFqn) ?: return null)
        val text = openDocuments[path] ?: runCatching { path.readText() }.getOrNull() ?: return null
        // Keyed on the text itself (its hash and length) as well as the member, so an edit is never answered
        // from before it. A Java sweep (Find Usages, Rename) lands here once per reference to the same Kotlin
        // declaration, and each answer was a fresh parse of the declaring file.
        val key = "$path|${text.length}|${text.hashCode()}|$classFqn|$member|$paramCount|$paramTypes"
        lightClassOffsets[key]?.let { return path to it }
        val offset = runCatching {
            dev.ide.lang.kotlin.synthetic.LightClassDeclarations.offsetOf(path.fileName.toString(), text, classFqn, member, paramCount, paramTypes)
        }.getOrDefault(0)
        if (lightClassOffsets.size > LIGHT_CLASS_OFFSET_MEMO_MAX) lightClassOffsets.clear()
        lightClassOffsets[key] = offset
        return path to offset
    }

    /** Where a light-class member's Kotlin declaration is, by file text and member; see [kotlinLightClassLocation]. */
    private val lightClassOffsets = ConcurrentHashMap<String, Int>()

    /**
     * The go-to-declaration targets plugins contribute for [offset] in [file] ([text] = live buffer), through
     * [dev.ide.analysis.DECLARATION_PROVIDER_EP]. A direct jump asks them only once the built-in navigation
     * found nothing, so a plugin cannot shadow a declaration a backend knows; the Go-to menu lists them beside
     * the built-in ones. A provider that throws is logged and skipped.
     */
    private fun pluginDeclarations(file: Path, text: String, offset: Int): List<dev.ide.lang.kotlin.NavTarget> {
        val language = languageFor(file)
        val providers = platform.extensions.extensions(dev.ide.analysis.DECLARATION_PROVIDER_EP)
            .filter { it.languages.isEmpty() || language in it.languages }
        if (providers.isEmpty()) return emptyList()
        val target = pluginTarget(file, text) ?: return emptyList()
        return providers.flatMap { provider ->
            runCatching { runSync { provider.declarations(target, offset) } }
                .onFailure { navigationLog.warn("declaration provider '${provider.id}' failed on $file", it) }
                .getOrDefault(emptyList())
        }.map { dev.ide.lang.kotlin.NavTarget(store.vfs.fileFor(Paths.get(it.path)), it.offset, it.label, "declaration") }
    }

    /**
     * The analysis target for [file]'s live buffer [text], as the plugin providers (declarations, navigation,
     * usages, rename) are handed it: the same target diagnostics get. Null when the file cannot be analysed.
     */
    internal fun pluginTarget(file: Path, text: String): dev.ide.analysis.AnalysisTarget? {
        if (moduleForEditableFile(file) != null) updateDocument(file, text)
        return runCatching {
            runSync { analysisEnvironment.targetFor(store.vfs.fileFor(file), needsBindings = false) }
        }.getOrNull()
    }

    /** Go to Implementation / Type Declaration targets the [dev.ide.analysis.NAVIGATION_PROVIDER_EP] plugins give. */
    private fun pluginNavigation(
        file: Path, text: String, offset: Int, kind: dev.ide.analysis.NavigationKind,
    ): List<dev.ide.lang.kotlin.NavTarget> {
        val language = languageFor(file)
        val providers = platform.extensions.extensions(dev.ide.analysis.NAVIGATION_PROVIDER_EP)
            .filter { it.languages.isEmpty() || language in it.languages }
        if (providers.isEmpty()) return emptyList()
        val target = pluginTarget(file, text) ?: return emptyList()
        val label = if (kind == dev.ide.analysis.NavigationKind.IMPLEMENTATION) "implementation" else "type"
        return providers.flatMap { provider ->
            runCatching { runSync { provider.targets(target, offset, kind) } }
                .onFailure { navigationLog.warn("navigation provider '${provider.id}' failed on $file", it) }
                .getOrDefault(emptyList())
        }.distinctBy { it.path to it.offset }
            .map { dev.ide.lang.kotlin.NavTarget(store.vfs.fileFor(Paths.get(it.path)), it.offset, it.label, label) }
    }

    /** A single-element DECLARATION target list for the Android resource reference under [offset], or null. */
    private fun resourceDeclaration(file: Path, text: String, offset: Int): List<dev.ide.lang.kotlin.NavTarget>? =
        resources.definitionAt(file, text, offset)?.let { (p, o) ->
            listOf(dev.ide.lang.kotlin.NavTarget(store.vfs.fileFor(p), o, p.fileName.toString(), "resource"))
        }

    /**
     * Run the `@Preview` composable [functionName] in [file] (buffer [text]): lower the file, verify the
     * preview is fully interpretable, then render it through the injected [composePreviewRunner] (on device)
     * — or, with no runner wired, report that it is interpretable.
     */
    suspend fun runComposePreview(file: Path, text: String, functionName: String): PreviewRunResult =
        composePreview.runComposePreview(file, text, functionName)

    /**
     * Whether [file]'s module can resolve library composables yet. False while the workspace index is still
     * building on first launch (real project: library composables resolve to 0 candidates until it settles) or
     * while the hidden Learn Compose scratch's `androidx.compose.*` AARs are still attaching. The preview host
     * polls this so a first-run failure shows a transient "Preparing" state (and retries once ready) instead of
     * latching into a permanent `unresolved/ambiguous call` / `not a .value delegate` error.
     */
    fun composePreviewReady(file: Path): Boolean = composePreview.composePreviewReady(file)

    /** The preview-sandbox categories this project restricts (settings-driven `SandboxCategory.id` strings;
     *  the launchers build a `PreviewSandboxPolicy` from them). */
    fun composePreviewSandbox(): Set<String> = composePreview.sandboxCategories()

    /** Whether the `@Preview` should render in the `:preview` OS process (the isolation toggle, default OFF). */
    fun composePreviewIsolated(): Boolean = composePreview.previewIsolated()

    /** Why [functionName] in [file] (buffer [text]) isn't interpretable yet: each lowering diagnostic as
     *  `"reason: \"offending source\""`. Empty when it's fully interpretable (or not found). The preview panel
     *  shows these so an un-renderable preview explains the unsupported construct instead of a bare message. */
    fun composePreviewDiagnostics(
        file: Path, text: String, functionName: String, arity: Int = 0
    ): List<String> = composePreview.composePreviewDiagnostics(file, text, functionName, arity)

    /** Lower the `@Preview` composable [functionName] in [file] (buffer [text]) to a renderable tree + the
     *  file's program (for its source calls), or null when not found or when the buffer must not be
     *  interpreted (syntax/semantic errors, or anything reachable missing or imperfectly lowered — see
     *  [dev.ide.core.services.ComposePreviewService.lowerComposePreview]). The on-device render host calls
     *  this, then composes [LoweredComposePreview] via the interpreter. */
    fun lowerComposePreview(
        file: Path, text: String, functionName: String, arity: Int = 0, knownClean: Boolean = false,
    ): LoweredComposePreview? = composePreview.lowerComposePreview(file, text, functionName, arity, knownClean)

    /** [text] patched into the last lowering of this preview when the edit only changed one literal, else null
     *  (see [dev.ide.core.services.ComposePreviewService.liveLiteralPreview]). Needs no engine lane. */
    fun liveLiteralPreview(file: Path, text: String, functionName: String, arity: Int = 0): LoweredComposePreview? =
        composePreview.liveLiteralPreview(file, text, functionName, arity)

    /** Whether [text] only changed one literal since a preview in [file] was last lowered. */
    fun isLiveLiteralEdit(file: Path, text: String): Boolean = composePreview.isLiveLiteralEdit(file, text)

    /**
     * The project library inputs the on-device Compose preview needs to make the user's library composables
     * (`Text`, third-party widgets, sibling library modules) callable: [file]'s module compile classpath
     * (transitive), the bundled `android.jar`, the module's `minSdk`, and a content-stable [fingerprint] (jar
     * paths + sizes) the launcher keys its dex cache on. The launcher (`:ide-android`) dexes [jars] once,
     * builds a `DexClassLoader` (parent = the IDE app loader → shared Compose runtime), and hands it to the
     * interpreter so library calls dispatch against the project's real libraries. Null when [file] isn't in a
     * Kotlin/Android module. Desktop doesn't use this (it resolves against Compose-for-Desktop).
     */
    fun composePreviewLibs(file: Path): ComposePreviewLibs? {
        val module = moduleForEditableFile(file) ?: moduleForFile(file) ?: return null
        val cp = runCatching {
            ModuleCompilationContext.create(
                store.workspace, module, activeConfigs(module)
            ).classpath
        }.getOrNull() ?: return null
        val jars = cp.entries.map { Paths.get(it.root.path) }
            .filter { it.toString().endsWith(".jar") && Files.exists(it) }.distinct()
        if (jars.isEmpty()) return null
        val fingerprint = jars.sortedBy { it.toString() }
            .joinToString("|") { "$it:${runCatching { Files.size(it) }.getOrDefault(-1L)}" }
            .hashCode().toString(16)
        val minApi = module.facets.get(AndroidFacet.KEY)?.minSdk ?: 21
        val cacheDir = store.rootPath.resolve(".platform").resolve("caches").resolve("preview-libs")
        return ComposePreviewLibs(jars, fingerprint, previewAndroidJar(), minApi, cacheDir)
    }

    /**
     * The previewed [file]'s module resources + R package for the interpreter-mediated resource resolution
     * (`stringResource`/`R.string.x`/…). Null when the file isn't in an Android module, the module declares no
     * `namespace`, or it has no resources. The [ResourceRepository] is fingerprint-cached ([resourceRepo]); the
     * first build parses all dependency/AAR res, so call this off the UI thread.
     */
    fun composePreviewResources(file: Path): ComposePreviewResources? {
        val log = Log.logger("ide.preview")
        val module = moduleForEditableFile(file) ?: moduleForFile(file)
            ?: return null.also { log.warn("composePreviewResources: no module owns $file → stringResource/R.* won't resolve") }
        val namespace = module.facets.get(AndroidFacet.KEY)?.namespace?.takeIf { it.isNotBlank() }
            ?: return null.also { log.warn("composePreviewResources: module ${module.name} has no Android namespace (facet=${module.facets.get(AndroidFacet.KEY) != null})") }
        val repo = resourceRepo(module)
            ?: return null.also { log.warn("composePreviewResources: resourceRepo(${module.name}) is null; resDirs=${runCatching { dev.ide.android.support.resources.AndroidResources.resourceDirs(module, store.workspace) }.getOrNull()}") }
        if (repo.isEmpty()) return null.also {
            log.warn("composePreviewResources: repo for ${module.name} is EMPTY; resDirs=${runCatching { dev.ide.android.support.resources.AndroidResources.resourceDirs(module, store.workspace) }.getOrNull()}")
        }
        return ComposePreviewResources(repo, namespace)
    }

    /**
     * The previewed module's res-dir paths + R namespace, for an out-of-process (`:preview`) renderer to rebuild
     * the [ResourceRepository] itself (it can't receive the in-memory repo across a process boundary). Mirrors
     * [composePreviewResources] but returns the serializable roots instead of the parsed repo. Null for a
     * non-Android module or one with no res dirs.
     */
    fun composePreviewResourceRoots(file: Path): ComposePreviewResourceRoots? {
        val module = moduleForEditableFile(file) ?: moduleForFile(file) ?: return null
        val namespace = module.facets.get(AndroidFacet.KEY)?.namespace?.takeIf { it.isNotBlank() } ?: return null
        val dirs = runCatching { dev.ide.android.support.resources.AndroidResources.resourceDirs(module, store.workspace) }
            .getOrDefault(emptyList())
            .takeIf { it.isNotEmpty() } ?: return null
        return ComposePreviewResourceRoots(dirs, namespace)
    }


    /**
     * Code actions (quick-fixes + caret intentions) available for [file]'s live buffer [text] over the
     * selection `[start, end)` — what the editor lightbulb / Alt-Enter menu lists. Stable order, so the host
     * round-trips a chosen action back through [applyEditorAction] by its list [Int] index.
     */
    fun editorActions(
        file: Path, text: String, start: Int, end: Int
    ): List<dev.ide.analysis.QuickFix> {
        if (analysisDisabled(file) || moduleForEditableFile(file) == null) return emptyList()
        updateDocument(file, text)
        return try {
            runSync {
                analysisEngine.editorActionsAt(
                    store.vfs.fileFor(file), TextRange(start, end)
                )
            }
        } catch (e: LinkageError) {
            analysisUnavailable.add(languageFor(file))
            emptyList()
        }
    }

    /**
     * What the caret is on at [offset] in [file]'s live buffer [text]: the flat snapshot both editor-action
     * tiers resolve against. Null when the file has no analysis backend or could not be parsed.
     *
     * Syntax-only (no binding analysis), so this is cheap enough to call when an action surface opens.
     */
    fun caretSnapshot(file: Path, text: String, offset: Int): CaretSnapshot? {
        if (analysisDisabled(file) || moduleForEditableFile(file) == null) return null
        updateDocument(file, text)
        return try {
            runSync { analysisEngine.caretSnapshotAt(store.vfs.fileFor(file), offset) }
        } catch (e: LinkageError) {
            analysisUnavailable.add(languageFor(file))
            null
        }
    }

    /**
     * Compute (don't apply) the edits of the action at [index] in [editorActions]'s list for [file]'s buffer
     * [text] at `[start, end)`, keyed by the file each one belongs to.
     *
     * EVERY file the action touches is returned, [file] included. It used to return only [file]'s own edits,
     * on the reasoning that no built-in fix reaches past the current file; a `QuickFix` returns a
     * [WorkspaceEdit] keyed by file, so the API invites the multi-file case, and dropping the rest here made
     * such a fix half-apply with no error and no log. Applying is still the caller's: [file]'s edits go
     * through the editor session (undoable, caret-aware) and the others through the multi-file writer.
     */
    fun applyEditorAction(
        file: Path, text: String, start: Int, end: Int, index: Int
    ): Map<Path, List<DocumentEdit>> {
        if (analysisDisabled(file) || moduleForEditableFile(file) == null) return emptyMap()
        updateDocument(file, text)
        val vf = store.vfs.fileFor(file)
        return try {
            runSync {
                analysisEngine.computeActionEdits(
                    vf, TextRange(start, end), index
                )
            }.edits.entries
                .filter { it.value.isNotEmpty() }
                .associate { Paths.get(it.key.path) to it.value }
        } catch (e: LinkageError) {
            analysisUnavailable.add(languageFor(file))
            emptyMap()
        }
    }

    /** The edits for [file] itself out of an [applyEditorAction] result: the ones the editor applies to the
     *  buffer the action ran in, as opposed to the other files it also touched. */
    internal fun Map<Path, List<DocumentEdit>>.editsFor(file: Path): List<DocumentEdit> =
        this[file.toAbsolutePath().normalize()].orEmpty()

    // ---- rename refactoring ----------------------------------------------------------------------

    /** The rename target under [offset] in [file]'s buffer (old name + kind), or null when not renameable: an
     *  Android resource anywhere it is named, else a Java symbol. */
    fun prepareRename(file: Path, text: String, offset: Int): RenameInfo? =
        androidEditor.rename.prepareRename(file, text, offset) ?: refactor.prepareRename(file, text, offset)

    /**
     * Rename the symbol under the caret to [newName] across the whole project. An Android resource renames
     * everywhere it is named (XML, `R.x.y`, binding classes, its files). Otherwise a Java symbol: resolve the
     * target, find every reference (binding-key match; a file-local symbol stays in its own file, otherwise
     * project `.java` files are pre-filtered by name then parsed), then apply a multi-file edit to disk + the
     * editor overlay. When a top-level public type whose name matches its file is renamed, the backing `.java`
     * file is renamed too (its new path is returned so the editor can reopen it). Re-indexes and invalidates
     * analyzers.
     */
    suspend fun rename(file: Path, text: String, offset: Int, newName: String): RenameOutcome =
        androidEditor.rename.rename(file, text, offset, newName) ?: refactor.rename(file, text, offset, newName)

    /** The function at [offset] for Change Signature, as (name, parameter list text); see [RefactorService]. */
    fun prepareChangeSignature(file: Path, text: String, offset: Int): Pair<String, String>? =
        refactor.prepareChangeSignature(file, text, offset)

    /** Change the parameters of the Kotlin function at [offset] and rearrange its calls to match. */
    suspend fun changeSignature(file: Path, text: String, offset: Int, newParameters: String): RenameOutcome =
        refactor.changeSignature(file, text, offset, newParameters)

    /** Rename project resource [type]/[oldName] everywhere it is named, with no caret to start from. */
    suspend fun renameResource(type: ResourceType, oldName: String, newName: String): RenameOutcome =
        androidEditor.rename.renameResource(type, oldName, newName)

    /** Every place resource [type]/[name] is named (XML and code), as (file, start offset) pairs. */
    fun resourceUsages(type: ResourceType, name: String): List<Pair<Path, Int>> =
        androidEditor.navigation.occurrences(type, name).map { (path, occ) -> path to occ.range.first }

    /** Every reference to the symbol under [offset] in [file]/[text], project-wide, as (file, range) pairs.
     *  Read-only (Java/JDT); empty when the position is not a resolvable symbol. */
    fun findReferences(file: Path, text: String, offset: Int): List<Pair<Path, dev.ide.lang.dom.TextRange>> =
        refactor.findReferences(file, text, offset)

    /** Highlight-usages-at-caret in [file]'s own buffer; null where only the editor's textual scan applies. */
    fun usageHighlights(file: Path, text: String, offset: Int): List<dev.ide.lang.highlight.UsageHighlight>? =
        refactor.usageHighlights(file, text, offset)

    // ---- file & package operations (delete / rename / move / copy), for files AND directories/packages ----

    /** Absolute-normalized form, matching how [openDocuments] is keyed. */
    private fun normPath(p: Path): Path = p.toAbsolutePath().normalize()

    /** Drop every open-document overlay at [root] or under it (after a delete). */
    private fun dropOverlaysUnder(root: Path) {
        val r = normPath(root)
        openDocuments.keys.filter { it == r || it.startsWith(r) }
            .forEach { openDocuments.remove(it); diskBaselines.remove(it); overlayChanged(it) }
    }

    /** Re-point open-document overlays from [from] (a file or directory) to [to] after a move/rename. */
    private fun rekeyOverlays(from: Path, to: Path) {
        val f = normPath(from)
        val t = normPath(to)
        for (k in openDocuments.keys.filter { it == f || it.startsWith(f) }) {
            val dest = if (k == f) t else t.resolve(f.relativize(k))
            openDocuments.remove(k)?.let { openDocuments[normPath(dest)] = it }
            diskBaselines.remove(k)?.let { diskBaselines[normPath(dest)] = it }
            overlayChanged(k)
        }
    }

    /** Offset of the identifier in a top-level `class/interface/enum/record TypeName` declaration, or null. */
    private fun javaTypeNameOffset(text: String, typeName: String): Int? =
        Regex("\\b(?:class|interface|enum|record)\\s+(${Regex.escape(typeName)})\\b").find(text)?.groups?.get(
            1
        )?.range?.first

    // A leading `package a.b.c;` declaration (the first one; package must precede all type decls in Java).
    private val PACKAGE_DECL = Regex("""(?m)^[ \t]*package[ \t]+([\w.]+)[ \t]*;[ \t]*\r?\n?""")

    /**
     * The Java package a directory maps to, by its position under the most-specific source root that contains
     * it: `<root>/com/example` → `com.example`. Returns `""` for a source root itself (the default package),
     * or null when [dir] sits under no source root (so the package can't be derived — leave the file alone).
     */
    private fun packageForDir(dir: Path): String? {
        val d = normPath(dir)
        val root =
            modules().asSequence().flatMap { sourceRoots(it).asSequence() }.map { normPath(it) }
                .filter { d == it || d.startsWith(it) }.maxByOrNull { it.nameCount } ?: return null
        if (d == root) return ""
        val rel = root.relativize(d)
        return (0 until rel.nameCount).joinToString(".") { rel.getName(it).toString() }
    }

    /** [text] with its `package` declaration set to [pkg] (`""` = default package), or null if already so. */
    private fun withPackageDeclaration(text: String, pkg: String): String? {
        val existing = PACKAGE_DECL.find(text)
        return when {
            existing != null && existing.groupValues[1] == pkg -> null
            existing != null && pkg.isEmpty() -> text.removeRange(existing.range) // → default package: drop the line
            existing != null -> text.replaceRange(existing.groups[1]!!.range, pkg)
            pkg.isEmpty() -> null // no declaration and the default package is wanted → nothing to do
            else -> "package $pkg;\n\n$text"
        }
    }

    /**
     * After a `.java`/`.kt` file (or a directory of them) lands at [dest], rewrite each moved file's `package`
     * declaration to match its new source-root-relative location, and — when [updateReferences] (a move, not a
     * copy) — rewrite explicit imports of the moved top-level declarations across the project to the new
     * package (`import old.Type;` for Java, `import old.Type` for Kotlin, including member/`as` suffixes). A
     * file outside any source root, or already in the right package, is left untouched. Fully-qualified usages
     * and same-package (un-imported) references are not rewritten — the compiler flags those for the import
     * quick-fix. Touches disk and the live overlay together; callers do the reindex.
     */
    private fun fixPackagesAfterRelocation(dest: Path, updateReferences: Boolean) {
        val typeRenames = LinkedHashMap<String, String>() // old FQN → new FQN, for the import sweep
        val movedKeys = HashSet<Path>()
        relocatePackages(dest, updateReferences, typeRenames, movedKeys)
        if (updateReferences && typeRenames.isNotEmpty()) updateImportsForMovedTypes(
            typeRenames, movedKeys
        )
    }

    /**
     * The per-item half of [fixPackagesAfterRelocation]: rewrite the `package` line of each source at or under
     * [dest], adding to [typeRenames] (old FQN → new FQN, when [updateReferences]) and [movedKeys] (the rewritten
     * files) so a batch of items runs one import sweep at the end instead of one per item.
     */
    private fun relocatePackages(
        dest: Path, updateReferences: Boolean, typeRenames: MutableMap<String, String>, movedKeys: MutableSet<Path>,
    ) {
        val movedFiles = when {
            Files.isDirectory(dest) -> runCatching {
                Files.walk(dest).use { s ->
                    s.filter { isRelocatableSource(it) }.collect(Collectors.toList())
                }
            }.getOrDefault(emptyList())

            isRelocatableSource(dest) -> listOf(dest)
            else -> return
        }
        for (f in movedFiles) {
            val parent = f.parent ?: continue
            val newPkg =
                packageForDir(parent) ?: continue // outside a source root → can't derive a package
            val key = normPath(f)
            movedKeys.add(key)
            val text = openDocuments[key] ?: runCatching { f.readText() }.getOrNull() ?: continue
            val rewrite = (if (isKotlinSource(f)) rewriteKotlinPackage(f, text, newPkg)
            else rewriteJavaPackage(f, text, newPkg)) ?: continue
            runCatching { f.writeText(rewrite.updated) }
                .onSuccess { putInStep(key, rewrite.updated) }
                .onFailure { openDocuments[key] = rewrite.updated; overlayChanged(key) }
            if (updateReferences) for (type in rewrite.topLevelNames) {
                val oldFqn = if (rewrite.oldPkg.isEmpty()) type else "${rewrite.oldPkg}.$type"
                val newFqn = if (newPkg.isEmpty()) type else "$newPkg.$type"
                typeRenames[oldFqn] = newFqn
            }
        }
    }

    /** A moved file whose `package` line tracks its directory: Java and Kotlin sources (not `.kts` scripts). */
    private fun isRelocatableSource(p: Path): Boolean =
        p.toString().let { it.endsWith(".java") || it.endsWith(".kt") }

    private fun isKotlinSource(p: Path): Boolean = p.toString().endsWith(".kt")

    /** A moved file's new package line and the top-level names it declares (for the reference sweep). */
    private class PackageRewrite(
        val updated: String, val oldPkg: String, val topLevelNames: List<String>
    )

    /** [PackageRewrite] for a moved `.java` file, or null when its package already matches [newPkg]. */
    private fun rewriteJavaPackage(file: Path, text: String, newPkg: String): PackageRewrite? {
        val oldPkg = PACKAGE_DECL.find(text)?.groupValues?.get(1) ?: ""
        if (oldPkg == newPkg) return null
        val updated = withPackageDeclaration(text, newPkg) ?: return null
        return PackageRewrite(updated, oldPkg, topLevelTypeNames(text, file))
    }

    /**
     * [PackageRewrite] for a moved `.kt` file, or null when its package already matches [newPkg]. The actual
     * parse + directive edit lives in [KotlinPackageRewrite] (in `:lang-kotlin`, which owns the Kotlin PSI);
     * this only adapts its plain-data result to the shared [PackageRewrite] shape.
     */
    private fun rewriteKotlinPackage(file: Path, text: String, newPkg: String): PackageRewrite? {
        val r = KotlinPackageRewrite.rewrite(file.fileName.toString(), text, newPkg) ?: return null
        return PackageRewrite(r.updatedText, r.oldPackage, r.topLevelNames)
    }

    /** Top-level type names declared in [text] (binding-free JDT parse), falling back to the file-name type. */
    private fun topLevelTypeNames(text: String, file: Path): List<String> = runCatching {
        JavaSourceIndexer.parse(text).decls.filter { it.container == null && it.kind in TOP_LEVEL_TYPE_KINDS }
            .map { it.name }
    }.getOrNull()?.takeIf { it.isNotEmpty() } ?: listOf(
        file.fileName.toString().removeSuffix(".java")
    ).filter { isValidJavaIdentifier(it) }

    /** Rewrite explicit imports of the moved types ([renames]: old FQN → new FQN) across the project. */
    private fun updateImportsForMovedTypes(renames: Map<String, String>, skip: Set<Path>) {
        for (file in projectSourceFiles()) {
            val key = normPath(file)
            if (key in skip) continue
            val text = openDocuments[key] ?: runCatching { file.readText() }.getOrNull() ?: continue
            val updated =
                if (isKotlinSource(file)) rewriteKotlinImports(text, renames)
                else rewriteJavaImports(text, renames)
            if (updated != text) {
                runCatching { file.writeText(updated) }
                    .onSuccess { putInStep(key, updated) }
                    .onFailure { openDocuments[key] = updated; overlayChanged(key) }
            }
        }
    }

    /** [text] with each `import old;` / `import static old.…;` (Java syntax) repointed to its new FQN. */
    private fun rewriteJavaImports(text: String, renames: Map<String, String>): String {
        var updated = text
        for ((oldFqn, newFqn) in renames) {
            updated = updated.replace("import $oldFqn;", "import $newFqn;")
                .replace("import static $oldFqn.", "import static $newFqn.")
        }
        return updated
    }

    /**
     * [text] with each Kotlin `import old…` repointed to its new FQN. Boundary-aware: `import a.b.Widget` is
     * rewritten but `import a.b.WidgetFactory` is not, and an `as` alias or a `.member` suffix is preserved
     * because only the matched FQN prefix is replaced.
     */
    private fun rewriteKotlinImports(text: String, renames: Map<String, String>): String {
        var updated = text
        for ((oldFqn, newFqn) in renames) {
            updated = Regex("(?m)^([ \\t]*import[ \\t]+)" + Regex.escape(oldFqn) + "(?![A-Za-z0-9_])")
                .replace(updated) { m -> m.groupValues[1] + newFqn }
        }
        return updated
    }

    /**
     * Delete a file or directory (recursively). Drops any open-document overlays under it, then invalidates
     * analyzers and resyncs the index. Returns true on success.
     */
    fun deletePath(target: Path): Boolean {
        val abs = normPath(target)
        val ok = runCatching {
            if (Files.isDirectory(abs)) abs.toFile().deleteRecursively() else Files.deleteIfExists(
                abs
            )
        }.getOrDefault(false)
        if (ok) events.fileDeleted(abs) // reaction: drop overlays under it, invalidate analyzers, re-sync
        return ok
    }

    /**
     * Write the Kotlin conversion of the Java source file [target] beside it, as `Foo.kt`. The text converted
     * is the open buffer's when the file is open with unsaved edits. `Foo.java` is left in place: removing it
     * is the caller's step, through [deletePaths], so it goes to the trash and can be undone like any delete.
     * Returns the new file, or null when [target] is not a Java source in a module, a `.kt` of that name
     * already exists, or the conversion failed (nothing is changed).
     */
    fun convertJavaToKotlin(target: Path): Path? {
        val abs = normPath(target)
        if (!abs.toString().endsWith(".java") || !Files.isRegularFile(abs)) return null
        val analyzer = javaAnalyzerFor(abs) ?: return null
        val destination = abs.resolveSibling(abs.fileName.toString().removeSuffix(".java") + ".kt")
        if (Files.exists(destination)) return null
        val source = openDocuments[abs] ?: runCatching { abs.readText() }.getOrNull() ?: return null
        val kotlin = runCatching { analyzer.convertToKotlin(store.vfs.fileFor(abs), source) }
            .onFailure { navigationLog.warn("Java to Kotlin conversion failed for $abs", it) }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        if (runCatching { Files.write(destination, kotlin.toByteArray()) }.isFailure) return null
        events.fileCreated(destination)
        return destination
    }

    /**
     * Rename a file or directory in place (same parent) to [newName]. For a Java source file whose public type
     * matches the file name, this delegates to the symbol [rename] so the type and all references update too
     * (the backing file is renamed as part of that). Otherwise it is a plain filesystem rename. [newName] is
     * the full new name (with extension for files).
     */
    suspend fun renameFile(target: Path, newName: String): RenameOutcome {
        val name = newName.trim()
        if (name.isEmpty() || name.contains('/') || name.contains('\\')) return RenameOutcome(
            false, "'$newName' is not a valid name."
        )
        val abs = normPath(target)
        if (!Files.exists(abs)) return RenameOutcome(false, "'${abs.fileName}' no longer exists.")
        val parent = abs.parent ?: return RenameOutcome(false, "Can't rename the workspace root.")

        // Java class-aware path: when the file actually declares a top-level type matching its name, rename the
        // type (and every reference) — which also moves the backing file — instead of a bare filesystem rename.
        if (!analysisDisabled(abs) && abs.toString().endsWith(".java")) {
            val oldType = abs.fileName.toString().removeSuffix(".java")
            val newType = name.removeSuffix(".java")
            if (isValidJavaIdentifier(newType)) {
                val text = openDocuments[abs] ?: runCatching { abs.readText() }.getOrNull()
                val offset = text?.let { javaTypeNameOffset(it, oldType) }
                if (text != null && offset != null) return rename(abs, text, offset, newType)
            }
        }

        val dest = parent.resolve(name)
        // Asked before the two checks below: where the file system ignores case, a name that differs only in
        // case both "exists" and, on Windows, is an equal path.
        val caseOnly = CaseOnlyRename.applies(abs, dest)
        if (!caseOnly) {
            if (dest == abs) return RenameOutcome(false, "The new name is the same as the current one.")
            if (Files.exists(dest)) return RenameOutcome(false, "'$name' already exists here.")
        }
        return runCatching {
            if (caseOnly) CaseOnlyRename.move(abs, dest) else Files.move(abs, dest)
            events.fileMoved(abs, dest) // reaction: re-key overlays, invalidate analyzers, re-sync
            RenameOutcome(true, "Renamed to '$name'", newPath = dest.toString())
        }.getOrElse { RenameOutcome(false, "Rename failed: ${it.message}") }
    }

    /** Move a file or directory into [destDir]. Returns the new path, or null on conflict/failure. */
    fun movePath(target: Path, destDir: Path): Path? {
        val abs = normPath(target)
        val dir = normPath(destDir)
        val dest = dir.resolve(abs.fileName)
        if (Files.exists(dest) || dest == abs || dir == abs || dir.startsWith(abs)) return null // no overwrite / move-into-self
        return runCatching {
            Files.createDirectories(dir)
            Files.move(abs, dest)
            // The package-line/import rewrite is mutation mechanics and needs the overlays re-keyed first;
            // the invalidation chain then runs as the hub's FileMoved reaction.
            rekeyOverlays(abs, dest)
            fixPackagesAfterRelocation(dest, updateReferences = true)
            events.fileMoved(abs, dest)
            dest
        }.getOrNull()
    }

    /** Copy a file or directory into [destDir]. Returns the new path, or null on conflict/failure. */
    fun copyPath(target: Path, destDir: Path): Path? {
        val abs = normPath(target)
        val dir = normPath(destDir)
        val dest = dir.resolve(abs.fileName)
        if (Files.exists(dest) || dest.startsWith(abs)) return null
        return runCatching {
            Files.createDirectories(dir)
            if (Files.isDirectory(abs)) abs.toFile()
                .copyRecursively(dest.toFile(), overwrite = false)
            else Files.copy(abs, dest)
            // The copy lands in a new package; fix its own `package` line, but leave references to the
            // original alone (a copy is a new type, not a moved one).
            fixPackagesAfterRelocation(dest, updateReferences = false)
            // Publish the real created-file set (a copied package = one event per file, coalesced reaction).
            events.filesCreated(filesUnder(dest))
            dest
        }.getOrNull()
    }

    // ---- batch file operations with undo (the file tree's multi-select, clipboard and drag and drop) ----

    private val fileOps by lazy { FileOpJournal(store.rootPath.resolve(".platform").resolve("trash")) }

    /** [paths] normalized, without any that sit inside another of them (moving the folder carries them along). */
    private fun outermost(paths: List<Path>): List<Path> {
        val all = paths.map { normPath(it) }.distinct()
        return all.filter { p -> all.none { q -> q != p && p.startsWith(q) } }
    }

    /** Put [target] aside in [token]'s trash; the trashed path, or null when it could not be moved there. */
    private fun moveToTrash(target: Path, token: String): Path? = runCatching {
        val dest = fileOps.trashSlot(token).resolve(target.fileName.toString())
        Files.move(target, dest)
        dest
    }.getOrNull()

    /**
     * Move ([move]) or copy every item into [destDir], as one operation: one import sweep for the moved sources,
     * one batch of workspace events (so one reindex), and one undo token for the lot.
     *
     * An item inside another item is carried along by it rather than transferred twice. A move into the folder an
     * item is already in is skipped. When the item's name is taken in [destDir], its [ConflictChoice] decides: Skip
     * leaves it, Replace puts the existing item in the trash first, Keep both lands it under [keepBothName]. A Java
     * source that lands under a new name has its own top-level type renamed to match, and every moved or copied
     * source gets the `package` line of where it landed (a move also repoints the project's imports of it).
     */
    fun transferPaths(move: Boolean, items: List<Pair<Path, ConflictChoice>>, destDir: Path): TransferOutcome {
        val dir = normPath(destDir)
        val done = LinkedHashMap<Path, Path>()
        val skipped = ArrayList<Path>()
        val failed = LinkedHashMap<Path, String>()
        if (!Files.isDirectory(dir)) {
            items.forEach { failed[normPath(it.first)] = "'${dir.fileName}' is not a folder." }
            return TransferOutcome(done, skipped, failed, null)
        }
        val choiceOf = items.associate { normPath(it.first) to it.second }
        val token = fileOps.newToken()
        val steps = ArrayList<FileOpJournal.Step>()
        val typeRenames = LinkedHashMap<String, String>()
        val relocated = HashSet<Path>()
        val created = ArrayList<Path>()
        val trashed = ArrayList<Path>()
        for (abs in outermost(items.map { it.first })) {
            val name = abs.fileName?.toString() ?: continue
            if (!Files.exists(abs)) { failed[abs] = "'$name' no longer exists."; continue }
            if (dir.startsWith(abs)) {
                failed[abs] = if (move) "A folder can't move into itself." else "A folder can't be copied into itself."
                continue
            }
            var dest = dir.resolve(name)
            if (move && dest == abs) { skipped.add(abs); continue }
            if (Files.exists(dest)) when (choiceOf[abs] ?: ConflictChoice.Skip) {
                ConflictChoice.Skip -> { skipped.add(abs); continue }
                ConflictChoice.KeepBoth ->
                    dest = dir.resolve(keepBothName(name, Files.isDirectory(abs)) { Files.exists(dir.resolve(it)) })
                ConflictChoice.Replace -> {
                    if (dest == abs || abs.startsWith(dest)) { failed[abs] = "'$name' can't replace itself."; continue }
                    val aside = moveToTrash(dest, token)
                    if (aside == null) { failed[abs] = "Could not put the existing '$name' aside."; continue }
                    steps += FileOpJournal.Step.Trashed(dest, aside)
                    trashed.add(dest)
                }
            }
            runCatching {
                if (move) {
                    Files.move(abs, dest)
                    rekeyOverlays(abs, dest)
                    steps += FileOpJournal.Step.Moved(abs, dest)
                } else {
                    if (Files.isDirectory(abs)) abs.toFile().copyRecursively(dest.toFile(), overwrite = false)
                    else Files.copy(abs, dest)
                    steps += FileOpJournal.Step.Created(dest)
                }
                if (dest.fileName.toString() != name) renameJavaTypeToFileName(dest, name)
                relocatePackages(dest, updateReferences = move, typeRenames, relocated)
                if (!move) created += filesUnder(dest)
                done[abs] = dest
            }.onFailure { failed[abs] = "Could not ${if (move) "move" else "copy"} '$name': ${it.message}" }
        }
        if (move && typeRenames.isNotEmpty()) updateImportsForMovedTypes(typeRenames, relocated)
        events.filesTransferred(moved = if (move) done else emptyMap(), created = created, deleted = trashed)
        val undoToken = token.takeIf { steps.isNotEmpty() }
        fileOps.record(token, steps)
        return TransferOutcome(done, skipped, failed, undoToken)
    }

    /**
     * When a Java file landed as [dest] under a new name (Keep both), rename the top-level type that was named
     * after its old file name ([oldName]), with the copy's own uses of it, so the file still compiles.
     */
    private fun renameJavaTypeToFileName(dest: Path, oldName: String) {
        if (!oldName.endsWith(".java") || !dest.toString().endsWith(".java")) return
        val oldType = oldName.removeSuffix(".java")
        val newType = dest.fileName.toString().removeSuffix(".java")
        if (!isValidJavaIdentifier(oldType) || !isValidJavaIdentifier(newType)) return
        val key = normPath(dest)
        val text = runCatching { dest.readText() }.getOrNull() ?: return
        if (javaTypeNameOffset(text, oldType) == null) return
        val updated = Regex("\\b${Regex.escape(oldType)}\\b").replace(text, newType)
        runCatching { dest.writeText(updated) }.onSuccess { putInStep(key, updated) }
    }

    /**
     * Delete every path (an item inside another is carried along), into the trash so the returned token can bring
     * them back. An item the trash cannot take is deleted for good. One batch of workspace events for the lot.
     */
    fun deletePaths(paths: List<Path>): DeleteOutcome {
        val token = fileOps.newToken()
        val steps = ArrayList<FileOpJournal.Step>()
        val deleted = ArrayList<Path>()
        val failed = LinkedHashMap<Path, String>()
        for (abs in outermost(paths)) {
            val name = abs.fileName?.toString() ?: continue
            if (!Files.exists(abs)) { failed[abs] = "'$name' no longer exists."; continue }
            val aside = moveToTrash(abs, token)
            if (aside != null) {
                steps += FileOpJournal.Step.Trashed(abs, aside)
                deleted.add(abs)
                continue
            }
            val gone = runCatching {
                if (Files.isDirectory(abs)) abs.toFile().deleteRecursively() else Files.deleteIfExists(abs)
            }.getOrDefault(false)
            if (gone) deleted.add(abs) else failed[abs] = "Could not delete '$name'."
        }
        events.filesTransferred(moved = emptyMap(), created = emptyList(), deleted = deleted)
        val undoToken = token.takeIf { steps.isNotEmpty() }
        fileOps.record(token, steps)
        return DeleteOutcome(deleted, failed, undoToken)
    }

    /**
     * Reverse the [transferPaths] or [deletePaths] call that returned [token], last step first: moved items go
     * back (their packages and the project's imports follow), copies are deleted, and trashed items come back. A
     * step whose place has been taken since is left out and named in the message.
     */
    fun undoFileOperation(token: String): UndoOutcome {
        val steps = fileOps.take(token) ?: return UndoOutcome(false, "That change can no longer be undone.")
        val moved = LinkedHashMap<Path, Path>()
        val removed = ArrayList<Path>()
        val restored = ArrayList<Path>()
        val created = ArrayList<Path>()
        val problems = ArrayList<String>()
        val typeRenames = LinkedHashMap<String, String>()
        val relocated = HashSet<Path>()
        for (step in steps.asReversed()) when (step) {
            is FileOpJournal.Step.Moved -> {
                val (from, to) = step
                when {
                    !Files.exists(to) -> problems += "'${to.fileName}' is gone"
                    Files.exists(from) -> problems += "something else is at '${from.fileName}'"
                    else -> runCatching {
                        from.parent?.let { Files.createDirectories(it) }
                        Files.move(to, from)
                        rekeyOverlays(to, from)
                        relocatePackages(from, updateReferences = true, typeRenames, relocated)
                        moved[to] = from
                    }.onFailure { problems += "could not move '${to.fileName}' back" }
                }
            }
            is FileOpJournal.Step.Created -> runCatching {
                val p = step.path
                if (Files.isDirectory(p)) p.toFile().deleteRecursively() else Files.deleteIfExists(p)
                removed.add(p)
            }.onFailure { problems += "could not remove '${step.path.fileName}'" }
            is FileOpJournal.Step.Trashed -> {
                val (original, aside) = step
                when {
                    !Files.exists(aside) -> problems += "the deleted '${original.fileName}' is gone"
                    Files.exists(original) -> problems += "something else is at '${original.fileName}'"
                    else -> runCatching {
                        original.parent?.let { Files.createDirectories(it) }
                        Files.move(aside, original)
                        restored.add(original)
                        created += contentFilesUnder(original)
                    }.onFailure { problems += "could not restore '${original.fileName}'" }
                }
            }
        }
        if (typeRenames.isNotEmpty()) updateImportsForMovedTypes(typeRenames, relocated)
        events.filesTransferred(moved = moved, created = created, deleted = removed)
        fileOps.finish(token)
        val message = if (problems.isEmpty()) "" else "Not undone: " + problems.joinToString("; ") + "."
        return UndoOutcome(problems.size < steps.size, message, moved, removed, restored)
    }

    /** [root] itself for a file, or every regular file under it for a directory (for created-file events). */
    private fun filesUnder(root: Path): List<Path> =
        if (Files.isDirectory(root)) {
            runCatching {
                Files.walk(root).use { s ->
                    // Collectors.toList, not Stream.toList: the latter is Java 16+, absent on ART/API 26.
                    s.filter { Files.isRegularFile(it) }.collect(Collectors.toList())
                }
            }.getOrDefault(listOf(root))
        } else {
            listOf(root)
        }

    /** Every `.java` file across the workspace's modules (for the project-wide reference sweep). */
    private fun projectJavaFiles(): List<Path> {
        val out = ArrayList<Path>()
        for (m in modules()) for (root in sourceRoots(m)) {
            contentFilesUnder(root).filterTo(out) { it.toString().endsWith(".java") }
        }
        return out
    }

    /** Every file across the workspace's modules' source roots whose name ends with [suffix]. */
    private fun projectFilesEndingWith(suffix: String): List<Path> {
        val out = ArrayList<Path>()
        for (m in modules()) for (root in sourceRoots(m)) {
            contentFilesUnder(root).filterTo(out) { it.toString().endsWith(suffix) }
        }
        return out.distinct()
    }

    /** Every `.java`/`.kt` file across the workspace's modules (for the move-time import sweep). */
    private fun projectSourceFiles(): List<Path> {
        val out = ArrayList<Path>()
        for (m in modules()) for (root in sourceRoots(m)) {
            contentFilesUnder(root).filterTo(out) { isRelocatableSource(it) }
        }
        return out
    }

    private fun isValidJavaIdentifier(s: String): Boolean =
        s.isNotEmpty() && Character.isJavaIdentifierStart(s[0]) && s.drop(1)
            .all { Character.isJavaIdentifierPart(it) } && s !in JAVA_RESERVED

    // ---- XML layout completion metadata ----

    // The SDK-derived metadata (widget/attribute set from attrs.xml + the android.jar hierarchy).
    // A workspace override (`.platform/android-sdk-metadata.txt`, e.g. a different API level generated by the
    // `:android-sdk-metadata` tool) wins; otherwise the asset bundled in android-support is used. Never null,
    // so completion covers the full set out of the box (including parent layout params such as
    // RelativeLayout's layout_below/toEndOf).
    @Volatile
    private var sdkMetadata: AndroidSdkMetadata? = null

    internal fun sdkLayoutMetadata(): AndroidSdkMetadata {
        sdkMetadata?.let { return it }
        val path = store.rootPath.resolve(".platform/android-sdk-metadata.txt")
        val md = runCatching {
            if (Files.exists(path)) SdkMetadataCodec.read(path.readText()) else null
        }.getOrNull() ?: AndroidSdkMetadata.bundled()
        return md.also { sdkMetadata = it }
    }

    /**
     * Custom-view attributes for [module]: parses every `attrs.xml`-style file in the module's resource roots
     * (project + AAR), merging their `<declare-styleable>`/`<attr>` definitions into an `app:`-prefixed
     * [AndroidSdkMetadata] (no class hierarchy — a custom view's own attrs; framework View attrs are added by
     * the layout metadata). Null when the module declares no custom attributes.
     */
    private fun customAttrsMetadata(
        module: Module, hierarchy: Map<String, String> = emptyMap()
    ): AndroidSdkMetadata? {
        val dirs =
            runCatching { AndroidResources.resourceDirs(module, store.workspace) }.getOrDefault(
                emptyList()
            )
        val attrs = LinkedHashMap<String, AttrEntry>()
        val styleables = LinkedHashMap<String, StyleableEntry>()
        for (dir in dirs) {
            val valuesDirs = runCatching {
                Files.list(dir).use { it.collect(Collectors.toList()) }
            }.getOrDefault(emptyList())
                .filter { Files.isDirectory(it) && it.fileName.toString().startsWith("values") }
            for (vd in valuesDirs) {
                val files = runCatching {
                    Files.list(vd).use { it.collect(Collectors.toList()) }
                }.getOrDefault(emptyList())
                    .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".xml") }
                for (f in files) {
                    val text = runCatching { f.readText() }.getOrNull() ?: continue
                    if (!text.contains("declare-styleable") && !text.contains("<attr")) continue
                    val parsed = AttrsXmlParser.parse(text)
                    attrs.putAll(parsed.attrs)
                    styleables.putAll(parsed.styleables)
                }
            }
        }
        if (attrs.isEmpty() && styleables.isEmpty()) return null
        return AndroidSdkMetadata(
            0, attrs, styleables, hierarchy, emptyList(), attrPrefix = "app:",
            viewSubstitutions = AndroidSdkMetadata.APPCOMPAT_SUBSTITUTIONS,
        )
    }

    /**
     * Custom `android.view.View` subclasses on [module]'s library classpath (Maven jars + AAR `classes.jar`),
     * so the layout editor suggests them as element tags by their fully-qualified name (e.g.
     * `com.google.android.material.button.MaterialButton`). Framework widgets come from the SDK metadata; this
     * fills the rest. The bytecode scan is content-fingerprint cached on disk — it only re-runs when the jar
     * set changes — so it does not repeat per analyzer rebuild.
     */
    private fun customViewScan(module: Module): dev.ide.android.support.metadata.CustomViewScanner.Scan {
        val empty = dev.ide.android.support.metadata.CustomViewScanner.Scan(emptyList(), emptyMap())
        val jars = runCatching {
            ModuleCompilationContext.create(
                store.workspace, module, activeConfigs(module)
            ).classpath.entries
        }.getOrDefault(emptyList())
            .mapNotNull { runCatching { Paths.get(it.root.path) }.getOrNull() }
            .filter { it.toString().endsWith(".jar") && Files.exists(it) }.distinct()
        if (jars.isEmpty()) return empty
        // Seed the scanner with the framework View hierarchy (a library view's chain bottoms out at a
        // framework base class that isn't in any jar) — simple name → is-it-a-ViewGroup.
        val frameworkWidgets = runCatching {
            sdkLayoutMetadata().childTagsFor(null).associate { it.tag to it.isViewGroup }
        }.getOrDefault(emptyMap())
        val cacheFile =
            store.rootPath.resolve(".platform/caches/custom-views/${module.id.value}.txt")
        return dev.ide.android.support.metadata.CustomViewScanner.cachedScan(
            jars, cacheFile, frameworkWidgets
        )
    }

    /**
     * Project-SOURCE custom `View` subclasses (uncompiled `.java`/`.kt`), discovered via the direct-inheritor
     * `SubtypeIndex` (source producers) seeded from the framework widgets — the source-side complement of
     * [customViewScan] (compiled library/AAR jars). Returns the same [dev.ide.android.support.metadata.CustomViewScanner.Scan]
     * shape (FQN tags + ancestry). Empty until the source subtype index has built ("dumb until indexed").
     */
    private fun sourceCustomViewScan(): dev.ide.android.support.metadata.CustomViewScanner.Scan {
        val empty = dev.ide.android.support.metadata.CustomViewScanner.Scan(emptyList(), emptyMap())
        val seeds = runCatching {
            sdkLayoutMetadata().childTagsFor(null).associate { it.tag to it.isViewGroup }
        }.getOrDefault(emptyMap()).toMutableMap()
            .apply { put("View", false); put("ViewGroup", true) }
        if (seeds.isEmpty()) return empty
        return runCatching {
            dev.ide.android.support.metadata.SourceCustomViewResolver.resolve(
                seeds,
                { id, key -> indexService.exact<dev.ide.index.SubtypeValue>(id, key) },
            )
        }.getOrDefault(empty)
    }

    /**
     * The host the XML lint provider ([dev.ide.lang.xml.lint.XmlDiagnosticProvider]) calls for the data that
     * lives in ide-core, not lang-xml: the SDK widget catalog, the Android resource index/repository, and the
     * `res/` filesystem. Resolves the module per file via [moduleForEditableFile] (XML files live under `res/`,
     * outside the source roots). The detection rules + fix construction live in lang-xml; this only supplies
     * resources, keeping lang-xml a generic XML backend.
     */
    private inner class IdeXmlResourceHost : dev.ide.lang.xml.lint.XmlResourceHost {
        override fun isViewLike(tag: String): Boolean = this@IdeServices.isViewLike(tag)

        override fun scanResourceReferences(text: String): List<dev.ide.lang.xml.lint.XmlResourceRef> =
            ResourceReferences.scan(text).filter {
                it.isLocal && !it.create && !it.themeAttr && it.type != null && it.name !in setOf(
                    "null", "empty", "undefined"
                )
            }.map {
                dev.ide.lang.xml.lint.XmlResourceRef(
                    it.type!!.rClass, it.name, it.range.first, it.range.last + 1
                )
            }

        // The incremental resource index (project + dependency/AAR res) is primary; the BUFFER-AWARE resource
        // repository is a fallback so a resource added/edited in an OPEN res buffer (not yet saved/indexed) is
        // seen live — otherwise `@string/justAdded` in a layout would be flagged unresolved until the next save.
        // The fallback only ADDS resolutions (never flags more), so it can't introduce a false positive.
        // The repository is also what sees a NON-XML file resource: the index reads only `res/**.xml`, so a
        // `drawable/ic_launcher.png` or a WebP mipmap is in the repository alone. Its module therefore has to be
        // found for every file the check runs in, the manifest included (outside `res/`): looking it up as a
        // resource file only left `android:icon="@drawable/ic_launcher"` flagged although the PNG was there.
        override fun typeHasAny(file: VirtualFile, rClass: String): Boolean {
            val type = ResourceType.byRClass(rClass) ?: return false
            if (indexTypeHasAny(type)) return true
            val module = moduleForXmlFile(file) ?: return false
            return resourceRepo(module)?.types()?.contains(type) == true
        }

        override fun hasResource(file: VirtualFile, rClass: String, name: String): Boolean {
            val type = ResourceType.byRClass(rClass) ?: return true // unknown type → don't flag
            if (indexHasResource(type, name)) return true
            val module = moduleForXmlFile(file) ?: return false
            return resourceRepo(module)?.has(type, name) == true
        }

        /** The Android module of a resource XML or a manifest. */
        private fun moduleForXmlFile(file: VirtualFile): Module? = Paths.get(file.path).let { p ->
            moduleForResourceFile(p) ?: moduleForManifestFile(p)?.takeIf { it.facets.get(AndroidFacet.KEY) != null }
        }

        override fun isValueType(rClass: String): Boolean = resources.isValueType(rClass)

        // The fix runs in the file the unresolved reference sits in (a layout, say), so the module comes from
        // that file; the write itself is the same call a plugin makes. RENAME because the fix must always
        // produce something to point `@string/…` at, even where the user has typed a name that is taken.
        override fun appendValueResource(
            file: VirtualFile, rClass: String, name: String, value: String
        ): String {
            val module = moduleForEditableFile(Paths.get(file.path)) ?: return name
            val write = resources.putValueResource(module, rClass, name, value, ResourceConflict.RENAME)
            return (write as? ResourceWrite.Written)?.name ?: name
        }

        override fun isFileType(rClass: String): Boolean = resources.isFileType(rClass)

        override fun createResourceFile(file: VirtualFile, rClass: String, name: String): String? {
            val module = moduleForEditableFile(Paths.get(file.path)) ?: return null
            // FAIL, then reuse what is already there: the fix's contract is "open a file for this resource",
            // and an existing one is that file. A rename would leave the reference unresolved.
            return when (val write = resources.createResourceFile(module, rClass, name)) {
                is ResourceWrite.Written -> write.file.toString()
                is ResourceWrite.AlreadyExists -> write.file?.toString()
                else -> null
            }
        }
    }

    /** The diagnostics last published for [file] (every language's), for a fix that looks across the file. */
    internal fun publishedDiagnostics(file: VirtualFile): List<dev.ide.analysis.Diagnostic> =
        runCatching { analysisEngine.diagnostics(file) }.getOrDefault(emptyList())

    /**
     * The libraries [file]'s code uses (imports, class names, layout tags) that its module does not have, read off
     * the file's published diagnostics, with the module. Null for a file outside every module.
     */
    internal fun missingLibrariesIn(file: Path, text: String): Pair<Module, List<dev.ide.core.services.MissingLibraries.Need>>? {
        val module = moduleForEditableFile(file) ?: return null
        val diagnostics = publishedDiagnostics(store.vfs.fileFor(file))
        if (diagnostics.isEmpty()) return module to emptyList()
        return module to dev.ide.core.analysis.MissingLibraryScan.needs(
            dependencies.missingLibraries, diagnostics, text, module, indexService,
        )
    }

    /** [module]'s `AndroidManifest.xml` as the facet names it, or null for a non-Android module. */
    internal fun manifestFileOf(module: Module): VirtualFile? {
        val facet = module.facets.get(AndroidFacet.KEY) ?: return null
        val path = moduleRoot(module)?.resolve(facet.manifest) ?: return null
        return store.vfs.fileFor(path)
    }

    /** True when [target]'s module library classpath includes AppCompat, so its `app:` compat attrs resolve. */
    internal fun moduleUsesAppCompat(target: AnalysisTarget): Boolean =
        runCatching {
            ModuleCompilationContext.create(
                store.workspace,
                target.module,
                activeConfigs(target.module)
            ).classpath.entries.any {
                it.root.path.contains("appcompat", ignoreCase = true)
            }
        }.getOrDefault(false)

    /** A tag that should carry layout params: a known framework widget (from the SDK metadata) or a custom view. */
    private fun isViewLike(tag: String): Boolean =
        sdkLayoutMetadata().isWidgetTag(tag) || tag.contains('.')

    /**
     * Go-to-definition for the Android resource the caret sits on — an `@type/name` reference in res XML, or
     * an `R.type.name` access in Java — resolved against the module's merged resources to its declaration
     * (file + offset). Local references only; framework (`@android:`) / other-namespace refs return null.
     */
    /** Go-to-definition for the `@type/name` (res XML) or `R.type.name` (Java) resource reference under
     *  [offset] in [file]'s live buffer, resolved through the resource index. */
    fun definitionAt(file: Path, text: String, offset: Int): Pair<Path, Int>? =
        resources.definitionAt(file, text, offset)

    // --- resource preview ------------------------------------------------------------------------------

    /** A render-ready model of the drawable XML in [file] ([text] = live buffer), colors/dimens/drawables
     *  resolved against the module's merged resources. Null for a non-Android module or a non-drawable file. */
    fun drawablePreview(file: Path, text: String): DrawablePreview? =
        resources.drawablePreview(file, text)

    /** The `<color>` entries of a `res/values` XML [file] ([text] = live buffer), resolved to ARGB for swatches. */
    fun colorResources(file: Path, text: String): List<ColorEntry> =
        resources.colorResources(file, text)

    /** Raw bytes of a resource file (for bitmap preview); null if unreadable. */
    fun resourceBytes(file: Path): ByteArray? = resources.resourceBytes(file)

    /**
     * Build the owned render tree + system chrome for a layout XML [file] (live buffer [text]) at the given
     * device viewport, for the Preview view. Null if [file] isn't an Android `res/layout` file. Custom views
     * currently render as placeholders (the live bridge is the next phase); built-ins + chrome are rendered.
     */
    /** How long the last [layoutPreview]'s resource-repository lookup took, for the real-view timing log. */
    @Volatile
    private var previewRepoNanos = 0L

    fun layoutPreview(
        file: Path, text: String, request: dev.ide.preview.PreviewRequest
    ): LayoutPreviewResult? {
        if (!file.toString().replace('\\', '/').contains("/res/layout")) return null
        val module = moduleForResourceFile(file) ?: return null
        if (module.facets.get(AndroidFacet.KEY) == null) return null
        val tRepo = System.nanoTime()
        val realView = request.realViews && realViewRuntime != null
        // The real-view render doesn't read the repository (it renders the aapt2-linked table), and an open
        // layout's every keystroke changes the repository's fingerprint, so waiting for a rebuild here put a
        // whole-repository parse in front of each render. Real view takes the last one built instead.
        val cached = (if (realView) repoCache[module.id.value] else null)
            ?: resourceRepository(module) ?: return null
        val repo = cached.repo
        val (themeName, title) = manifestThemeAndLabel(module, repo)
        previewRepoNanos = System.nanoTime() - tRepo
        // Real-view ("layoutlib-on-device") path, when requested and a runtime is wired. On success it returns
        // the rendered PNG; on any failure it returns owned rendering annotated with the reason (never blank).
        if (realView) {
            // realViewPreview publishes its pipeline stage to _realViewProgress (the status chip); clear it
            // here so every exit path (success or owned fallback) leaves the chip idle.
            // One at a time: the link works in the module's own folders, and a render the user is waiting for
            // that arrives during the warm-up ([prewarmLayoutPreview]) waits for it and then finds its work done.
            return try {
                synchronized(realViewLock) {
                    realViewPreview(
                        module,
                        repo,
                        cached.fingerprint,
                        themeName,
                        title,
                        file,
                        text,
                        request
                    )
                }
            } finally {
                _realViewProgress.value = null
            }
        }
        return ownedPreview(
            repo,
            themeName,
            title,
            text,
            request,
            extraProblem = null
        )
    }

    /** Build the owned render tree + chrome (the cross-platform path), optionally appending [extraProblem]. */
    private fun ownedPreview(
        repo: ResourceRepository,
        themeName: String?,
        title: String,
        text: String,
        request: dev.ide.preview.PreviewRequest,
        extraProblem: String?,
    ): LayoutPreviewResult? {
        // This rendering draws the IDE's own widgets and runs no project code, so a project view cannot be
        // drawn here. (It once could: the classes were dexed and loaded, which Play's dynamic-code policy
        // rules out.) Say so in the pane, per view, and point at the rendering that does run them.
        val refs = projectCustomViewRefs(text)
        val built = if (refs.javaTags.isEmpty()) null else failingCustomViewFactory(
            "This rendering cannot run a project's own views. Switch to \"Real views\" (build the project " +
                "once) to render custom views."
        )
        val customViews: dev.ide.preview.impl.CustomViewFactory? = if (refs.kotlinOnlyTags.isEmpty()) built else
            object : dev.ide.preview.impl.CustomViewFactory {
                override fun create(
                    fqName: String, attrs: dev.ide.preview.AttrReader, ctx: dev.ide.preview.RenderContext,
                ): dev.ide.preview.RenderNode? {
                    if (fqName in refs.kotlinOnlyTags) throw dev.ide.preview.impl.CustomViewPreviewException(
                        "$fqName is a Kotlin custom view — this rendering compiles only Java. Switch to " +
                            "\"Real views\" (build the project once) to render Kotlin custom views."
                    )
                    return (built ?: dev.ide.preview.impl.CustomViewFactory.NONE).create(fqName, attrs, ctx)
                }
            }
        val base = runCatching {
            dev.ide.preview.impl.LayoutPreviewService(
                customViewFactory = customViews ?: dev.ide.preview.impl.CustomViewFactory.NONE
            ).preview(
                xml = text, repo = repo, themeName = themeName, title = title,
                density = request.density, scaledDensity = request.density,
                showChrome = request.showChrome, night = request.night,
                layoutProvider = { name ->
                    repo.definitions(ResourceType.LAYOUT, name)
                        .firstOrNull()?.source?.let { runCatching { it.readText() }.getOrNull() }
                },
            )
        }.getOrNull() ?: return null
        if (extraProblem == null) return base
        return LayoutPreviewResult(
            base.root, base.resources, base.density, base.scaledDensity, base.imageFile,
            base.problems + dev.ide.preview.PreviewProblem("real-view", extraProblem),
        )
    }

    @Volatile private var previewAapt2Daemon: dev.ide.android.support.tools.Aapt2Daemon? = null

    private val realViewLock = Any()

    /** Relinks the build's compiled resources with the live editor buffer for the real-view preview, so the
     *  edited (or newly added) layout renders. Null when no Android tooling is wired (desktop). */
    private val previewResourceLinker: PreviewResourceLinker? by lazy {
        val t = androidTools ?: return@lazy null
        val sdk = AndroidSdk.forDevice(t.androidJar, t.nativeLibDir)
            .takeIf { it.hasNativeTools() } ?: return@lazy null
        val cache = (sharedCachesRoot ?: store.rootPath).resolve("caches").resolve("preview-res")
        PreviewResourceLinker(
            // A long-lived aapt2: the preview relinks one layout per edit, and two process launches were most of that.
            Aapt2Subprocess(sdk.aapt2, dev.ide.android.support.tools.Aapt2Daemon(sdk.aapt2).also { previewAapt2Daemon = it }), t.androidJar, cache,
            // The cache is every project's: two with an `app` module must not link into one folder.
            projectId = Integer.toHexString(store.rootPath.toAbsolutePath().normalize().toString().hashCode()),
        )
    }

    /**
     * The shareable report for a diagnostic the user says is wrong: the diagnostic, the flagged file, and what
     * the editor resolved it against (the module, its platform, its classpath and which entries declare the
     * classes the file imports). See [FalseErrorReport].
     */
    fun falseErrorReport(file: Path, text: String, startOffset: Int, endOffset: Int, message: String, severity: String): String {
        val module = moduleForFile(file) ?: moduleForEditableFile(file)
        val language = languageFor(file)
        val context = module?.let { m -> runCatching { compilationContext(m, language) }.getOrNull() }
        val target = file.toAbsolutePath().normalize()
        val sourceSet = module?.sourceSets?.firstOrNull { set ->
            set.contentRoots.any { target.startsWith(Paths.get(it.dir.path).toAbsolutePath().normalize()) }
        }
        val sdk = module?.let { runCatching { dev.ide.model.SdkResolution.sdkFor(store.workspace, it) }.getOrNull() }
        val facts = ArrayList<Pair<String, String>>()
        module?.facets?.get(AndroidFacet.KEY)?.let { f ->
            facts += "compileSdk" to f.compileSdk.toString()
            facts += "minSdk" to f.minSdk.toString()
            facts += "targetSdk" to f.targetSdk.toString()
            facts += "Active variant" to runCatching { activeVariant(module) }.getOrDefault("unknown")
        }
        fun entries(list: List<dev.ide.model.ClasspathEntry>) =
            list.map { FalseErrorReport.Entry(Paths.get(it.root.path), it.kind.toString()) }
        val index = _indexStatus.value
        return FalseErrorReport.render(
            FalseErrorReport.Input(
                appVersion = env.hostVersion,
                host = FalseErrorReports.hostDescription(),
                severity = severity,
                message = message,
                file = file,
                text = text,
                startOffset = startOffset,
                endOffset = endOffset,
                language = language.id,
                projectRoot = runCatching { workspaceRoot }.getOrNull(),
                moduleName = module?.name,
                moduleType = module?.type?.id,
                languageLevel = module?.languageLevel?.toString(),
                sourceSet = sourceSet?.let { "${it.name} (${it.scope})" },
                platformSdk = sdk?.let { "${it.name} (${it.kind})" },
                moduleFacts = facts,
                indexState = if (index.building) "building (${index.phase.ifEmpty { index.message }})" else "ready",
                boot = context?.let { entries(it.bootClasspath.entries) }.orEmpty(),
                classpath = context?.let { entries(it.classpath.entries) }.orEmpty(),
                dependencies = module?.dependencies.orEmpty().map { d ->
                    val name = when (d) {
                        is LibraryDependency -> d.library.name
                        is ModuleDependency -> "module ${d.target.value}"
                        is dev.ide.model.SdkDependency -> "sdk ${d.sdk}"
                        is dev.ide.model.PlatformDependency -> "bom ${d.bom}"
                        else -> d.toString()
                    }
                    FalseErrorReport.Dependency(d.scope.toString(), name, d.exported)
                },
                recentLog = dev.ide.platform.log.Log.recent().takeLast(FalseErrorReports.LOG_LINES).map { r ->
                    "[${r.level}] ${r.tag}: ${r.message}" + (r.throwable?.let { " (${it.javaClass.simpleName}: ${it.message})" } ?: "")
                },
            ),
        )
    }

    /** The runtime library jars last resolved for a module's real-view render; see [previewRuntimeLibs]. */
    private class CachedRuntimeLibs(val key: String, val dexJars: List<Path>)

    private val runtimeLibsCache = ConcurrentHashMap<String, CachedRuntimeLibs>()

    /**
     * [AndroidLibraries.resolve]'s runtime jars for the real-view render, resolved once per model state instead
     * of on every render: it classifies every library and checks each exploded AAR (about 12ms for a Material
     * project, a quarter of a render that changed nothing), for an answer no keystroke in a layout changes. Dropped
     * with the other preview caches on any model or variant change ([invalidateAnalyzers]), and not reused once
     * a jar has gone from disk (a clean removes the exploded AARs).
     */
    private fun previewRuntimeLibs(module: Module, explodeRoot: Path, configurations: Set<String>?): List<Path>? {
        val key = "$explodeRoot|$configurations"
        runtimeLibsCache[module.id.value]?.let { c ->
            if (c.key == key && c.dexJars.all { Files.exists(it) }) return c.dexJars
        }
        val resolved = runCatching { AndroidLibraries.resolve(module, explodeRoot, configurations) }.getOrNull() ?: return null
        runtimeLibsCache[module.id.value] = CachedRuntimeLibs(key, resolved.dexJars)
        return resolved.dexJars
    }

    /** Whether the last real-view render inflated the layout from its text without a relink (diagnostics, tests). */
    @Volatile var lastRealViewUsedRawLayout: Boolean = false
        private set

    /** The Preview page's "Skip aapt2 for layout-only edits" toggle (default on). */
    private fun rawLayoutInflationEnabled(): Boolean =
        projectPref("settings.${dev.ide.core.settings.BuiltInSettingsPages.PREVIEW}.${dev.ide.core.settings.BuiltInSettingsPages.LAYOUT_RAW_INFLATION}")
            ?.toBooleanStrictOrNull() ?: true

    /** The logical dp of a pixel size at [density]: the preview frame is authored in dp and sent as pixels. */
    private fun dpOf(px: Int, density: Float): Int =
        if (density > 0f) (px / density).roundToInt() else px

    /**
     * Render [file] with the on-device real-view runtime (the real framework + the project's real libraries).
     * The build's aapt2-linked resources are relinked with the live editor buffer ([previewResourceLinker]) so
     * the edited (or newly added) layout renders, falling back to the build's own `resources.ap_` if the relink
     * fails; the build's `R.jar` is reused on the class loader. On success returns a [LayoutPreviewResult]
     * carrying the rendered PNG; otherwise returns owned rendering annotated with the reason. Never returns null
     * (the caller only enters here with a non-null runtime).
     */
    private fun realViewPreview(
        module: Module,
        repo: ResourceRepository,
        fingerprint: String,
        themeName: String?,
        title: String,
        file: Path,
        text: String,
        request: dev.ide.preview.PreviewRequest,
        /** False on the retry after a raw-layout render asked for the linked path ([RealViewRuntime.RAW_FALLBACK]). */
        allowRaw: Boolean = true,
    ): LayoutPreviewResult? {
        // [repo] may be the last repository built rather than one matching this edit (see [layoutPreview]): the
        // real-view render reads resources from the linked table, not from it. Owned rendering draws from the
        // repository, so a fallback to it takes a current one.
        fun owned(problem: String?): LayoutPreviewResult? {
            val fresh = resourceRepository(module)
            return ownedPreview(fresh?.repo ?: repo, themeName, title, text, request, problem)
        }
        val runtime = realViewRuntime ?: return owned(null)
        val facet = module.facets.get(AndroidFacet.KEY) ?: return owned(null)
        val t0 = System.nanoTime()

        // Resolve against the user's ACTIVE variant (the persisted per-module choice the editor and build
        // target), not the default — the exploded AARs, resource link caches and dex caches
        // are all variant-scoped, so the default here made a variant switch invisible to the preview.
        val selectedVariant = AndroidVariants.select(module, activeVariant(module))
            ?: AndroidVariants.defaultVariant(module)
        val variant = selectedVariant?.name ?: "debug"
        val tVariant = System.nanoTime()
        val resDirs = AndroidResources.resourceDirs(module, store.workspace)
        val tResDirs = System.nanoTime()

        // The runtime library set + the AAR package names, resolved once. Must be the RUNTIME set (what the APK
        // packages), NOT the compile classpath: a Material widget's `implementation` transitives (e.g.
        // androidx.emoji2, pulled in by AppCompatTextView's EmojiCompat) are on the runtime path but absent from
        // compile, so a compile-only classpath inflates with NoClassDefFoundError. `AndroidLibraries.resolve`
        // gives exactly the runtime/packaged set the build's dexBuilder uses; module outputs cover multi-module
        // + user custom views. The VM interprets these jars directly (no dexing).
        val explodeRoot =
            AndroidBuildSystem.explodedAarPath(module, variant)
        val resolvedDexJars = previewRuntimeLibs(module, explodeRoot, selectedVariant?.configurations)
        val tResolved = System.nanoTime()
        // Relink the live buffer over the project's resources so the preview reflects the edited (or newly
        // added) layout. The linker self-builds its base from the live res tree, so a prior successful build
        // is NOT required and edits to other resources show. It also generates a preview `R.jar` with ids matching
        // the relinked arsc (every library's `R` resolves to the app's in the renderer), so the preview no longer
        // depends on a prior build's (id-mismatched, possibly absent) R.jar.
        // A runtime that reads the resource folders itself (layoutlib, on a host with no Android framework)
        // needs no linked table and no R.jar: nothing is linked for it.
        val sourceResources = runtime.readsSourceResources
        val compileLibraryResDirs = runCatching { AndroidResources.libraryResourceDirs(module, store.workspace) }.getOrDefault(emptyList())
        // A runtime that reads the folders itself also makes each library's `R` from them, and what runs is the
        // RUNTIME set of libraries: one that is only there at run time (Compose's `customview-poolingcontainer`)
        // has an `R` its classes ask for all the same, so its resources are read too.
        // Such a library may have been unpacked for its classes alone (nothing compiled against its
        // resources): the rest of it is then unpacked here, from the archive beside it.
        val libraryResDirs = if (!sourceResources) compileLibraryResDirs else (compileLibraryResDirs + resolvedDexJars.orEmpty()
            .filter { it.fileName?.toString() == "classes.jar" }
            .mapNotNull { jar ->
                val unpacked = jar.parent ?: return@mapNotNull null
                val res = unpacked.resolve("res")
                if (Files.isDirectory(res)) return@mapNotNull res
                val archive = unpacked.resolveSibling(unpacked.fileName.toString().removeSuffix("-exploded") + ".aar")
                if (!Files.isRegularFile(archive)) return@mapNotNull null
                runCatching {
                    // Shared across projects: the unpacked folder is named after the AAR's own path, which for a
                    // downloaded library is the shared download cache, so every project gets the same folder for
                    // the same AAR. The unpack is atomic, so the IDE and the preview process can race on it.
                    dev.ide.android.support.tools.AarExtractor.explode(
                        archive,
                        (sharedCachesRoot?.resolve("caches") ?: store.rootPath.resolve(".platform").resolve("caches")).resolve("preview-aar")
                            .resolve(dev.ide.android.support.tools.AarExtractor.explodeDirName(archive)),
                    ).resDir
                }.getOrNull()
            }).distinct()
        // A layout-only edit needs no relink when the runtime can inflate the layout's text itself: the last linked
        // table still holds every other resource. reuseTable says null whenever aapt2 is needed after all.
        val rawTable = if (sourceResources || !allowRaw || !runtime.inflatesRawLayouts || !rawLayoutInflationEnabled()) null
        else previewResourceLinker?.reuseTable(
            module, variant, resDirs, file, text, facet.namespace, facet.minSdk, facet.targetSdk,
            progress = { _realViewProgress.value = PreviewProgress(it) },
            libraryResDirs = libraryResDirs,
        )
        val linked = if (sourceResources) null else rawTable?.result ?: previewResourceLinker?.link(
            module,
            variant,
            resDirs,
            file,
            text,
            facet.namespace,
            facet.minSdk,
            facet.targetSdk,
            progress = { _realViewProgress.value = PreviewProgress(it) },
            libraryResDirs = libraryResDirs,
        )
        val tLinked = System.nanoTime()
        // Broken project resources: report them. Rendering the build's last resources.ap_ (or owned rendering)
        // here would show the layout wrong with no hint why.
        if (linked != null && linked.resourceErrors.isNotEmpty()) {
            return LayoutPreviewResult(
                RenderNode().apply { renderer = PlaceholderRenderer; tag = "real-view" },
                ProjectPreviewResources(repo, request.density, request.density, night = request.night, themeName = themeName),
                request.density,
                request.density,
                resourceErrors = linked.resourceErrors.map {
                    dev.ide.preview.ResourceError(it.file?.toString(), it.line, it.message)
                },
            )
        }
        // The resources.ap_ to render against: the live relink, else the build's own, else owned rendering.
        val resourcesAp = if (sourceResources) null else linked?.resourcesAp
            ?: AndroidBuildSystem.resourcesApPath(module, variant)
                .takeIf { Files.exists(it) }
            ?: return owned(
                "Real-view resources unavailable (${linked?.error ?: "build the project once"}) — showing owned rendering"
            )
        // The build's table holds the layout as it was last built, not the live buffer: say so with the frame.
        val staleResources = if (sourceResources || linked?.resourcesAp != null) null else {
            val why = linked?.error ?: "resource linking unavailable"
            Log.logger("ide.preview").warn("real-view: live relink failed ($why); rendering the last build's resources")
            dev.ide.preview.PreviewProblem("real-view", "Showing the last build, not your edits: $why")
        }
        // The R.jar: prefer the relink's (ids match the relinked arsc AND it covers every lib package); fall
        // back to the build's if the relink didn't produce one (e.g. it used the build's compiled-flats base).
        val rJar = if (sourceResources) null else linked?.rJar?.takeIf { Files.exists(it) }
            ?: AndroidBuildSystem.rJarPath(module, variant)
                .takeIf { Files.exists(it) }
        val runtimeLibs = resolvedDexJars ?: emptyList()
        // The real-view runtime always INTERPRETS the library + project view classes with the bytecode VM
        // instead of dexing them onto a DexClassLoader. Nothing downloaded or user-built is loaded into ART,
        // which sidesteps Google Play's Device-and-Network-Abuse "DDL" scorer — and a project-SOURCE custom view
        // (`<com.example.app.MyView/>`) resolves from its compiled `.class` bytes. It reads compiled `.class`
        // DIRECTORIES directly (this module + dependency modules); a nonexistent dir is filtered by the runtime,
        // so a not-yet-built module simply contributes no custom views.
        val projectClassDirs: List<Path> =
            (listOf(module) + modules().filter { it !== module }).flatMap {
                listOf(
                    AndroidBuildSystem.classesPath(it, variant),
                    AndroidBuildSystem.kotlinClassesPath(it, variant),
                )
            }.filter { Files.isDirectory(it) } +
                listOfNotNull(if (sourceResources) sourceViewClasses(text) else null)
        // EXTERNAL libraries (the maven/AAR runtime set) are dexed via the shared cache; the project's own code
        // arrives PRE-DEXED (above) and needs no re-dex. The readiness gate + the render must key the shared cache
        // the SAME way the build does — an external lib desugars against the external set alone. A single combined
        // universe re-keys the cache tag below API 26 (or with core-library desugaring), so the build's buckets are
        // missed and the gate never flips after a successful prepare build.
        fun androidDexJars(paths: List<Path>) = dedupeJarsForAndroidDex(
            paths.filter { Files.exists(it) && it.toString().endsWith(".jar") }.distinct()
        )

        val externalJars = androidDexJars(runtimeLibs)

        // The VM interprets the compiled project class DIRS (reads their bytes), the external library jars, and
        // the preview R.jar — no dexing, no DexClassLoader.
        val classpath = externalJars + projectClassDirs + listOfNotNull(rJar, linked?.toolsJar)
        Log.logger("ide.preview").info(
            "real-view (interpret) resolved=${resolvedDexJars != null} runtimeLibs=${runtimeLibs.size} " +
                "externalJars=${externalJars.size} projectDirs=${projectClassDirs.size} rJar=${rJar != null} " +
                "classpath=${classpath.size}"
        )
        // The runtime resolves the layout by NAME, so the resource table picks whichever variant matches the
        // render configuration. That configuration is the previewed device frame with the OPENED FILE's own
        // folder qualifiers folded on top, which is what makes `res/layout-land/main.xml` render as itself
        // rather than as the unqualified `res/layout/main.xml` sitting beside it.
        val config = ResourceQualifiers.forFile(
            file.toString(),
            frameWidthDp = dpOf(request.widthPx, request.density),
            frameHeightDp = dpOf(request.heightPx, request.density),
            night = request.night,
        )
        val req = RealViewRequest(
            layoutName = file.fileName.toString().substringBeforeLast('.'),
            layoutText = text,
            widthPx = request.widthPx,
            heightPx = request.heightPx,
            density = request.density,
            night = config.night,
            resourcesAp = resourcesAp,
            classpath = classpath,
            packageName = facet.namespace,
            themeName = themeName,
            minApi = facet.minSdk,
            interpretClasses = true,
            screenWidthDp = config.screenWidthDp,
            screenHeightDp = config.screenHeightDp,
            smallestWidthDp = config.smallestWidthDp,
            rtl = config.rtl,
            renderScale = request.renderScale,
            resourceDirs = if (sourceResources) libraryResDirs + resDirs else emptyList(),
            resourcePackages = if (sourceResources) listOf(facet.namespace) + libraryPackages(libraryResDirs) else emptyList(),
            layoutFile = if (sourceResources) liveLayoutFile(module, file, text) else null,
            builtResourceIds = if (sourceResources) AndroidBuildSystem.rJarPath(module, variant).resolveSibling("R.txt").takeIf { Files.isRegularFile(it) } else null,
            rawLayoutText = rawTable?.text,
            // Sent with every linked render, not only raw ones: the runtime reads them ahead of the first raw render.
            attrResourceDirs = if (sourceResources) emptyList() else resDirs.filter { it !in libraryResDirs },
            libraryAttrResourceDirs = if (sourceResources) emptyList() else libraryResDirs,
        ).apply {
            stageListener = { _realViewProgress.value = PreviewProgress(it) }
        }
        _realViewProgress.value = PreviewProgress("Rendering")
        val tRender = System.nanoTime()
        val result = runCatching { runtime.render(req) }.getOrElse { t ->
            RealViewResult(null, error = t.message ?: t.javaClass.simpleName)
        }
        val tRendered = System.nanoTime()
        lastRealViewUsedRawLayout = rawTable != null && result?.error == null
        if (rawTable != null && result?.error?.startsWith(RealViewRuntime.RAW_FALLBACK) == true) {
            Log.logger("ide.preview").info("real-view raw render declined (${result.error}); relinking")
            return realViewPreview(module, repo, fingerprint, themeName, title, file, text, request, allowRaw = false)
        }
        // The render is a live native Bitmap on device (no PNG round-trip) or PNG bytes as the portable form.
        val nativeImage = result?.nativeBitmap
        val png = result?.pngBytes
        val argb = result?.argb
        if (nativeImage == null && png == null && argb == null) {
            return owned(
                "Real-view render unavailable (${result?.error ?: "no result"}). Showing Legacy Rendering"
            )
        }
        val resources = ProjectPreviewResources(
            repo, request.density, request.density, night = config.night, themeName = themeName
        )
        val root = RenderNode()
            .apply { renderer = PlaceholderRenderer; tag = "real-view" }
        // Trace each captured view back to its `<Tag …>` in the live buffer (stamping sourceOffset) so the
        // Preview can open the editable attribute editor on tap. Best-effort — a failure leaves the tree
        // unstamped (read-only), never breaking the render.
        val viewTree = result.viewTree?.let { captured ->
            // A view whose id only the unsaved buffer declares was rendered with a spare id (the quick relink's
            // stand-in, see PreviewResourceLinker.withSpareIds): give it its own name back before matching by id.
            val vt = linked?.idAliases?.takeIf { it.isNotEmpty() }?.let { renameIds(captured, it) } ?: captured
            runCatching {
                LayoutSourceMapper.stamp(
                    vt,
                    parseLayoutXml(file, text)
                )
            }.getOrDefault(vt)
        }
        fun ms(a: Long, b: Long) = (b - a) / 1_000_000
        Log.logger("ide.preview").info(
            "real-view host '${req.layoutName}': repo=${previewRepoNanos / 1_000_000}ms resolve=${ms(t0, tResolved)}ms (variant=${ms(t0, tVariant)} resDirs=${ms(tVariant, tResDirs)} libs=${ms(tResDirs, tResolved)}) " +
                "link=${ms(tResolved, tLinked)}ms${if (rawTable != null) " (raw: no relink)" else ""} classpath=${ms(tLinked, tRender)}ms render=${ms(tRender, tRendered)}ms " +
                "stamp=${ms(tRendered, System.nanoTime())}ms" +
                (previewAapt2Daemon?.let { " aapt2-daemon=${it.served} served/${it.declined} declined" } ?: "")
        )
        return LayoutPreviewResult(
            root,
            resources,
            request.density,
            request.density,
            renderedImage = png,
            renderedNativeImage = nativeImage,
            renderedArgb = argb,
            renderedArgbWidth = if (argb != null) result.width else 0,
            renderedArgbHeight = if (argb != null) result.height else 0,
            viewTree = viewTree,
            // The views that rendered as a stand-in or failed mid-frame (the rest of the frame rendered).
            problems = listOfNotNull(staleResources) + result.problems.map { line ->
                dev.ide.preview.PreviewProblem(line.substringBefore('\t'), line.substringAfter('\t', line))
            },
        )
    }

    /**
     * The package of each library whose resources are in [libraryResDirs], read from the manifest beside its
     * `res/` (an exploded AAR keeps both in one folder). These are the packages library code reads `R` from.
     */
    private fun libraryPackages(libraryResDirs: List<Path>): List<String> = libraryResDirs.mapNotNull { res ->
        val manifest = res.resolveSibling("AndroidManifest.xml")
        if (!Files.isRegularFile(manifest)) return@mapNotNull null
        runCatching { Regex("package=\"([^\"]+)\"").find(manifest.readText())?.groupValues?.get(1) }.getOrNull()
    }.distinct()

    /**
     * The live buffer as a file, for a runtime that reads layouts from disk: beside nothing of the project's,
     * under the module's preview cache, and named as the layout is so errors name the file the user knows.
     */
    private fun liveLayoutFile(module: Module, file: Path, text: String): Path? = runCatching {
        val dir = workspaceRoot.resolve(".platform/preview/live-layout/${module.name}")
        Files.createDirectories(dir)
        dir.resolve(file.fileName.toString()).also { it.writeText(text) }
    }.getOrNull()

    /** [node] and its subtree with every id in [aliases] replaced by the name it stands for. */
    private fun renameIds(node: dev.ide.preview.PreviewViewNode, aliases: Map<String, String>): dev.ide.preview.PreviewViewNode =
        dev.ide.preview.PreviewViewNode(
            node.className, node.id?.let { aliases[it] ?: it }, node.left, node.top, node.right, node.bottom,
            node.properties, node.children.map { renameIds(it, aliases) }, node.sourceOffset,
        )

    /** Parse the live layout buffer into the tolerant XML DOM (with source offsets) for the attribute editor. */
    private fun parseLayoutXml(file: Path, text: String): XmlParsedFile =
        dev.ide.lang.xml.XmlIncrementalParser()
            .parseFull(
                EditorDocument(
                    store.vfs.fileFor(file),
                    docVersion.incrementAndGet(),
                    text
                )
            ) as XmlParsedFile

    // ---- Real-view layout attribute editor -----------------------------------------------------------------
    // The Preview's editable attribute panel. It edits the layout XML source (the same file the Code view
    // shows), driven by the SAME metadata + resource index the XML editor's completion uses, so only attributes
    // valid for the tapped view are offered and value completion is byte-for-byte the editor's.

    /**
     * The attribute-editor model for the layout element at [sourceOffset] in [file]'s live buffer [text] — its
     * currently-set attributes (from the source DOM) plus the allowed-but-unset attributes for the view (from
     * the SDK metadata, hierarchy-aware, incl. custom-view `app:` attrs). Null when [file] isn't an editable
     * layout element.
     */
    fun layoutElement(
        file: Path,
        text: String,
        sourceOffset: Int,
        id: String?
    ): LayoutElementInfo? {
        val module = moduleForResourceFile(file) ?: return null
        val contributor = androidXmlContributor(module) ?: return null
        val tag = resolveElement(parseLayoutXml(file, text), sourceOffset, id) ?: return null
        val parentTag = (tag.parent as? XmlNode)?.takeIf { it.kind == XmlNodeKinds.TAG }?.name
        val allowed = contributor.allowedAttributes(tag.name, parentTag)
        val bySpec = allowed.associateBy { it.name }
        val setAttrs = tag.attributes.mapNotNull { a ->
            val name = a.name ?: return@mapNotNull null
            if (name == "xmlns" || name.startsWith("xmlns:")) return@mapNotNull null
            val spec = bySpec[name]
            LayoutAttrInfo(
                name = name,
                value = a.valueNode?.text()?.toString() ?: "",
                boolean = spec?.boolean ?: false,
                enumValues = spec?.enumValues ?: emptyList(),
                flagValues = spec?.flags ?: emptyList(),
                resourceRClasses = spec?.resourceTypes?.map { it.rClass } ?: emptyList(),
            )
        }
        val present = setAttrs.mapTo(HashSet()) { it.name }
        val addable = allowed.filter { it.name !in present }.map {
            LayoutAttrInfo(
                it.name,
                null,
                it.boolean,
                it.enumValues,
                it.flags,
                it.resourceTypes.map { r -> r.rClass })
        }
        return LayoutElementInfo(tag.name ?: "", elementId(tag), tag.startOffset, setAttrs, addable)
    }

    /**
     * The attributes a layout element [tag] may carry inside [parentTag] (null for the root), for the module [file]
     * belongs to: the same hierarchy-aware SDK + library + project set the XML editor completes from. Null when
     * [file] is not an Android resource of a module with XML support.
     */
    internal fun layoutAttributeSpecs(
        file: Path,
        tag: String,
        parentTag: String?,
    ): List<dev.ide.android.support.metadata.AttributeSpec>? {
        val module = moduleForResourceFile(file) ?: return null
        val contributor = androidXmlContributor(module) ?: return null
        return contributor.allowedAttributes(tag, parentTag)
    }

    /** One resource for the layout services: its name, default-config value or file, and resolved color. */
    internal class LayoutResourceInfo(val name: String, val value: String?, val file: String?, val argb: Int?, val library: Boolean = false)

    /**
     * The module's resources of the R class [rClass] for [file]'s module, default configuration first, with
     * colors resolved against the app theme. Null when [file] is not in an Android module.
     */
    internal fun layoutResources(file: Path, rClass: String): List<LayoutResourceInfo>? {
        val module = moduleForResourceFile(file) ?: return null
        val type = ResourceType.byRClass(rClass) ?: return emptyList()
        // Ids and layout names come from layout files, the open buffer included; every other type is a value.
        val cached = if (type == ResourceType.ID || type == ResourceType.LAYOUT) resourceRepository(module) else resourceRepositoryForValues(module)
        val repo = cached?.repo ?: return null
        val theme = manifestThemeAndLabel(module, repo).first
        val values = dev.ide.preview.impl.ProjectPreviewResources(repo, 1f, themeName = theme)
        // The project's own res dirs (this module and the modules it depends on); anything else came from a library.
        val own = runCatching { AndroidResources.projectResourceDirs(module, store.workspace) }.getOrDefault(emptyList())
            .map { it.toAbsolutePath().normalize() }
        return repo.names(type).sorted().map { name ->
            val defs = repo.definitions(type, name)
            val def = defs.firstOrNull { it.qualifier.isEmpty() } ?: defs.first()
            val argb = if (type == ResourceType.COLOR) {
                (values.resolve("@color/$name", dev.ide.preview.ValueFormat.COLOR) as? dev.ide.preview.ResolvedValue.Color)?.argb
            } else null
            val library = defs.none { d -> d.source?.toAbsolutePath()?.normalize()?.let { src -> own.any { src.startsWith(it) } } == true }
            LayoutResourceInfo(name, def.value, def.source?.toString(), argb, library)
        }
    }

    /**
     * The module to compile so the preview of layout [file] ([text]) shows the project's own views as they are
     * now, with its active variant, or null when none is needed: every project view the layout names has a
     * compiled class no older than its source. The preview interprets compiled classes, so a view never built, or
     * edited since, would otherwise render as a stand-in or stale.
     */
    internal fun projectViewsToCompile(file: Path, text: String): Triple<String, String, Long>? {
        // Only the real-view runtime reads compiled classes; the approximate renderer compiles its own.
        val runtime = realViewRuntime ?: return null
        // A runtime that reads the project's sources has no build behind it: its views are compiled for the
        // preview alone (see sourceViewClasses).
        if (runtime.readsSourceResources) return null
        val module = moduleForResourceFile(file) ?: return null
        val refs = projectCustomViewRefs(text)
        val fqns = refs.javaTags + refs.kotlinOnlyTags
        if (fqns.isEmpty()) return null
        val variant = activeVariant(module)
        val closure = listOf(module) + modules().filter { it !== module }
        for (fqn in fqns) {
            val rel = fqn.replace('.', '/')
            for (m in closure) {
                val source = sourceRoots(m).asSequence().flatMap { r -> sequenceOf(r.resolve("$rel.java"), r.resolve("$rel.kt")) }
                    .firstOrNull { Files.isRegularFile(it) } ?: continue
                val compiled = listOf(AndroidBuildSystem.classesPath(m, variant), AndroidBuildSystem.kotlinClassesPath(m, variant))
                    .map { it.resolve("$rel.class") }.firstOrNull { Files.isRegularFile(it) }
                val sourceTime = Files.getLastModifiedTime(source).toMillis()
                val stale = compiled == null || sourceTime > Files.getLastModifiedTime(compiled).toMillis()
                // Compiling the layout's module compiles the modules it depends on first. The source time keys
                // the attempt, so a compile that fails is not retried until the source changes again.
                if (stale) return Triple(module.name, variant, sourceTime)
                break
            }
        }
        return null
    }

    /** A view class for the layout palette: tag, holds children, and 0 = framework, 1 = library, 2 = project. */
    internal class LayoutViewClassInfo(val tag: String, val isViewGroup: Boolean, val origin: Int, val doc: String?)

    /** The view classes a layout in [file]'s module can use: framework widgets, library views, project views. */
    internal fun layoutViewClasses(file: Path): List<LayoutViewClassInfo>? {
        val module = moduleForResourceFile(file) ?: return null
        val contributor = androidXmlContributor(module) ?: return null
        val project = runCatching { currentSourceCustomViewScan().widgets }.getOrDefault(emptyList()).mapTo(HashSet()) { it.tag }
        val out = ArrayList<LayoutViewClassInfo>()
        val seen = HashSet<String>()
        for (w in contributor.frameworkWidgets()) if (seen.add(w.tag)) out += LayoutViewClassInfo(w.tag, w.isViewGroup, 0, w.doc)
        for (w in contributor.customViewTags()) if (seen.add(w.tag)) {
            out += LayoutViewClassInfo(w.tag, w.isViewGroup, if (w.tag in project) 2 else 1, w.doc)
        }
        return out
    }

    /** The app theme's color attributes that resolve to a color, as (attr name, argb). */
    internal fun layoutThemeColors(file: Path): List<Pair<String, Int>>? {
        val module = moduleForResourceFile(file) ?: return null
        val repo = resourceRepositoryForValues(module)?.repo ?: return null
        val theme = manifestThemeAndLabel(module, repo).first ?: return emptyList()
        val values = dev.ide.preview.impl.ProjectPreviewResources(repo, 1f, themeName = theme)
        return THEME_COLOR_ATTRS.mapNotNull { a ->
            (values.resolve("?attr/$a", dev.ide.preview.ValueFormat.COLOR) as? dev.ide.preview.ResolvedValue.Color)
                ?.let { a to it.argb }
        }
    }

    /**
     * Value completion for [attrName] on the layout element at [sourceOffset], as if [fieldText] (caret at
     * [caret]) were typed into the attribute's value — the exact candidates the XML editor offers, since it runs
     * the same [XmlContextScanner] + [AndroidXmlContributor] over a synthetic buffer that carries the in-progress
     * value. Returned replacement range is field-relative (so the caller can splice into its text field).
     */
    fun completeLayoutAttributeValue(
        file: Path,
        text: String,
        sourceOffset: Int,
        id: String?,
        attrName: String,
        fieldText: String,
        caret: Int
    ): CompletionResult {
        val empty = CompletionResult(emptyList(), false, TextRange(0, 0))
        val module = moduleForResourceFile(file) ?: return empty
        val analyzer = analyzerFor(module, languageFor(file)) as? XmlSourceAnalyzer ?: return empty
        val tag = resolveElement(parseLayoutXml(file, text), sourceOffset, id) ?: return empty
        val (synthText, valueStart) = spliceAttributeValue(text, tag, attrName, fieldText)
            ?: return empty
        val synthCaret = valueStart + caret.coerceIn(0, fieldText.length)
        val parsed = parseLayoutXml(file, synthText)
        val pos = XmlContextScanner.scan(synthText, synthCaret, parsed, file.toString())
        val items = analyzer.contributors
            .flatMap { runCatching { it.contribute(pos) }.getOrDefault(emptyList()) }
            .filter {
                XmlCompletion.nameMatches(it.label, pos.prefix) || XmlCompletion.nameMatches(
                    it.insertText,
                    pos.prefix
                )
            }
            .sortedWith(compareBy({ it.sortPriority }, { it.label.lowercase() }))
        val relStart = (pos.replacementRange.start - valueStart).coerceIn(0, fieldText.length)
        val relEnd = (pos.replacementRange.end - valueStart).coerceIn(relStart, fieldText.length)
        return CompletionResult(items, false, TextRange(relStart, relEnd))
    }

    /** Text edits that set [attrName]="[value]" on the element at [sourceOffset] (replacing the value if it is
     *  already present, else inserting the attribute + auto-declaring its `xmlns` when needed). */
    fun setLayoutAttributeEdits(
        file: Path,
        text: String,
        sourceOffset: Int,
        id: String?,
        attrName: String,
        value: String
    ): List<TextEdit> {
        val parsed = parseLayoutXml(file, text)
        val tag = resolveElement(parsed, sourceOffset, id) ?: return emptyList()
        val escaped = escapeXmlAttrValue(value)
        val existing = tag.attributes.firstOrNull { it.name == attrName }
        if (existing != null) {
            val vn = existing.valueNode
            // No-op guard: setting an attribute to the value it already has produces NO edit, so a redundant
            // commit (e.g. a control re-emitting its current value) can't churn the buffer or wedge the editor.
            if (vn != null && vn.text().toString() == value) return emptyList()
            return if (vn != null) listOf(
                TextEdit(
                    TextRange(vn.startOffset, vn.endOffset),
                    escaped
                )
            )
            else listOf(
                TextEdit(
                    TextRange(existing.startOffset, existing.endOffset),
                    "$attrName=\"$escaped\""
                )
            )
        }
        val edits = ArrayList<TextEdit>()
        val at = attributeInsertOffset(tag)
        // Land the new attribute the way the element already writes them: on its own line, at its siblings'
        // indent, when the element is written one-attribute-per-line (the Android convention). Appending it
        // to the last attribute's line would grow one unreadable line as the panel is used.
        val separator = XmlAttributeInsert.separatorForAppend(text, tag)
        edits.add(TextEdit(TextRange(at, at), "$separator$attrName=\"$escaped\""))
        namespaceDeclarationEdit(attrName, parsed)?.let { edits.add(it) }
        return edits
    }

    /** Text edits that remove [attrName] from the element at [sourceOffset] (with one leading whitespace). */
    fun removeLayoutAttributeEdits(
        file: Path,
        text: String,
        sourceOffset: Int,
        id: String?,
        attrName: String
    ): List<TextEdit> {
        val tag = resolveElement(parseLayoutXml(file, text), sourceOffset, id) ?: return emptyList()
        val existing = tag.attributes.firstOrNull { it.name == attrName } ?: return emptyList()
        var start = existing.startOffset
        if (start > 0 && text[start - 1].isWhitespace()) start--
        return listOf(TextEdit(TextRange(start, existing.endOffset), ""))
    }

    /** The module's Android XML completion contributor (allowed attributes + value candidates), or null. */
    private fun androidXmlContributor(module: Module): AndroidXmlContributor? =
        (analyzerFor(module, LanguageId("xml")) as? XmlSourceAnalyzer)?.contributors
            ?.filterIsInstance<AndroidXmlContributor>()?.firstOrNull()

    /**
     * The non-framework `View` classes a layout in [file] may name (FQN → is-it-a-ViewGroup) for the
     * unknown-element diagnostic ([AndroidXmlTagChecker]) - the SAME library/AAR + project-source set the XML
     * completion contributor offers as tags, so analysis can never call a suggestible view missing.
     *
     * Null means "not known yet", which suppresses the diagnostic entirely: before the index is `ready` the
     * project's own source `View` subclasses are invisible (the subtype index is still building), and flagging
     * then would mark every custom view in the file red until indexing finished.
     */
    internal fun layoutViewCatalog(file: Path): Map<String, Boolean>? {
        if (!indexService.status.ready) return null
        val module = moduleForResourceFile(file) ?: return null
        // Memoized per (module, source-index generation): the diagnostic asks once PER ELEMENT, and a big
        // dependency set holds thousands of library views, so rebuilding the map per tag would dominate the pass.
        val gen = sourceIndexGeneration.get()
        layoutViewCatalogMemo.get()?.let { if (it.first == module.id.value && it.second == gen) return it.third }
        val contributor = androidXmlContributor(module) ?: return null
        val catalog = runCatching { contributor.customViewTags().associate { it.tag to it.isViewGroup } }
            .getOrNull() ?: return null
        layoutViewCatalogMemo.set(Triple(module.id.value, gen, catalog))
        return catalog
    }

    /** The single-entry [layoutViewCatalog] memo: (module id, source-index generation) → catalog. */
    private val layoutViewCatalogMemo =
        java.util.concurrent.atomic.AtomicReference<Triple<String, Long, Map<String, Boolean>>?>(null)

    /**
     * Does a class named [fqn] exist for [file]'s project (project source or classpath)? The last word before
     * the unknown-element diagnostic calls a layout tag missing: the View catalogs above only contain classes
     * whose `View` ancestry they could walk, so a class they missed (e.g. a project view extending an AAR
     * view) must still resolve. Answered from the class-name index, which covers project source AND binaries.
     */
    internal fun layoutClassExists(file: Path, fqn: String): Boolean {
        if (!indexService.status.ready) return true    // unknown → assume it exists (never flag while cold)
        if (moduleForResourceFile(file) == null) return true          // not a project resource → don't judge
        val simple = fqn.substringAfterLast('.')
        return runCatching {
            indexService.exactAll<ClassNameValue>(ClassNameIndex.ALL, simple)
                .any { it.fqn == fqn }
        }.getOrDefault(true)
    }

    /**
     * The element the editor is anchored to in the freshly-parsed [parsed] — located by [id] when the view has
     * one (robust: the raw [sourceOffset] from the captured tree can lag the live buffer after an edit that
     * shifts offsets, e.g. an auto-declared root `xmlns`), else the enclosing tag at [sourceOffset].
     */
    private fun resolveElement(parsed: XmlParsedFile, sourceOffset: Int, id: String?): XmlNode? {
        if (id != null) rootTagOf(parsed)?.let { findById(it, id) }?.let { return it }
        return enclosingTag(parsed, sourceOffset)
    }

    /** The element in the [tag] subtree whose `@+id/…`/`@id/…` entry name is [id], or null. */
    private fun findById(tag: XmlNode, id: String): XmlNode? {
        val here =
            tag.attributes.firstOrNull { it.name == "android:id" }?.valueNode?.text()?.toString()
                ?.substringAfterLast('/')
        if (here == id) return tag
        for (child in tag.childTags) findById(child, id)?.let { return it }
        return null
    }

    /** The nearest enclosing element (TAG) at [offset], or null. */
    private fun enclosingTag(parsed: XmlParsedFile, offset: Int): XmlNode? {
        var node: dev.ide.lang.dom.DomNode? = parsed.nodeAt(offset)
        while (node != null && !(node is XmlNode && node.kind == XmlNodeKinds.TAG)) node =
            node.parent
        return node as? XmlNode
    }

    /** The `@+id/…`/`@id/…` entry name declared on [tag], or null. */
    private fun elementId(tag: XmlNode): String? =
        tag.attributes.firstOrNull { it.name == "android:id" }?.valueNode?.text()?.toString()
            ?.substringAfterLast('/')?.ifEmpty { null }

    /** Where a new attribute is spliced into [tag]'s start tag — after the last attribute, else after the
     *  tag name (always before the closing `>`/`/>`). The whitespace written in front of it comes from
     *  [XmlAttributeInsert.separatorForAppend], so the editor and the XML quick-fixes agree on the style. */
    private fun attributeInsertOffset(tag: XmlNode): Int = XmlAttributeInsert.offsetAfterAttributes(tag)

    /** Splice [fieldText] into [attrName]'s value on [tag] in a synthetic copy of [text] (adding the attribute
     *  when absent), returning the new text + the offset where the value begins. Null when it can't be placed. */
    private fun spliceAttributeValue(
        text: String,
        tag: XmlNode,
        attrName: String,
        fieldText: String
    ): Pair<String, Int>? {
        val vn = tag.attributes.firstOrNull { it.name == attrName }?.valueNode
        if (vn != null) {
            return (text.substring(
                0,
                vn.startOffset
            ) + fieldText + text.substring(vn.endOffset)) to vn.startOffset
        }
        val at = attributeInsertOffset(tag)
        val prefix = " $attrName=\""
        return (text.substring(
            0,
            at
        ) + prefix + fieldText + "\"" + text.substring(at)) to (at + prefix.length)
    }

    /** The edit declaring [attrName]'s namespace on the root when it's a known prefix that isn't declared. */
    private fun namespaceDeclarationEdit(attrName: String, parsed: XmlParsedFile): TextEdit? {
        val prefix = attrName.substringBefore(':', "")
        val uri = AndroidXmlContributor.NAMESPACE_URIS[prefix] ?: return null
        val root = rootTagOf(parsed) ?: return null
        val declared = root.attributes.mapNotNull { it.name }.filter { it.startsWith("xmlns:") }
            .mapTo(HashSet()) { it.removePrefix("xmlns:") }
        if (prefix in declared) return null
        val at = XmlAttributeInsert.offsetAfterName(root)
        // A declaration goes before the root's other attributes, on its own line when they are written that way.
        val separator = XmlAttributeInsert.separatorForPrepend(parsed.text(), root)
        return TextEdit(TextRange(at, at), "${separator}xmlns:$prefix=\"$uri\"")
    }

    private fun rootTagOf(parsed: XmlParsedFile): XmlNode? {
        fun find(node: dev.ide.lang.dom.DomNode): XmlNode? {
            if (node is XmlNode && node.kind == XmlNodeKinds.TAG) return node
            for (child in node.children) find(child)?.let { return it }
            return null
        }
        return find(parsed)
    }

    private fun escapeXmlAttrValue(v: String): String =
        v.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;")

    /** Fully-qualified view tags in a layout (`<lower.pkg.Upper …>`) — candidate custom views. */
    private val customViewTagRegex = Regex("""<([a-z][\w.]*\.[A-Z]\w*)[\s/>]""")

    /** FQ custom-view tags in a layout, classified by the USER'S OWN source that backs each: [javaTags] have a
     *  `.java` (the owned Java-only preview can compile + render them), [kotlinOnlyTags] have only a `.kt` (owned
     *  can't — Real views renders them, from the build's dexed classes). A tag with neither is a library/framework
     *  view (`androidx.*`, Material) — in NEITHER set, so it never drags the whole project through a preview build. */
    private class ProjectCustomViewRefs(val javaTags: Set<String>, val kotlinOnlyTags: Set<String>)

    /** Classify the fully-qualified custom-view tags in [xml] against the project's source roots — see
     *  [ProjectCustomViewRefs]. One filesystem pass; used to decide whether the owned preview must run its (heavy)
     *  Java compile+dex at all, and which tags to answer with the Kotlin "use Real views" notice. */
    private fun projectCustomViewRefs(xml: String): ProjectCustomViewRefs {
        val fqns = customViewTagRegex.findAll(xml).map { it.groupValues[1] }.toSet()
        if (fqns.isEmpty()) return ProjectCustomViewRefs(emptySet(), emptySet())
        val roots = modules().flatMap { sourceRoots(it) }.filter { Files.isDirectory(it) }
        val java = HashSet<String>()
        val kotlinOnly = HashSet<String>()
        for (fqn in fqns) {
            val rel = fqn.replace('.', '/')
            when {
                roots.any { Files.exists(it.resolve("$rel.java")) } -> java.add(fqn)
                roots.any { Files.exists(it.resolve("$rel.kt")) } -> kotlinOnly.add(fqn)
            }
        }
        return ProjectCustomViewRefs(java, kotlinOnly)
    }

    // ---- Preview caches: layout preview re-renders on every keystroke, so the per-render work below
    // (parse all res XML into a ResourceRepository; preview-compile + instrument + dex the project's Java
    // closure for custom views) is memoized. Both depend on the project's resource/source FILES, never on
    // the layout buffer being typed, so a content fingerprint over those files is the cache key — typing in
    // a layout hits the cache; saving a res or .java file changes the fingerprint and rebuilds.

    /** [valuesFingerprint] is [fingerprint] without the open LAYOUT buffers (see [resourceRepositoryForValues]). */
    private class CachedRepo(
        val fingerprint: String, val repo: ResourceRepository, val valuesFingerprint: String = fingerprint,
    )

    private val repoCache = ConcurrentHashMap<String, CachedRepo>()

    /** Parses res XML per file and remembers each, so a rebuild for one edited buffer re-parses only that file. */
    private val resourceModel = dev.ide.android.support.resources.CachingResourceModel()

    /**
     * The on-disk half of a module's res fingerprint, reused while [resFilesEpoch] is unchanged and it is younger
     * than [RES_DISK_FINGERPRINT_TTL_MS]. Computing it walks and stats every `.xml` under every res dir, AAR
     * dependencies included, and the repository is asked for several times per completion and per diagnostics
     * pass; on device that walk is a FUSE stat storm. The IDE's own file operations bump the epoch (they arrive
     * as VFS events, which call [invalidateSyntheticClasses]); the TTL bounds how long a write from outside the
     * IDE can go unseen. Unsaved edits don't need a walk at all: they are in the buffer half of the fingerprint.
     */
    private class DiskFingerprint(val epoch: Long, val at: Long, val value: String)
    private val resDiskFingerprints = ConcurrentHashMap<String, DiskFingerprint>()
    private val resFilesEpoch = java.util.concurrent.atomic.AtomicLong()

    /** Content hash of each open res buffer, remembered per text instance (the overlay stores the same String). */
    private class BufferHash(val text: String, val hash: String)
    private val resBufferHashes = ConcurrentHashMap<Path, BufferHash>()

    /** Serializes resource-repository builds so concurrent first-callers (analysis + preview on project open)
     *  don't each launch a full parse of the same dependency `res/` set. */
    private val repoBuildLock = Any()

    /** Bumped whenever the SOURCE index changes (a per-file save reindex, or a full resync). Consumers that snapshot
     *  a source-index-derived value key their memo on this, so it refreshes when — and only when — source
     *  declarations changed, without disposing analyzers on every save. */
    private val sourceIndexGeneration = java.util.concurrent.atomic.AtomicLong(0)

    /** Bump [sourceIndexGeneration] so source-index snapshots ([currentSourceCustomViewScan]) refresh on next use. */
    private fun bumpSourceIndexGeneration() {
        sourceIndexGeneration.incrementAndGet()
    }

    /**
     * How many times the project's sources use the member a completion item labeled [label] names, after a `.`
     * (see [MemberUsageIndex]), for the app-global `platform.projectUsage` weigher. A Kotlin property and its
     * Java accessors count as one member (`text` also counts `getText`/`setText`, and the reverse), so a Java
     * project's `setText(...)` calls rank `text` in a Kotlin file. Memoized per [sourceIndexGeneration]:
     * completion asks for every candidate on every query.
     */
    fun memberUsageCount(label: String): Int {
        val name = label.takeWhile { it.isLetterOrDigit() || it == '_' }
        if (name.isEmpty()) return 0
        val gen = sourceIndexGeneration.get()
        val memo = memberUsageMemo
        val counts = if (memo.first == gen) memo.second else ConcurrentHashMap<String, Int>().also { memberUsageMemo = gen to it }
        return memberNameForms(name).sumOf { form ->
            counts.computeIfAbsent(form) { indexService.exact<Int>(MemberUsageIndex.id, it).sum() }
        }
    }

    @Volatile
    private var memberUsageMemo: Pair<Long, ConcurrentHashMap<String, Int>> = -1L to ConcurrentHashMap()

    /** [name] and the other spellings of the same member: a property's accessors, or an accessor's property. */
    private fun memberNameForms(name: String): List<String> {
        fun decap(rest: String) = rest.takeIf { it.isNotEmpty() && it[0].isUpperCase() }?.let { it[0].lowercaseChar() + it.substring(1) }
        val property = when {
            name.startsWith("get") -> decap(name.substring(3))
            name.startsWith("set") -> decap(name.substring(3))
            else -> null
        }
        return when {
            property != null -> listOf(name, property)
            name[0].isLowerCase() && !name.startsWith("is") -> {
                val cap = name[0].uppercaseChar() + name.substring(1)
                listOf(name, "get$cap", "set$cap")
            }
            else -> listOf(name)
        }
    }

    /** Memoized [sourceCustomViewScan], keyed by [sourceIndexGeneration] — so the XML analyzer's custom-view tag
     *  list reflects a just-saved project `View` subclass WITHOUT an analyzer rebuild, yet completion stays O(1)
     *  between source edits (the [SubtypeIndex] BFS runs only when a source save/resync bumped the generation). */
    private val sourceCustomViewMemo =
        java.util.concurrent.atomic.AtomicReference<Pair<Long, dev.ide.android.support.metadata.CustomViewScanner.Scan>?>(null)

    private fun currentSourceCustomViewScan(): dev.ide.android.support.metadata.CustomViewScanner.Scan {
        val gen = sourceIndexGeneration.get()
        sourceCustomViewMemo.get()?.let { if (it.first == gen) return it.second }
        // Recompute against the current index (at least [gen] fresh); store under [gen] so the next unchanged
        // completion is a memo hit. A concurrent bump between the read and store costs at most one extra recompute.
        return sourceCustomViewScan().also { sourceCustomViewMemo.set(gen to it) }
    }

    /**
     * The module's merged [dev.ide.android.support.resources.ResourceRepository] — the ONE shared,
     * fingerprint-cached instance every consumer (synthetic `R`, layout preview, value hints, go-to-def,
     * color resolution) uses, so a Material/AndroidX resource set is parsed once per content-state, not
     * re-parsed per use case. Rebuilt only when the module's res files change (the `.xml` fingerprint), and
     * stampede-guarded so concurrent first-callers don't each launch a full parse.
     */
    /**
     * Parse each Android module's resources in the background, so the editor's first pass doesn't. The first
     * type name a Kotlin file resolves can reach the synthetic `R` class, which needs every resource XML of the
     * module and its libraries parsed (~0.7 s on an emulator, on the engine thread, during the first preview or
     * highlighting of a cold start). Started with each index pass: the res set follows the dependencies. The
     * repository is keyed on the res files' fingerprint and built under [repoBuildLock], so a pass that asks while
     * this runs waits for it instead of parsing a second time, and a stale one is never served.
     */
    private fun prewarmResourceRepositories() {
        val android = runCatching { modules().filter { it.facets.get(AndroidFacet.KEY) != null } }.getOrDefault(emptyList())
        if (android.isEmpty()) return
        indexScope.launch(Dispatchers.IO) {
            for (m in android) runCatching { resourceRepository(m) }
        }
    }

    /** What [prewarmLayoutPreview] last rendered for (the module and its libraries), so a pass that changed neither does not render again. */
    @Volatile private var warmedLayoutPreview: String? = null

    /**
     * Render one of the project's layouts in the background once it has opened, so the first layout the user
     * opens does not pay for what only the first render does: the libraries' resources compiled and the table
     * linked, the `R` jar made, the preview process started, the libraries' jars opened and their view classes
     * read (3.3 s of a first render on an emulator, against 40 ms for the next). What is rendered is thrown away;
     * what it left behind is what the user's layout needs, whichever one it is.
     *
     * Only for the runtime that links a table (a device's) and only for a project that has a layout. Where
     * memory is tight the table is linked and nothing is rendered: that is half of the first render's time and
     * starts no process, where the render starts the preview's, which a project that never shows a layout
     * would not. Not before the project's libraries are there (a new project's are still being downloaded when
     * its first pass ends, and the pass that follows them comes back here). Again when the libraries change,
     * since most of that work is theirs.
     */
    private fun prewarmLayoutPreview() {
        val runtime = realViewRuntime ?: return
        if (runtime.readsSourceResources) return
        indexScope.launch(Dispatchers.IO) {
            runCatching {
                for (m in modules()) {
                    val facet = m.facets.get(AndroidFacet.KEY) ?: continue
                    if (!facet.isApplication) continue
                    val layout = AndroidResources.projectResourceDirs(m, store.workspace).asReversed().firstNotNullOfOrNull { res ->
                        val dir = res.resolve("layout")
                        if (!Files.isDirectory(dir)) null
                        else Files.list(dir).use { files -> files.filter { it.toString().endsWith(".xml") }.sorted().findFirst().orElse(null) }
                    } ?: continue
                    val selected = AndroidVariants.select(m, activeVariant(m)) ?: AndroidVariants.defaultVariant(m)
                    val variant = selected?.name ?: "debug"
                    val libraries = AndroidResources.libraryResourceDirs(m, store.workspace)
                    val declaresLibraries = m.dependencies.any { it is dev.ide.model.LibraryDependency }
                    if (declaresLibraries && previewRuntimeLibs(m, AndroidBuildSystem.explodedAarPath(m, variant), selected?.configurations).isNullOrEmpty()) {
                        return@runCatching
                    }
                    val key = m.id.value + "|" + libraries.joinToString("|")
                    // Claimed before it is rendered: two passes that end together must not both render.
                    synchronized(realViewLock) {
                        if (key == warmedLayoutPreview) return@runCatching
                        warmedLayoutPreview = key
                    }
                    val started = System.nanoTime()
                    val text = layout.readText()
                    val how = if (DeviceMemory.isLow) {
                        synchronized(realViewLock) {
                            previewResourceLinker?.link(
                                m, variant, AndroidResources.resourceDirs(m, store.workspace), layout, text,
                                facet.namespace, facet.minSdk, facet.targetSdk, libraryResDirs = libraries,
                            )
                        }
                        "linked"
                    } else {
                        val warmed = layoutPreview(
                            layout, text,
                            dev.ide.preview.PreviewRequest(widthPx = 1080, heightPx = 2140, density = 2.75f, realViews = true),
                        )
                        if (warmed?.renderedNativeImage == null && warmed?.renderedImage == null) "tried (it did not render)" else "rendered"
                    }
                    Log.logger("ide.preview").info(
                        "layout preview warmed: '${layout.fileName}' $how in ${(System.nanoTime() - started) / 1_000_000}ms"
                    )
                    // One module: the process, the libraries' classes and their compiled resources are shared.
                    return@runCatching
                }
            }.onFailure { Log.logger("ide.preview").info("layout preview not warmed: $it") }
        }
    }

    private fun resourceRepository(module: Module): CachedRepo? {
        val key = module.id.value
        val resDirs = runCatching { AndroidResources.resourceDirs(module, store.workspace) }.getOrDefault(emptyList())
        // Fingerprint the res FILES on disk PLUS any open editor buffer of a res `.xml` under those dirs — so an
        // UNSAVED edit (a just-typed `<string>`) produces a fresh fingerprint and rebuilds the repository, and
        // the synthetic `R` sees the new resource before the file is saved (matching the live XML `@string/` path).
        val disk = resDiskFingerprint(key, resDirs)
        val fp = disk + resourceBufferFingerprint(resDirs)
        repoCache[key]?.let { if (it.fingerprint == fp) return it }
        return synchronized(repoBuildLock) {
            val cur = repoCache[key]
            if (cur != null && cur.fingerprint == fp) cur
            else runCatching { AndroidResources.repository(module, store.workspace, resourceModel, textOverride = ::resourceBufferText) }
                .getOrNull()?.let {
                    CachedRepo(fp, it, disk + resourceBufferFingerprint(resDirs, layouts = false)).also { c -> repoCache[key] = c }
                }
        }
    }

    /**
     * The repository for questions about resource VALUES (strings, colors, the theme), which an open layout's
     * unsaved buffer cannot change: a layout contributes only its own name and the ids it declares. So a cached
     * repository that differs from the live state only in open layout buffers answers as well as a fresh one.
     * The layout editor asks for the project's strings after every render: warm, a rebuild re-parses only the
     * edited buffer and is cheap, but while the first index pass runs it measured 3 s to 22 s on an emulator per
     * ask, each one queued on the background lane in front of the preview's next render.
     */
    private fun resourceRepositoryForValues(module: Module): CachedRepo? {
        val key = module.id.value
        repoCache[key]?.let { cached ->
            val resDirs = runCatching { AndroidResources.resourceDirs(module, store.workspace) }.getOrDefault(emptyList())
            if (cached.valuesFingerprint == resDiskFingerprint(key, resDirs) + resourceBufferFingerprint(resDirs, layouts = false)) {
                return cached
            }
        }
        return resourceRepository(module)
    }

    /** The live editor-buffer text of an open `res/` file, or null (the parser then reads disk). */
    private fun resourceBufferText(file: Path): String? = openDocuments[file.toAbsolutePath().normalize()]

    /** A fingerprint fragment for every open `.xml` buffer under [resDirs] (path + content hash), so an unsaved
     *  resource edit invalidates the repository cache. Empty when nothing under res/ is open. */
    private fun resourceBufferFingerprint(resDirs: List<Path>, layouts: Boolean = true): String {
        if (resDirs.isEmpty() || openDocuments.isEmpty()) return ""
        val norm = resDirs.map { it.toAbsolutePath().normalize() }
        return openDocuments.entries.asSequence()
            .filter { (p, _) -> p.toString().endsWith(".xml") && norm.any { p.startsWith(it) } }
            .filter { (p, _) -> layouts || p.parent?.fileName?.toString()?.startsWith("layout") != true }
            .map { (p, text) -> "$p:${bufferHash(p, text)}" }
            .sorted().joinToString("|", prefix = "|buf:")
            .takeIf { it != "|buf:" } ?: ""
    }

    private fun resDiskFingerprint(moduleKey: String, resDirs: List<Path>): String {
        val epoch = resFilesEpoch.get()
        val now = System.currentTimeMillis()
        resDiskFingerprints[moduleKey]?.let { if (it.epoch == epoch && now - it.at < RES_DISK_FINGERPRINT_TTL_MS) return it.value }
        return filesFingerprint(resDirs, ".xml").also { resDiskFingerprints[moduleKey] = DiskFingerprint(epoch, now, it) }
    }

    private fun bufferHash(path: Path, text: String): String {
        resBufferHashes[path]?.let { if (it.text === text) return it.hash }
        return dev.ide.platform.ContentHash.of(text).value.also { resBufferHashes[path] = BufferHash(text, it) }
    }

    /** The shared merged repository instance for [module] (see [resourceRepository]), or null. */
    internal fun resourceRepo(module: Module): ResourceRepository? =
        resourceRepository(module)?.repo

    /** Stable content fingerprint over the files (with [suffix]) under [roots]: sorted `path:size:mtime` tuples. */
    private fun filesFingerprint(roots: List<Path>, suffix: String): String {
        val entries = ArrayList<String>()
        for (root in roots) {
            if (!Files.isDirectory(root)) continue
            runCatching {
                contentFilesUnder(root).let { w ->
                    w.filter { it.toString().endsWith(suffix) && Files.isRegularFile(it) }
                        .forEach { p ->
                            runCatching {
                                entries.add(
                                    "$p:${Files.size(p)}:${
                                        Files.getLastModifiedTime(
                                            p
                                        ).toMillis()
                                    }"
                                )
                            }
                        }
                }
            }
        }
        entries.sort()
        return entries.joinToString("\n").hashCode().toString()
    }

    /**
     * Render a failed preview compile as a short, copy-friendly block: each error as `File.java:line  message`
     * (file name only — the absolute cache path is noise) with the actual ecj description, capped at a few lines.
     */
    private fun formatCompileErrors(result: JdtBatchCompiler.Result): String {
        val errs = result.diagnostics.filter { it.isError }
        if (errs.isNotEmpty()) {
            val cap = 5
            val shown = errs.take(cap).joinToString("\n") { d ->
                val name = d.file?.substringAfterLast('/')?.substringAfterLast('\\')
                val loc = name?.let { n -> d.line?.let { "$n:$it" } ?: n }
                if (loc != null) "$loc  ${d.message}" else d.message
            }
            return if (errs.size > cap) "$shown\n…and ${errs.size - cap} more" else shown
        }
        // Fallback when nothing parsed (an unusual compiler message shape): the raw lines, sans the path noise.
        return result.messages.take(3).joinToString("\n").ifBlank { "(no diagnostics)" }
    }

    /** A [CustomViewFactory] whose every [create] fails with [reason], so the preview pane shows it. */
    private fun failingCustomViewFactory(reason: String): dev.ide.preview.impl.CustomViewFactory =
        object : dev.ide.preview.impl.CustomViewFactory {
            override fun create(
                fqName: String,
                attrs: dev.ide.preview.AttrReader,
                ctx: dev.ide.preview.RenderContext
            ): RenderNode =
                throw dev.ide.preview.impl.CustomViewPreviewException(reason)
        }

    /** The last [sourceViewClasses] compile: the sources' stamp it was made from, and its classes (null: failed). */
    @Volatile
    private var sourceViews: Pair<Long, Path?>? = null
    private val sourceViewsLock = Any()

    /**
     * The project's Java classes, compiled for a preview that has no build to take them from, or null when the
     * layout ([text]) names no view of the project, or they do not compile.
     *
     * A host that renders from the resource folders (layoutlib, where there is no Android framework and so no
     * build either) still has to run a project's own view, and a view is code. This is the build's Java compile
     * without the build: the project's sources and the editor's own `R` against `android.jar`. It is made again
     * when a source is saved, into a folder named for that state of the sources, so the renderer (which keeps
     * its class loader for as long as its class path reads the same) sees a new one.
     *
     * The `R` it compiles against is not the one that runs: the renderer numbers resources itself. So `R`'s
     * fields are not constants here, or javac would copy this `R`'s numbers into the classes. A source that
     * needs them constant (`case R.id.x:`) is compiled again with them so, which runs with the wrong numbers
     * in that one place and is better than not at all. Kotlin sources are not compiled: a Kotlin class is
     * here in outline only, enough for the Java that names it.
     */
    private fun sourceViewClasses(text: String): Path? {
        val refs = projectCustomViewRefs(text)
        if (refs.javaTags.isEmpty() && refs.kotlinOnlyTags.isEmpty()) return null
        val androidJar = previewAndroidJar() ?: return null
        val javaSources = modules().flatMap { m -> sourceRoots(m).flatMap { root -> contentFilesUnder(root).filter { it.toString().endsWith(".java") } } }
        var stamp = javaSources.size.toLong()
        for (f in javaSources) stamp = stamp * 31 + runCatching { Files.getLastModifiedTime(f).toMillis() }.getOrDefault(0L) + f.toString().hashCode()
        sourceViews?.let { if (it.first == stamp) return it.second }
        synchronized(sourceViewsLock) {
            sourceViews?.let { if (it.first == stamp) return it.second }
            val started = System.nanoTime()
            val work = store.rootPath.resolve(".platform/caches/preview-views")
            val classes = runCatching {
                work.toFile().deleteRecursively()
                val srcDir = work.resolve("src")
                val outDir = work.resolve(java.lang.Long.toHexString(stamp))
                Files.createDirectories(outDir)
                val deps = dedupeJarsForAndroidDex(
                    modules().flatMap { m ->
                        runCatching {
                            ModuleCompilationContext.create(store.workspace, m, activeConfigs(m)).classpath.entries.map { Paths.get(it.root.path) }
                        }.getOrDefault(emptyList())
                    }.filter { Files.exists(it) }.distinct()
                )
                val boot = listOf(androidJar) + (androidTools?.desugarStubs ?: emptyList()) +
                    listOfNotNull(androidJar.resolveSibling("core-lambda-stubs.jar").takeIf { Files.isRegularFile(it) })
                val overlay = syntheticOverlay()
                fun compile(constantIds: Boolean): JdtBatchCompiler.Result {
                    val sources = ArrayList<Path>(javaSources)
                    for ((fqn, src) in overlay) {
                        val f = srcDir.resolve(fqn.replace('.', '/') + ".java")
                        Files.createDirectories(f.parent)
                        val java = String(src)
                        val isR = fqn == "R" || fqn.endsWith(".R")
                        Files.write(f, (if (isR && !constantIds) java.replace("static final int ", "static int ") else java).toByteArray())
                        sources.add(f)
                    }
                    // Java 8 for the reason the build compiles at it: android.jar is the boot library, and ecj
                    // takes a boot class path at no higher level.
                    return JdtBatchCompiler.compile(sources, deps, outDir, sourceLevel = "8", bootClasspath = boot)
                }
                var result = compile(constantIds = false)
                if (!result.success) result = compile(constantIds = true)
                if (!result.success) {
                    Log.logger("ide.preview").info("project views did not compile for the preview:\n${formatCompileErrors(result)}")
                    return@runCatching null
                }
                // The renderer's own R is the one that runs.
                Files.walk(outDir).use { w ->
                    w.filter { val n = it.fileName.toString(); n == "R.class" || n.startsWith("R$") && n.endsWith(".class") }
                        .forEach { runCatching { Files.delete(it) } }
                }
                outDir
            }.onFailure { Log.logger("ide.preview").info("project views did not compile for the preview: $it") }.getOrNull()
            Log.logger("ide.preview").info(
                "project views for the preview: ${javaSources.size} sources in ${(System.nanoTime() - started) / 1_000_000}ms, ${if (classes != null) "compiled" else "failed"}"
            )
            sourceViews = stamp to classes
            return classes
        }
    }

    /** The `android.jar` for the preview compile: the device's bundled jar, else a desktop SDK's or the desktop
     *  app's own. */
    private fun previewAndroidJar(): Path? =
        androidTools?.androidJar ?: BundledAndroidToolchain.androidJar()

    /** The activity/application theme name (raw dotted, sans `@style/`) and window title from the manifest. */
    private fun manifestThemeAndLabel(
        module: Module, repo: ResourceRepository
    ): Pair<String?, String> {
        val manifest = manifestPath(module)?.let { runCatching { it.readText() }.getOrNull() } ?: ""
        // `@style/Name` (project) or `@android:style/Name` (framework — kept `android:`-prefixed so theme
        // resolution can target the framework package). The first match is in practice the <application> theme.
        val themeName = Regex("""android:theme\s*=\s*"@(android:)?style/([^"]+)"""").find(manifest)
            ?.let { if (it.groupValues[1].isEmpty()) it.groupValues[2] else "android:" + it.groupValues[2] }
        val labelRaw =
            Regex("""android:label\s*=\s*"([^"]+)"""").find(manifest)?.groupValues?.get(1)
        val title = when {
            labelRaw == null -> module.name
            labelRaw.startsWith("@string/") -> repo.definitions(
                ResourceType.STRING, sanitizeResName(labelRaw.removePrefix("@string/"))
            ).firstOrNull()?.value ?: module.name

            else -> labelRaw
        }
        return themeName to title
    }

    /**
     * Resource candidates (name + value hint) of [type] for completion. The incremental resource index is the
     * primary source (ONE `prefix("type/")` query yields name + resolved value + AAR/library resources), MERGED
     * with the BUFFER-AWARE [ResourceRepository]: a resource added/edited in an OPEN `res/` buffer isn't in the
     * save-driven index yet, so the repository (whose fingerprint includes open res buffers) surfaces it live -
     * the same live-edit behavior the synthetic `R` gives code. `putIfAbsent` keeps the index's value hint for an
     * already-indexed name. Ids declared inline with `@+id/…` in open buffers are also surfaced live.
     */
    private fun resourceCandidatesFor(module: Module, type: ResourceType): List<ResourceCandidate> {
        val byName = LinkedHashMap<String, ResourceCandidate>()
        for (hit in indexService.prefix<ResourceDeclValue>(
            AndroidResourceIndex.id, "${type.rClass}/", limit = 2000
        )) {
            byName.putIfAbsent(hit.value.name, ResourceCandidate(hit.value.name, hit.value.value))
        }
        resourceRepo(module)?.all()?.forEach { item ->
            if (item.type == type) byName.putIfAbsent(item.name, ResourceCandidate(item.name, item.value))
        }
        if (type == ResourceType.ID) for (id in liveDeclaredIds()) byName.putIfAbsent(
            id, ResourceCandidate(id)
        )
        return byName.values.toList()
    }

    private val ID_DECL = Regex("""@\+id/([A-Za-z_][\w.]*)""")

    /** `@+id/…` declarations across all open editor buffers (sanitized), for live id completion. */
    private fun liveDeclaredIds(): List<String> = openDocuments.values.flatMap { text ->
        ID_DECL.findAll(text).map { sanitizeResName(it.groupValues[1]) }
    }.distinct()

    /** Framework (`@android:`) resource names by android.jar identity - scanned once from `android.R$*`. */
    private val frameworkResCache = ConcurrentHashMap<String, Map<ResourceType, List<String>>>()

    /**
     * Framework resource names of [type] for `@android:type/name` completion, scanned from the SDK/device
     * `android.jar`'s `android.R$*` classes and cached by the jar's identity (it's fixed per platform). Empty
     * when there's no android.jar (no Android SDK / a non-Android module).
     */
    private fun frameworkResources(type: ResourceType): List<String> {
        val jar = previewAndroidJar() ?: return emptyList()
        val key = runCatching {
            "$jar:${Files.size(jar)}:${
                Files.getLastModifiedTime(jar).toMillis()
            }"
        }.getOrDefault(jar.toString())
        return frameworkResCache.getOrPut(key) {
            runCatching { dev.ide.android.support.resources.FrameworkResourceScanner.scan(jar) }.getOrDefault(
                emptyMap()
            )
        }[type].orEmpty()
    }

    /** Whether the index knows resource `@type/name` (precise). */
    private fun indexHasResource(type: ResourceType, name: String): Boolean =
        indexService.exact<ResourceDeclValue>(
            AndroidResourceIndex.id, AndroidResourceIndex.key(type.rClass, name)
        ).any()

    /** The resolved literal value of `@type/name` from the index (a value resource's text/`#…`/`16dp`), or
     *  null for a file resource / unindexed reference. Used for the inlay-hint preview. */
    private fun resourceHintValue(type: ResourceType, name: String): String? =
        indexService.exact<ResourceDeclValue>(
            AndroidResourceIndex.id, AndroidResourceIndex.key(type.rClass, name)
        ).firstNotNullOfOrNull { it.value }

    /** Whether the index has any resource of [type]; used to stay conservative (don't flag invisible types). */
    private fun indexTypeHasAny(type: ResourceType): Boolean =
        indexService.prefix<ResourceDeclValue>(
            AndroidResourceIndex.id, "${type.rClass}/", limit = 1
        ).any()

    private fun sanitizeResName(s: String): String = s.replace('.', '_').replace('-', '_').trim()

    private fun resourceRoots(m: Module): List<Path> = m.contentRootsFor(ContentRole.ANDROID_RES)

    /** The module whose `aidl/` tree contains [file], or null. AIDL roots are deliberately not source roots
     *  (nothing there compiles as Java or Kotlin), so a `.aidl` needs its own way back to its module. */
    private fun moduleForAidlFile(file: Path): Module? {
        val target = file.toAbsolutePath().normalize()
        return modules().firstOrNull { m ->
            aidlRoots(m).any { target.startsWith(it.toAbsolutePath().normalize()) }
        }
    }

    /** The Android module whose `res/` tree contains [file] (an XML resource), or null. */
    private fun moduleForResourceFile(file: Path): Module? {
        val target = file.toAbsolutePath().normalize()
        return modules().firstOrNull { m ->
            m.facets.get(AndroidFacet.KEY) != null && resourceRoots(m).any {
                target.startsWith(
                    it.toAbsolutePath().normalize()
                )
            }
        }
    }

    /** Builds each per-file analysis target off the live overlay (true working copies, as completion does). */
    private inner class IdeAnalysisEnvironment : AnalysisEnvironment {
        override suspend fun targetFor(file: VirtualFile, needsBindings: Boolean): AnalysisTarget? {
            val path = Paths.get(file.path)
            val language = languageFor(path)
            // Nothing to analyze when neither a backend nor an analyzer claims the file's language (a
            // `res/raw/` data file, a `.txt`, Markdown, ProGuard keep rules): bail before building a target,
            // so such a file is never parsed, and in particular never parsed as Java. A backend-less language
            // that does have analyzers (AIDL) gets a plain-text target, which carries the buffer they read.
            if (!hasLanguageBackend(language) && language !in analyzedLanguages) return null
            // `moduleForEditableFile` (not `moduleForFile`) so XML resource files + the manifest, which sit
            // outside the source roots, still resolve to a module and get analyzed.
            val module = moduleForEditableFile(path) ?: return null
            val key = path.toAbsolutePath().normalize()
            val text =
                openDocuments[key] ?: runCatching { key.readText() }.getOrNull() ?: return null
            // Pick the analyzer by the file's language (Java / Kotlin / XML); each backend's diagnostic +
            // action providers are language-gated, so the one pipeline serves every language.
            val analyzer = analyzerFor(module, language)
            // Every backend hands the pass its incremental parse: none builds a separate binding-resolved
            // tree for a SEMANTIC+ pass, each resolves on demand through its analyzer instead.
            val doc = EditorDocument(file, docVersion.incrementAndGet(), text)
            val parsed = analyzer.incrementalParser.parseFull(doc)
            return IdeAnalysisTarget(
                file, parsed, parsed.documentVersion, analyzer, indexService, module
            )
        }

        override fun languageOf(file: VirtualFile): LanguageId = languageFor(Paths.get(file.path))

        override fun projectScope(): ProjectAnalysisScope = IdeProjectScope()

        override suspend fun applyEdit(edit: WorkspaceEdit): WorkspaceEdit {
            for ((vf, edits) in edit.edits) {
                val p = Paths.get(vf.path).toAbsolutePath().normalize()
                val current = openDocuments[p] ?: runCatching { p.readText() }.getOrDefault("")
                val sb = StringBuilder(current)
                for (e in edits.sortedByDescending { it.offset }) {
                    val s = e.offset.coerceIn(0, sb.length)
                    val en = (e.offset + e.oldLength).coerceIn(s, sb.length)
                    sb.replace(s, en, e.newText.toString())
                }
                openDocuments[p] = sb.toString()
                overlayChanged(p)
            }
            return edit
        }
    }

    private inner class IdeProjectScope : ProjectAnalysisScope {
        override val modules get() = this@IdeServices.modules()
        override val index get() = indexService
        override fun files(): Sequence<VirtualFile> {
            val out = ArrayList<VirtualFile>()
            for (m in modules()) for (root in sourceRoots(m)) {
                // Every file the per-file pass would analyze (the same gate as targetFor), not just Java.
                for (f in contentFilesUnder(root)) if (Files.isRegularFile(f) && isAnalyzable(f)) out += store.vfs.fileFor(f)
            }
            return out.asSequence()
        }

        override suspend fun targetFor(file: VirtualFile): AnalysisTarget =
        // Batch/project sweep: hand analyzers a binding-resolved tree (correctness over the per-keystroke
            // cost, since this path is not the typing path).
            analysisEnvironment.targetFor(file, needsBindings = true)
                ?: error("no analysis target for ${file.path}")

        // The sweep runs in the editor's background lane, so a completion request must be able to cut in.
        override fun checkCanceled() = dev.ide.platform.EngineCancellation.checkCanceled()

        private fun isAnalyzable(file: Path): Boolean {
            val language = languageFor(file)
            return hasLanguageBackend(language) || language in analyzedLanguages
        }
    }

    override fun close() {
        // A project setting changed on the UI thread and still queued reaches the file before the engine goes.
        runCatching { flushProjectPrefs() }
        // Stop being the app's active engine (only if a newer project hasn't already taken over).
        if (env.activeEngine === this) env.activeEngine = null
        // This project's language servers: `shutdown` + `exit`, off this thread.
        runCatching { languageServerFiles?.dispose() }
        runCatching { env.languageServers.projectClosed(workspaceRoot) }
        analysisEngine.dispose()
        // The build/run cleanup (unblocking an in-flight run + clearing the process-global sandbox broker)
        // now happens in BuildService.dispose(), run when the workspace container is disposed by store.close().
        indexScope.cancel()
        // The SDK manager is APPLICATION-scoped (shared across projects), so this engine only drops its own
        // change subscription — the shared instance itself is disposed by the application container at app
        // shutdown, not on a per-project close.
        runCatching { sdkChangeSubscription?.dispose() }
        // Unsubscribe the event hub from the (app-wide) bus so a closed engine's reactions never fire again.
        runCatching { events.close() }
        // Dispose the workspace + module service containers (the application container, the parent, is owned
        // by ProjectManager). This disposes the per-module analyzers, closing their library-jar handles,
        // before the index's segment channels are released.
        runCatching { store.close() }
        runCatching { (indexService as? AutoCloseable)?.close() } // release the on-disk index segment file channels
        platform.dispose()
    }

    private class EditorDocument(
        override val file: VirtualFile,
        override val version: Long,
        override val text: CharSequence,
    ) : DocumentSnapshot {
        override fun length() = text.length
    }

    companion object {
        /** How long a read of the project settings trusts the last stat of their file. */
        private const val PROJECT_SETTINGS_RECHECK_NS = 250_000_000L

        /** Where project settings changed on the UI thread are written, one flush at a time. */
        private val projectPrefsIo = BackgroundThreads.prompt("project-prefs-io")

        /** How long a module's on-disk res fingerprint is trusted without a VFS event (see [resDiskFingerprints]). */
        private const val RES_DISK_FINGERPRINT_TTL_MS = 3_000L
        /** Entries [kotlinLightClassLocation] keeps before starting over; a sweep needs one per member. */
        private const val LIGHT_CLASS_OFFSET_MEMO_MAX = 512
        /** The go-to kinds a [dev.ide.analysis.NavigationProvider] answers, as the editor's own. */
        /** The go-to target kinds that name a type, across the Kotlin and Java backends. */
        private val TYPE_TARGET_KINDS = setOf(
            "class", "interface", "enum", "object", "record", "annotation_type", "enum_class", "annotation_class",
        )
        private const val HIERARCHY_MAX_SUPER_DEPTH = 8
        private const val USAGE_COUNT_TTL_MS = 30_000L
        private const val USAGE_COUNT_BATCH = 6
        private const val HIERARCHY_MAX_SUB_DEPTH = 4
        private const val HIERARCHY_MAX_ROWS = 200
        private val PLUGIN_NAV_KINDS = listOf(
            dev.ide.lang.kotlin.NavKind.IMPLEMENTATION to dev.ide.analysis.NavigationKind.IMPLEMENTATION,
            dev.ide.lang.kotlin.NavKind.TYPE_DECLARATION to dev.ide.analysis.NavigationKind.TYPE_DECLARATION,
        )
        private const val PERMISSION_CONTEXT_TTL_NANOS = 2_000_000_000L
        private const val PLATFORM_PERMISSION = "android.permission."
        /** The name of the library [ensureKotlinStdlib] adds, and the prefix of a kotlin-stdlib jar. */
        private const val KOTLIN_STDLIB = "kotlin-stdlib"
        /** Cache subdirs under `.platform/caches` the "Clear caches" action removes — all regenerable, none
         *  shared across projects (the static SDK/library index segments live under the shared caches root). */
        private val CLEARABLE_CACHE_DIRS =
            listOf("kotlin-ext", "custom-views", "preview", "preview-libs", "build", "source-index")


        /** Free-heap floor below which the in-process Kotlin COMPILE warm-up (a throwaway compile that loads
         *  and RETAINS the frontend + JVM backend) is skipped; the first real build pays its cold start
         *  instead. */
        private const val COMPILER_WARMUP_MIN_FREE_BYTES = 224L * 1024 * 1024


        /** Java reserved words + literals, rejected as rename targets (a valid identifier can't be one). */
        private val JAVA_RESERVED = setOf(
            "abstract",
            "assert",
            "boolean",
            "break",
            "byte",
            "case",
            "catch",
            "char",
            "class",
            "const",
            "continue",
            "default",
            "do",
            "double",
            "else",
            "enum",
            "extends",
            "final",
            "finally",
            "float",
            "for",
            "goto",
            "if",
            "implements",
            "import",
            "instanceof",
            "int",
            "interface",
            "long",
            "native",
            "new",
            "package",
            "private",
            "protected",
            "public",
            "return",
            "short",
            "static",
            "strictfp",
            "super",
            "switch",
            "synchronized",
            "this",
            "throw",
            "throws",
            "transient",
            "try",
            "void",
            "volatile",
            "while",
            "true",
            "false",
            "null",
            "var",
            "record",
            "yield",
            "sealed",
            "permits",
        )

        /** Declaration kinds that name a top-level type (for the import sweep on a package move). */
        private val TOP_LEVEL_TYPE_KINDS = setOf(
            JavaSourceIndexer.DeclKind.CLASS, JavaSourceIndexer.DeclKind.INTERFACE,
            JavaSourceIndexer.DeclKind.ENUM, JavaSourceIndexer.DeclKind.RECORD,
            JavaSourceIndexer.DeclKind.ANNOTATION,
        )

        /**
         * Test fixture: create the Android multi-module sample (`app → feature → core`) at [root] (replacing
         * any existing one) and open it. On a desktop the framework `android.jar` is resolved from an installed
         * Android SDK so `android.*` resolves; with no SDK it falls back to a JDK (Java resolves, `android.*`
         * does not). Not used by the launchers — the IDE no longer seeds a demo on first run.
         */
        fun bootstrapDemo(
            root: Path,
            sharedCachesRoot: Path? = null,
            /** A real-view renderer for the sample's layouts, as a host would register one. */
            realViewRuntime: RealViewRuntime? = null,
        ): IdeServices {
            if (Files.exists(root)) root.toFile().deleteRecursively()
            Files.createDirectories(root)
            val env = ApplicationEnvironment()
            realViewRuntime?.let { runtime -> env.container.registerServiceIfAbsent(REAL_VIEW_RUNTIME) { runtime } }
            val (platform, store) = openStore(root, env)
            ensureSdks(
                store,
                detectAndroidSdk() ?: JdkSdkProvider.detect(),
                sharedCachesRoot ?: root
            )
            val types = ModuleTypeRegistry(platform.extensions)
            SampleAndroidProject.generate(
                store,
                types.resolve("android-app"),
                types.resolve("android-lib"),
                types.resolve("java-lib"),
            )
            store.save()
            return IdeServices(platform, store, sharedCachesRoot = sharedCachesRoot, env = env)
        }

        /**
         * Test fixture: seed the Android sample to [root] on disk **without** opening an engine, so a test can
         * exercise the lazy-open path (list it in the picker, then open it via [ProjectManager.open]). No-op when
         * a project already exists at [root]. The transient platform used to write the model is disposed before
         * returning, so this leaks nothing.
         */
        fun seedDemo(root: Path) {
            if (ModelPersistence.exists(root.toString())) return
            Files.createDirectories(root)
            val env = ApplicationEnvironment()
            val (platform, store) = openStore(root, env)
            try {
                ensureSdks(store, detectAndroidSdk() ?: JdkSdkProvider.detect(), root)
                val types = ModuleTypeRegistry(platform.extensions)
                SampleAndroidProject.generate(
                    store,
                    types.resolve("android-app"),
                    types.resolve("android-lib"),
                    types.resolve("java-lib"),
                )
                store.save()
            } finally {
                platform.dispose()
                env.close()
            }
        }

        /** The plain-Java multi-module demo (`app → util → core`) — the fixture for the Java build/run/completion tests. */
        fun bootstrapJavaDemo(
            root: Path,
            /** Defaulted, like the sibling factories: a caller that needs to contribute an extension the
             *  engine snapshots at construction (analyzers, action providers) builds the environment,
             *  registers on it, and passes it here. */
            env: ApplicationEnvironment = ApplicationEnvironment(),
        ): IdeServices {
            if (Files.exists(root)) root.toFile().deleteRecursively()
            Files.createDirectories(root)
            val (platform, store) = openStore(root, env)
            store.replaceSdks(listOf(JdkSdkProvider.detect()))
            SampleProject.generate(
                store, ModuleTypeRegistry(platform.extensions).resolve("java-lib")
            )
            store.save()
            return IdeServices(platform, store, env = env)
        }

        /** An Android `android.jar` as the workspace SDK (installed or bundled), or null if there is none. */
        private fun detectAndroidSdk(): SdkData? {
            // An installed SDK, else the toolchain the desktop app ships, so a machine with no SDK still opens
            // Android projects against android.jar rather than the JDK.
            val sdk = AndroidSdk.findSdkRoot()?.let(AndroidSdk::detect) ?: BundledAndroidToolchain.bundled()
                ?: return null
            // android.jar omits java.lang.invoke.StringConcatFactory / LambdaMetafactory; ship the build-tools
            // desugar stubs alongside it on the boot classpath so Java ≥ 9 string-concat (`"a" + b`) and
            // lambdas resolve during analysis (and compilation). Compile-only — see AndroidSdk.coreLambdaStubs.
            // android.jar has no java.awt/javax.swing either, and the IDE prefers this SDK over the JDK
            // whenever one is installed — so a Swing project would not compile on a desktop that happens to
            // have the Android SDK. The owned toolkit's API (see [SwingApiStubs]) fills that in.
            val boot =
                listOf(sdk.androidJar.toString()) + listOfNotNull(
                    sdk.coreLambdaStubs.takeIf { Files.exists(it) }?.toString(),
                    SwingApiStubs.bundled()?.toString(),
                )
            return SdkData(
                "android",
                boot,
                sdk.buildToolsDir.toString(),
                kind = PlatformKind.ANDROID
            )
        }

        /**
         * Install the workspace SDK table so BOTH platforms are present: the injected [primary] (the Android
         * SDK on-device / android-or-JDK on desktop) AND a JVM "core-Java" SDK, so a plain Java/Kotlin module
         * resolves a non-Android platform ([SdkResolution]) instead of the one android.jar. Idempotent and
         * migration-safe: it also augments an OLDER workspace whose sdks.json holds only the Android SDK
         * (adds the missing core-Java SDK on reopen). [baseDir] roots the filtered-jar cache on-device.
         */
        /** The SDK-table names [syncPlatformSdks] owns: `android-34`, one per installed platform. */
        private val PLATFORM_SDK_NAME = Regex("""android-\d+""")

        private fun ensureSdks(store: ProjectModelStore, primary: SdkData?, baseDir: Path) {
            val current = store.data.sdks.toMutableList()
            // A table written where the app no longer is names jars that are gone: an iOS app's bundle and
            // container move on every update, a desktop JDK is uninstalled. Kept, every file of the project
            // would resolve nothing ("Cannot resolve symbol 'String'"). The two SDKs this function installs are
            // installed again; the per-platform ones are syncPlatformSdks' to look after.
            val gone = current.filter { sdk ->
                (sdk.name == primary?.name || sdk.name == CorePlatformProvider.SDK_NAME) &&
                    sdk.bootClasspath.firstOrNull()?.let { Files.isRegularFile(Paths.get(it)) } != true
            }
            current.removeAll(gone)
            if (current.isEmpty() || gone.any { it.name == primary?.name }) primary?.let { current.add(0, it) }
            if (current.none { it.kind == PlatformKind.JVM }) {
                val androidLike = current.firstOrNull { it.kind == PlatformKind.ANDROID } ?: primary
                coreJavaSdkFor(androidLike, baseDir)?.let { core ->
                    if (current.none { it.name == core.name }) current.add(core)
                }
            }
            if (current != store.data.sdks) store.replaceSdks(current)
        }

        /**
         * The JVM "core-Java" platform SDK. On the desktop that is the real host JDK; on ART (no JDK) it is
         * android.jar filtered down to the standard `java.*`/`javax.*` surface ([CorePlatformProvider]), the
         * desugar stubs carried over from [primary]. Null when neither is available.
         */
        private fun coreJavaSdkFor(primary: SdkData?, baseDir: Path): SdkData? {
            val host = JdkSdkProvider.detect()
            if (host.name != "synthetic") return host.copy(
                name = CorePlatformProvider.SDK_NAME,
                kind = PlatformKind.JVM
            )
            if (primary == null || primary.kind != PlatformKind.ANDROID) return null
            val androidJar =
                primary.bootClasspath.firstOrNull()?.let { Paths.get(it) } ?: return null
            val stubs = primary.bootClasspath.drop(1).map { Paths.get(it) }
            return CorePlatformProvider.coreJavaSdk(
                androidJar,
                stubs,
                baseDir.resolve(".platform/caches/core-platform"),
                // A console program runs in the bytecode VM, which supplies the Java 21 API android.jar lacks
                // (virtual-thread builders, ScopedValue, StructuredTaskScope): declare it, so it compiles too.
                VmApiAdditions,
            )
        }

        private object VmApiAdditions : CorePlatformProvider.ApiAdditions {
            override val version get() = dev.ide.jvm.CoreJavaApiAdditions.VERSION
            override fun rewrite(entryName: String, bytes: ByteArray) = dev.ide.jvm.CoreJavaApiAdditions.rewrite(entryName, bytes)
            override fun additions(has: (String) -> Boolean) = dev.ide.jvm.CoreJavaApiAdditions.additions(has)
        }

        /** Open an existing workspace at [root] (used by the "Open Project…" picker). */
        fun open(
            root: Path,
            /** The host's real-view renderer, for one that has it but is not built through a ProjectManager. */
            realViewRuntime: RealViewRuntime? = null,
        ): IdeServices {
            val env = ApplicationEnvironment()
            realViewRuntime?.let { runtime -> env.container.registerServiceIfAbsent(REAL_VIEW_RUNTIME) { runtime } }
            val (platform, store) = openStore(root, env)
            ensureSdks(store, defaultDesktopSdk(), root)
            return IdeServices(platform, store, env = env)
        }

        private fun openStore(
            root: Path,
            // The application environment (substrate + container) every opened project shares. A standalone
            // caller (a test / one-off bootstrap with no ProjectManager) gets a fresh transient one.
            env: ApplicationEnvironment = ApplicationEnvironment(),
        ): Pair<PlatformCore, ProjectModelStore> {
            // The per-project platform is a thin CHILD of the app substrate: its extension registry parents the
            // app registry (so app-global host extensions are visible), and its bus + lock ARE the app's. EVERY
            // host + engine contribution now registers ONCE on the app registry (in [registerStaticPlugins]) and
            // resolves the per-project engine through the service scope / [ApplicationEnvironment.activeEngine], so
            // this child registry holds NOTHING project-local — it exists only as the hierarchy shim. (Kept rather
            // than eliminated: its bus/lock are the app's, so its `dispose()` is a no-op over the shared substrate.)
            val platform = PlatformCore(
                env.platform.extensions,
                env.platform.messageBus,
                env.platform.modelLock
            )
            val store = ProjectModel.open(root, platform, env.codecs, env.container)
            return platform to store
        }

        /** Desktop default SDK: an installed Android SDK's `android.jar` if present, else a detected JDK. */
        internal fun defaultDesktopSdk(): SdkData = detectAndroidSdk() ?: JdkSdkProvider.detect()

        /**
         * Create a brand-new project at [root] from the template [templateId], seeding [sdk] and writing
         * the model + sources, then open it. The reusable core behind [ProjectManager.create], generalizing
         * the `bootstrap*` demos: the template (not a hard-coded `Sample*Project`) authors the project,
         * and the host injects the SDK, [languageLevel] (JAVA_17 desktop / JAVA_8 on-device) and [androidTools].
         */
        fun createProjectAt(
            root: Path,
            templateId: String,
            args: Map<String, String>,
            sdk: SdkData,
            languageLevel: LanguageLevel,
            /** App-level shared download cache (projects-root parent); null → per-project. */
            sharedCachesRoot: Path? = null,
            /** The host's application environment, so app-scoped substrate + services are shared across projects.
             *  The self-contained platform ports (programInterpreter/apkInstaller/kotlinPluginLoader)
             *  are resolved from its container, registered there by the host. */
            env: ApplicationEnvironment = ApplicationEnvironment(),
        ): IdeServices {
            Files.createDirectories(root)
            val (platform, store) = openStore(root, env)
            ensureSdks(store, sdk, sharedCachesRoot ?: root)
            val template = ProjectTemplateRegistry(platform.extensions).byId(TemplateId(templateId))
                ?: error("Unknown project template '$templateId'")
            val templateArgs = TemplateArgs(args)
            template.generate(StoreScaffold(store, languageLevel), templateArgs)
            store.save()
            // A template may author a foreign build rather than a model (the Kotlin Multiplatform ones write a
            // Gradle project, which is the only shape a multi-target build has). It then declared no modules,
            // and the importer that claims what it wrote reads them in, exactly as Import would.
            if (store.workspace.projects.all { it.modules.isEmpty() }) {
                ProjectSyncService.importerFor(env.platform.extensions, root)
                    ?.let { importInto(root, store, it, languageLevel, env) }
            }
            val services = IdeServices(
                platform,
                store,
                sharedCachesRoot,
                env = env,
            )
            // The template's declared Maven dependencies (e.g. Material You's material, or the Compose AAR
            // graph) are DECLARED into `module.toml` now (the durable source of truth for what the project
            // requires) but NOT resolved here — the closure can be large/slow and would block creation.
            // Resolution (→ `libraries.json`) is deferred to the background once the host opens the project
            // ([startPendingDependencyResolution]), so creation returns immediately and the user can work
            // while deps stream in (progress on `depsState`). Decoupling the two means a slow/offline resolve
            // can't drop a declaration: it stays in `module.toml` and the next open retries it.
            val pending = template.dependencies(templateArgs)
            // Before the declarations are queued: the first resolve must already see a repository that
            // only the template's own coordinates are served from.
            template.repositories(templateArgs).forEach { services.dependencies.addRepository(it.name, it.url) }
            services.dependencies.setPendingDependencies(pending)
            return services
        }

        /** Open the existing workspace at [root] (seeding [sdk] only if it has none). The [ProjectManager.open] core. */
        fun openAt(
            root: Path,
            sdk: SdkData,
            /** App-level shared download cache (projects-root parent); null → per-project. */
            sharedCachesRoot: Path? = null,
            /** The host's application environment; the self-contained platform ports are resolved from its container. */
            env: ApplicationEnvironment = ApplicationEnvironment(),
            /** Headless build-only engine (the :build daemon): skip the editor cold-start. See [buildOnly]. */
            buildOnly: Boolean = false,
        ): IdeServices {
            val (platform, store) = openStore(root, env)
            ensureSdks(store, sdk, sharedCachesRoot ?: root)
            return IdeServices(
                platform,
                store,
                sharedCachesRoot,
                buildOnly = buildOnly,
                env = env,
            )
        }

        /**
         * Import the foreign-build-system project at [root] into a workspace written there (so it lists and
         * opens like any project), owned by the [dev.ide.model.sync.ProjectImporter] that claims it. The
         * import reads the build files without executing them, so the result may have unresolved
         * dependencies and may not build without adjustment. Returns false (writing nothing) when no
         * importer claims [root].
         */
        fun importExternalProjectAt(
            root: Path,
            sdk: SdkData,
            languageLevel: LanguageLevel,
            env: ApplicationEnvironment = ApplicationEnvironment(),
        ): Boolean {
            // Detect before opening a store, so a folder no importer claims is left untouched on disk.
            val importer = ProjectSyncService.importerFor(env.platform.extensions, root) ?: return false
            val (_, store) = openStore(root, env)
            ensureSdks(store, sdk, root)
            return importInto(root, store, importer, languageLevel, env)
        }

        /**
         * Read [root]'s build files with [importer] into [store] and record the import (marker, repositories,
         * stamp): what [importExternalProjectAt] does once its store is open, and what [createProjectAt] does
         * for a template that wrote a foreign build instead of a model.
         */
        private fun importInto(
            root: Path,
            store: ProjectModelStore,
            importer: ProjectImporter,
            languageLevel: LanguageLevel,
            env: ApplicationEnvironment,
        ): Boolean {
            val request = SyncRequest(root, NoSyncProgress, SyncReason.IMPORT)
            val outcome = runSync { importer.resolve(request) }
            val rawModel = outcome.model ?: return false
            // The same enrichment a later Sync applies, so a project imported once and one re-synced
            // afterwards cannot disagree about what is in it.
            val model = ProjectSyncService.contributeTo(env.platform.extensions, importer, request, rawModel)
            ExternalModelApplier(store).apply(model, languageLevel, removeAbsent = false)
            store.save()
            // Custom Maven repositories captured from the build files → the format DependencyService reads.
            ExternalRepositories.merge(root, model.repositories)
            if (importer.ownership == ModelOwnership.EXTERNAL) {
                ExternalProjectMarker.write(
                    root,
                    importer.id.value,
                    "Imported from ${importer.displayName}. The build files were read statically, not executed, " +
                        "so dependencies and versions are extracted as far as they can be read.",
                    outcome.messages.filter { it.severity != SyncSeverity.INFO }.map { it.text },
                )
            }
            SyncStamp.write(root, importer.id.value, SyncStamp.match(root, importer.syncFiles()))
            // What this import declared, so the first sync replaces only that (see SyncSnapshot).
            SyncSnapshot.write(root, importer.id.value, model)
            return true
        }

        /**
         * Write a workspace at [root] for a folder nothing recognized, so it lists and opens like any other
         * project even though no build system claims it. The workspace holds the project and no modules: the
         * IDE has no basis to invent one, and guessing source roots wrong is worse than having none.
         *
         * [origin] is recorded for the editor's notice (a clone URL, or blank). Unlike
         * [importExternalProjectAt] this cannot fail on the folder's contents, because it reads none of them.
         */
        fun adoptPlainFolderAt(
            root: Path,
            sdk: SdkData,
            /** App-level shared download cache (projects-root parent); null -> per-project. */
            sharedCachesRoot: Path? = null,
            env: ApplicationEnvironment = ApplicationEnvironment(),
            origin: String = "",
        ) {
            val (_, store) = openStore(root, env)
            ensureSdks(store, sdk, sharedCachesRoot ?: root)
            val name = root.fileName?.toString()?.takeIf { it.isNotBlank() } ?: "project"
            store.workspace.beginModification().apply {
                addProject(name, BuildSystemId.NATIVE, store.vfs.root())
                commit()
            }
            store.save()
            UnrecognizedProjectMarker.write(root, origin)
        }
    }

    /** The VFS subscription feeding the language servers' file watchers; null when no plugin registered one. */
    @Volatile private var languageServerFiles: dev.ide.platform.MessageBusConnection? = null

    /** Files whose diagnostics a language server changed on its own; the editor re-analyzes the open ones. */
    val externalDiagnosticsChanged: kotlinx.coroutines.flow.Flow<Set<Path>> get() = env.languageServers.diagnosticsChanged

    /**
     * The language server support serving [file]'s language, or null. The editor uses it to do a pass's server
     * round trip off the engine thread first ([dev.ide.lsp.client.LspLanguageSupport.prefetch]), so the engine
     * call that follows is a lookup rather than a wait on another process.
     */
    /** [file]'s language id, as the file-type mappings route it (for diagnostics in the timing log). */
    fun languageIdOf(file: Path): String = languageFor(file).id

    fun languageServerFor(file: Path): dev.ide.lsp.client.LspLanguageSupport? =
        if (env.languageServers.hasServers) env.languageServers.supportFor(languageFor(file)) else null

    /** Edits a language server asked to make on its own; the editor applies them like a multi-file quick fix. */
    val languageServerEdits: kotlinx.coroutines.flow.Flow<Map<Path, List<DocumentEdit>>> get() = env.languageServers.externalEdits

    /**
     * The last of construction, deliberately after every property: Kotlin runs property initializers and `init`
     * blocks in source order, so anything that can call back into this engine from ANOTHER thread must not
     * start before the fields below the first `init` exist. The project-open index pass used to be launched
     * from that first `init` on `Dispatchers.Default`, and a fast worker reached [runIndexPass] while
     * [indexSyncMutex] (declared ~200 lines later) was still null: an NPE on `Mutex.lock`.
     */
    init {
        // Arm the event hub's reactions only now: init's own commits (ensureKotlinStdlib) must not trigger
        // invalidation over fields that are still initializing (a throwing reaction would abort the commit, and a
        // resync reads fields declared late in the class).
        events.activate()
        // This is now the active project for app-level extension callbacks that fire outside any service scope
        // (the command actions, the synthetic-R provider, the XML resource host — all registered once on the
        // app registry). Set once the engine is fully constructed, so it can't be resolved half-built. The
        // backend re-asserts this on project swap; an engine clears it (if still itself) on close.
        env.activeEngine = this
        // The language servers watch files through the client: a save, a create, a delete reaches them here.
        if (env.languageServers.hasServers) {
            languageServerFiles = store.bus.connect().also { conn ->
                conn.subscribe(dev.ide.vfs.VfsTopics.CHANGES, dev.ide.vfs.VfsListener { events ->
                    env.languageServers.filesChanged(events)
                })
            }
        }
        openJob?.start()
    }
}

/**
 * The app-global [dev.ide.lang.xml.lint.XmlResourceHost] for the XML diagnostics pipeline: registered once,
 * it forwards every call to the currently-open engine's per-project host
 * ([IdeServices.xmlResourceHost], resolved through [ApplicationEnvironment.activeEngine]). With no project
 * open it returns the quiet defaults (nothing is view-like, no references, nothing flagged), so the XML
 * pipeline never false-positives before/between projects.
 */
internal class ActiveEngineXmlResourceHost(private val env: ApplicationEnvironment) :
    dev.ide.lang.xml.lint.XmlResourceHost {
    private val host get() = env.activeEngine?.xmlResourceHost

    override fun isViewLike(tag: String): Boolean = host?.isViewLike(tag) ?: false
    override fun scanResourceReferences(text: String): List<dev.ide.lang.xml.lint.XmlResourceRef> =
        host?.scanResourceReferences(text) ?: emptyList()

    override fun typeHasAny(file: VirtualFile, rClass: String): Boolean =
        host?.typeHasAny(file, rClass) ?: false

    override fun hasResource(file: VirtualFile, rClass: String, name: String): Boolean =
        host?.hasResource(file, rClass, name) ?: true

    override fun isValueType(rClass: String): Boolean = host?.isValueType(rClass) ?: false
    override fun appendValueResource(
        file: VirtualFile,
        rClass: String,
        name: String,
        value: String
    ): String =
        host?.appendValueResource(file, rClass, name, value) ?: name

    override fun isFileType(rClass: String): Boolean = host?.isFileType(rClass) ?: false
    override fun createResourceFile(file: VirtualFile, rClass: String, name: String): String? =
        host?.createResourceFile(file, rClass, name)
}

/**
 * Whether a content root with [role] shows in the project tree: the built-in code, resource, asset and AIDL
 * roles, and every role a plugin defined. A plugin's role is the layout of a language the core knows nothing
 * about (a Dart package, a Python package root), and hiding it left such a module looking empty in the
 * Project view. The built-ins left out (`jni-libs`, `excluded`) stay out.
 */
private fun surfacedInTree(role: ContentRole): Boolean = role in TREE_ROOT_ROLES || role !in ContentRole.entries

/**
 * The roles the project tree draws as roots: [surfacedInTree] plus `jniLibs`. Prebuilt native libraries are
 * part of a module the way `assets/` is, and Android Studio's Android view lists them, but they are binaries:
 * they stay out of [IdeServices.treeRoots], which search and rename walk for text.
 */
private fun shownInTree(role: ContentRole): Boolean = surfacedInTree(role) || role == ContentRole.JNI_LIBS

/** The built-in content roles surfaced in the project tree (code + resources + assets + AIDL); see [IdeServices.treeRoots]. */
private val TREE_ROOT_ROLES = setOf(
    ContentRole.SOURCE,
    ContentRole.GENERATED,
    ContentRole.RESOURCE,
    ContentRole.ANDROID_RES,
    ContentRole.ASSETS,
    ContentRole.AIDL,
)

/** The per-file analysis context the engine consumes: live DOM + the module's resolver (Java/Kotlin/XML)
 *  + the index. Backend-neutral — it holds whatever [SourceAnalyzer] the file's language resolved to. */
private class IdeAnalysisTarget(
    override val file: VirtualFile,
    override val parsed: ParsedFile,
    override val documentVersion: Long,
    override val resolver: SourceAnalyzer,
    override val index: IndexService,
    override val module: Module,
) : AnalysisTarget {
    // The engine polls this between analyzers; delegate to the editor-thread cancel token so a completion
    // request can preempt an in-flight analysis pass (the Kotlin path polls its own walk directly).
    override fun checkCanceled() = dev.ide.platform.EngineCancellation.checkCanceled()
}

/**
 * Drives a `suspend` SPI call to completion synchronously. The built-in analyzers never actually suspend, so the
 * result is there when [startCoroutine] returns; a plugin's provider may (a `withContext`, a channel), and this
 * then blocks the calling thread until it resumes, wherever that happens, rather than reading a result that is
 * not there yet.
 */
internal fun <T> runSync(block: suspend () -> T): T {
    val result = java.util.concurrent.atomic.AtomicReference<Result<T>?>(null)
    val done = java.util.concurrent.CountDownLatch(1)
    block.startCoroutine(Continuation(EmptyCoroutineContext) { result.set(it); done.countDown() })
    if (result.get() == null) done.await()
    return result.get()!!.getOrThrow()
}

/** Shared by every [IdeServices]: index threads idle out after 30s, so one pool serves every open project. */
private val sharedIndexDispatcher: CoroutineDispatcher by lazy {
    BackgroundThreads.pool("ide-index", Runtime.getRuntime().availableProcessors().coerceAtLeast(2))
        .asCoroutineDispatcher()
}

/** The 32-bit ART variant: every index-scope task on one thread (see [dev.ide.platform.RuntimeInfo]). */
private val sharedIndexDispatcher1: CoroutineDispatcher by lazy {
    BackgroundThreads.single("ide-index").asCoroutineDispatcher()
}

/** The theme color attributes a layout color picker offers, Material 3 roles first, then the AppCompat ones. */
private val THEME_COLOR_ATTRS = listOf(
    "colorPrimary", "colorOnPrimary", "colorPrimaryContainer", "colorOnPrimaryContainer",
    "colorSecondary", "colorOnSecondary", "colorSecondaryContainer", "colorOnSecondaryContainer",
    "colorTertiary", "colorOnTertiary", "colorTertiaryContainer", "colorOnTertiaryContainer",
    "colorSurface", "colorOnSurface", "colorSurfaceVariant", "colorOnSurfaceVariant",
    "colorSurfaceContainer", "colorSurfaceContainerHigh", "colorOutline", "colorOutlineVariant",
    "colorError", "colorOnError", "colorAccent", "colorPrimaryDark", "colorControlNormal",
)
