package dev.ide.lang.kotlin

import dev.ide.index.IndexService
import dev.ide.kotlin.syntax.psi.KtCallExpression
import dev.ide.kotlin.syntax.psi.KtCallableDeclaration
import dev.ide.kotlin.syntax.psi.KtClass
import dev.ide.kotlin.syntax.psi.KtClassOrObject
import dev.ide.kotlin.syntax.psi.KtDeclaration
import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtEnumEntry
import dev.ide.kotlin.syntax.psi.KtExpression
import dev.ide.kotlin.syntax.psi.KtFile
import dev.ide.kotlin.syntax.psi.KtLambdaArgument
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtNamedDeclaration
import dev.ide.kotlin.syntax.psi.KtNamedFunction
import dev.ide.kotlin.syntax.psi.KtParameter
import dev.ide.kotlin.syntax.psi.KtProperty
import dev.ide.kotlin.syntax.psi.KtQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtSecondaryConstructor
import dev.ide.kotlin.syntax.psi.KtTokens
import dev.ide.kotlin.syntax.psi.KtUserType
import dev.ide.kotlin.syntax.psi.KtValueArgument
import dev.ide.kotlin.syntax.psi.collectDescendantsOfType
import dev.ide.kotlin.syntax.psi.findElementAt
import dev.ide.kotlin.syntax.psi.getParentOfType
import dev.ide.lang.AnalysisResult
import dev.ide.lang.CacheInvalidation
import dev.ide.platform.DeviceMemory
import dev.ide.lang.CompilationContext
import dev.ide.lang.SourceAnalyzer
import dev.ide.lang.completion.CompletionContribution
import dev.ide.lang.dom.Diagnostic
import dev.ide.lang.dom.DomNode
import dev.ide.lang.dom.ParsedFile
import dev.ide.lang.dom.Severity
import dev.ide.lang.folding.FoldingService
import dev.ide.lang.formatting.FormattingService
import dev.ide.lang.highlight.SemanticHighlightService
import dev.ide.lang.imports.ImportOrganizerService
import dev.ide.lang.incremental.DocumentEdit
import dev.ide.lang.incremental.DocumentSnapshot
import dev.ide.lang.incremental.IncrementalParser
import dev.ide.lang.incremental.ReparseResult
import dev.ide.lang.kotlin.completion.KotlinCompletion
import dev.ide.lang.kotlin.completion.KotlinCompletionItems
import dev.ide.lang.kotlin.interp.KotlinPreviewLowering
import dev.ide.lang.kotlin.interp.LazyPreviewDeclProvider
import dev.ide.lang.kotlin.interp.PreviewFileModel
import dev.ide.lang.kotlin.interp.PreviewInfo
import dev.ide.lang.kotlin.interp.PreviewLazyFile
import dev.ide.lang.kotlin.interp.PreviewLoweringDiskCache
import dev.ide.lang.kotlin.interp.PreviewModel
import dev.ide.lang.kotlin.interp.ResolvedClass
import dev.ide.lang.kotlin.interp.ResolvedFunction
import dev.ide.lang.kotlin.parse.KotlinDomNode
import dev.ide.lang.kotlin.parse.KotlinIncrementalParser
import dev.ide.lang.kotlin.parse.KotlinParsedFile
import dev.ide.lang.kotlin.parse.KotlinParserHost
import dev.ide.lang.kotlin.parse.TextDiff
import dev.ide.lang.kotlin.resolve.*
import dev.ide.lang.kotlin.symbols.BuiltinStubRenderer
import dev.ide.lang.kotlin.symbols.KotlinSymbol
import dev.ide.lang.kotlin.symbols.KotlinSymbolService
import dev.ide.lang.kotlin.symbols.KotlinType
import dev.ide.lang.kotlin.symbols.SourceIndexBuilder
import dev.ide.lang.resolve.DocFormat
import dev.ide.lang.resolve.QuickDocInfo
import dev.ide.lang.resolve.ResolveResult
import dev.ide.lang.resolve.Scope
import dev.ide.lang.resolve.SourceDocProvider
import dev.ide.lang.resolve.StructureItem
import dev.ide.lang.resolve.Symbol
import dev.ide.lang.resolve.SymbolFilter
import dev.ide.lang.resolve.SymbolKind
import dev.ide.lang.resolve.TypeRef
import dev.ide.lang.signature.SignatureHelpService
import dev.ide.lang.synthetic.SyntheticClass
import dev.ide.platform.Disposable
import dev.ide.vfs.VirtualFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap

/**
 * The editor-time engine for Kotlin. Tolerant PSI parse to neutral DOM, plus resolution, the inference
 * subset, and member/name/type completion, all on an independent symbol model (the compiler is used only to
 * parse). Like the Java analyzer, it is built from a model-derived [CompilationContext],
 * with [indexService] injected by the host after construction (it powers type-NAME completion via
 * `java.classNames`; members come from bytecode).
 */
/** Android framework FQN prefixes hidden from index-backed type-name completion in a non-Android module. */
private val ANDROID_TYPE_PREFIXES = listOf("android.", "androidx.", "com.android.", "com.google.android.", "dalvik.")

/**
 * Whether `android.*`/`androidx.*` type names should stay VISIBLE in this module's type-name completion,
 * i.e. NOT be hidden as "another module's classpath leaking through the shared index". True when either the
 * host says this is an Android module ([isAndroidModule] `== true`), OR the Android world is actually on this
 * module's own [classpathJars] — an `android.jar` boot classpath (by name, for a desktop SDK) OR any jar under
 * an `androidx`/`android`/`com.android`/`com.google.android` coordinate group. The classpath check is read
 * from the resolved jar PATHS, whose Maven layout encodes the group (`…/androidx/compose/ui/…`), so it holds
 * where the filename sniff cannot: an on-device `android.jar` bundled under another name, a Compose module
 * whose `AndroidFacet` didn't decode (android-support disabled), or a plain `kotlin-*`/JVM Compose-Multiplatform
 * module. Crucially a `false`/`null` from the host does NOT force hiding — on-classpath evidence still wins, so
 * `androidx.compose.ui.Modifier` is offered wherever Compose is a real dependency.
 */
internal fun androidNamespacesVisible(isAndroidModule: Boolean?, classpathJars: List<Path>): Boolean {
    if (isAndroidModule == true) return true
    return classpathJars.any { jar ->
        jar.fileName?.toString() == "android.jar" || run {
            val p = "/" + jar.toString().replace('\\', '/').trim('/') + "/"
            p.contains("/androidx/") || p.contains("/com/android/") || p.contains("/com/google/android/")
        }
    }
}

class KotlinSourceAnalyzer(ctx: CompilationContext) : SourceAnalyzer, Disposable {

    /** Injected by the host (ide-core's `analyzerFor`). */
    @Volatile
    var indexService: IndexService? = null

    /** Injected by the host: where to persist the classpath extension scan across launches. */
    @Volatile
    var extensionCacheDir: Path? = null

    /** Injected by the host: where to persist lowered Compose-preview declarations across launches, so the
     *  first preview after a project reopen decodes instead of re-running overload resolution (the dominant
     *  cold cost on a big project). Null → in-memory lowering cache only. Must be set before the first preview
     *  use (the host sets it at analyzer creation, like [extensionCacheDir]). */
    @Volatile
    var previewLoweringCacheDir: Path? = null

    /** Injected by the host: synthetic ("light") classes this module should resolve (Android `R`/`BuildConfig`,
     *  ViewBinding, …). The host excludes the Kotlin `<File>Kt` facades (a Kotlin file uses its own top-level
     *  declarations directly). Queried lazily so a resource change is picked up without rebuilding the analyzer. */
    @Volatile
    var syntheticClassProvider: () -> List<SyntheticClass> = { emptyList() }

    /** Injected by the host: real parameter names + javadoc/KDoc from attached SOURCES (index-backed, with an
     *  on-demand parse fallback). Lets completing a Java/Android/library API from a `.kt` file show real names
     *  and docs instead of `p0`/`p1` and nothing. */
    @Volatile
    var sourceDocProvider: SourceDocProvider = SourceDocProvider.NONE

    /**
     * What the symbol service is given: [sourceDocProvider] as it is at each call. The service captures its
     * provider once, when it is first built, and the host assigns [sourceDocProvider] after construction; when
     * anything touched the service in between, the service kept NONE for good, and every Kotlin file lost its
     * library docs and real parameter names (seen on a device: `ScrollView` completed with no doc).
     */
    private val currentSourceDocs = object : SourceDocProvider {
        override fun method(declaringFqn: String, methodName: String, arity: Int) =
            sourceDocProvider.method(declaringFqn, methodName, arity)
        override fun classDoc(fqn: String) = sourceDocProvider.classDoc(fqn)
        override fun methodRaw(declaringFqn: String, methodName: String, arity: Int) =
            sourceDocProvider.methodRaw(declaringFqn, methodName, arity)
        override fun classDocRaw(fqn: String) = sourceDocProvider.classDocRaw(fqn)
    }

    /** Injected by the host: whether this module targets Android (has an `AndroidFacet`, or an `android-*`
     *  module type). When `true` it forces `android.*`/`androidx.*` type names to stay VISIBLE in completion;
     *  otherwise the decision falls to the module's own classpath (see [androidNamespacesVisible]). A `false`
     *  is NOT taken as "hide them" — the analyzer still offers the namespaces whenever their jars are on this
     *  module's classpath — so a Compose module whose `AndroidFacet` didn't decode (e.g. android-support
     *  disabled) or a `kotlin-*`-typed Compose-Multiplatform module never loses `androidx.compose.ui.Modifier`. */
    @Volatile
    var isAndroidModule: Boolean? = null

    /** Injected by the host: an Android module's minSdk + platform table, or a JVM module's Java release + the
     *  JDK table, for the API-level check and the "Added in API N" / "Since Java N" doc line. Read on every
     *  pass, so a minSdk edit applies without a rebuild. */
    @Volatile
    var apiContext: () -> dev.ide.lang.resolve.ApiLevelContext? = { null }

    /** Injected by the host: the module's explicit API mode (`kotlin { explicitApi() }`), read each pass so a
     *  build-script edit applies on the next analysis. */
    @Volatile
    var explicitApiMode: () -> KotlinExplicitApiMode = { KotlinExplicitApiMode.DISABLED }

    /** Injected by the host for an Android module: its declared permissions + SDK levels, for the
     *  missing-permission check. Read on every pass, so a manifest edit applies. */
    @Volatile
    var permissionContext: () -> dev.ide.lang.resolve.PermissionContext? = { null }

    /** Injected by the host: the current live editor buffers (VirtualFile path → text) for CROSS-file
     *  freshness — a declaration just typed in ANOTHER open file resolves/completes here before it is saved
     *  and reindexed. Pushed into the symbol model at each analyze/complete/resolve; the model diffs the
     *  buffers and reparses only what changed (a no-op when nothing did), so the refresh is cheap. */
    @Volatile
    var liveOverlayProvider: () -> Map<String, String> = { emptyMap() }

    /** Injected by the host: editor synthetic-member providers (kotlinx.serialization's `serializer()`, …) —
     *  compiler-plugin-generated members the parse-only model can't see. Defaults to the built-ins so serialization
     *  editor support works even in direct/test wiring; ide-core overrides with the `platform.kotlinSyntheticMember`
     *  EP contributions (falling back to the same built-ins). See [KotlinSyntheticMemberProvider]. */
    @Volatile
    var syntheticMemberProviders: () -> List<dev.ide.lang.kotlin.symbols.KotlinSyntheticMemberProvider> =
        { dev.ide.lang.kotlin.symbols.BUILTIN_KOTLIN_SYNTHETIC_MEMBER_PROVIDERS }

    /** Injected by the host: members of a currently-OPEN same-project Java SOURCE class, parsed from its live
     *  editor buffer (keyed/encoded like the `java.membersByOwner` index). Lets a Kotlin file see an UNSAVED
     *  Java edit — a new method, a changed signature — before it is saved and reindexed. Null for an fqn no
     *  open `.java` buffer declares, so the save-driven index answers instead. See [KotlinSymbolService]. */
    @Volatile
    var javaSourceMemberProvider: (String) -> List<dev.ide.index.MemberValue>? = { null }

    /** Injected by the host: a stamp that moves when the members of a same-project Java SOURCE class may have
     *  changed, and not for an edit that leaves them alone. See [KotlinSymbolService]. */
    @Volatile
    var javaSourceStamp: () -> Long = { 0L }

    /** Sync the symbol model to the current live buffers before a query (see [liveOverlayProvider]). */
    private fun refreshOverlay() {
        runCatching { service.setOverlay(liveOverlayProvider()) }
    }

    /** Register the file being queried as the model's focal source from its live PSI, so a class/member declared
     *  in the buffer being edited resolves immediately — even before it's saved and reindexed (same-file
     *  freshness). Keyed by text hash in the service, so a repeated query on unchanged text is a no-op. */
    private fun syncFocal(parsed: KotlinParsedFile) {
        runCatching {
            service.syncFocal(parsed.file.path, parsed.ktFile.text.hashCode()) {
                dev.ide.lang.kotlin.symbols.SourceIndexBuilder.extractFrom(
                    parsed.ktFile,
                    parsed,
                    parsed.file.path
                )
            }
        }
    }

    private val sourceRoots: List<VirtualFile> = ctx.sourceRoots
    private val classpathJars: List<Path> =
        (ctx.classpath.entries + ctx.bootClasspath.entries)
            .mapNotNull { runCatching { Paths.get(it.root.path) }.getOrNull() }
            .filter { Files.exists(it) }

    private val serviceLazy = lazy {
        KotlinSymbolService(
            sourceRoots,
            // The symbol service names classpath entries as strings, since it is the half of this backend
            // that has to compile without `java.nio.file`.
            classpathJars.map { it.toString() },
            indexService,
            extensionCacheDir?.toString(),
            { syntheticClassProvider() },
            currentSourceDocs,
            // Hide the Android namespaces ONLY from a module that genuinely can't use them (see
            // [androidNamespacesVisible]) — never purely because the host's Android-ness flag was false/unset.
            // Hide the Android namespaces ONLY from a module that genuinely can't use them (see
            // [androidNamespacesVisible]) — never purely because the host's Android-ness flag was false/unset.
            excludedTypePrefixes = if (androidNamespacesVisible(isAndroidModule, classpathJars)) emptyList() else ANDROID_TYPE_PREFIXES,
            syntheticMemberProviders = { syntheticMemberProviders() },
            javaSourceMemberProvider = { javaSourceMemberProvider(it) },
            javaSourceStamp = { javaSourceStamp() },
            apiContext = { apiContext() },
        )
    }
    private val service: KotlinSymbolService get() = serviceLazy.value

    /** Whether the classpath symbol model can resolve library symbols yet. False during "dumb mode" (the
     *  workspace index is still building on first launch), the window in which library callables resolve to
     *  0 candidates. Mirrors the gate the editor's diagnostics/completion already honor; the Compose preview
     *  uses it to tell a still-warming classpath from a genuinely unsupported construct. */
    fun classpathReady(): Boolean = runCatching { service.classpathReady() }.getOrDefault(true)

    /** Whether the classpath index is still BUILDING. The Compose preview gates on this rather than
     *  [classpathReady] so a finished-but-partial index (a skipped/undecoded jar never flips `ready`) doesn't
     *  wedge it at "Preparing" forever — resolution still answers from the open segments. See
     *  [dev.ide.lang.kotlin.symbols.KotlinSymbolService.classpathIndexBuilding]. */
    fun classpathIndexBuilding(): Boolean = runCatching { service.classpathIndexBuilding() }.getOrDefault(false)

    /** Whether the Compose runtime is actually on this module's classpath: a top-level `mutableStateOf` from
     *  `androidx.compose.runtime` resolves. Lets the preview distinguish "the `androidx.compose.*` AARs are
     *  still attaching" (the Learn scratch's one-time first-run download; show Preparing and retry) from a
     *  real failure. Defaults to true on any error so it never blocks a working preview. */
    fun composeRuntimeAttached(): Boolean = runCatching {
        service.topLevelByName("mutableStateOf").any {
            (it.packageName ?: it.declaringClassFqn.orEmpty()).startsWith("androidx.compose.runtime")
        }
    }.getOrDefault(true)

    private val backing = KotlinIncrementalParser()

    /**
     * The latest parse of each recently edited file, which every editor feature reads as "the current tree".
     * Bounded, least-recently-used first out: every per-file cache in this analyzer (the shared resolver memos,
     * the incremental diagnostics, folds and highlight tokens) is keyed by the same path and is dropped with
     * its entry here, so none of them grows with the number of files a session happens to open.
     */
    private val lastByFile = RecentParses(DeviceMemory.pick(normal = 8, low = 4), ::forgetFile)

    // A single keystroke resolves the SAME snapshot from several passes — diagnostics (incrementalAnalysis),
    // semantic highlight (callee classification), inlay hints, and the Compose preview lowerer — each through its
    // own KotlinResolver. Each pass recomputes inference + overload resolution + member enumeration from cold
    // (measured on-device: highlight's `hl.call` alone ~800ms on a member-heavy file, most of it re-resolving
    // callees the diagnostics pass already resolved). Sharing the per-snapshot memo caches across those passes
    // means only the FIRST pays; the rest hit the memos. Keyed by file path; the prior entry is unreachable once
    // replaced. Safe: every engine lane runs on EngineScheduler's single serialized worker, so the shared caches
    // are never touched concurrently, and each pass keeps its own transient resolver state (narrowings/
    // reentrancy) — only the pure memo caches are shared.
    private class CachesEntry(val parsed: KotlinParsedFile, val externalStamp: Long, val caches: KotlinResolverCaches)

    private val cachesBySnapshot = ConcurrentHashMap<String, CachesEntry>()

    /**
     * The per-snapshot resolver memo caches shared across a keystroke's passes. Reuse is gated on snapshot
     * IDENTITY *and* the external content stamp: a cross-file dependency edit leaves this file's own snapshot
     * unchanged (same [parsed] object) but bumps the stamp, so it forces a fresh cache — the resolution memos
     * would otherwise stale-serve the old cross-file shape (caught by
     * `crossFileDependencyEditInvalidatesDependentCache`). Within one keystroke (same snapshot, same stamp) every
     * pass reuses the one cache; the first to run builds it.
     */
    private fun sharedCachesFor(parsed: KotlinParsedFile): KotlinResolverCaches {
        val stamp = service.externalContentStamp(parsed.file.path)
        cachesBySnapshot[parsed.file.path]?.let { if (it.parsed === parsed && it.externalStamp == stamp) return it.caches }
        val c = KotlinResolverCaches()
        cachesBySnapshot[parsed.file.path] = CachesEntry(parsed, stamp, c)
        return c
    }

    /** Drop every per-file cache keyed by [path]; it fell out of [lastByFile]. */
    private fun forgetFile(path: String) {
        cachesBySnapshot.remove(path)
        if (incrementalAnalysisLazy.isInitialized()) incrementalAnalysis.forget(path)
        if (highlighterLazy.isInitialized()) highlighterLazy.value.forget(path)
        if (folderLazy.isInitialized()) folderLazy.value.forget(path)
        if (inlayLazy.isInitialized()) inlayLazy.value.forget(path)
    }

    /**
     * [CacheInvalidation.MEMORY_PRESSURE] drops everything rebuildable: the resolver memos, the per-file
     * incremental caches, the symbol service's session memos, and every parse but the most recent (the file
     * on screen, which features read without reparsing). The next pass pays one cold resolution.
     */
    override fun invalidateCaches(reason: CacheInvalidation) {
        if (reason != CacheInvalidation.MEMORY_PRESSURE) return
        lastByFile.trimTo(1)
        cachesBySnapshot.clear()
        if (incrementalAnalysisLazy.isInitialized()) incrementalAnalysis.clear()
        if (highlighterLazy.isInitialized()) highlighterLazy.value.clear()
        if (folderLazy.isInitialized()) folderLazy.value.clear()
        if (inlayLazy.isInitialized()) inlayLazy.value.clear()
        service.releaseMemory()
        KotlinParserHost.releaseMemory()
        SourceIndexBuilder.forgetLastBuilds()
    }

    override val incrementalParser: IncrementalParser = object : IncrementalParser {
        override fun parseFull(snapshot: DocumentSnapshot): ParsedFile {
            // A settled buffer is parseFull'd for several features in succession (analyze, semantic highlight,
            // breadcrumb, …). The PSI parse is pure for a given text, so reuse the last parse when the text is
            // unchanged instead of re-running the parser each time.
            val prev = lastByFile[snapshot.file.path]
            if (prev != null && prev.ktFile.text.contentEquals(snapshot.text)) return prev
            // Text changed: build the new tree from the last one, which parses only the edited body when the
            // edit stays inside one (a keystroke almost always does), and the whole file otherwise.
            val parsed = if (prev != null) {
                KotlinParsedFile(KotlinParserHost.reparse(prev.ktFile, snapshot.file.name, snapshot.text), snapshot.file, snapshot.version)
            } else {
                backing.parseFull(snapshot) as KotlinParsedFile
            }
            return parsed.also { lastByFile[snapshot.file.path] = it }
        }

        override fun reparse(
            previous: ParsedFile,
            newSnapshot: DocumentSnapshot,
            edits: List<DocumentEdit>
        ): ReparseResult =
            backing.reparse(previous, newSnapshot, edits)
                .also { lastByFile[newSnapshot.file.path] = it.tree as KotlinParsedFile }
    }

    private val completionContributor by lazy { KotlinCompletion(service) { refreshOverlay() } }
    override fun completionContributions(): List<CompletionContribution> =
        listOf(CompletionContribution(completionContributor))

    override val inlayHints: dev.ide.lang.hints.InlayHintService get() = inlayLazy.value
    private val inlayLazy = lazy {
        KotlinInlayHintService(
            parsedFor = { lastByFile[it.path] },
            resolverFor = { syncFocal(it); KotlinResolver(it.ktFile, it, service, sharedCachesFor(it)) },
            externalStampFor = { service.externalContentStamp(it) },
        )
    }

    override val signatureHelp: SignatureHelpService by lazy {
        KotlinSignatureHelpService(service) { refreshOverlay() }
    }

    override val semanticHighlighter: SemanticHighlightService get() = highlighterLazy.value
    private val highlighterLazy = lazy {
        KotlinSemanticHighlighter(
            parsedFor = { lastByFile[it.path] },
            resolverFor = { syncFocal(it); KotlinResolver(it.ktFile, it, service, sharedCachesFor(it)) },
            refresh = { refreshOverlay() },
            externalStampFor = { service.externalContentStamp(it) },
        )
    }

    override val folding: FoldingService get() = folderLazy.value
    private val folderLazy = lazy { KotlinCodeFolder(parsedFor = { lastByFile[it.path] }) }

    /** Re-indentation + whitespace cleanup over the parse-only PSI (no IntelliJ formatting model on ART). */
    override val formatting: FormattingService = KotlinFormatter()

    /** "Optimize Imports": sort/dedupe/collapse + drop unused, over the parse-only PSI. */
    override val importOrganizer: ImportOrganizerService = KotlinImportOrganizer()

    override suspend fun parsedFile(file: VirtualFile): ParsedFile =
        lastByFile[file.path] ?: incrementalParser.parseFull(EmptyDocument(file))

    // --- Compose preview (interpreter integration; see docs/compose-interpreter.md) ---

    /** PSI→ResolvedTree lowering for the Compose-preview interpreter, with its own per-declaration memoization
     *  (and disk persistence when the host provided [previewLoweringCacheDir]). The disk salt is this module's
     *  classpath jar fingerprint (paths and sizes): a dependency change alters overload resolution, so stale entries must miss —
     *  the same signal that makes the host dispose this whole analyzer on classpath change. */
    private val previewLowering by lazy {
        val disk = previewLoweringCacheDir?.let { dir ->
            runCatching {
                // Path and size, not the modification time: a dependency change moves a jar's path (its version
                // is in it) or its size, while an mtime moves on its own. The IDE re-copies its bundled jars, and
                // emulated external storage reports an unreliable mtime for a freshly written file, so with the
                // mtime in it this salt changed on every launch and the cache never served a cold start.
                val fp = classpathJars.asSequence()
                    .map { p -> "$p:${runCatching { Files.size(p) }.getOrDefault(-1L)}" }
                    .sorted().joinToString("|").hashCode().toString(16)
                PreviewLoweringDiskCache(dir, "cp=$fp")
            }.getOrNull()
        }
        KotlinPreviewLowering(service, ::sharedCachesFor, disk)
    }

    /** The `@Preview @Composable` functions in [file]'s last parse — the editor's preview targets. */
    fun composePreviews(file: VirtualFile): List<PreviewInfo> =
        lastByFile[file.path]?.let { previewLowering.previews(it) } ?: emptyList()

    /**
     * The editor features that need no build: navigation, quick doc, the quick fixes.
     *
     * They live in [KotlinEditorFeatures] (commonMain) because none of them names a `CompilationContext`,
     * and a host without one -- the iOS app -- needs exactly these. This class keeps the entry points so
     * its callers are unchanged, and supplies the four things the features cannot know: the parse cache
     * and the two freshness hooks, plus the diagnostics the fixes are offered for.
     */
    private val featuresLazy = lazy {
        KotlinEditorFeatures(
            service = service,
            analysis = incrementalAnalysis,
            parsedFor = { path -> lastByFile[path] },
            refreshOverlay = ::refreshOverlay,
            syncFocal = ::syncFocal,
        ).also { f ->
            sourceLocator?.let { f.javaSourceLocator = it }
            memberLocator?.let { f.javaMemberLocator = it }
        }
    }
    private val features: KotlinEditorFeatures get() = featuresLazy.value

    // The locators the host sets, held here until [features] exists. Creating [features] creates the symbol
    // service, which reads [extensionCacheDir] once; the host sets these locators BEFORE that dir, so a setter
    // that reached for [features] built the service with no cache dir, and the jar scan was never persisted.
    @Volatile
    private var sourceLocator: ((fqn: String, member: String?) -> NavTarget?)? = null
    @Volatile
    private var memberLocator: ((fqn: String, member: String, paramTypes: List<String>?) -> NavTarget?)? = null

    fun inheritorMarkers(file: VirtualFile): List<InheritorMarker> = features.inheritorMarkers(file)

    fun declarationLocation(fqn: String): Pair<VirtualFile, Int>? = features.declarationLocation(fqn)

    /** Where a Java source type [fqn], or its member, is declared; set by the host (see
     *  [KotlinEditorFeatures.javaSourceLocator]). */
    var javaSourceLocator: (fqn: String, member: String?) -> NavTarget?
        get() = features.javaSourceLocator
        set(value) {
            sourceLocator = value
            if (featuresLazy.isInitialized()) features.javaSourceLocator = value
        }

    /** See [KotlinEditorFeatures.javaMemberLocator]. */
    var javaMemberLocator: (fqn: String, member: String, paramTypes: List<String>?) -> NavTarget?
        get() = features.javaMemberLocator
        set(value) {
            memberLocator = value
            if (featuresLazy.isInitialized()) features.javaMemberLocator = value
        }

    fun navigationTargets(file: VirtualFile, text: CharSequence, offset: Int, kind: NavKind): List<NavTarget> =
        features.navigationTargets(file, text, offset, kind)

    fun navigationOptions(file: VirtualFile, text: CharSequence, offset: Int): List<Pair<NavKind, List<NavTarget>>> =
        features.navigationOptions(file, text, offset)

    fun builtinStub(fqn: String): String? = features.builtinStub(fqn)

    /** What Find Usages / Rename at [offset] acts on; see [KotlinEditorFeatures.usageTargetAt]. */
    fun usageTargetAt(
        file: VirtualFile, text: CharSequence, offset: Int, readSource: (String) -> CharSequence?, includeOverloads: Boolean = false,
    ): KotlinUsageTarget? = features.usageTargetAt(file, text, offset, readSource, includeOverloads)

    /** See [KotlinEditorFeatures.usageTargetForDeclaration]. */
    fun usageTargetForDeclaration(path: String, offset: Int, name: String, importFqn: String?): KotlinUsageTarget =
        features.usageTargetForDeclaration(path, offset, name, importFqn)

    /** References to [target] in [file]'s [text]; see [KotlinEditorFeatures.usagesIn]. */
    fun usagesIn(file: VirtualFile, text: CharSequence, target: KotlinUsageTarget): List<dev.ide.lang.dom.TextRange> =
        features.usagesIn(file, text, target)

    /** Highlight-usages-at-caret for [file]'s [text]; see [KotlinEditorFeatures.usageHighlightsAt]. */
    fun usageHighlightsAt(
        file: VirtualFile, text: CharSequence, offset: Int, readSource: (String) -> CharSequence?,
    ): List<dev.ide.lang.highlight.UsageHighlight>? = features.usageHighlightsAt(file, text, offset, readSource)

    /** Whether [file]'s last parse contains syntax errors; a preview must not interpret such a file. See
     *  [KotlinPreviewLowering.hasSyntaxErrors] for why. */
    fun hasSyntaxErrors(file: VirtualFile): Boolean =
        lastByFile[file.path]?.let { previewLowering.hasSyntaxErrors(it) } ?: false

    /**
     * The messages of [file]'s ERROR diagnostics that must stop the Compose preview interpreting it — the
     * [KotlinDiagnosticCodes.PREVIEW_BLOCKING] codes, which documents why this set and not "any error".
     *
     * This is the gate for the errors that survive [hasSyntaxErrors]: half-typed code very often parses into a
     * clean tree (the parser recovers) and lowers into a clean tree too, and only then feeds the real Compose
     * runtime a value of the wrong shape. Runs the same semantic pass the editor runs per keystroke, over the
     * same snapshot and the same per-declaration cache, so on the preview's (debounced, later) pass it is
     * normally a cache hit; the analysis it does pay for is a fraction of the lowering it saves by refusing.
     *
     * With an [entry] (the `@Preview` function's name), only the declarations of this file the preview can reach
     * are checked (see [IncrementalSemanticAnalysis.reachableDiagnostics]): an error the preview never runs does
     * not block it, and the first preview of a file no longer waits for every class in it to be analysed.
     */
    fun previewBlockingErrors(file: VirtualFile, entry: String? = null): List<String> {
        val parsed = lastByFile[file.path] ?: return emptyList()
        refreshOverlay()
        syncFocal(parsed)
        val semantic = entry?.let { incrementalAnalysis.reachableDiagnostics(parsed, it) }
            ?: incrementalAnalysis.diagnostics(parsed)
        return (parsed.diagnostics + semantic)
            .filter { it.severity == Severity.ERROR && it.code in KotlinDiagnosticCodes.PREVIEW_BLOCKING }
            .map { it.message }
    }

    /** Best-effort FQN of a `@PreviewParameter` provider named by [simpleName] in [file] (imports/same package)
     *  — so the renderer can load a library provider class reflectively when it isn't project source. */
    fun previewProviderFqn(file: VirtualFile, simpleName: String): String? =
        lastByFile[file.path]?.let { previewLowering.typeFqn(it, simpleName) }

    /** Lower every top-level function in [file] to a [ResolvedFunction], keyed
     *  `"name/arity"` — the program the interpreter runs a preview against (same-file composables included). */
    fun lowerFile(file: VirtualFile): Map<String, ResolvedFunction> =
        lastByFile[file.path]?.let { previewLowering.program(it) } ?: emptyMap()

    /** Lower every source class/object/enum in [file] to a [ResolvedClass] — the
     *  project-source types a preview's program may construct or reference. */
    fun lowerFileClasses(file: VirtualFile): List<ResolvedClass> =
        lastByFile[file.path]?.let { previewLowering.classes(it) } ?: emptyList()

    /** The cross-file-expanded preview program + classes for [file]: its own program/classes plus every
     *  project-source type/top-level function it transitively reaches in OTHER files (same module), so a
     *  preview that constructs a `data class` or calls a helper declared elsewhere still interprets. Null when
     *  [file] hasn't been parsed. See [KotlinPreviewLowering.crossFileModel]. */
    fun lowerFileWithDeps(file: VirtualFile): PreviewModel? =
        lastByFile[file.path]?.let { previewLowering.crossFileModel(it) }

    /** Cross-MODULE preview model for [file]: seed from [file]'s own lowering, then run the reachable-declaration
     *  expansion over the supplied [provider] (the host's cross-module dispatcher). Null when [file] isn't parsed.
     *  This is the multi-module counterpart to [lowerFileWithDeps] — see `ComposePreviewService` for how the
     *  provider is built (find a reached declaration across the dependency-module closure, lower it with its
     *  OWNING module's analyzer). */
    fun lowerFileWithDeps(
        file: VirtualFile, provider: LazyPreviewDeclProvider,
    ): PreviewModel? =
        lastByFile[file.path]?.let {
            previewLowering.expand(
                previewLowering.loweredEntryFile(it),
                provider
            )
        }

    /** The source file declaring top-level type [fqn] within this module's source model (which spans its own +
     *  dependency-module sources), or null. The cross-module preview dispatcher uses this to LOCATE a reached
     *  declaration; the file is lowered by its owning module's analyzer via [loweredFile]. */
    /** Whether [fqn] names a class this module can see (a source class, a stdlib type, or one on its classpath). */
    fun isKnownType(fqn: String): Boolean = service.isKnownType(fqn)

    fun findDeclaringTypeFile(fqn: String): KotlinSymbolService.PreviewSourceFile? =
        service.sourceFileDeclaringType(fqn)

    /** The source files declaring a top-level function named [name] within this module's source model. */
    fun findDeclaringFunctionFiles(name: String): List<KotlinSymbolService.PreviewSourceFile> =
        service.sourceFilesDeclaringFunction(name)

    /** Lower a single source file (located via [findDeclaringTypeFile]/[findDeclaringFunctionFiles]) with THIS
     *  module's analyzer — so a dependency module's file resolves against ITS OWN classpath. */
    fun loweredFile(pf: KotlinSymbolService.PreviewSourceFile): PreviewFileModel? =
        previewLowering.loweredFile(pf)

    /** The lazily-lowering handle for [pf], lowered by THIS module's analyzer on demand — the cross-module
     *  expansion pulls exactly the reached declaration through it instead of materializing the whole file. */
    fun lazyLoweredFile(pf: KotlinSymbolService.PreviewSourceFile): PreviewLazyFile? =
        previewLowering.lazyFile(pf)

    /** The incremental-analyze engine (runs the semantic checks with per-declaration caching). Holds the
     *  per-file analyze cache, so a single instance is kept for the analyzer's lifetime. */
    private val incrementalAnalysisLazy = lazy {
        IncrementalSemanticAnalysis(
            service,
            ::sharedCachesFor,
            apiContext = { apiContext() },
            permissionContext = { permissionContext() },
            explicitApiMode = { explicitApiMode() },
        )
    }
    private val incrementalAnalysis by incrementalAnalysisLazy

    override suspend fun analyze(file: VirtualFile): AnalysisResult =
        KotlinPerf.trace("kt.analyze") {
            val parsed = lastByFile[file.path] ?: return@trace AnalysisResult(file, emptyList())
            KotlinPerf.span("overlay") {
                // cross-file freshness + same-file (the live buffer's own classes)
                refreshOverlay();
                syncFocal(parsed)
            }

            val diagnostics = KotlinPerf.span("semantic") {
                incrementalAnalysis.diagnostics(parsed)
            }
            AnalysisResult(
                file,
                parsed.diagnostics + diagnostics
            )
        }

    fun importFixesAt(file: VirtualFile, offset: Int): List<KotlinImportFix> = features.importFixesAt(file, offset)

    fun implementMembersFix(file: VirtualFile, offset: Int): KotlinImportFix? = features.implementMembersFix(file, offset)

    fun suspendModifierFix(file: VirtualFile, offset: Int): KotlinImportFix? = features.suspendModifierFix(file, offset)

    fun argumentNamesFix(file: VirtualFile, offset: Int): KotlinImportFix? = features.argumentNamesFix(file, offset)

    fun lambdaToReferenceFix(file: VirtualFile, offset: Int): KotlinImportFix? = features.lambdaToReferenceFix(file, offset)

    /** The quick fixes for one of this analyzer's diagnostics; see [KotlinEditorFeatures.diagnosticFixes]. */
    fun diagnosticFixes(file: VirtualFile, code: String, start: Int, end: Int, message: String): List<KotlinImportFix> =
        features.diagnosticFixes(file, code, start, end, message)

    /** The minSdk check's quick fixes (`@RequiresApi`, an `SDK_INT` guard); see [KotlinEditorFeatures.newApiFixes]. */
    fun newApiFixes(file: VirtualFile, offset: Int, level: Int): List<KotlinImportFix> = features.newApiFixes(file, offset, level)

    fun permissionCheckFix(file: VirtualFile, offset: Int, permissions: List<String>, anyOf: Boolean): KotlinImportFix? =
        features.permissionCheckFix(file, offset, permissions, anyOf)

    // --- resolution / inference ---

    /** The file's classes/objects/functions/properties in document order with nesting depth — for the
     *  structure view and sticky scroll headers. Purely syntactic (PSI), so it's safe before the index is ready. */
    /** The last [fileStructure] answer and the text it was built from. The sticky headers and the breadcrumb
     *  both ask after every edit, and the breadcrumb again on every caret move, always for the same text. Kept
     *  per top-level declaration too, so the answer for the next keystroke reads only the declaration the edit
     *  is in, and moves the others' items by the edit's length. */
    private class StructureMemo(
        val path: String,
        val text: String,
        val items: List<StructureItem>,
        val decls: List<KtDeclaration>,
        val itemsByDecl: List<List<StructureItem>>,
    )

    @Volatile
    private var structureMemo: StructureMemo? = null

    override fun fileStructure(file: VirtualFile, text: CharSequence): List<StructureItem> {
        structureMemo?.let { m ->
            if (m.path == file.path && m.text.length == text.length && m.text.contentEquals(text)) return m.items
        }
        // Reuse the editor's own parse when it is of this exact text, instead of parsing again. While typing it
        // is usually a keystroke behind (the breadcrumb asks before analysis catches up), so start from it: a
        // keystroke inside a body reparses only that body instead of the whole file.
        val previous = lastByFile[file.path]?.ktFile
        val ktFile = when {
            previous == null -> KotlinParserHost.parse(file.name, text)
            previous.sourceText.contentEquals(text) -> previous
            else -> KotlinParserHost.reparse(previous, file.name, text)
        }
        val newText = text.toString()
        val decls = ktFile.declarations
        val last = structureMemo?.takeIf { it.path == file.path && it.decls.size == decls.size }
        val diff = last?.let { TextDiff.between(it.text, newText) }
        val itemsByDecl = ArrayList<List<StructureItem>>(decls.size)
        val out = ArrayList<StructureItem>()
        for ((i, d) in decls.withIndex()) {
            val items = (if (last != null && diff != null) carriedStructure(last.decls[i], last.itemsByDecl[i], d, diff) else null)
                ?: ArrayList<StructureItem>().also { collectStructure(d, 0, it) }
            itemsByDecl += items
            out += items
        }
        structureMemo = StructureMemo(file.path, newText, out, decls, itemsByDecl)
        return out
    }

    /** [oldItems], the structure of [oldDecl], moved onto [newDecl] when the edit left the declaration's text
     *  alone; null when it has to be read again. */
    private fun carriedStructure(
        oldDecl: KtDeclaration,
        oldItems: List<StructureItem>,
        newDecl: KtDeclaration,
        diff: TextDiff,
    ): List<StructureItem>? {
        if (oldDecl::class != newDecl::class) return null
        val newStart = newDecl.textRange.startOffset
        val oldStart = diff.oldStartOf(newStart, newDecl.textRange.endOffset) ?: return null
        if (oldDecl.textRange.startOffset != oldStart || oldDecl.textRange.length != newDecl.textRange.length) return null
        val shift = newStart - oldStart
        return if (shift == 0) oldItems else oldItems.map { it.copy(nameOffset = it.nameOffset + shift, endOffset = it.endOffset + shift) }
    }

    private fun collectStructure(decl: KtDeclaration, depth: Int, out: MutableList<StructureItem>) {
        when (decl) {
            is KtEnumEntry -> addStructure(
                decl.name,
                null,
                SymbolKind.ENUM_CONSTANT,
                decl,
                depth,
                out
            )

            is KtClassOrObject -> {
                val kind = when {
                    decl is KtClass && decl.isInterface() -> SymbolKind.INTERFACE
                    decl is KtClass && decl.isEnum() -> SymbolKind.ENUM
                    decl is KtClass && decl.isAnnotation() -> SymbolKind.ANNOTATION_TYPE
                    else -> SymbolKind.CLASS
                }
                addStructure(decl.name, null, kind, decl, depth, out)
                for (m in decl.declarations) collectStructure(m, depth + 1, out)
            }

            is KtNamedFunction -> addStructure(
                decl.name,
                "(${paramTypes(decl.valueParameters)})",
                SymbolKind.METHOD,
                decl,
                depth,
                out
            )

            is KtSecondaryConstructor -> addStructure(
                "constructor",
                "(${paramTypes(decl.valueParameters)})",
                SymbolKind.CONSTRUCTOR,
                decl,
                depth,
                out
            )

            is KtProperty -> addStructure(
                decl.name,
                decl.typeReference?.text,
                SymbolKind.FIELD,
                decl,
                depth,
                out
            )

            else -> {}
        }
    }

    private fun addStructure(
        name: String?,
        detail: String?,
        kind: SymbolKind,
        element: KtElement,
        depth: Int,
        out: MutableList<StructureItem>
    ) {
        val n = name ?: return
        val nameOffset = (element as? KtNamedDeclaration)?.nameIdentifier?.textRange?.startOffset
            ?: element.textRange.startOffset
        out.add(StructureItem(n, detail, kind, nameOffset, element.textRange.endOffset, depth))
    }

    override fun quickDoc(file: VirtualFile, text: CharSequence, offset: Int): QuickDocInfo? =
        features.quickDoc(file, text, offset)

    override fun resolve(node: DomNode): ResolveResult = features.resolve(node)

    override fun scopeAt(file: VirtualFile, offset: Int): Scope {
        val parsed = lastByFile[file.path] ?: return EmptyScope
        val resolver = KotlinResolver(parsed.ktFile, parsed, service)
        return KotlinScope(offset, resolver)
    }

    override fun expectedTypeAt(file: VirtualFile, offset: Int): TypeRef? {
        val parsed = lastByFile[file.path] ?: return null
        return KotlinResolver(parsed.ktFile, parsed, service).expectedTypeAt(offset)
    }

    override fun resolveType(node: DomNode): TypeRef? {
        val kdn = node as? KotlinDomNode ?: return null
        val expr = kdn.psi as? KtExpression ?: return null
        return KotlinResolver(kdn.owner.ktFile, kdn.owner, service).inferType(expr)
    }

    private class KotlinScope(private val offset: Int, private val resolver: KotlinResolver) :
        Scope {
        override val enclosing: Scope? = null
        override fun symbols(filter: SymbolFilter): List<Symbol> {
            val all = resolver.scopeSymbolsAt(offset)
            return if (filter.kinds == null) all else all.filter { it.kind in filter.kinds!! }
        }

        override fun resolve(name: String): ResolveResult =
            resolver.scopeSymbolsAt(offset).firstOrNull { it.name == name }
                ?.let { ResolveResult.Resolved(it) } ?: ResolveResult.Unresolved
    }

    /** Release the symbol service's open jar handles (tied to the analyzer's lifecycle). */
    override fun dispose() {
        if (serviceLazy.isInitialized()) service.close()
    }

    private class EmptyDocument(override val file: VirtualFile) : DocumentSnapshot {
        override val version: Long = 0
        override val text: CharSequence = ""
        override fun length(): Int = 0
    }

    private object EmptyScope : Scope {
        override val enclosing: Scope? = null
        override fun symbols(filter: SymbolFilter): List<Symbol> = emptyList()
        override fun resolve(name: String): ResolveResult = ResolveResult.Unresolved
    }
}

/**
 * A bounded, access-ordered map from file path to its latest parse. Reading an entry refreshes it, so the file
 * on screen (read by every feature on every pass) is never the one evicted. [onEvict] runs for each path that
 * leaves, outside the lock.
 */
private class RecentParses(private val capacity: Int, private val onEvict: (String) -> Unit) {
    private val map = java.util.LinkedHashMap<String, KotlinParsedFile>(16, 0.75f, /* accessOrder = */ true)

    operator fun get(path: String): KotlinParsedFile? = synchronized(map) { map[path] }

    operator fun set(path: String, parsed: KotlinParsedFile) {
        val evicted = synchronized(map) {
            map[path] = parsed
            evictDownTo(capacity)
        }
        evicted.forEach(onEvict)
    }

    /** Keep only the [n] most recently used entries. */
    fun trimTo(n: Int) {
        synchronized(map) { evictDownTo(n) }.forEach(onEvict)
    }

    private fun evictDownTo(n: Int): List<String> {
        if (map.size <= n) return emptyList()
        val out = ArrayList<String>(map.size - n)
        val it = map.keys.iterator()
        while (map.size - out.size > n && it.hasNext()) out += it.next()
        out.forEach { map.remove(it) }
        return out
    }
}
