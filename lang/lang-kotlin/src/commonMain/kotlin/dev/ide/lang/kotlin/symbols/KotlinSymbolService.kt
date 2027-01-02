package dev.ide.lang.kotlin.symbols

import dev.ide.index.ClassNameIndex
import dev.ide.index.ClassNameValue
import dev.ide.index.IndexId
import dev.ide.index.IndexOrigin
import dev.ide.index.IndexQueries
import dev.ide.index.JavaSourceMemberCodec
import dev.ide.index.MemberValue
import dev.ide.index.PackageTypesIndex
import dev.ide.index.PackagesIndex
import dev.ide.index.SubtypeIndex
import dev.ide.index.SubtypeValue
import dev.ide.index.exactAll
import dev.ide.index.fuzzyAll
import dev.ide.index.prefixAll
import dev.ide.kotlin.syntax.psi.KtDeclaration
import dev.ide.kotlin.syntax.psi.KtExpression
import dev.ide.kotlin.syntax.psi.KtFile
import dev.ide.kotlin.syntax.psi.KtNamedFunction
import dev.ide.kotlin.syntax.psi.KtProperty
import dev.ide.lang.completion.PrefixMatcher
import dev.ide.lang.dom.DomNode
import dev.ide.lang.kotlin.KotlinPerf
import dev.ide.lang.kotlin.index.CallableShape
import dev.ide.lang.kotlin.index.KotlinBuiltinCallableIndex
import dev.ide.lang.kotlin.index.KotlinCallableIndex
import dev.ide.lang.kotlin.index.KotlinPackageDeclIndex
import dev.ide.lang.kotlin.index.KotlinSourceCallableIndex
import dev.ide.lang.kotlin.index.PkgDecl
import dev.ide.lang.kotlin.parse.KotlinDomNode
import dev.ide.lang.kotlin.parse.KotlinParsedFile
import dev.ide.lang.kotlin.resolve.KotlinResolver
import dev.ide.lang.kotlin.resolve.approximateEscapingLocalType
import dev.ide.lang.kotlin.resolve.delegatedValueType
import dev.ide.lang.kotlin.resolve.inferType
import dev.ide.lang.resolve.ApiLevel
import dev.ide.lang.resolve.Modifier
import dev.ide.lang.resolve.ApiLevelContext
import dev.ide.lang.resolve.ApiPlatform
import dev.ide.lang.resolve.SourceDocProvider
import dev.ide.lang.resolve.Symbol
import dev.ide.lang.resolve.SymbolKind
import dev.ide.lang.resolve.SymbolOrigin
import dev.ide.lang.resolve.TypeRef
import dev.ide.lang.synthetic.SyntheticClass
import dev.ide.lang.synthetic.SyntheticField
import dev.ide.lang.synthetic.SyntheticMethod
import dev.ide.lang.synthetic.SyntheticModifier
import dev.ide.lang.synthetic.SyntheticTypeKind
import dev.ide.platform.ConcurrentMap
import dev.ide.platform.DeviceMemory
import dev.ide.platform.EngineCanceledException
import dev.ide.platform.Lock
import dev.ide.platform.ThreadLocalValue
import dev.ide.vfs.VirtualFile
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The symbol/type hub. It unifies the two sources, project source (full fidelity, incl. extensions) and
 * classpath binaries (Kotlin via `@Metadata`, Java via bytecode), behind one neutral model, and resolves
 * type names against imports/defaults/same-package/classpath. Implements [KotlinTypeContext] so a
 * [KotlinType]'s `members()`/`supertypes()` route back here.
 *
 * The expensive bits (the source-model build, the classpath extension scan, per-type bytecode reads) are
 * lazy and cached; an edit invalidates the source model via [setOverlay].
 */
/** The severity a `@RequiresOptIn` marker declares — `ERROR` (the Kotlin default) or `WARNING`. */
enum class OptInLevel { WARNING, ERROR }

/** A `@RequiresOptIn` marker annotation ([fqn]) gating an experimental API, at its declared [level]. */
data class OptInMarker(val fqn: String, val level: OptInLevel)

class KotlinSymbolService(
    private val sourceRoots: List<VirtualFile>,
    classpathJars: List<String>,
    /** Optional: powers type-NAME completion (the `java.classNames` index). Members come from bytecode. */
    val index: IndexQueries? = null,
    /** Optional: persists the classpath extension scan across launches. In-memory only if null. */
    cacheDir: String? = null,
    /** Synthetic ("light") classes this module should see (Android `R`/`BuildConfig`, ViewBinding, …),
     *  contributed via `platform.syntheticClass`. The host MUST exclude the Kotlin `<File>Kt` facades — a
     *  Kotlin file references its own top-level declarations directly, not through their Java-facade shape. */
    private val syntheticProvider: () -> List<SyntheticClass> = { emptyList() },
    /** Optional: real parameter names + javadoc/KDoc from attached SOURCES, used to enrich binary symbols
     *  (Java bytecode strips parameter names; neither bytecode nor `@Metadata` carries doc comments). */
    private val sourceDoc: SourceDocProvider = SourceDocProvider.NONE,
    /** FQN prefixes hidden from index-backed type-NAME completion — the Android namespaces for a non-Android
     *  (JVM/console) module, so the shared `java.classNames` index never offers `android.*` to auto-import. */
    private val excludedTypePrefixes: List<String> = emptyList(),
    /** Editor synthetic-member providers (kotlinx.serialization's `serializer()`, …): compiler-plugin-generated
     *  members the parse-only model can't see, folded into a SOURCE class's member enumeration. Contributed via
     *  `platform.kotlinSyntheticMember`; queried lazily so a re-registration is picked up. See
     *  [KotlinSyntheticMemberProvider]. */
    private val syntheticMemberProviders: () -> List<KotlinSyntheticMemberProvider> = { emptyList() },
    /** Optional: members of a currently-OPEN Java SOURCE class ([MemberValue]s keyed by owner FQN, encoded
     *  via [dev.ide.index.JavaSourceMemberCodec]), parsed from its live editor buffer. Non-null return =
     *  "this fqn is a same-project Java source class, use these members" (an UNSAVED edit is visible before it
     *  is saved + reindexed); null = not an open Java buffer, so the save-driven `java.membersByOwner` index
     *  answers instead. A same-project Java source class is never pinned in the session-stable classpath memos:
     *  it is cached against [javaSourceStamp] instead, so both live-buffer and post-save edits show at once. */
    private val javaSourceMemberProvider: (String) -> List<MemberValue>? = { null },
    /** Optional: a stamp that moves whenever the members of a project Java SOURCE class may have changed (an
     *  open buffer's members changed, a buffer closed, a saved `.java` was re-indexed), and stays put for an edit
     *  that leaves them alone (a method body). It keys the Java-source memo and is part of
     *  [externalContentStamp], so a Kotlin file's cached analysis is redone when a Java class it uses changes. */
    private val javaSourceStamp: () -> Long = { 0L },
    /** Optional: the module's API-level context (the Android platform's table, or the JDK's for a JVM module),
     *  for the "Added in API N" / "Since Java N" line of a platform symbol's docs. Null when there is none. */
    private val apiContext: () -> ApiLevelContext? = { null },
) : KotlinTypeContext, AutoCloseable {

    // Kotlin's stdlib is an IMPLICIT dependency of every Kotlin file (like java.lang for Java). Always
    // include it so println/listOf/let/String extensions resolve even when the project never declared a
    // kotlin-stdlib dependency (e.g. an editor-only Kotlin project). Sourced from the bundled jar, never the
    // host runtime; see [BundledKotlinStdlib]. When an [index] is wired (the IDE path) the host adds this same
    // jar to the index scope, so the stdlib's callables/type-shapes come from the persistent index like any
    // other library; [reader] is only consulted when NO index is wired (standalone / tests).
    private val stdlibJar = bundledStdlibJarPath()
    // Paths are strings here, and down in ClasspathReader: `java.nio.file.Path` cannot be named from common
    // code, and a path is a string on every platform that has one.
    private val allJars = (classpathJars + listOfNotNull(stdlibJar)).distinct()
    private val reader = ClasspathReader(allJars, cacheDir)

    // The real Kotlin built-ins (List/Int/String/…) from .kotlin_builtins, preferred over the java mapping.
    // These are NOT `.class` files, so the `kotlin.typeShape` index can't carry them — this stays a (lazy,
    // one-time, content-cached) read of the stdlib jar's `.kotlin_builtins` resources, the language intrinsics.
    private val builtins = BuiltinsReader(allJars)
    private val javaShapeCache = ConcurrentMap<String, Holder<JavaShape>>()

    private class Holder<T>(val value: T?)

    /** A functional type's value-parameter types + result type (see [functionalShape]). */
    class FunctionalShape(
        val parameterTypes: List<TypeRef?>,
        val returnType: TypeRef?,
        val isExtension: Boolean,
        /** The receiver a lambda of this shape has as its implicit `this` — the receiver of an extension
         *  function type (`ColumnScope.() -> Unit`), or the extension receiver of a `fun interface`'s abstract
         *  method (`MeasurePolicy` is `MeasureScope.measure(…)`). Null when the shape provides none. */
        val receiverType: TypeRef? = null,
    )

    @Volatile
    private var overlay: Map<String, String> = emptyMap()
    @Volatile
    private var cachedModel: ModuleSourceModel? = null

    // The file currently being edited, as an already-parsed [SourceFile] (built from the live PSI, no re-parse),
    // OVERRIDING disk/overlay for its path in the model — so a class declared in the buffer being edited resolves
    // its members immediately (same-file freshness), before the file is saved and reindexed. Keyed path+textHash.
    @Volatile
    private var focalSource: SourceFile? = null
    @Volatile
    private var focalKey: Pair<String, Int>? = null

    /** Whether [focalSource] was read from completion's copy of the text [focalKey] names: the one with a marker
     *  spliced in at the caret, whose declarations are not the text's own when the caret is in one's header. */
    private var focalHasMarker = false

    // A monotonic content version per source file, bumped whenever its effective (overlay/focal) text changes.
    // Lets a file's analyze cache detect that a DIFFERENT file it depends on changed — cross-file invalidation
    // (editing a class in one file must refresh a dependent file's diagnostics). Only edited files are tracked.
    private val fileVersions = HashMap<String, Long>()
    private var versionClock = 0L

    // Path -> VirtualFile for every source `.kt` walked into the model, so a cross-file consumer (the Compose
    // preview's reachable-declaration lowering) can re-open the file declaring a reached type/function. Rebuilt
    // alongside the model, so it tracks files added/removed since the last build.
    @Volatile
    private var sourceVfByPath: Map<String, VirtualFile> = emptyMap()

    // Per-file parse cache so a model rebuild reparses ONLY the files whose effective text changed (the one
    // being edited) and reuses every other file's prior parse. Parsing is the dominant cost, so this keeps a
    // cross-file overlay refresh at O(one reparse) instead of O(whole module). Keyed by VirtualFile path; the
    // value is the content hash it was parsed from + the resulting SourceFile (null = parse failed/unreadable).
    private class CachedFile(val hash: Int, val file: SourceFile?)

    private val fileCache = ConcurrentMap<String, CachedFile>()

    // Guards the source model and the per-file version map: the instance monitor these blocks used to take,
    // named, because common Kotlin has no `synchronized`. Reentrant, as a monitor is — [model] is reached
    // from inside a guarded section.
    private val stateLock = Lock()

    // Inferred return type of expression-body declaration with no explicit type (`fun f() = expr`,
    // `val p = expr`) whose initializer the cheap text heuristic [inferInitializerType] couldn't type —
    // computed lazily by resolving the body with a real [KotlinResolver]. Memoized by declaration identity and
    // cleared on a source-model rebuild ([buildModel]); a changed file produces fresh RawCallables, so a stale
    // entry can't survive an edit. [inferringBody] (per-thread) breaks the recursion when a body's type depends
    // (transitively) on its own — self/mutual recursion — which Kotlin itself rejects, so null is safe there.
    // Keyed by declaration IDENTITY, which a plain map gives here: `RawCallable` declares no `equals`, so
    // two callables compare equal only when they are the same object. An identity map was the JVM spelling
    // of that, not a different guarantee.
    private val inferredBodyTypeMemo = ConcurrentMap<RawCallable, Holder<KotlinType>>()
    private val inferringBody = ThreadLocalValue { HashSet<RawCallable>() }

    /**
     * The resolver caches body inference uses for each source file, so the many declarations of one file it
     * types share them: a file's per-file tables (the cast targets and null-checked names its flow analysis
     * walks the whole file for, the symbols of its locals and declarations) used to be rebuilt for EVERY
     * declaration typed, which on a large file is a full tree walk per implicitly typed member. Valid for one
     * source model (a rebuilt model starts over, as [inferredBodyTypeMemo] may) and for one thread: the caches
     * are plain maps, and a completion and an analysis pass can infer bodies on different threads, so a thread
     * other than the one that built them gets fresh caches, as every inference did before.
     *
     * Held HERE, not in a thread-local: a thread-local's value outlives the service on a long-lived thread,
     * and through the model it reaches the service itself, which pinned every analyzer ever made on that
     * thread (the compiler test-data sweep, one analyzer per case, ran out of heap). The thread-local holds
     * only an identity token.
     */
    private class BodyResolverCaches(val thread: Any, val model: ModuleSourceModel, val epoch: Int) {
        val byFile = HashMap<KtFile, dev.ide.lang.kotlin.resolve.KotlinResolverCaches>()
    }

    @Volatile
    private var bodyResolverCaches: BodyResolverCaches? = null

    /** Bumped by [releaseMemory], so the [bodyResolverCaches] start over on next use. */
    @Volatile
    private var bodyCachesEpoch = 0

    private fun bodyResolverCachesFor(owner: KotlinParsedFile): dev.ide.lang.kotlin.resolve.KotlinResolverCaches {
        val thread = THREAD_TOKEN.get()
        val model = model()
        val epoch = bodyCachesEpoch
        val held = bodyResolverCaches
        val current = when {
            held != null && held.thread === thread && held.model === model && held.epoch == epoch -> held
            // Another thread's caches are live: leave them, and use throwaway ones.
            held != null && held.thread !== thread && held.model === model && held.epoch == epoch ->
                return dev.ide.lang.kotlin.resolve.KotlinResolverCaches()
            else -> BodyResolverCaches(thread, model, epoch).also { bodyResolverCaches = it }
        }
        return current.byFile.getOrPut(owner.ktFile) { dev.ide.lang.kotlin.resolve.KotlinResolverCaches() }
    }

    /**
     * How deep [inferReturnFromBody] may nest before it answers "unknown" instead of recursing further.
     *
     * Measured, not chosen: 32 still overflowed the test JVM's stack on a 200-property object, 12 and 4 did
     * not. One level is not one frame -- it spans member enumeration, symbol construction, scope resolution
     * and a PSI walk, twenty-odd frames before the next level starts -- and the editor's own stack is smaller
     * than a test JVM's on Android. A declaration whose type depends on a chain of twelve other inferred
     * declarations is not a thing real code does; a file with a hundred INDEPENDENT ones is, and that case
     * never nests at all.
     */
    private val MAX_BODY_INFERENCE_DEPTH = 12

    // FQNs of source classes with a member whose type is currently being inferred ([inferReturnFromBody]), as a
    // per-thread reference count (a member inference nests into its class's other members). While a class is in
    // here, enumerating ITS OWN members ([ownAndInheritedCached]) sees the in-flight member come back
    // re-entrant-null, so that (partial) list must not be pinned in the session cache — but OTHER classes
    // enumerated during the same inference are complete and stay cached. Scoping the bypass to the owner class
    // (not every source class) keeps member enumeration O(members), not O(members × delegates).
    private val inferringMemberOwners = ThreadLocalValue { HashMap<String, Int>() }

    private fun pushInferringOwner(fqn: String) {
        val m = inferringMemberOwners.get(); m[fqn] = (m[fqn] ?: 0) + 1
    }

    private fun popInferringOwner(fqn: String) {
        val m = inferringMemberOwners.get();
        val n = (m[fqn] ?: 0) - 1
        if (n <= 0) m.remove(fqn) else m[fqn] = n
    }

    private fun isInferringOwner(fqn: String): Boolean =
        inferringMemberOwners.get().containsKey(fqn)

    // Per-receiver-FQN memo of the (recursively-walked) Kotlin supertype chain — the expensive part of
    // `extensionsFor`/`supertypesOf`, recomputed on every member-access keystroke otherwise. Split by origin:
    // a classpath/builtin type's chain CANNOT depend on project source (the classpath can't extend your code),
    // so it's stable for the session; only a SOURCE type's chain can change on an edit. Keeping the classpath
    // memo across edits is the win for Compose (its deep `Modifier`/`MaterialTheme`/… chains stay warm).
    private val classpathSupertypeMemo = ConcurrentMap<String, List<String>>()
    @Volatile
    private var sourceSupertypeMemo = ConcurrentMap<String, List<String>>()

    // Per-(sub → super) memo of a type's parameterized instantiation of a supertype, expressed as a TEMPLATE
    // in the sub type's own type-parameter refs (arg-independent, so a receiver's actual args substitute in per
    // call). Keyed "sub\u0000super"; a genuine non-supertype is not cached (rare — the receiver's extension set
    // only carries extensions whose declared receiver IS a supertype). Powers [receiverSupertypeArgs].
    private val supertypeArgTemplateMemo = ConcurrentMap<String, List<TypeRef>>()

    // The same template memo for a SOURCE sub type, dropped with the other source memos: its chain — and the
    // arguments it passes up — changes on edit. A classpath sub type cannot reach project source (the classpath
    // can't extend your code), so its template stays in the session-stable map above.
    @Volatile
    private var sourceSupertypeArgTemplateMemo = ConcurrentMap<String, List<TypeRef>>()

    // Per-(receiver-target, name-prefix) memo of the classpath extension-index query. Like the classpath
    // supertype memo, this is session-stable: the persistent `kotlin.callables` index can't gain a project
    // extension (the classpath can't extend your code), and any re-index rebuilds this whole service. The
    // bare-dot (empty-prefix) query pulls the entire `kotlin.Any` bucket — ~0.6ms at Compose scale — and was
    // re-run on every keystroke; caching it makes a repeat query free. Holds the index portion only (the
    // stdlib scan + source extensions + per-receiver type-arg binding are applied fresh by the caller).
    private val classpathExtMemo = ConcurrentMap<String, List<KotlinSymbol>>()

    // Per-(receiver-fqn, member-name) memo of the same-named-member lookup for a CLASSPATH receiver type,
    // session-stable for the same reason. The diagnostics pass's unresolved-member check probes the same
    // receiver+name repeatedly (every `s.uppercase()`, `modifier.padding`, …), and it only needs the members'
    // existence + isExtension + import identity (all type-argument-independent), so the unbound result is cached.
    private val checkMembersMemo = ConcurrentMap<String, List<KotlinSymbol>>()

    // Per-(type-fqn, name-prefix) memo of a TYPE's companion-object members — `MaterialTheme.colorScheme`,
    // `Arrangement.spacedBy`, `Color.Transparent`. The diagnostics pass + member/expected-type completion probe
    // the same `Type.` companion repeatedly; for a CLASSPATH type the companion's shape is session-stable.
    private val companionMembersMemo = ConcurrentMap<String, List<KotlinSymbol>>()

    // Per-fqn memo of a mapped JVM type's STATIC members (`java.lang.String` → `valueOf`/`format`/`join`,
    // `java.lang.Integer` → `parseInt`). A JVM type named by its Java FQN maps to a Kotlin classifier whose API
    // omits these statics, so [ownAndInherited] (which walks the mapped Kotlin type) drops them; this reads them
    // back from the real bytecode shape. Session-stable like the sibling classpath memos (dropped on build-start).
    private val mappedStaticsMemo = ConcurrentMap<String, List<KotlinSymbol>>()

    // Per-fqn memo of "does this classpath BINARY type exist?" (the [typeShape] presence half of [isKnownType]),
    // probed per name reference by the unresolved-member/-type checks. Binary existence is session-stable; the
    // SOURCE-class half stays uncached (a Java class added mid-edit must resolve without a rebuild).
    private val classpathTypeExistsMemo = ConcurrentMap<String, Boolean>()

    // Per-fqn memo of the classpath type SHAPE and the Kotlin built-in shape — the two disk-segment `exact`
    // queries behind [typeShape] / [builtinShape]. Session-stable for the same reason as the sibling classpath
    // memos, and — the point — the MISS is cached too: [resolveTypeName]'s star-import loop probes
    // `<pkg>.<Name>` once per default-imported package for every simple name that isn't a type (i.e. every
    // ordinary call/member name in a file), and a miss costs a segment probe per artifact. Empty-Optional =
    // "queried, not there", so the second such probe of a name is a map lookup.
    private val classpathShapeMemo = ConcurrentMap<String, Holder<TypeShape>>()
    private val builtinShapeMemo = ConcurrentMap<String, Holder<TypeShape>>()

    /** A package's top-level classifiers by simple name, for [libraryClassifier]. Its index query returns EVERY
     *  declaration of the package and decodes them all to find one name, and [aliasedShape] asks once for each
     *  name [typeShape] misses: every partially typed identifier, probed against each default-imported
     *  package, so a per-name memo never hit (~25 MB per 30 s of typing on a device profile). Per package, a
     *  new name is a map lookup. */
    private val libraryClassifiersMemo = ConcurrentMap<String, Map<String, PkgDecl>>()

    /** Key for [typeNameMemo]: a simple/qualified type name, resolved in one file scope ([FileContext.scopeKey])
     *  and one enclosing-class chain. A small allocation per lookup, but every field's `hashCode` is a cached
     *  String hash, so the probe is far cheaper than the resolution it replaces. */
    private class TypeNameKey(val scope: String, val enclosing: String?, val name: String) {
        override fun hashCode(): Int =
            (scope.hashCode() * 31 + (enclosing?.hashCode() ?: 0)) * 31 + name.hashCode()

        override fun equals(other: Any?): Boolean =
            other is TypeNameKey && name == other.name && enclosing == other.enclosing && scope == other.scope
    }

    // Memo of [resolveTypeName] — the single most-called resolution entry point (60-odd call sites across the
    // checks, the highlighter and every resolution phase), and previously uncached, so the same name was walked
    // through the whole import/package/star-import/nested chain once per REFERENCE rather than once per name.
    // Its inputs are the file scope, the enclosing class chain, the source model, the synthetic classes and the
    // classpath index, so it is dropped exactly where those change: with the source memos in [setOverlay] /
    // [syncFocal], in [synthetic] when the provider swaps its list, and on an index (re)build via
    // [classpathCacheUsable]. Optional-wrapped so the (rare) null answer is memoized too.
    @Volatile
    private var typeNameMemo = ConcurrentMap<TypeNameKey, Holder<String>>()

    // Memo of [typeFromText], on the same key and dropped at exactly the same points as [typeNameMemo].
    @Volatile
    private var typeTextMemo = ConcurrentMap<TypeNameKey, Holder<KotlinType>>()

    // Names [isKnownType] found in no index as a project Java source class. Dropped with [typeNameMemo], whose
    // answers already depend on the same source index, so a class added mid-edit is seen at the same point.
    @Volatile
    private var sourceTypeMissMemo = ConcurrentMap<String, Boolean>()

    // Per-fqn memo of a type's FULL own+inherited member list (the recursive [ownAndInherited] walk) — the
    // dominant editor cost on a member-heavy file (every `view.x`, `canvas.drawBitmap`, `bmp.width` otherwise
    // re-walks the whole View/Canvas/Bitmap member+supertype closure). Only the UNBOUND (no-type-args) list is
    // cached, keyed by fqn: a member's name/kind/existence is type-argument-independent (same rationale as
    // [checkMembersMemo]); a generic receiver (`Box<String>`) bypasses the memo and binds fresh. Split by
    // origin like the supertype memo — a classpath type's members can't change without a re-index (session-
    // stable, dropped on build-start via [classpathCacheUsable]); a SOURCE type's change on edit.
    private val classpathOwnMembersMemo = ConcurrentMap<String, List<KotlinSymbol>>()

    // The same member lists bound to a generic receiver's plain type arguments (see [boundMembersCached]).
    private val classpathBoundMembersMemo = ConcurrentMap<String, List<KotlinSymbol>>()

    // The same member lists for a project Java SOURCE class, which an edit can change, so each entry carries the
    // [javaSourceStamp] it was computed under and is served only while the stamp is unchanged. Keys are the
    // sibling memo's key behind a tag naming that memo.
    private val javaSourceMemo = ConcurrentMap<String, Pair<Long, List<KotlinSymbol>>>()

    // A project Java SOURCE class's [TypeShape] ([javaSourceShape]) and supertype closure, under the same stamp.
    private val javaSourceShapeMemo = ConcurrentMap<String, Pair<Long, Holder<TypeShape>>>()
    private val javaSourceSupertypeMemo = ConcurrentMap<String, Pair<Long, List<String>>>()

    @Volatile
    private var javaSourceMemoStamp = Long.MIN_VALUE

    /** The current [javaSourceStamp]. When it moved, drop what was computed from Java source under the old one:
     *  [javaSourceMemo], and the source members memo, since a Kotlin class can inherit from a Java source class. */
    private fun syncJavaSourceStamp(): Long {
        val stamp = javaSourceStamp()
        if (stamp != javaSourceMemoStamp) {
            javaSourceMemo.clear()
            javaSourceShapeMemo.clear()
            javaSourceSupertypeMemo.clear()
            sourceOwnMembersMemo = ConcurrentMap()
            javaSourceMemoStamp = stamp
        }
        return stamp
    }

    /**
     * [memo]'s entry for [key], else [compute]d and cached: in [memo] for a classpath type, or in [javaSourceMemo]
     * against the current stamp for a project Java source class ([fqn]). The [isJavaSourceType] probe runs only on
     * a miss.
     */
    private fun memoizedMembers(
        memo: ConcurrentMap<String, List<KotlinSymbol>>,
        tag: Char,
        key: String,
        fqn: String,
        compute: () -> List<KotlinSymbol>,
    ): List<KotlinSymbol> {
        memo[key]?.let { return it }
        val stamp = syncJavaSourceStamp()
        val javaKey = "$tag|$key"
        javaSourceMemo[javaKey]?.let { if (it.first == stamp) return it.second }
        val result = compute()
        if (isJavaSourceType(fqn)) javaSourceMemo[javaKey] = stamp to result else memo[key] = result
        return result
    }
    @Volatile
    private var sourceOwnMembersMemo = ConcurrentMap<String, List<KotlinSymbol>>()

    // Per-name memo of [topLevelByName]'s two DISK-SEGMENT-backed callable-index scans (library + Kotlin
    // builtins). These are the `Segment.exact` queries a CPU trace showed being re-run once per node of the
    // deep call/overload-inference recursion on a Compose file (every `Text`/`Column`/`remember` re-queried
    // per inference step) — a segment-read storm that pegged CPU and churned the heap. Session-stable exactly
    // like the sibling classpath memos (dropped on a (re)build via [classpathCacheUsable]); the PROJECT-SOURCE
    // callable query stays live (in-memory + edit-sensitive), so a source top-level edit is still seen at once.
    private val topLevelLibMemo = ConcurrentMap<String, List<KotlinSymbol>>()
    private val topLevelBuiltinMemo = ConcurrentMap<String, List<KotlinSymbol>>()

    // Tracks the index's last-seen build state so the classpath memos above are dropped the moment a (re)build
    // STARTS — a rebuilt index can carry different members/extensions (a dependency was added), and a query
    // mid-build sees only a partial index, so partial results must never be cached.
    @Volatile
    private var extMemoBuilding = false

    // The finished build the classpath memos were filled against. Watching for a build START (above) is not
    // enough on its own: it only works when some query happens to run WHILE the build does. A dependency added
    // to a fresh project shows the gap: this service is recreated with the new jars, a background analysis
    // queries it at once against the index's previous, settled build (which doesn't have them yet) and caches
    // the misses (`Text` is not a library function), and then the index rebuilds with nobody asking. Every
    // later query sees `building == false` both times and keeps serving the misses: a Compose template's
    // preview said `unresolved/ambiguous call Text (candidates=0)` for good, "Rebuild preview" included.
    @Volatile
    private var memoBuild: dev.ide.index.IndexBuildStats? = null

    /**
     * The wired [index] when it can be trusted to ANSWER a classpath query, else null — which routes the query
     * to the live classpath reader, the same source a standalone/test run uses.
     *
     * It is withheld in exactly one state: the index has SETTLED ([IndexStatus.settled] — a build ran to its
     * end) without becoming [IndexStatus.ready]. That is a real, reachable state, not a hypothetical: the
     * builder publishes `ready = skipped == 0 && missing == 0`, so one skipped artifact or one unbuilt segment
     * leaves a permanently partial index. Its misses are then meaningless, and the Compose preview deliberately
     * proceeds on a settled-but-partial index rather than wedge on "Preparing" forever — so those misses
     * reached the user as a wall of "unresolved" on ordinary library calls (`Column` → `candidates=0` in a
     * two-line file, with `Text` from a neighbouring artifact resolving fine). The JDT name environment already
     * keeps probing the classpath when the index isn't ready; this is the Kotlin side of the same rule.
     *
     * The two states that look similar and must NOT fall back:
     *  - **Still building.** Partial answers there are progressive by design, and a live jar scan per miss on a
     *    slow device is exactly the cost the index exists to remove.
     *  - **Never built.** A probe would duplicate the build that is about to run, at cold start, where it hurts
     *    most.
     */
    private val queryIndex: IndexQueries?
        get() = index?.takeIf { val s = it.status; !(s.settled && !s.ready) }

    /** The session-stable classpath memos, which only an index (re)build otherwise empties. */
    private val classpathMemos: List<ConcurrentMap<*, *>> get() = listOf(
        classpathExtMemo, checkMembersMemo, companionMembersMemo, mappedStaticsMemo, classpathTypeExistsMemo,
        classpathOwnMembersMemo, classpathBoundMembersMemo, classpathSupertypeMemo, supertypeArgTemplateMemo, topLevelLibMemo,
        topLevelBuiltinMemo, classpathShapeMemo, builtinShapeMemo, javaShapeCache, libraryClassifiersMemo,
    )

    /** Bumped every time the classpath memos are dropped, i.e. whenever what a library lookup answers may have
     *  changed. Folded into [externalContentStamp], so the analyzer's per-file resolver caches (which memoize
     *  call targets resolved THROUGH these lookups) are dropped with them instead of serving the old answers. */
    @Volatile
    private var classpathEpoch = 0L

    private fun clearClasspathMemos() {
        classpathEpoch++
        for (m in classpathMemos) m.clear()
        typeNameMemo = ConcurrentMap()
        typeTextMemo = ConcurrentMap()
        sourceTypeMissMemo = ConcurrentMap()
    }

    /**
     * Most entries a single session memo may hold before it is emptied and refilled on demand. The classpath
     * memos are keyed by every name and type the session resolves, and a long session over a large classpath
     * would otherwise only ever grow them. Emptying (rather than evicting one entry) keeps the hot lookup a
     * plain map read; the refill costs a few cold resolutions, once.
     */
    private val memoCap = DeviceMemory.pick(normal = 16_384, low = 4_096)

    /** Empty any memo past [memoCap]. Checked once per edit ([setOverlay] / [syncFocal]), not per lookup. */
    private fun trimMemos() {
        for (m in classpathMemos) if (m.size > memoCap) m.clear()
        if (inferredBodyTypeMemo.size > memoCap) inferredBodyTypeMemo.clear()
        if (typeTextMemo.size > memoCap) typeTextMemo = ConcurrentMap()
        if (sourceTypeMissMemo.size > memoCap) sourceTypeMissMemo = ConcurrentMap()
    }

    /**
     * Drop every session memo and the decoded classpath data, because the system is short of memory. The
     * source model and its per-file parses stay: rebuilding those means re-reading every source file, and
     * correctness never depended on the memos, only speed.
     */
    fun releaseMemory() {
        clearClasspathMemos()
        sourceExtReceiverMemo = null
        bodyCachesEpoch++
        inferredBodyTypeMemo.clear()
        stateLock.withLock {
            sourceSupertypeMemo = ConcurrentMap()
            sourceSupertypeArgTemplateMemo = ConcurrentMap()
            sourceOwnMembersMemo = ConcurrentMap()
        }
        reader.releaseMemory()
    }

    /** True when the classpath memos are safe to use: clears them on a (re)build start, never caches mid-build. */
    private fun classpathCacheUsable(idx: IndexQueries): Boolean {
        val status = idx.status
        val building = status.building
        if (building && !extMemoBuilding) clearClasspathMemos()
        extMemoBuilding = building
        // A build that ran unobserved still publishes new stats when it ends. Drop the memos when it changed the
        // classpath (indexed something new, or a different set size); a plain resync over the same artifacts,
        // the frequent case while typing, keeps them.
        val stats = status.stats
        if (!building && stats != null && stats !== memoBuild) {
            val previous = memoBuild
            memoBuild = stats
            if (previous != null && (stats.artifactsBuilt > 0 || stats.artifacts != previous.artifacts)) clearClasspathMemos()
        }
        // Not ready ⇒ queries return PARTIAL results (whatever segments are open) for progressive completion;
        // those must never enter the session memos or they'd keep serving the partial view after the build.
        // A SETTLED-but-partial index is the exception: [queryIndex] withholds it, so the answers being cached
        // there come from the live reader over jars that cannot change under us — as session-stable as a ready
        // index, and the state where re-reading bytecode per lookup would hurt most.
        return !building && (status.ready || status.settled)
    }

    /**
     * "Dumb mode" gate for RESOLUTION-driven negative conclusions (the unresolved-symbol diagnostics): until
     * the classpath index is [IndexStatus.ready] a miss can't be told apart from a not-yet-indexed symbol.
     * COMPLETION no longer blacks out behind this — the list queries ([extensionsFor], [topLevelCallables],
     * [typeNamesByPrefix]) answer progressively from whatever segments are already open while the build runs
     * (never a live jar scan; partial answers stay out of the session memos via [classpathCacheUsable]).
     * The type-SHAPE lookups ([typeShape]/[builtinShape]) stay gated: they feed inference whose consumers
     * would turn a partial supertype chain into false mismatch errors. With no index wired (standalone /
     * tests) there is no other source, so the live reader IS the classpath and this is always true.
     */
    fun classpathReady(): Boolean = index?.status?.ready ?: true

    /**
     * Whether the classpath index is STILL BUILDING (vs. done — whether it finished complete or partial). A
     * finished-but-partial index (a jar was skipped or a segment isn't built) never flips [classpathReady] to
     * true, but resolution still answers progressively from the open segments, so a consumer that only needs
     * "the build is no longer running" (the Compose preview, which must stop waiting once indexing settles rather
     * than wedge forever on a partial index) gates on this instead. No index wired ⇒ nothing is building.
     */
    fun classpathIndexBuilding(): Boolean = index?.status?.building == true

    /** Whether [fqn] is a compiled class on this module's CLASSPATH (library/SDK type). The gate for offering a
     *  decompiled "go to declaration/type" when no project source declares it. Cheap: one classpath lookup. */
    fun isClasspathType(fqn: String): Boolean = reader.classBytes(fqn) != null

    // ---- opt-in (@RequiresOptIn / experimental API) --------------------------------------------------------

    /** Level → not-null Optional so a "not a marker" answer is cached too. */
    private val optInLevelCache = ConcurrentMap<String, Holder<OptInLevel>>()
    private val optInScanCache = ConcurrentMap<String, Holder<KotlinOptIn.OptInScan>>()

    /** The opt-in [OptInLevel] of annotation class [annotationFqn] IF it is a `@RequiresOptIn` marker (source
     *  or library), else null. Cached. This is what turns "is this annotation experimental?" into a decision. */
    fun optInLevelOf(annotationFqn: String): OptInLevel? =
        optInLevelCache.getOrPut(annotationFqn) {
            val fromSource = model().classByFqn[annotationFqn]?.optInLevel
            val level = fromSource ?: reader.classBytes(annotationFqn)?.let { KotlinOptIn.scan(it)?.requiresOptInLevel }
            Holder(level?.let { if (it == "WARNING") OptInLevel.WARNING else OptInLevel.ERROR })
        }.value

    /** The ASM opt-in scan of library class [classFqn]'s bytecode (annotations on the class + its methods),
     *  cached. Null for a source class / one not on the classpath. */
    private fun optInScanOf(classFqn: String): KotlinOptIn.OptInScan? =
        optInScanCache.getOrPut(classFqn) {
            Holder(reader.classBytes(classFqn)?.let { KotlinOptIn.scan(it) })
        }.value

    /** The `@RequiresOptIn` markers that gate USE of [target] — those placed on the declaration itself, plus
     *  those on its declaring class (an experimental type makes its members experimental). Empty when [target]
     *  is not experimental or nothing can be decided (sound: the usage check then reports nothing). */
    fun optInMarkersOf(target: KotlinSymbol): List<OptInMarker> {
        val candidates = LinkedHashSet<String>()
        // The declaration's own annotations: source symbols carry them directly; a library symbol's are read
        // lazily from bytecode (by the demangled member name — value-class mangling is normalized in the scan).
        candidates += target.annotationFqns
        val owner = target.declaringClassFqn
        if (owner != null && !target.origin.fromSource) {
            optInScanOf(owner)?.let { scan ->
                candidates += scan.classAnnotations
                scan.methodAnnotations[target.name]?.let { candidates += it }
                if (target.kind == dev.ide.lang.resolve.SymbolKind.FIELD) {
                    scan.methodAnnotations["get" + target.name.replaceFirstChar { c -> if (c.isLowerCase()) c.titlecase() else c.toString() }]
                        ?.let { candidates += it }
                }
            }
        }
        // The declaring class's own markers (source path — a library owner's class markers are added above).
        if (owner != null && target.origin.fromSource) candidates += optInMarkerFqnsOfType(owner)
        return candidates.mapNotNull { fqn -> optInLevelOf(fqn)?.let { OptInMarker(fqn, it) } }
    }

    /** The `@RequiresOptIn` markers annotating TYPE [fqn] (an experimental class/interface). */
    fun optInMarkersOfType(fqn: String): List<OptInMarker> =
        optInMarkerFqnsOfType(fqn).mapNotNull { a -> optInLevelOf(a)?.let { OptInMarker(a, it) } }

    /** The annotation FQNs on class [fqn] (source model or library bytecode), unfiltered by marker-ness. */
    private fun optInMarkerFqnsOfType(fqn: String): List<String> =
        model().classByFqn[fqn]?.annotationFqns ?: optInScanOf(fqn)?.classAnnotations ?: emptyList()

    /** The library type (in [typeFqn]'s hierarchy) that declares an `internal` member/property named [name],
     *  or null. Lets the unresolved-member check report the precise INVISIBLE_REFERENCE ("it is internal") for
     *  a library-internal access instead of a bare "unresolved reference". A SOURCE type is never a hit — its
     *  `internal` is same-module and therefore accessible. Only consulted on the already-unresolved path. */
    fun invisibleInternalMemberOwner(typeFqn: String, name: String): String? {
        if (model().classByFqn.containsKey(typeFqn)) return null
        for (t in listOf(typeFqn) + kotlinSupertypesMemo(typeFqn)) {
            if (model().classByFqn.containsKey(t)) continue // a source supertype: its internal is accessible
            val decoded = reader.decoded(t, this) ?: continue
            if (decoded.ownMembers.any { it.name == name && it.isInternal }) return t
        }
        return null
    }

    /** Whether [fqn] is a Kotlin BUILT-IN type (`kotlin.collections.List`, `kotlin.Int`, `kotlin.String`, …):
     *  declared in the stdlib's `.kotlin_builtins`, with NO `.class` file. Navigable via a reconstructed
     *  declaration stub ([builtinShapeFor]) rather than a bytecode decompile. */
    fun isBuiltinType(fqn: String): Boolean =
        builtinShape(fqn) != null || fqn in Builtins.DEFAULT_SIMPLE_TYPES.values

    /** The decoded shape of a Kotlin BUILT-IN type [fqn] (members, supertypes, type parameters + variances),
     *  or null when [fqn] is not a built-in (or the index isn't ready yet). The public seam for rendering a
     *  read-only "go to declaration" stub of a built-in that has no bytecode to decompile. */
    fun builtinShapeFor(fqn: String): TypeShape? = builtinShape(fqn)

    /**
     * Replace the live editor buffers (VirtualFile path → text) the source model overlays on top of disk, so
     * cross-file completion/resolution/diagnostics see UNSAVED edits in other open files. Diffs against the
     * current overlay and invalidates only the files whose effective text actually changed (a no-op when none
     * did), so the steady-state per-keystroke cost is one file's reparse, not the whole module's.
     */
    fun setOverlay(map: Map<String, String>) {
        stateLock.withLock {
            val old = overlay
            if (map == old) return@withLock // identical content → the model already reflects it
            // Files whose effective text changed: present on only one side, or on both with differing text. A
            // path that LEFT the overlay reverts to its disk content, so drop its cache too (model() re-reads).
            val changed = HashSet<String>()
            for ((p, t) in map) if (old[p] != t) changed += p
            for (p in old.keys) if (p !in map) changed += p
            overlay = map
            // The focal file's buffer is the one being typed in, and the model never reads it from the overlay:
            // it takes the live [focalSource] instead, and [syncFocal] decides what that edit invalidates.
            // Treating it as changed here would drop the model and every source memo on each keystroke.
            focalKey?.first?.let { focalPath ->
                if (focalSource != null && changed.remove(focalPath)) fileCache.remove(focalPath)
            }
            if (changed.isEmpty()) return@withLock
            changed.forEach { fileCache.remove(it); fileVersions[it] = ++versionClock }
            cachedModel = null
            bodyMemoStale = true
            sourceSupertypeMemo =
                ConcurrentMap() // only SOURCE chains can change; classpath memo stays warm
            sourceSupertypeArgTemplateMemo = ConcurrentMap()
            sourceOwnMembersMemo =
                ConcurrentMap() // a source type's members change on edit; classpath memo stays warm
            typeNameMemo = ConcurrentMap() // a name can now resolve to a different (source) class
            typeTextMemo = ConcurrentMap()
            sourceTypeMissMemo = ConcurrentMap()
            trimMemos()
        }
    }

    /**
     * Register the file currently being analyzed as the model's FOCAL source — built from its live PSI (via
     * [build], called only when the path+hash key changed, so it reuses the parse the editor already has). It
     * OVERRIDES the disk/overlay version of its path in the model, so a class/member declared in the buffer
     * being edited resolves immediately (same-file freshness), even before the file is saved/indexed. Keyed by
     * (path, textHash): a repeated query on unchanged text is a no-op.
     *
     * [withMarker] is completion's call. It builds from a copy of that text with a marker at the caret, and in a
     * declaration's header the marker is part of the declaration: `class Point constructor|(val x: Int)` reads
     * as a class with no constructor. Completion is content with a file already registered for the text, but a
     * caller that read the text itself is not content with completion's copy: on a keystroke completion comes
     * first, and the analysis after it reported `Point(1).x` as unresolved in a file with nothing wrong in it.
     * The rebuild this costs is a carried-over one, and with the caret in a body (the usual place) the
     * declarations come out the same, so the memos below are kept.
     */
    fun syncFocal(path: String, textHash: Int, withMarker: Boolean = false, build: () -> SourceFile?) {
        stateLock.withLock {
            if (focalKey == path to textHash && (withMarker || !focalHasMarker)) return@withLock
            val previous = focalSource.takeIf { focalKey?.first == path }
            val next = runCatching { build() }.getOrNull()
            focalSource = next
            focalKey = path to textHash
            focalHasMarker = withMarker
            // The model always takes the new focal file: its declarations point into the new tree, and body
            // inference reads through those pointers.
            cachedModel = null
            if (previous != null && next != null && sameDeclarations(previous, next)) {
                // The edit changed no declaration (a keystroke inside a body). Every source memo keyed by NAME
                // (type names, supertype chains, supertype arguments) still holds, and so does every other file's
                // analysis, so neither is dropped. What goes is what points into the old tree: the source member
                // lists (a subclass elsewhere inherits this file's members) and this file's inferred body types.
                forgetDeclarationsOf(previous)
                return@withLock
            }
            fileVersions[path] =
                ++versionClock // the focal file's content changed (matters to files depending on it)
            bodyMemoStale = true
            sourceSupertypeMemo =
                ConcurrentMap() // only SOURCE chains can change; classpath memo stays warm
            sourceSupertypeArgTemplateMemo = ConcurrentMap()
            sourceOwnMembersMemo =
                ConcurrentMap() // a source type's members change on edit; classpath memo stays warm
            typeNameMemo = ConcurrentMap() // a name can now resolve to a different (source) class
            typeTextMemo = ConcurrentMap()
            sourceTypeMissMemo = ConcurrentMap()
            trimMemos()
        }
    }

    /** Drop the memo entries that point into [file]'s old tree (see [syncFocal]). */
    private fun forgetDeclarationsOf(file: SourceFile) {
        for (rc in file.topLevel) inferredBodyTypeMemo.remove(rc)
        for (rc in file.extensions) inferredBodyTypeMemo.remove(rc)
        for (c in file.classes) {
            for (rc in c.members) inferredBodyTypeMemo.remove(rc)
            for (rc in c.constructors) inferredBodyTypeMemo.remove(rc)
        }
        sourceOwnMembersMemo = ConcurrentMap()
    }

    /** Set when a model rebuild may carry changed declarations, so [buildModel] must drop every inferred body
     *  type; a rebuild after a body-only focal edit keeps them (see [syncFocal]). */
    @Volatile
    private var bodyMemoStale = true

    /** A stamp over the content versions of every edited source file EXCEPT [exceptPath] — so a file's analyze
     *  cache can tell that a DIFFERENT file (a cross-file dependency) changed and invalidate itself, while its
     *  OWN edits (excluded here, handled by the per-declaration text diff) don't force a full re-analyze. */
    fun externalContentStamp(exceptPath: String): Long {
        // Read outside [stateLock]: the host may parse an open Java buffer to answer.
        val java = javaSourceStamp()
        // The classpath counts as external content too. A dependency that finished indexing changes what `Text`
        // resolves to without touching any source, and the per-file resolver caches keyed on this stamp had
        // memoized the miss: a new Compose project's preview said `Text (candidates=0)` for the rest of the
        // session. The memo check runs first because it is lazy (it notices a finished rebuild on the next
        // lookup), and a pass reusing its old resolver caches would otherwise never make that lookup.
        queryIndex?.let { classpathCacheUsable(it) }
        return stateLock.withLock { kotlinContentStamp(exceptPath) * 31L + java } * 31L + classpathEpoch
    }

    private fun kotlinContentStamp(exceptPath: String): Long {
        var h = 0L
        for ((p, v) in fileVersions) if (p != exceptPath) h =
            h * 1_000_003L + (p.hashCode().toLong() * 31L + v)
        return h
    }

    private fun model(): ModuleSourceModel =
        cachedModel ?: stateLock.withLock {
            cachedModel ?: buildModel().also { cachedModel = it }
        }

    /** Aggregate the per-file [SourceFile]s into the module model, reusing unchanged files' cached parses and
     *  reparsing only those whose effective (overlay-or-disk) text changed since the last build. */
    private fun buildModel(): ModuleSourceModel {
        if (bodyMemoStale) {
            inferredBodyTypeMemo.clear() // a rebuilt model may carry edited declarations; re-infer on demand
            bodyMemoStale = false
        }
        val ov = overlay
        val focal = focalSource
        val focalPath = focalKey?.first
        val files = ArrayList<SourceFile>()
        val vfByPath = HashMap<String, VirtualFile>()
        val seen = HashSet<String>()
        // The focal file's LIVE version is appended below — skip its disk/overlay copy so it isn't read twice
        // (and so a not-yet-saved focal file, absent from disk, still contributes its declarations).
        if (focal != null && focalPath != null) seen.add(focalPath)
        for (vf in sourceKtFiles()) {
            if (seen.add(vf.path)) {
                vfByPath[vf.path] = vf
                sourceFileFor(vf, ov)?.let(files::add)
            } else if (vf.path == focalPath) {
                // The focal file is excluded from the disk-walk SourceFile above (its LIVE version is appended
                // below via `files.add(focal)`), but its VirtualFile must still be registered here — otherwise
                // previewSourceFile() can't resolve it as a cross-file preview dependency. Concretely: previewing
                // file A which calls a top-level helper declared in file B fails with "no source function"
                // whenever B is the focal file (e.g. the user visited B, then switched back to A and the preview
                // re-rendered before A was re-analyzed and made focal). The model already carries B's declarations
                // (via the focal SourceFile), so without this the lookup FINDS the declaration but can't produce a
                // PreviewSourceFile for it, silently dropping it from the cross-file expansion.
                vfByPath[vf.path] = vf
            }
        }
        if (focal != null) files.add(focal)
        sourceVfByPath = vfByPath
        return ModuleSourceModel(files)
    }

    /** A project-source `.kt` file plus the text the preview should lower (the live overlay buffer when the file
     *  is open and edited, else its disk content) — what cross-file Compose-preview lowering re-opens. */
    class PreviewSourceFile(val file: VirtualFile, val text: String)

    private fun previewSourceFile(path: String?): PreviewSourceFile? {
        if (path == null) return null
        model() // ensure sourceVfByPath is populated for this overlay generation
        val vf = sourceVfByPath[path] ?: return null
        val text =
            overlay[path] ?: runCatching { vf.readText().toString() }.getOrNull() ?: return null
        return PreviewSourceFile(vf, text)
    }

    /** The source file declaring top-level type [fqn] (or, failing an exact FQN match, one whose SIMPLE name
     *  matches — a constructor callee carries only the simple name), or null when no project source declares it
     *  (a library/synthetic type). For cross-file Compose-preview lowering. */
    fun sourceFileDeclaringType(fqn: String): PreviewSourceFile? {
        val m = model()
        val raw = m.classByFqn[fqn]
            ?: m.classByFqn.values.firstOrNull { it.simpleName == fqn.substringAfterLast('.') }
        return previewSourceFile(raw?.ctx?.path)
    }

    /** The source files declaring a top-level CALLABLE named [name] — a function (INCLUDING a top-level
     *  extension function, which a preview may call cross-file: `"x".shout()` where `fun String.shout()` lives in
     *  a sibling file) OR a non-extension top-level property — for cross-file preview lowering. A property read
     *  lowers to a `name/0` TOP_LEVEL source call (its synthetic zero-arg getter), so a preview referencing a
     *  `val` defined in another file (e.g. a theme color `Purple80`) must follow it here too. An extension
     *  PROPERTY stays excluded (its read routes through its receiver type, not this by-name lookup). Distinct by
     *  path. */
    fun sourceFilesDeclaringFunction(name: String): List<PreviewSourceFile> {
        val m = model()
        // `topLevel` holds NON-extension callables (functions + properties); extension callables live in a
        // separate `extensions` list, so an extension FUNCTION must be looked up there too, and an extension
        // PROPERTY as well: the preview lowers a valued one to a synthetic `name/0` getter, and the cross-file
        // expander asks for it by name when a merged function reads it (JetNews's `PostScreen` → `PostContent`
        // → `private val ColorScheme.codeBlockBackground`); excluded, it was "called but wasn't lowered".
        val candidates = m.topLevel.asSequence().filter { it.name == name } +
                m.extensions.asSequence().filter { it.name == name }
        return candidates
            .mapNotNull { previewSourceFile(it.ctx.path) }
            .distinctBy { it.file.path }
            .toList()
    }

    private fun sourceFileFor(vf: VirtualFile, ov: Map<String, String>): SourceFile? {
        val path = vf.path
        val overlayText = ov[path]
        val cached = fileCache[path]
        if (overlayText != null) {
            val h = overlayText.hashCode()
            cached?.let { if (it.hash == h) return it.file }
            val sf = SourceIndexBuilder.extract(vf, overlayText)
            fileCache[path] = CachedFile(h, sf)
            return sf
        }
        // No overlay → disk content. A prior parse is reused without touching disk: disk is stable during a
        // session, and a save routes the file through the overlay (which invalidates this entry via setOverlay).
        cached?.let { return it.file }
        val text = runCatching { vf.readText().toString() }.getOrNull() ?: return null
        val sf = SourceIndexBuilder.extract(vf, text)
        fileCache[path] = CachedFile(text.hashCode(), sf)
        return sf
    }

    /** The last walk of the source roots, when it was taken, and when it was last asked for (see
     *  [sourceKtFiles]). */
    private class WalkedSources(val files: List<VirtualFile>, val at: TimeSource.Monotonic.ValueTimeMark) {
        @Volatile
        var lastAsked: TimeSource.Monotonic.ValueTimeMark = at
    }

    @Volatile
    private var walkedSources: WalkedSources? = null

    /**
     * Every `.kt` file under the source roots. The model is rebuilt after each edit, and re-walking every
     * directory of the module per keystroke was a full tree traversal for a set that almost never changes:
     * creating, deleting or moving a source file replaces this whole service. The walk is still taken again
     * after a pause of [SOURCE_WALK_TTL], and at least every [SOURCE_WALK_MAX_AGE], so a file written without
     * an event (a generator's output) appears promptly.
     *
     * Not on a fixed timer while the user types, though: the model is rebuilt per keystroke, and on Android's
     * shared storage each directory check is a slow call into the storage daemon, so a walk every couple of
     * seconds of typing was a tenth of the analysis thread's time.
     */
    private fun sourceKtFiles(): List<VirtualFile> {
        walkedSources?.let {
            val age = it.at.elapsedNow()
            if (age < SOURCE_WALK_MAX_AGE && (age < SOURCE_WALK_TTL || it.lastAsked.elapsedNow() < SOURCE_WALK_TTL)) {
                it.lastAsked = TimeSource.Monotonic.markNow()
                return it.files
            }
        }
        val out = ArrayList<VirtualFile>()
        for (root in sourceRoots) walkKt(root) { out += it }
        walkedSources = WalkedSources(out, TimeSource.Monotonic.markNow())
        return out
    }

    private fun walkKt(file: VirtualFile, onFile: (VirtualFile) -> Unit) {
        if (file.isDirectory) file.children().forEach { walkKt(it, onFile) }
        else if (file.name.endsWith(".kt")) onFile(file)
    }

    // --- synthetic ("light") classes (Android R/BuildConfig, ViewBinding, …) ---

    /** Every contributed synthetic class flattened by FQN (nested types included), plus the set of top-level
     *  FQNs (resolvable by simple name; a nested type is reached only through its outer, e.g. `R.layout`). */
    private class SyntheticIndex(
        val byFqn: Map<String, SyntheticClass>,
        val topLevelFqns: Set<String>
    ) {
        companion object {
            val EMPTY = SyntheticIndex(emptyMap(), emptySet())
        }
    }

    // Cached by the identity of the provider's result: the host returns a stable list per cache epoch and
    // swaps it (a fresh instance) when resources change, so an identity check both reuses and self-invalidates.
    @Volatile
    private var syntheticCacheKey: List<SyntheticClass>? = null
    @Volatile
    private var syntheticCache: SyntheticIndex? = null

    private fun synthetic(): SyntheticIndex {
        val current = runCatching { syntheticProvider() }.getOrDefault(emptyList())
        syntheticCache?.let { if (current === syntheticCacheKey) return it }
        // The provider swapped its list — a generated class (Android `R`/`BuildConfig`, a ViewBinding) may have
        // appeared or gone, and a simple name can resolve to one (step 6 of [resolveTypeName]). Drop the
        // type-name memo so it isn't answered from the previous resource epoch.
        typeNameMemo = ConcurrentMap()
        typeTextMemo = ConcurrentMap()
        sourceTypeMissMemo = ConcurrentMap()
        if (current.isEmpty()) return SyntheticIndex.EMPTY.also {
            syntheticCache = it; syntheticCacheKey = current
        }
        val byFqn = HashMap<String, SyntheticClass>()
        fun add(sc: SyntheticClass) {
            byFqn[sc.fqName] = sc; sc.nestedClasses.forEach(::add)
        }
        current.forEach(::add)
        return SyntheticIndex(byFqn, current.map { it.fqName }.toHashSet())
            .also { syntheticCache = it; syntheticCacheKey = current }
    }

    /** Whether [fqn] is a contributed synthetic class (Android `R`/`BuildConfig`, ViewBinding). Its members are
     *  volatile (resource-driven) and cheap, so they must NOT enter the session-stable classpath member memos —
     *  they are enumerated fresh so a resource edit is reflected at once. [synthetic] is identity-cached. */
    private fun isSyntheticType(fqn: String): Boolean =
        synthetic().byFqn.containsKey(Builtins.kotlinTypeFor(fqn) ?: fqn)

    /** Members of a synthetic class: fields + methods (with their declared modifiers) + nested types (the
     *  navigation `R.layout` → `R.layout.activity_main`). Null if [fqn] is not a synthetic class. */
    private fun syntheticMembers(fqn: String): List<KotlinSymbol>? {
        val sc = synthetic().byFqn[fqn] ?: return null
        val out = ArrayList<KotlinSymbol>(sc.fields.size + sc.methods.size + sc.nestedClasses.size)
        sc.fields.forEach { out += syntheticField(it) }
        sc.methods.forEach { out += syntheticMethod(it) }
        sc.nestedClasses.forEach { out += syntheticNestedType(it) }
        return out
    }

    /** The gate a [KotlinSyntheticMemberProvider] uses to require its runtime before contributing (a plugin's
     *  generated members are only real when the plugin actually ran, i.e. its runtime is on the classpath). */
    private val syntheticMemberContext = object : KotlinSyntheticMemberProvider.Context {
        override fun hasType(fqn: String): Boolean = isKnownType(fqn)
    }

    /** Compiler-plugin STATIC (type-/companion-accessible) synthetic members for [fqn] (kotlinx.serialization's
     *  `serializer()`), surfaced at a `Foo.` reference alongside the real companion members. Empty unless [fqn]
     *  is a PROJECT SOURCE class a registered provider targets — so it is a cheap map miss for every other type
     *  (a binary `@Serializable` class already carries its real `serializer()` in bytecode). */
    private fun syntheticStaticMembers(fqn: String, namePrefix: String): List<KotlinSymbol> {
        val rc = sourceClass(fqn) ?: return emptyList()
        val providers = runCatching { syntheticMemberProviders() }.getOrDefault(emptyList())
        if (providers.isEmpty()) return emptyList()
        val m = PrefixMatcher(namePrefix)
        return providers
            .flatMap {
                runCatching { it.staticMembers(rc, syntheticMemberContext) }.getOrDefault(
                    emptyList()
                )
            }
            .filter { namePrefix.isEmpty() || m.matches(it.name) }
            .map { toSymbol(it, fqn, rc.typeParameterNames) }
    }

    /** Compiler-plugin INSTANCE synthetic members for source class [rc] (a future Parcelize provider's
     *  `writeToParcel`/`describeContents`), folded into the class's own members. Empty unless a registered
     *  provider targets [rc]. */
    private fun syntheticInstanceMembers(rc: RawClass): List<KotlinSymbol> {
        val providers = runCatching { syntheticMemberProviders() }.getOrDefault(emptyList())
        if (providers.isEmpty()) return emptyList()
        return providers
            .flatMap {
                runCatching { it.instanceMembers(rc, syntheticMemberContext) }.getOrDefault(
                    emptyList()
                )
            }
            .map { toSymbol(it, rc.fqn, rc.typeParameterNames) }
    }

    private fun syntheticField(f: SyntheticField): KotlinSymbol = KotlinSymbol(
        name = f.name, kind = SymbolKind.FIELD, type = syntheticType(f.type),
        modifiers = syntheticModifiers(f.modifiers), origin = SOURCE,
        signature = ": ${f.type.substringAfterLast('.')}",
    )

    private fun syntheticMethod(m: SyntheticMethod): KotlinSymbol = KotlinSymbol(
        name = m.name, kind = SymbolKind.METHOD, type = syntheticType(m.returnType),
        modifiers = syntheticModifiers(m.modifiers), origin = SOURCE,
        signature = "(" + m.parameters.joinToString(", ") {
            "${it.name}: ${
                it.type.substringAfterLast(
                    '.'
                )
            }"
        } +
                "): " + m.returnType.substringAfterLast('.'),
        paramTypes = m.parameters.map { syntheticType(it.type) },
        paramNames = m.parameters.map { it.name },
    )

    private fun syntheticNestedType(nested: SyntheticClass): KotlinSymbol = KotlinSymbol(
        name = nested.fqName.substringAfterLast('.'), kind = syntheticKind(nested.kind),
        type = typeByFqn(nested.fqName), modifiers = setOf(Modifier.STATIC), origin = SOURCE,
    )

    private fun syntheticModifiers(mods: Set<SyntheticModifier>): Set<Modifier> = buildSet {
        if (SyntheticModifier.STATIC in mods) add(Modifier.STATIC)
        if (SyntheticModifier.PRIVATE in mods) add(Modifier.PRIVATE)
        if (SyntheticModifier.PROTECTED in mods) add(Modifier.PROTECTED)
    }

    private fun syntheticKind(kind: SyntheticTypeKind): SymbolKind = when (kind) {
        SyntheticTypeKind.INTERFACE -> SymbolKind.INTERFACE
        SyntheticTypeKind.ENUM -> SymbolKind.ENUM
        SyntheticTypeKind.ANNOTATION -> SymbolKind.ANNOTATION_TYPE
        SyntheticTypeKind.CLASS -> SymbolKind.CLASS
    }

    /** A synthetic field/return type string (a primitive or a Java FQN) → a [KotlinType]. */
    private fun syntheticType(t: String): KotlinType? = when (t) {
        "int" -> typeByFqn("kotlin.Int")
        "long" -> typeByFqn("kotlin.Long")
        "short" -> typeByFqn("kotlin.Short")
        "byte" -> typeByFqn("kotlin.Byte")
        "boolean" -> typeByFqn("kotlin.Boolean")
        "char" -> typeByFqn("kotlin.Char")
        "float" -> typeByFqn("kotlin.Float")
        "double" -> typeByFqn("kotlin.Double")
        "void", "" -> null
        else -> typeByFqn(t)
    }

    // --- type construction & name resolution ---

    fun typeByFqn(
        fqn: String,
        args: List<TypeRef> = emptyList(),
        nullable: Boolean = false
    ): KotlinType =
        KotlinType(fqn, args, nullable, this)

    /** Resolve a (possibly generic / nullable / qualified) type TEXT to a [KotlinType]. */
    fun typeFromText(text: String?, ctx: FileContext?, enclosingClassFqn: String? = null): KotlinType? {
        if (text.isNullOrBlank()) return null
        // Memoized on the same inputs as [resolveTypeName] (the text, the file scope, the enclosing class) and
        // dropped with it: the same declared types are read again for every reference to a member, and parsing
        // the text each time (splitting type arguments, rebuilding the type) was a large share of what an
        // analysis pass allocated. Only at the top of an alias chain, where [aliasExpandDepth] is zero, since the
        // depth guard can change a nested answer.
        if (aliasExpandDepth.get().value != 0) return typeFromTextUncached(text, ctx, enclosingClassFqn)
        val key = TypeNameKey(ctx?.scopeKey ?: "", enclosingClassFqn, text)
        val memo = typeTextMemo
        memo[key]?.let { return it.value }
        val t = typeFromTextUncached(text, ctx, enclosingClassFqn)
        memo[key] = Holder(t)
        return t
    }

    private fun typeFromTextUncached(text: String, ctx: FileContext?, enclosingClassFqn: String?): KotlinType? {
        val trimmed = stripTypeDecorations(text.trim())
        // `T & Any`, the definitely-non-null type: its left side with the nullability removed for good, so a
        // nullable `T` binding substitutes non-null ([KotlinType.definitelyNonNull]).
        topLevelAmpersand(trimmed)?.let { amp ->
            if (trimmed.substring(amp + 1).trim() != "Any") return null
            val left = typeFromText(trimmed.take(amp).trim(), ctx, enclosingClassFqn) ?: return null
            return KotlinType(left.qualifiedName, left.typeArguments, false, this, left.isTypeParameter,
                left.isExtensionFunctionType, left.isComposable, left.projection, definitelyNonNull = true)
        }
        // A function type (`(A) -> B`, `T.() -> R`, `suspend (…) -> …`, `@Composable (…) -> …`) maps to a
        // `kotlin.FunctionN` carrying the extension-receiver / composable flags — so a content-lambda parameter
        // (`Row(content: RowScope.() -> Unit)`) establishes its implicit `this` receiver during resolution.
        functionTypeFromText(trimmed, ctx, enclosingClassFqn)?.let { return it }
        val nullable = trimmed.endsWith("?")
        val core = trimmed.removeSuffix("?").trim()
        // A qualified type whose OUTER segment carries arguments: `A<Int>.B`, `Outer<U>.Inner<S>` (an inner class
        // of a generic outer). Splitting at the first `<` read it as `A` applied to `Int>.B`. The classifier is the
        // dotted path without the outer arguments, with the last segment's own arguments.
        qualifiedSegments(core)?.let { segs ->
            val path = segs.joinToString(".") { it.substringBefore('<').trim() }
            val lastArgs = segs.last().substringAfter('<', "").substringBeforeLast('>', "")
            val fqn = resolveTypeName(path, ctx, enclosingClassFqn) ?: return null
            val args = if (lastArgs.isBlank()) emptyList()
            else splitTopLevel(lastArgs).mapNotNull { typeArgumentFromText(it, ctx, enclosingClassFqn) }
            return KotlinType(fqn, args, nullable, this)
        }
        val head = core.substringBefore('<').trim()
        val argText = core.substringAfter('<', "").substringBeforeLast('>', "")
        // Expand a NON-generic project typealias applied WITHOUT type arguments (`Board = List<Tile>`, used as
        // `Board`) to its target type, so member/extension resolution runs on the REAL type (`plan.settled: Board`
        // → `List<Tile>`, and `.any { }` / `it.value` resolve). A generic alias, or one applied with args, is left
        // to normal resolution (no unsound substitution). The target is resolved in the ALIAS's own file context
        // (its imports/package), and [aliasExpandDepth] bounds a cyclic/deep alias chain.
        if (argText.isBlank() && aliasExpandDepth.get().value < ALIAS_EXPAND_LIMIT) {
            (nestedTypeAlias(head, enclosingClassFqn) ?: visibleTypeAlias(head, ctx))
                ?.takeIf { it.typeParamCount == 0 && it.targetText.isNotBlank() }?.let { alias ->
                aliasExpandDepth.get().value++
                try {
                    typeFromText(alias.targetText, alias.ctx)?.let { return if (nullable) it.withNullable(true) else it }
                } finally {
                    aliasExpandDepth.get().value--
                }
            }
        }
        val fqn = resolveTypeName(head, ctx, enclosingClassFqn) ?: return null
        val args = if (argText.isBlank()) emptyList()
        else splitTopLevel(argText).mapNotNull { typeArgumentFromText(it, ctx, enclosingClassFqn) }
        return KotlinType(fqn, args, nullable, this)
    }

    /** One written type argument: a use-site projection (`out T`, `in T`) is read off the text and carried as the
     *  argument's [KotlinType.projection], the way a classpath type carries it, instead of becoming part of the
     *  classifier name (a type named "out T", which resolved to nothing). */
    private fun typeArgumentFromText(text: String, ctx: FileContext?, enclosingClassFqn: String?): KotlinType? {
        val t = text.trim()
        val projection = when {
            t.length > 4 && t.startsWith("out") && t[3].isWhitespace() -> "out"
            t.length > 3 && t.startsWith("in") && t[2].isWhitespace() -> "in"
            else -> return typeFromText(t, ctx, enclosingClassFqn)
        }
        return typeFromText(t.substring(projection.length).trim(), ctx, enclosingClassFqn)?.withProjection(projection)
    }

    /** [core]'s segments split at top-level dots when some segment before the last carries type arguments
     *  (`A<Int>.B` -> [`A<Int>`, `B`]), else null: a plain dotted name is left to [resolveTypeName]. */
    private fun qualifiedSegments(core: String): List<String>? {
        val lt = core.indexOf('<')
        if (lt < 0) return null
        val segs = ArrayList<String>()
        var depth = 0
        var from = 0
        for (i in core.indices) {
            when (core[i]) {
                '<' -> depth++
                '>' -> if (core.getOrNull(i - 1) != '-') depth--
                '(' , ')' -> if (depth == 0) return null // a function type or an annotation, not a path
                '.' -> if (depth == 0) { segs += core.substring(from, i); from = i + 1 }
            }
        }
        segs += core.substring(from)
        if (segs.size < 2 || segs.dropLast(1).none { '<' in it }) return null
        return segs
    }

    /** Re-entrancy depth for project-typealias expansion in [typeFromText] — bounds a cyclic/deeply-chained
     *  alias so resolution can't recurse forever (a cyclic alias is invalid Kotlin, but the buffer may be mid-edit).
     *  A mutable box, because a per-thread value is read here and written back in place. */
    private class Depth { var value = 0 }
    private val aliasExpandDepth = ThreadLocalValue { Depth() }
    private val ALIAS_EXPAND_LIMIT = 8

    /**
     * Whether [s] is a NULLABLE function type — `((A) -> B)?`, the whole thing parenthesized and then made
     * nullable — as opposed to a plain function type whose RESULT is nullable.
     *
     * The test used to be `endsWith("?") && startsWith("(")`, which is true of every function type that has
     * a parameter list and a nullable result. `(String) -> Parsed?` was therefore read as a nullable function
     * type, and stripping the outer parentheses that were never there mangled it to `String) -> Parsed`,
     * losing the member's type entirely. Any call through such a member then resolved to nothing: 473
     * unresolved references over 170 files in the module sweep began here.
     *
     * The real question is whether the opening parenthesis closes the whole expression, just before the `?`.
     * Anything unbalanced answers false, so an unparsable type falls through to plain-type parsing as before.
     */
    private fun isNullableFunctionType(s: String): Boolean {
        if (!s.endsWith("?") || !s.startsWith("(")) return false
        var depth = 0
        for (i in 0..s.length - 2) {
            when (s[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return i == s.length - 2
                }
            }
        }
        return false
    }

    /**
     * Parse a Kotlin function type from source text into a `kotlin.FunctionN` (the shape resolution expects).
     * Handles a leading `suspend` / `@Composable` (and any other `@Anno`) prefix, an optional extension
     * receiver (`Receiver.(params) -> R`, possibly generic), value parameters, the result type, and an outer
     * `?`. Returns null when [text] is not a function type, so the caller falls through to plain-type parsing.
     */
    /** [t] without what does not change the type it names: leading annotations (`@L1 A`, a DSL marker) and
     *  parentheses around the whole of it (`(@L1 A)`, `(A)?` -> `A?`). A function type keeps both, since its own
     *  parser reads `@Composable` and a nullable `((A) -> B)?`. */
    private fun stripTypeDecorations(t: String): String {
        var s = t
        while (true) {
            if (topLevelArrowIndex(s) != null) return s
            val before = s
            if (s.startsWith("@")) {
                var rest = s.drop(1).dropWhile { it.isLetterOrDigit() || it == '.' || it == '_' || it == ':' }
                if (rest.startsWith("(")) {
                    val close = matchingParen(rest, 0)
                    if (close >= 0) rest = rest.substring(close + 1)
                }
                s = rest.trim()
            } else if (s.startsWith("(")) {
                val close = matchingParen(s, 0)
                val tail = if (close >= 0) s.substring(close + 1).trim() else "x"
                val inner = if (close > 0) s.substring(1, close).trim() else ""
                // `((A) -> B)?` is a nullable FUNCTION; unwrapped it would read as one returning `B?`.
                if (close > 0 && (tail.isEmpty() || tail == "?") && !(tail == "?" && topLevelArrowIndex(inner) != null)) {
                    s = inner + tail
                }
            }
            if (s == before || s.isEmpty()) return if (s.isEmpty()) t else s
        }
    }

    private fun functionTypeFromText(text: String, ctx: FileContext?, enclosingClassFqn: String? = null): KotlinType? {
        var s = text.trim()
        val nullable = isNullableFunctionType(s)
        if (nullable) s = s.removeSuffix("?").trim().removePrefix("(").removeSuffix(")").trim()
        // Strip leading annotations (`@Composable`, `@ExtensionFunctionType`, …), noting `@Composable`. Only an
        // `(…)` IMMEDIATELY following the name is annotation arguments (`@Anno(x)`); a space before it (`@Composable
        // () -> Unit`) is the function type's own parameter list, which must NOT be consumed.
        var isComposable = false
        while (s.startsWith("@")) {
            val rest = s.drop(1)
            val anno = rest.takeWhile { it.isLetterOrDigit() || it == '.' || it == '_' }
            if (anno.substringAfterLast('.') == "Composable") isComposable = true
            var after = rest.drop(anno.length)
            if (after.startsWith("(")) {
                val close = matchingParen(after, 0)
                if (close >= 0) after = after.substring(close + 1)
            }
            s = after.trim()
        }
        val suspend = s.startsWith("suspend") && s.getOrNull(7)?.isWhitespace() == true
        if (suspend) s = s.removePrefix("suspend").trim()
        val arrow = topLevelArrowIndex(s) ?: return null
        val left = s.take(arrow).trim()
        val returnText = s.substring(arrow + 2).trim()
        // The value-parameter group is the final top-level `(…)`; anything before it (minus the `.`) is the
        // extension receiver (`Map<K, V>.() -> …`).
        val open = if (left.endsWith(")")) openOfFinalGroup(left) else return null
        if (open < 0) return null
        val receiverText = stripTypeDecorations(left.take(open).trim().removeSuffix(".").trim())
        val paramsInner = left.substring(open + 1, left.length - 1).trim()
        val params =
            if (paramsInner.isBlank()) emptyList() else splitTopLevelParens(paramsInner).mapNotNull {
                typeFromText(
                    it,
                    ctx,
                    enclosingClassFqn,
                )
            }
        val returnType = typeFromText(returnText, ctx, enclosingClassFqn) ?: return null
        val isExtension = receiverText.isNotEmpty()
        val receiverType = if (isExtension) typeFromText(receiverText, ctx, enclosingClassFqn) else null
        if (isExtension && receiverType == null) return null
        val arity = (if (isExtension) 1 else 0) + params.size
        val fqn = "kotlin." + (if (suspend) "SuspendFunction" else "Function") + arity
        val args = (listOfNotNull(receiverType) + params + returnType)
        return KotlinType(
            fqn,
            args,
            nullable = false,
            context = this,
            isExtensionFunctionType = isExtension,
            isComposable = isComposable
        )
    }

    /** Index of the top-level `&` of an intersection type (`T & Any`), or null. */
    private fun topLevelAmpersand(s: String): Int? {
        if ('&' !in s) return null
        var depth = 0
        for ((i, ch) in s.withIndex()) when (ch) {
            '(', '<' -> depth++
            ')' -> depth--
            '>' -> if (s.getOrNull(i - 1) != '-') depth--
            '&' -> if (depth == 0) return i
        }
        return null
    }

    /** Index of the top-level `->` (depth 0 across `()`/`<>`), or null if there is none. */
    private fun topLevelArrowIndex(s: String): Int? {
        var depth = 0
        var i = 0
        while (i < s.length - 1) {
            when (s[i]) {
                '(', '<' -> depth++
                ')', '>' -> depth--
                // An arrow nested in a type argument (`Pair<Int, () -> String>`) is stepped over whole: its `>`
                // closes no `<`.
                '-' -> if (s[i + 1] == '>') { if (depth == 0) return i; i++ }
            }
            i++
        }
        return null
    }

    /** The index of the `(` opening the LAST top-level parenthesized group of [s] (which must end with `)`). */
    private fun openOfFinalGroup(s: String): Int {
        var depth = 0
        for (i in s.indices.reversed()) {
            when (s[i]) {
                ')' -> depth++
                '(' -> {
                    depth--; if (depth == 0) return i
                }
            }
        }
        return -1
    }

    /** The index of the `)` matching the `(` at [open]. */
    private fun matchingParen(s: String, open: Int): Int {
        var depth = 0
        for (i in open until s.length) {
            when (s[i]) {
                '(' -> depth++
                ')' -> {
                    depth--; if (depth == 0) return i
                }
            }
        }
        return -1
    }

    /** Split top-level comma-separated parts, tracking BOTH `<>` and `()` depth (function-type aware). */
    private fun splitTopLevelParens(args: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        val sb = StringBuilder()
        for ((i, ch) in args.withIndex()) {
            when (ch) {
                '<', '(' -> {
                    depth++; sb.append(ch)
                }

                // The `>` of a function type's `->` closes nothing.
                '>', ')' -> {
                    if (!(ch == '>' && args.getOrNull(i - 1) == '-')) depth--; sb.append(ch)
                }

                ',' -> if (depth == 0) {
                    out += sb.toString(); sb.clear()
                } else sb.append(ch)

                else -> sb.append(ch)
            }
        }
        if (sb.isNotBlank()) out += sb.toString()
        return out.map { it.trim() }
    }

    /**
     * Simple/qualified type name -> FQN, resolved via imports / same package / defaults / classpath. STRICT: an
     * unimported classpath type does NOT resolve (its bare name is returned verbatim) — matching Kotlin/IntelliJ
     * (a type must be imported), so the unresolved-TYPE diagnostic flags the missing import and completion on a
     * value of an unresolved type yields nothing. The bare name returned lets callers detect "unresolved" via
     * [isKnownType] (false for a simple name).
     *
     * The same rule holds a **project** SOURCE type: only a SAME-PACKAGE one resolves bare; a different-package
     * project type needs an import just like a library type does. So an unimported same-module type in another
     * package stays unresolved (the diagnostic flags the missing import) and completion offers no members on it —
     * resolving it would only surface members the code can't call until the import is added.
     */
    fun resolveTypeName(name: String, ctx: FileContext?, enclosingClassFqn: String? = null): String? {
        // An inner class of a generic outer (`Super<T1>.Inner`): the classifier is the dotted path without the
        // outer's type arguments; cutting at the first `<` named the OUTER class.
        val trimmed = name.trim().removeSuffix("?")
        val simple = (if (">." in trimmed) stripOuterTypeArguments(trimmed) else trimmed).substringBefore('<').trim()
        if (simple.isEmpty()) return null
        // Memoized per (file scope, enclosing chain, name) — see [typeNameMemo] for the inputs this depends on
        // and where it is dropped. Keyed on the NORMALIZED [simple], so `Foo`, `Foo?` and `Foo<Bar>` share one
        // entry. The recursive qualified-name step below re-enters through here, so its head lookup is memoized
        // too. A memo-less path (no context at all) can't collide with a real scope: [FileContext.scopeKey] of
        // a file with no package and no imports is "", and so is the null-ctx key — which is correct, they
        // resolve identically.
        val memo = typeNameMemo
        val key = TypeNameKey(ctx?.scopeKey ?: "", enclosingClassFqn, simple)
        memo[key]?.let { return it.value }
        val computed = resolveTypeNameUncached(simple, ctx, enclosingClassFqn)
        // Only publish into the map this lookup started from: an invalidation mid-resolution swaps in a fresh
        // map, and a result computed against the OLD model must not land in the NEW one.
        if (typeNameMemo === memo) memo[key] = Holder(computed)
        return computed
    }

    /** [text] without its type-argument lists, on every segment: `Outer<T>.Inner<U>` is `Outer.Inner` (cutting at
     *  the first `<` read an inner class's supertype `Super<T1>.Inner` as `Super`). */
    internal fun withoutTypeArguments(text: String): String {
        val lt = text.indexOf('<')
        if (lt < 0) return text
        val sb = StringBuilder(text.length)
        var depth = 0
        var prev = ' '
        for (c in text) {
            when {
                c == '<' -> depth++
                c == '>' && prev != '-' && depth > 0 -> depth--
                depth == 0 -> sb.append(c)
            }
            prev = c
        }
        return sb.toString()
    }

    /** `A<X>.B<Y>` without the type arguments of every segment but the last: `A.B<Y>`. */
    private fun stripOuterTypeArguments(text: String): String {
        // Each segment before the last top-level dot loses its `<...>`.
        val out = StringBuilder(text.length)
        var depth = 0
        var lastDot = -1
        // The `>` of a function type's `->` closes no `<`.
        fun closes(i: Int) = text[i] == '>' && text.getOrNull(i - 1) != '-'
        for ((i, ch) in text.withIndex()) if (ch == '<') depth++ else if (closes(i)) depth-- else if (ch == '.' && depth == 0) lastDot = i
        depth = 0
        for ((i, ch) in text.withIndex()) {
            if (i > lastDot) { out.append(ch); continue }
            when {
                ch == '<' -> depth++
                closes(i) -> depth--
                else -> if (depth == 0) out.append(ch)
            }
        }
        return out.toString()
    }

    /** Whether the source class [rc] is `@Deprecated(level = HIDDEN)`. */
    private fun hiddenDeprecated(rc: RawClass): Boolean {
        if ("Deprecated" !in rc.annotationNames) return false
        val psi = (rc.node as? dev.ide.lang.kotlin.parse.KotlinDomNode)?.psi as? dev.ide.kotlin.syntax.psi.KtClassOrObject ?: return false
        return psi.annotationEntries.any { it.shortName?.asString() == "Deprecated" && it.text.contains("HIDDEN") }
    }

    /** [resolveTypeName]'s resolution proper, on an already-normalized [simple] name. */
    private fun resolveTypeNameUncached(simple: String, ctx: FileContext?, enclosingClassFqn: String?): String? {
        if ('.' in simple) {
            // A qualified name. It may already be a full FQN (`java.util.Locale`) or an `Outer.Inner` whose
            // outer is reached by its simple name (`Icons.AutoMirrored.Filled`, with `Icons` imported). Resolve
            // the head segment; if that yields a different FQN and the re-attached nested name is real, use it
            // — so a source extension's nested receiver type keys to the same FQN the use site infers.
            val head = simple.substringBefore('.')
            val headFqn = resolveTypeName(head, ctx, enclosingClassFqn)
            if (headFqn != null && headFqn != head) {
                val cand = "$headFqn.${simple.substringAfter('.')}"
                if (isKnownType(cand)) return cand
            }
            return simple // already a full FQN (or unresolvable) → verbatim
        }

        // 1. A NESTED SOURCE type reached by SIMPLE name from within an enclosing class (`Plan` inside
        //    `class Game { private class Plan }`, or a sibling nested type). Kotlin scopes a classifier
        //    INNERMOST-OUT, so this comes before every file-level step below: a nested type SHADOWS a
        //    same-named import, same-package, or star-imported one. Running it last, as it used to, meant a
        //    nested `object Cfg` lost to a top-level `class Cfg` in the same package and every reference to
        //    the object read as a classifier used as a value.
        //
        //    Sitting ahead of the file-level steps means this runs on EVERY simple-name resolution, so it is
        //    kept to a [ModuleSourceModel.nestedSimpleNames] set probe plus, only for a name that IS some
        //    class's nested type, a walk of map lookups. The type-SHAPE probe for a nested BINARY stays at
        //    step 9 (below), where it is reached only if nothing else resolved: an enclosing class taken from
        //    this file's PSI is a source class, so its nested types live in the source model.
        if (enclosingClassFqn != null && simple in model().nestedSimpleNames) {
            val classes = model().classByFqn
            var owner: String? = enclosingClassFqn
            // A class's OWN companion object is part of its static scope: `class X { companion object { class Y };
            // val y: Y }` names the companion's nested type bare. A supertype's companion is not: K2 reports
            // `FromCompanionA` unresolved in a subclass of the class whose companion declares it.
            fun companionNested(cls: String): String? =
                classes[cls]?.companionObjectName?.let { "$cls.$it.$simple" }?.takeIf { it in classes }
            while (!owner.isNullOrEmpty()) {
                "$owner.$simple".let { if (it in classes) return it }
                companionNested(owner)?.let { return it }
                // A nested classifier is INHERITED into the scope of a subclass, so `N` resolves inside
                // `class Sub : Base()` when `Base` declares `class N`. Only from a superCLASS: an interface's
                // nested types are never inherited (`object : Iface { inner class I : Nested }` is unresolved
                // in K2, and so is one reached through a class implementing that interface). The supertype
                // chain is walked only for a name that is some class's nested type (the guard above), so the
                // memoized walk stays off the common path.
                for (sup in kotlinSupertypesMemo(owner)) {
                    if (classes[sup]?.isInterface == true) continue
                    // A HIDDEN-deprecated nested class is not inherited into the subclass's scope (KT-14059): the
                    // name goes on to the outer scopes.
                    "$sup.$simple".let { if (it in classes && !hiddenDeprecated(classes.getValue(it))) return it }
                }
                owner = owner.substringBeforeLast('.', "").ifEmpty { null }
            }
        }
        // 1b. The same, for a nested type a LIBRARY supertype declares: `Result` inside a `Worker` subclass is
        //     `ListenableWorker.Result`. It shadows every file-level step below too, the default imports included,
        //     so it must run here: probed last (as step 9 still does for the enclosing chain), `kotlin.Result`
        //     won and every `return Result.success(data)` read as a type mismatch.
        if (enclosingClassFqn != null) inheritedLibraryNestedType(simple, enclosingClassFqn)?.let { return it }
        // 2. A SAME-PACKAGE source class of that name, when nothing imports the name explicitly. The built-ins
        //    below reach a file through the OUTERMOST scope there is -- the implicit `kotlin.*` /
        //    `kotlin.collections.*` star imports -- so anything declared nearer than that shadows them, and a
        //    file's own package is nearer. Guarded on the absence of an explicit import because an explicit
        //    import does outrank the package (and step 4's note below depends on still reaching that case).
        //
        //    `Iterator`, `Comparator`, `Function`, `Number`, `Enum`, `Annotation` and `Throwable` are all
        //    names an ordinary project declares. Unshadowable, they resolved to the built-in and every use
        //    was checked against the wrong type: the stdlib's own `UByteArray` -- which declares a nested
        //    `class Iterator` and calls `Iterator(storage)` -- was told it could not instantiate an interface.
        val explicitImportFqn =
            ctx?.imports?.firstOrNull { !it.isStar && it.simpleName == simple }?.fqn
        if (explicitImportFqn == null) {
            val pkg = ctx?.packageName ?: ""
            val own = if (pkg.isEmpty()) simple else "$pkg.$simple"
            if (own in model().classByFqn) return own
        }
        // 3. Kotlin built-in simple types (String/Int/List/Map/…). They are in scope everywhere via the
        //    implicit `kotlin.*`/`kotlin.collections.*` imports, and are NOT displaced by an explicit import
        //    that happens to share the simple name (e.g. `import icons.automirrored.filled.List` → the icon
        //    object must not displace `kotlin.collections.List` in type-annotation position). What does
        //    displace them is a nearer DECLARATION, which is why steps 1 and 2 run first.
        //    An explicit import of a known TYPE is not a coincidence of names, though: Kotlin ranks explicit
        //    imports above the default ones, so `import java.util.function.Function` makes `Function` the Java
        //    interface, not `kotlin.Function`, whose missing `apply` then bound the scope function instead.
        //    The icon case above is a PROPERTY import, which `isKnownType` rejects, so it still yields.
        explicitImportFqn?.let { if (isKnownType(it)) return it }
        Builtins.DEFAULT_SIMPLE_TYPES[simple]?.let { return it }
        // 4. An explicit (non-star) import. It wins when it resolves to a KNOWN type. When the imported FQN is
        //    NOT known (a stale/typo'd import whose target doesn't exist — `import com.foo.Food` alongside a
        //    same-file `data class Food`), it must NOT shadow a real same-file/same-package declaration of the
        //    same simple name: Kotlin resolves the name to that local type and flags the import, rather than
        //    treating every use as the missing import's (unknown) type — which suppresses member checks on the
        //    real, known local type (an unknown receiver backs off). So an unknown import is remembered and used
        //    only as the LAST resort below, preserving the "return the intended FQN so the unresolved-type
        //    diagnostic points at it" behaviour when nothing local shadows it.
        explicitImportFqn?.let { if (isKnownType(it)) return it }
        // 5. The file's own package (source, then classpath) — a same-package type needs no import.
        ctx?.packageName?.takeIf { it.isNotEmpty() }?.let { pkg ->
            "$pkg.$simple".let { cand -> if (cand in model().classByFqn || typeShape(cand) != null) return cand }
        }
        // 6. A SAME-PACKAGE project SOURCE class by simple name — needs no import. Kotlin sources come from the
        //    model (step 5 also covers these when the file has a package directive); Java sources from the index
        //    (SOURCE origin, no `.class` on disk yet). A DIFFERENT-package project type needs an import just like
        //    a library type does, so it is NOT resolved bare here: its use stays unresolved (the unresolved-TYPE
        //    diagnostic flags the missing import), and completion offers no members on it — matching Kotlin. A
        //    LIBRARY type likewise never resolves bare (index SOURCE-origin only), so `ComponentActivity` (an
        //    unimported classpath type) is always flagged.
        val samePkg = ctx?.packageName ?: ""
        // Equivalent to the scan over `classByFqn.keys` this used to run ("the key whose simple name is [simple]
        // and whose package is [samePkg]"), as an O(1) probe: for a NON-empty package that key is exactly
        // `$samePkg.$simple`, which step 5 above has already tested, so the only case left for the scan to find
        // is a file with no package directive, where the key IS the bare simple name. The scan was O(classes in
        // the module) with two substring allocations per key, run on every simple name that isn't a type.
        if (samePkg.isEmpty() && simple in model().classByFqn) return simple
        index?.exactAll<ClassNameValue>(CLASS_NAMES, simple)
            ?.firstOrNull { it.origin == IndexOrigin.SOURCE && it.fqn.substringBeforeLast('.', "") == samePkg }
            ?.let { return it.fqn }
        val starPackages =
            (ctx?.imports?.filter { it.isStar }?.map { it.packageName } ?: emptyList()) +
                    DefaultImports.STAR_PACKAGES
        // 7. A top-level synthetic class (Android `R`/`BuildConfig`, a ViewBinding) by simple name; nested
        //    types (`R.layout`) are reached through their outer, never resolved bare. Being generated changes
        //    nothing about SCOPE: like a source class it resolves bare only from its own package, and needs an
        //    import anywhere else. An explicit import already resolved it at step 4 (a synthetic FQN satisfies
        //    [isKnownType]), so what remains here is the same-package case and a star import of its package,
        //    which the step-8 loop below cannot cover, since a synthetic has no type shape to probe.
        //    Resolving one from ANY package, as this did, is why `R.string.app_name` in a subpackage read as
        //    fine in the editor and then failed to compile.
        synthetic().topLevelFqns.firstOrNull {
            it.substringAfterLast('.') == simple &&
                it.substringBeforeLast('.', "").let { pkg -> pkg == samePkg || pkg in starPackages }
        }?.let { return it }
        // 8. A star-imported package, then Kotlin's implicit default star imports (kotlin.*, java.lang, …):
        //    a simple name is visible if it lives in one of these packages.
        for (pkg in starPackages) { // existence via the type-shape index (self-gates in dumb mode); no live probe when wired
            val cand = "$pkg.$simple"
            // `kotlin.FunctionN` / `kotlin.SuspendFunctionN` are synthesized by the compiler, with no class file or
            // builtin shape, yet `Function1<Int, Unit>` names them through the `kotlin` default import.
            if (pkg == "kotlin" && TypeRendering.isFunctionType(cand) && TypeRendering.reflectFunctionArity(cand) == null) return cand
            // The module model is consulted alongside the type-shape index because a project SOURCE class has
            // no shape (nothing compiled it yet), so a star-imported one would otherwise never resolve here,
            // the way the same-package step above already handles.
            // A star import brings in only what this file can see, as K2's star-import scope filters invisible
            // classifiers: a `private` project class is skipped and the name goes on to the next package. A
            // private top-level class is seen only in its own file, which reaches it by its own package (step 2)
            // first; a private nested one only inside its outer class, which step 1 resolves.
            val src = model().classByFqn[cand]
            if (src != null) {
                if (src.isPrivate) continue
                return cand
            }
            // A package-private library class (`java.net.InetAddressImpl`) is invisible from another package.
            // A built-in with no class file (`kotlin.js.JsName`, kept in the stdlib's module file) is one too.
            val shape = typeShape(cand) ?: builtinShape(cand) ?: continue
            if (!shape.isPublic && pkg != samePkg) continue
            return cand
        }
        // 9. A nested type in the enclosing chain that has a compiled type SHAPE but no source class (step 1
        //    covers the source model). Last-resort, as it always was, so the index probe stays off the hot path.
        if (enclosingClassFqn != null) {
            var owner: String? = enclosingClassFqn
            while (!owner.isNullOrEmpty()) {
                val cand = "$owner.$simple"
                if (typeShape(cand) != null) return cand
                owner = owner.substringBeforeLast('.', "").ifEmpty { null }
            }
        }
        // 10. An explicit import whose target is not a known type and that nothing local shadowed: return
        //     its FQN so the unresolved-type/import diagnostic still points at the intended name (the pre-fix
        //     behaviour for the no-conflict case — a missing import with no same-named local declaration).
        explicitImportFqn?.let { return it }
        // NOT brought into scope by any import. Deliberately NO blind classpath lookup by simple name — that
        // fallback masked missing-import errors (e.g. `ComponentActivity` silently resolving to
        // `androidx.activity.ComponentActivity`, then its members/extensions completing as if imported). The
        // name is returned verbatim so callers can detect "unresolved" via `isKnownType` (false for a bare name).
        return simple
    }

    /**
     * The members a class inherits from a function-type supertype (`fun interface F : () -> Unit`): `kotlin.FunctionN`
     * is synthetic (no class file declares it), and its `invoke` is the one of the JVM interface it compiles to,
     * `kotlin.jvm.functions.FunctionN`. Null when [superFqn] is not a function type. Only the supertype walk asks:
     * a value OF a function type is invoked through its own call path.
     */
    private fun functionTypeSupertypeMembers(superFqn: String, args: List<TypeRef>, visited: MutableSet<String>): List<KotlinSymbol>? {
        if (!superFqn.startsWith("kotlin.Function") || superFqn.length <= 15 || !superFqn.substring(15).all { it.isDigit() }) return null
        val shape = typeShape("kotlin.jvm.functions.Function${superFqn.substring(15)}") ?: return null
        if (!visited.add(superFqn)) return emptyList()
        return membersFromShape(shape, args, visited, synthesizeBeanProps = false)
    }

    /**
     * A nested type named [simple] that a LIBRARY supertype of [enclosingClassFqn] (or of one of its outer
     * classes) declares, by its dot-form FQN; null when none does. Source supertypes are left to step 1 of
     * [resolveTypeNameUncached], which reads them from the model.
     *
     * Each probe is a [typeShape] lookup, whose misses are memoized per FQN: `androidx.activity.ComponentActivity.
     * String` is probed once for the session, however many Activity subclasses resolve `String`. The result is
     * memoized again per enclosing class by [resolveTypeName].
     */
    private fun inheritedLibraryNestedType(simple: String, enclosingClassFqn: String): String? {
        val classes = model().classByFqn
        var owner: String? = enclosingClassFqn
        while (!owner.isNullOrEmpty()) {
            for (sup in kotlinSupertypesMemo(owner)) {
                if (sup in classes || sup == "kotlin.Any" || sup == "java.lang.Object") continue
                val cand = "${sup.replace('$', '.')}.$simple"
                if (typeShape(cand) != null) return cand
            }
            owner = owner.substringBeforeLast('.', "").ifEmpty { null }
        }
        return null
    }

    // --- members / supertypes / extensions (KotlinTypeContext) ---

    override fun membersOf(
        typeFqn: String,
        typeArgs: List<TypeRef>,
        accessibleFrom: Symbol?
    ): List<Symbol> =
        ownAndInheritedCached(typeFqn, typeArgs) + extensionsFor(typeFqn, typeArgs)

    /** The members [typeFqn] declares or inherits, its MEMBER extensions included, without the top-level
     *  extensions [membersOf] adds for the receiver. What a subclass can override or must implement. */
    fun ownAndInheritedMembers(typeFqn: String): List<KotlinSymbol> = ownAndInheritedCached(typeFqn, emptyList())

    /** [ownAndInheritedMembers] as a supertype written with [typeArgs] sees them (`CustomStyle<StyleScope>`). */
    fun ownAndInheritedMembers(typeFqn: String, typeArgs: List<TypeRef>): List<KotlinSymbol> =
        ownAndInheritedCached(typeFqn, typeArgs)

    /**
     * Members of [typeFqn] whose name starts with [namePrefix] — the completion path. Pushing the prefix down
     * matters with large classpaths (Compose): a type's extension set (esp. the `kotlin.Any` bucket, which
     * grows with every library) is filtered BEFORE the per-symbol receiver binding, so only the handful the
     * user is actually typing toward gets materialized, not hundreds per keystroke. An empty prefix = all
     * (same as [membersOf]).
     */
    fun membersForCompletion(
        typeFqn: String,
        typeArgs: List<TypeRef>,
        namePrefix: String,
        /** EXACT-name mode for the resolution probes ([membersNamed]): the graded matcher would admit
         *  hump/substring matches ("first" nets `indexOfFirst`, `firstOrNull`, …) only for the caller to
         *  discard them — per inference step, the dominant chain-completion allocation. */
        exactName: Boolean = false,
    ): List<KotlinSymbol> {
        val m = PrefixMatcher(namePrefix)
        val own =
            KotlinPerf.span("own") { ownAndInheritedCached(typeFqn, typeArgs) }
        // A value typed by the Java spelling `java.lang.Object` (`this as java.lang.Object`) has the Java class's
        // own instance methods (`getClass()`, `notify()`, `wait()`), which the mapped `kotlin.Any` omits.
        val all = if (typeFqn == JAVA_OBJECT) own + javaObjectInstanceMembers().filter { j -> own.none { it.name == j.name } } else own
        val ownMatched = when {
            namePrefix.isEmpty() -> all
            exactName -> all.filter { it.name == namePrefix }
            else -> all.filter { m.matches(it.name) }
        }
        return ownMatched + KotlinPerf.span("ext") {
            extensionsFor(
                typeFqn,
                typeArgs,
                namePrefix,
                exactName
            )
        }
    }

    /**
     * The STATIC members of a JVM type NAMED BY ITS JAVA FQN — `java.lang.String` → `valueOf`/`format`/`join`/
     * `copyValueOf`/`CASE_INSENSITIVE_ORDER`, `java.lang.Integer` → `parseInt`, `java.util.List` → `of`, … Kotlin
     * maps such a type to a classifier (`kotlin.String`) whose API intentionally omits these JVM statics, so
     * [ownAndInherited] — which enumerates the mapped Kotlin type — never surfaces them, and a `java.lang.String.`
     * type reference came up empty. Read them from the real bytecode shape so they resolve and complete, exactly
     * as a non-mapped type's statics already do (`android.widget.FrameLayout.LayoutParams.MATCH_PARENT`). Empty
     * for any type that ISN'T a mapped JVM FQN (bare `String`/`List` present as `kotlin.*`, so they stay
     * static-free as before) — the sole hot-path cost is one map lookup. The caller offers these ONLY for a
     * receiver written as the explicit JVM FQN (a dotted `java.lang.String`), never a bare `String`, since
     * Kotlin exposes the JVM statics only through the Java spelling — both resolve to the same [typeFqn] here.
     */
    /** Whether some project class declares a member extension PROPERTY named [name] (`val String.x` in its body). */
    fun isMemberExtensionPropertyName(name: String): Boolean = name in model().memberExtensionPropertyNames

    /** `java.lang.Object`'s instance methods read from its bytecode shape (see [membersForCompletion]). */
    private fun javaObjectInstanceMembers(): List<KotlinSymbol> =
        typeShape(JAVA_OBJECT)
            ?.let { membersFromShape(it, emptyList(), HashSet(), synthesizeBeanProps = false) }
            ?.filter { Modifier.STATIC !in it.modifiers && it.kind == SymbolKind.METHOD }
            ?: emptyList()

    fun mappedTypeStatics(typeFqn: String): List<KotlinSymbol> {
        if (Builtins.kotlinTypeFor(typeFqn) == null) return emptyList() // not an explicit mapped JVM FQN
        val compute = {
            typeShape(typeFqn)
                ?.let { membersFromShape(it, emptyList(), HashSet(), synthesizeBeanProps = false) }
                ?.filter { Modifier.STATIC in it.modifiers }
                ?: emptyList()
        }
        val idx = index
        // Cache for a classpath binary (session-stable); uncached with no index (tests) or mid-build (partial).
        return if (idx == null || !classpathCacheUsable(idx)) compute() else mappedStaticsMemo.getOrPut(typeFqn, compute)
    }

    /**
     * Members of [typeFqn] named EXACTLY [name] — the diagnostic path's "does this member exist on the receiver?"
     * probe (unresolved-member checking). Pushes the name through the same prefix machinery as
     * [membersForCompletion], so only same-named members + extensions are materialized and receiver-bound —
     * NOT the type's entire extension set (the `kotlin.Any` bucket alone is thousands on a Compose classpath),
     * which `membersOf(…)` with no prefix enumerated and allocated just to keep the one matching name.
     * Empty [name] returns nothing (an incomplete `recv.` is not a real member reference) rather than everything.
     */
    fun membersNamed(typeFqn: String, typeArgs: List<TypeRef>, name: String): List<KotlinSymbol> {
        if (name.isEmpty()) return emptyList()
        val memo = membersNamedMemo(typeFqn) ?: return membersForCompletion(typeFqn, typeArgs, name, exactName = true)
        val key = MembersNamedKey(typeFqn, name, typeArgs)
        memo.map[key]?.let { return it }
        return membersForCompletion(typeFqn, typeArgs, name, exactName = true).also { memo.map[key] = it }
    }

    /**
     * [membersNamed] answers for one source model, classpath epoch and Java source stamp, on one thread. A
     * diagnostics pass asks the same receiver for the same name at every use (every `list.size`, `s.length`,
     * each operator and iteration convention), and each answer listed and receiver-bound the type's matching
     * members and extensions afresh: the largest remaining allocation of a pass. Not kept while the classpath
     * is building (partial answers), for a synthetic type (resource-driven), or while any declaration's type is
     * being inferred on this thread (a member caught mid-inference reads untyped, and must not be pinned so).
     * Held on the service rather than in a thread-local, for the reason [BodyResolverCaches] gives.
     */
    private class MembersNamedMemo(
        val thread: Any, val model: ModuleSourceModel, val epoch: Int, val classpath: Long, val javaStamp: Long,
    ) {
        val map = HashMap<MembersNamedKey, List<KotlinSymbol>>()
    }

    private data class MembersNamedKey(val fqn: String, val name: String, val typeArgs: List<TypeRef>)

    @Volatile
    private var membersNamedMemo: MembersNamedMemo? = null

    private fun membersNamedMemo(typeFqn: String): MembersNamedMemo? {
        if (inferringBody.get().isNotEmpty() || inferringMemberOwners.get().isNotEmpty()) return null
        if (queryIndex?.let { classpathCacheUsable(it) } == false) return null
        if (isSyntheticType(typeFqn)) return null
        val thread = THREAD_TOKEN.get()
        val model = model()
        val epoch = bodyCachesEpoch
        val classpath = classpathEpoch
        val javaStamp = javaSourceStamp()
        val held = membersNamedMemo
        if (held != null && held.model === model && held.epoch == epoch && held.classpath == classpath &&
            held.javaStamp == javaStamp
        ) return if (held.thread === thread) held else null
        return MembersNamedMemo(thread, model, epoch, classpath, javaStamp).also { membersNamedMemo = it }
    }

    /** Same-named members for the diagnostics existence / extension-in-scope check. Cached for a CLASSPATH
     *  receiver (session-stable, index-invalidated); a source receiver — whose members change on edit — goes
     *  uncached. Type arguments don't affect a member's existence / isExtension / import identity, so the
     *  unbound (no-type-args) result is what's cached and reused. */
    fun membersNamedForCheck(
        typeFqn: String,
        typeArgs: List<TypeRef>,
        name: String
    ): List<KotlinSymbol> {
        if (name.isEmpty()) return emptyList()
        val idx = index
        // A synthetic class's members are volatile (resource-driven) — never pin them in the session-stable
        // check memo, or a just-added `strings.xml` string would be flagged unresolved until a full rebuild.
        if (idx == null || sourceClass(typeFqn) != null || isSyntheticType(typeFqn) || !classpathCacheUsable(
                idx
            )
        )
            return membersNamed(typeFqn, typeArgs, name)
        // A project JAVA SOURCE receiver changes on edit, so it is cached against the Java source stamp: a member
        // the user just typed into the Java class isn't wrongly flagged unresolved.
        return memoizedMembers(checkMembersMemo, 'c', "$typeFqn $name", typeFqn) {
            membersNamed(typeFqn, emptyList(), name)
        }
    }

    override fun supertypesOf(typeFqn: String): List<TypeRef> =
        kotlinSupertypesMemo(typeFqn).map { typeByFqn(it) }

    /** [kotlinSupertypes] memoized per FQN; the walk is the hot cost. A SOURCE type's chain (its FQN is in the
     *  project model) goes in the edit-dropped memo, everything else in the session-stable classpath memo.
     *  While the index is (re)BUILDING a classpath chain is INCOMPLETE (shapes gated / segments still opening),
     *  so it is computed uncached via [classpathCacheUsable] — otherwise a mid-build walk pins a partial chain
     *  (e.g. `SolidColor` with `Brush` missing) for the whole session, and since `isKnownType` recomputes fresh
     *  the two disagree → a false "SolidColor but Color expected" mismatch. Gated exactly like
     *  [ownAndInheritedCached]/`classpathTypeExists`; the memo is also cleared on a build start (see
     *  [classpathCacheUsable]), which the ready-only gate below previously left it out of. */
    /**
     * FQNs whose supertype walk is already running on this thread.
     *
     * [resolveTypeNameUncached]'s nested-type probe asks for the supertypes of the very class it is resolving
     * a supertype OF: `sealed interface Plan { object Full : Plan }` resolves `Plan` with `Full` as the
     * enclosing class, and the probe then wants `Full`'s supertypes. A re-entrant `getOrPut` on the memo
     * throws `IllegalStateException: Recursive update`, which surfaced as `Plan.Full` not being a `Plan` at
     * all -- every `return Plan.Full` from a function declared to return `Plan` was a type mismatch.
     *
     * Answering EMPTY there is right, not merely safe: the probe asks whether a SUPERTYPE of this class
     * declares `Plan`, and the chain it would need is the one being computed. The owner walk then strips a
     * segment and finds the enclosing `Plan` directly, which is the correct answer. A TOP-LEVEL sealed family
     * never hit this, because its name is not a nested one and the probe is skipped -- which is why only a
     * hierarchy nested in a class or object lost its supertypes.
     */
    private val supertypeWalkInProgress = ThreadLocalValue { HashSet<String>() }

    private fun kotlinSupertypesMemo(fqn: String): List<String> {
        val memo = if (model().classByFqn.containsKey(fqn)) sourceSupertypeMemo else {
            val idx = index
            if (idx != null && !classpathCacheUsable(idx)) return kotlinSupertypes(fqn, HashSet())
            classpathSupertypeMemo
        }
        memo[fqn]?.let { return it }
        // A project Java source class's supertypes can change on an edit: cached against the Java source stamp,
        // never pinned in the session-stable classpath memo.
        val stamp = if (memo === classpathSupertypeMemo) syncJavaSourceStamp() else null
        if (stamp != null) javaSourceSupertypeMemo[fqn]?.let { if (it.first == stamp) return it.second }
        val running = supertypeWalkInProgress.get()
        if (!running.add(fqn)) return emptyList()
        // Computed OUTSIDE the map, then stored. `getOrPut` is `computeIfAbsent`, and this walk re-enters the
        // same memo for a DIFFERENT key (a supertype's own supertypes), which `ConcurrentHashMap` rejects with
        // "Recursive update" the moment the nested insert triggers a resize -- an exception thrown out of the
        // analysis, which is a dead editor pane. Racing threads may both compute; the walk is a pure function
        // of the model, so the loser's result is identical.
        val computed = try {
            kotlinSupertypes(fqn, HashSet())
        } finally {
            running.remove(fqn)
        }
        if (stamp != null && isJavaSourceType(fqn)) javaSourceSupertypeMemo[fqn] = stamp to computed
        else memo[fqn] = computed
        return computed
    }

    /**
     * [ownAndInherited] memoized at the top level (its callers start a fresh `visited` set, so this never sees
     * the recursion's shared guard — the internal supertype recursion stays on the raw function). Only the
     * UNBOUND case (no type arguments) is cached: the walk's member names/kinds don't depend on type arguments
     * (same rationale as [checkMembersMemo]/[membersNamedForCheck]), while a generic receiver (`Box<String>`,
     * `List<Foo>`) still binds fresh — rare next to the flood of non-generic framework receivers a file hits.
     * Classpath types cache session-stable (dropped on build-start / withheld mid-build, like the other
     * classpath memos); source types cache into the edit-dropped memo.
     */
    /**
     * The members of a GENERIC library receiver bound to [typeArgs] (`List<Int>`), memoized per receiver type.
     * Binding substitutes the type arguments into every member of the type, and a file full of `xs.map { }`
     * over the same `List<Int>` rebound all of `List` per reference: the largest single source of what an
     * analysis pass allocated. Only a library type (whose members cannot change without a re-index, dropped
     * with the sibling classpath memos) with PLAIN arguments ([plainTypeKey]) is memoized; anything else binds
     * fresh as before.
     */
    private fun boundMembersCached(fqn: String, typeArgs: List<TypeRef>): List<KotlinSymbol> {
        val kfqn = Builtins.kotlinTypeFor(fqn) ?: fqn
        val idx = index
        val cacheable = !model().classByFqn.containsKey(kfqn) && !isSyntheticType(kfqn) &&
            (idx == null || classpathCacheUsable(idx))
        val key = if (cacheable) boundKey(kfqn, typeArgs) else null
        if (key == null) return ownAndInherited(fqn, typeArgs, HashSet())
        return memoizedMembers(classpathBoundMembersMemo, 'b', key, kfqn) { ownAndInherited(fqn, typeArgs, HashSet()) }
    }

    private fun boundKey(fqn: String, typeArgs: List<TypeRef>): String? {
        val sb = StringBuilder(fqn).append('<')
        for ((i, a) in typeArgs.withIndex()) {
            if (i > 0) sb.append(',')
            if (!plainTypeKey(a, sb)) return null
        }
        return sb.append('>').toString()
    }

    /**
     * Append [t]'s key when it is a plain type: a named class, possibly nullable, whose arguments are plain too.
     * A type parameter, a projection or a function-type flag carries meaning beyond its name, so such a type is
     * reported not plain (and its receiver is bound fresh) rather than risk two different types sharing a key.
     */
    private fun plainTypeKey(t: TypeRef, sb: StringBuilder): Boolean {
        if (t !is KotlinType) return false
        if (t.isTypeParameter || t.isExtensionFunctionType || t.isComposable || t.projection.isNotEmpty()) return false
        sb.append(t.qualifiedName)
        if (t.nullable) sb.append('?')
        if (t.typeArguments.isNotEmpty()) {
            sb.append('<')
            for ((i, a) in t.typeArguments.withIndex()) {
                if (i > 0) sb.append(',')
                if (!plainTypeKey(a, sb)) return false
            }
            sb.append('>')
        }
        return true
    }

    private fun ownAndInheritedCached(fqn: String, typeArgs: List<TypeRef>): List<KotlinSymbol> {
        // A generic class over its OWN parameters (`Outer<E>`, the `this` of its body) has exactly its unbound
        // members: served from the unbound memo rather than recomputed (type-parameter arguments make no bound key).
        if (typeArgs.isNotEmpty() && model().classByFqn.containsKey(Builtins.kotlinTypeFor(fqn) ?: fqn) &&
            typeArgs.all { (it as? KotlinType)?.isTypeParameter == true && it.typeArguments.isEmpty() } &&
            typeArgs.map { it.qualifiedName } == classTypeParameters(fqn)
        ) return ownAndInheritedCached(fqn, emptyList())
        if (typeArgs.isNotEmpty()) return boundMembersCached(fqn, typeArgs)
        val kfqn = Builtins.kotlinTypeFor(fqn) ?: fqn
        val idx = index
        return when {
            // While THIS class has a member whose type is mid-inference ([isInferringOwner]), enumerating its own
            // members returns that member re-entrant-null; pinning the partial list would leave it stuck untyped
            // for the session (`var x by mutableStateOf(emptyList<T>())`). Compute uncached in that window (only
            // for the owner class — other classes stay cached), like the mid-build partial-shape guard below.
            model().classByFqn.containsKey(kfqn) ->
                if (isInferringOwner(kfqn)) ownAndInherited(fqn, emptyList(), HashSet())
                else {
                    syncJavaSourceStamp() // a Kotlin class can inherit members from a Java source class
                    sourceOwnMembersMemo.getOrPut(kfqn) { ownAndInherited(fqn, emptyList(), HashSet()) }
                }
            // A synthetic class (Android `R`/`BuildConfig`, ViewBinding) is VOLATILE — its members change when
            // resources change — and cheap to enumerate (in-memory). Pinning it in the session-stable classpath
            // memo (dropped only on a (re)build) would make an added/edited `strings.xml` string never appear in
            // `R.string.` / `stringResource` completion until a full rebuild. Compute fresh: `synthetic()`
            // self-invalidates by list identity when the host swaps the resource-driven list.
            isSyntheticType(kfqn) -> ownAndInherited(fqn, emptyList(), HashSet())
            idx != null && !classpathCacheUsable(idx) -> ownAndInherited(
                fqn,
                emptyList(),
                HashSet()
            ) // mid-build: don't pin a partial shape
            // A project JAVA SOURCE class's members change on an edit/save, so it is never pinned in the
            // session-stable classpath memo; [memoizedMembers] caches it against the Java source stamp instead.
            else -> memoizedMembers(classpathOwnMembersMemo, 'o', kfqn, kfqn) { ownAndInherited(fqn, emptyList(), HashSet()) }
        }
    }

    private fun ownAndInherited(
        fqnRaw: String,
        typeArgs: List<TypeRef>,
        visited: MutableSet<String>
    ): List<KotlinSymbol> {
        // A JVM type maps to its Kotlin classifier (`java.lang.String` → `kotlin.String`), so member
        // enumeration uses the Kotlin built-in's real members + the Kotlin-keyed supertype chain.
        val fqn = Builtins.kotlinTypeFor(fqnRaw) ?: fqnRaw
        if (!visited.add(fqn)) return emptyList()
        syntheticMembers(fqn)?.let { return it }
        model().classByFqn[fqn]?.let { rc ->
            // Bind the source class's type parameters from the receiver's type arguments (`Box<String>` →
            // `value: T` becomes `value: String`). toSymbol marks the class's `T` as a type parameter, then
            // substituteSymbol replaces it. No type arguments (a raw use) → members keep their `T` (unbound).
            val classBindings = rc.typeParameterNames.zip(typeArgs).toMap()
            val readBindings = capturedReadBindings(classBindings, { rc.typeParameterNames }, { capturedUpperBounds(rc) })
            val own = rc.members.map {
                val sym = toSymbol(it, fqn, rc.typeParameterNames)
                if (classBindings.isEmpty()) sym else substituteSymbol(sym, classBindings, readBindings)
            }
            // An enum's `values()`/`valueOf()`/`entries` are compiler-synthesized (not written in source), so
            // the source model would otherwise miss them and `Color.values()` would flag unresolved.
            val synthetic = if (rc.isEnum) enumSyntheticMembers(fqn) else emptyList()
            // A compiler plugin's generated INSTANCE members (a future Parcelize provider's writeToParcel/…), for
            // the same reason: the parse-only model never runs the plugin. Cheap — gated on the class's annotations.
            val syntheticPlugin = syntheticInstanceMembers(rc)
            // Each supertype is enumerated WITH the arguments this class gives it (`class Sub : Box<Sb>` binds
            // Box's `S` to `Sb`, and `class B1<X> : B0<X>` passes the receiver's own binding of X through), so an
            // inherited member's parameter types are concrete. Without them a lambda filling an inherited
            // `S.() -> S` parameter had an unbound receiver and every member call in its body went unresolved.
            val tps = rc.typeParameterNames.toHashSet()
            val inherited = rc.superTypeTexts.mapNotNull { text ->
                val superFqn = sourceSupertypeFqn(text, rc.ctx, rc.fqn) ?: return@mapNotNull null
                val args = if ('<' !in text || "->" in text) emptyList()
                else markTypeParameters(typeFromText(text, rc.ctx, headerScopeOwner(fqn)), tps)?.typeArguments.orEmpty()
                    .map { if (classBindings.isEmpty()) it else substitute(it, classBindings) }
                superFqn to args
            }.flatMap { (superFqn, args) ->
                // The class's own `override fun invoke(myParamName: String)` replaces the function type's `invoke`,
                // whose `p1` names are not the class's.
                functionTypeSupertypeMembers(superFqn, args, visited)
                    ?.filter { inh -> own.none { it.name == inh.name && it.paramTypes.size == inh.paramTypes.size } }
                    ?: ownAndInherited(superFqn, args, visited)
            }
            // …and the supertypes the compiler adds that source never writes down ([implicitSupertypes]).
            // LAST, so an explicit supertype's override (or the class's own member) is found before the
            // inherited default — the enumeration is order-sensitive, first match wins.
            val implicit = implicitSupertypes(rc, fqn).flatMap { (superFqn, args) ->
                ownAndInherited(superFqn, args, visited)
            }
            return own + synthetic + syntheticPlugin + inherited + implicit
        }
        // `kotlin.Throwable` is a mapped built-in whose `.kotlin_builtins` shape is intentionally minimal
        // (`message`, `cause`); the rest of its API — `stackTrace`, `printStackTrace`, `localizedMessage`,
        // `addSuppressed`, `fillInStackTrace`, … — lives on `java.lang.Throwable`, and Kotlin surfaces it
        // through the mapping. Enumerate the JVM type's members WITH bean synthesis (so `getStackTrace()` →
        // the `stackTrace` property) instead of the stub, so `e.stackTrace`/`e.message` complete on any
        // `Throwable`/`Exception` (an exception caught as `java.lang.Exception` inherits this via its supertype
        // chain). Unlike `Any`/`String`, whose Kotlin built-in IS the full API, Throwable's is deliberately a
        // subset — so this is a Throwable-specific augmentation, not a general "read the java type" rule.
        if (fqn == "kotlin.Throwable") {
            typeShape(Builtins.javaTypeFor(fqn) ?: "java.lang.Throwable")
                ?.let { return membersFromShape(it, typeArgs, visited, synthesizeBeanProps = true) }
        }
        // Kotlin built-ins (List/Int/String/…): the real members, preferred over the java.* approximation.
        // These ARE Kotlin types (even though their bytecode is java.lang.String etc.), so NO synthetic Java
        // bean properties — `"".bytes` is not a Kotlin property of String. A mapped COLLECTION built-in also
        // gets the JDK methods Kotlin grafts on from its `java.util.*` type but leaves out of `.kotlin_builtins`
        // (`MutableList.replaceAll`/`sort`, `Map.getOrDefault`, …); see [additionalJvmMembers].
        builtinShape(fqn)?.let { shape ->
            // A built-in's constructors are not members: `kotlin.Enum`'s, named `Enum`, would otherwise be inherited
            // by every enum and shadow a user class of that name. [constructorsOf] reads them off the shape directly.
            val members = membersFromShape(shape, typeArgs, visited, synthesizeBeanProps = false)
                .filter { it.kind != SymbolKind.CONSTRUCTOR }
            val extraNames = Builtins.ADDITIONAL_JVM_MEMBERS[fqn] ?: return members
            return members + additionalJvmMembers(fqn, extraNames, typeArgs, members)
        }
        // Classpath BINARY (@Metadata Kotlin or plain Java/Android): the type's shape comes from the
        // persistent `kotlin.typeShape` index when built, else a live decode/bytecode read (graceful degrade
        // while indexing). Either way the generic shape is enumerated + bound the same way. Synthesize Java bean
        // properties (getX/isX/setX → x) ONLY for a genuine Java type — not a Kotlin `@Metadata` binary
        // (`shape.isKotlin`) and not a mapped type (its `fqn` was rewritten to `kotlin.*` above).
        typeShape(fqn)?.let {
            return membersFromShape(
                it,
                typeArgs,
                visited,
                synthesizeBeanProps = !it.isKotlin && !fqn.startsWith("kotlin.")
            )
        }
        // A concrete mapped collection (`java.util.HashMap`/`ArrayList`/…) with no loadable shape — the JDK isn't
        // indexed yet (dumb mode) or at all (standalone). Fall back to its built-in supertype chain so its members
        // (`MutableMap.put`, `MutableList.add`, …) still resolve, exactly as the interface forms already do, rather
        // than reporting a bogus unresolved-member. The shared `visited` set dedups the closure to each type once,
        // and `typeArgs` bind through (`HashMap<K,V>` → `MutableMap<K,V>`). On-device this block is skipped (the
        // platform shape resolves above); it only covers the no-shape case.
        Builtins.builtinSupertypes(fqn).takeIf { it.isNotEmpty() }?.let { supers ->
            val inherited = supers.flatMap { ownAndInherited(it, typeArgs, visited) }
            if (inherited.isNotEmpty()) return inherited
        }
        // Cross-language: a same-project Java SOURCE class (no .class, no metadata). Its members come LIVE from
        // an open editor buffer when the host serves one (so an unsaved Java edit is visible), else the
        // save-driven `java.membersByOwner` index — both decoded through the same [memberFromIndex]. Kept fresh
        // (never pinned) via [isJavaSourceType] in [ownAndInheritedCached] / [membersNamedForCheck].
        javaSourceMembers(fqn).takeIf { it.isNotEmpty() }?.let { return it }
        return emptyList()
    }

    /** Members of a same-project Java SOURCE class [fqn]: the host's LIVE open-buffer members if it has any for
     *  [fqn] (unsaved edits win), else the save-driven `java.membersByOwner` index. Both are [MemberValue]s
     *  carrying the shape encoded by [JavaSourceMemberCodec], rebuilt into full [KotlinSymbol]s here. */
    private fun javaSourceMembers(fqn: String): List<KotlinSymbol> {
        javaSourceMemberProvider(fqn)?.let { return it.map(::memberFromIndex) }
        return index?.exact<MemberValue>(MEMBERS_BY_OWNER, fqn)?.map(::memberFromIndex)?.toList() ?: emptyList()
    }

    /**
     * A project Java SOURCE class as the same [TypeShape] a bytecode-read Java class gets, so everything built on
     * shapes applies to it unchanged: inherited members through its supertypes (Java or library), assignability
     * to them, its type parameters bound by a receiver's type arguments, its constructors for a `Foo(...)` call,
     * bean properties for its getters. Built from the members the host serves for an open buffer, else the
     * `java.membersByOwner` index, and cached against the Java source stamp. Null for anything that isn't one,
     * and for an index entry from before the type entry existed (the members-only fallback still covers that).
     */
    private fun javaSourceShape(fqn: String): TypeShape? {
        val stamp = syncJavaSourceStamp()
        javaSourceShapeMemo[fqn]?.let { if (it.first == stamp) return it.second.value }
        val values = javaSourceMemberProvider(fqn)
            ?: index?.exact<MemberValue>(MEMBERS_BY_OWNER, fqn)?.toList()
            ?: emptyList()
        val computed = runCatching { buildJavaSourceShape(fqn, values) }.getOrNull()
        // A miss while the index is still building may only mean the file isn't indexed yet: don't pin it.
        if (computed != null || index?.status?.ready != false) javaSourceShapeMemo[fqn] = stamp to Holder(computed)
        return computed
    }

    private fun buildJavaSourceShape(fqn: String, values: List<MemberValue>): TypeShape? {
        val typeValue = values.firstOrNull { it.kind == JavaSourceMemberCodec.TYPE } ?: return null
        val type = JavaSourceMemberCodec.decodeType(typeValue.signature) ?: return null
        val names = JavaSourceNames(fqn, type)
        val classTypeParams = type.typeParameters.map { it.first }
        val classScope = classTypeParams.toSet()
        val simple = fqn.substringAfterLast('.')
        val ownerSym = KotlinSymbol(simple, SymbolKind.CLASS, origin = SOURCE)
        fun mods(sig: String, isMethod: Boolean, static: Boolean): Set<Modifier> = buildSet {
            when (JavaSourceMemberCodec.visibilityOf(sig, isMethod)) {
                "public" -> add(Modifier.PUBLIC)
                "protected" -> add(Modifier.PROTECTED)
            }
            if (static) add(Modifier.STATIC)
        }
        val members = ArrayList<KotlinSymbol>()
        var declaredConstructors = 0
        for (mv in values) when (mv.kind) {
            "method", JavaSourceMemberCodec.CONSTRUCTOR -> {
                val m = JavaSourceMemberCodec.decodeMethod(mv.signature) ?: continue
                val isCtor = mv.kind == JavaSourceMemberCodec.CONSTRUCTOR
                if (isCtor) declaredConstructors++
                if (JavaSourceMemberCodec.visibilityOf(mv.signature, isMethod = true) == "private") continue
                val ownTypeParams = JavaSourceMemberCodec.typeParametersOf(mv.signature)
                val scope = classScope + ownTypeParams.map { it.first }
                val paramTypes = m.paramTypes.mapIndexed { i, t ->
                    javaSourceType(if (i == m.varargIndex) t.removeSuffix("...").trim() else t, names, scope)
                }
                val returnType = if (isCtor) KotlinType(fqn, context = this) else javaSourceType(m.returnType, names, scope)
                members += KotlinSymbol(
                    name = if (isCtor) simple else mv.name,
                    kind = if (isCtor) SymbolKind.CONSTRUCTOR else SymbolKind.METHOD,
                    type = returnType,
                    owner = ownerSym,
                    modifiers = mods(mv.signature, isMethod = true, static = m.static),
                    origin = SOURCE,
                    signature = javaMethodDisplaySignature(m, if (isCtor) null else returnType),
                    typeParameters = ownTypeParams.map { it.first },
                    typeParameterBounds = ownTypeParams.map { (_, bound) ->
                        javaSourceType(bound.substringBefore('&'), names, scope) ?: KotlinType("kotlin.Any", context = this)
                    },
                    paramTypes = paramTypes,
                    paramNames = m.paramNames,
                    declaringClassFqn = fqn,
                    // Java has no default parameters, so arity is judged precisely.
                    paramHasDefault = List(paramTypes.size) { false },
                    varargParamIndex = m.varargIndex,
                )
            }
            "field" -> {
                val f = JavaSourceMemberCodec.decodeField(mv.signature) ?: continue
                val fieldType = javaSourceType(f.type, names, classScope)
                members += KotlinSymbol(
                    name = mv.name,
                    kind = SymbolKind.FIELD,
                    type = fieldType,
                    owner = ownerSym,
                    modifiers = mods(mv.signature, isMethod = false, static = f.static),
                    origin = SOURCE,
                    signature = fieldType?.let { ": $it" },
                    declaringClassFqn = fqn,
                )
            }
        }
        // A class that declares no constructor has the implicit public no-arg one.
        if (type.kind == "class" && declaredConstructors == 0) {
            members += KotlinSymbol(
                simple, SymbolKind.CONSTRUCTOR, type = KotlinType(fqn, context = this), owner = ownerSym,
                modifiers = setOf(Modifier.PUBLIC), origin = SOURCE, signature = "()", declaringClassFqn = fqn,
            )
        }
        if (type.kind == "enum") members += enumSyntheticMembers(fqn)
        val self = KotlinType(fqn, classTypeParams.map { KotlinType(it, isTypeParameter = true, context = this) }, context = this)
        val written = type.supertypes.map { if (it.isEmpty()) null else javaSourceType(it, names, classScope) }
        val supertypes = ArrayList<TypeRef>()
        when (type.kind) {
            "class" -> {
                supertypes += written.firstOrNull() ?: KotlinType(JAVA_OBJECT, context = this)
                written.drop(1).filterNotNullTo(supertypes)
            }
            "enum" -> { supertypes += KotlinType("java.lang.Enum", listOf(self), context = this); written.filterNotNullTo(supertypes) }
            "record" -> { supertypes += KotlinType("java.lang.Record", context = this); written.filterNotNullTo(supertypes) }
            "annotation" -> supertypes += KotlinType("java.lang.annotation.Annotation", context = this)
            else -> { written.filterNotNullTo(supertypes); supertypes += KotlinType(JAVA_OBJECT, context = this) }
        }
        return TypeShape(
            typeParameters = classTypeParams,
            typeParameterBounds = type.typeParameters.map { (_, bound) ->
                javaSourceType(bound.substringBefore('&'), names, classScope) ?: KotlinType(JAVA_OBJECT, context = this)
            },
            supertypes = supertypes,
            members = members,
            isInterface = type.kind == "interface" || type.kind == "annotation",
            isAbstract = type.isAbstract,
            isFinalClass = (type.isFinal && type.kind == "class") || type.kind == "record",
        )
    }

    /** What a name written in a Java source file resolves against: the declaring type [fqn] (and so its enclosing
     *  types), and the file's package, imports and declared types, from [type]. */
    private class JavaSourceNames(val fqn: String, val type: JavaSourceMemberCodec.SourceType) {
        val pkg = type.packageName
        /** The declaring type's dotted path within the file (`Outer.Inner`). */
        val path = if (pkg.isEmpty()) fqn else fqn.removePrefix("$pkg.")
        fun inFile(path: String) = if (pkg.isEmpty()) path else "$pkg.$path"
    }

    /**
     * A Java type AS WRITTEN in [names]' file, as the [KotlinType] a bytecode read of it would give: JVM class
     * names (`java.lang.String`, mapped to Kotlin later exactly as for a library), primitives as Kotlin
     * classifiers, arrays per [JAVA_PRIMITIVE_ARRAYS], wildcards as projections, and a name in [typeParams] as a
     * type parameter. Null when the head doesn't resolve; a type argument that doesn't resolve leaves the type raw.
     */
    private fun javaSourceType(raw: String?, names: JavaSourceNames, typeParams: Set<String>): KotlinType? {
        if (raw.isNullOrBlank()) return null
        var t = raw.trim()
        // Type-use annotations (`@NonNull String`) say nothing about the type itself.
        while (t.startsWith("@")) t = t.substringAfter(' ', "").trim()
        if (t.isEmpty()) return null
        if (t.endsWith("...")) t = t.removeSuffix("...").trim() + "[]"
        if (t.endsWith("[]")) {
            val element = t.removeSuffix("[]").trim()
            JAVA_PRIMITIVE_ARRAYS[element]?.let { return KotlinType(it, context = this) }
            val e = javaSourceType(element, names, typeParams) ?: return null
            return KotlinType("kotlin.Array", listOf(e), context = this)
        }
        JAVA_PRIMITIVES[t]?.let { return KotlinType(it, context = this) }
        if (t == "?") return KotlinType("kotlin.Any", context = this, projection = "*")
        if (t.startsWith("?")) {
            val rest = t.removePrefix("?").trim()
            return when {
                rest.startsWith("extends ") -> javaSourceType(rest.removePrefix("extends "), names, typeParams)?.withProjection("out")
                rest.startsWith("super ") -> javaSourceType(rest.removePrefix("super "), names, typeParams)?.withProjection("in")
                else -> KotlinType("kotlin.Any", context = this, projection = "*")
            }
        }
        val lt = t.indexOf('<')
        val head = (if (lt < 0) t else t.substring(0, lt)).trim()
        val argTexts = if (lt < 0) emptyList() else splitTypeArguments(t.substring(lt + 1, t.lastIndexOf('>').coerceAtLeast(lt + 1)))
        if (argTexts.isEmpty() && head in typeParams) return KotlinType(head, isTypeParameter = true, context = this)
        val fqn = resolveJavaSourceName(head, names) ?: return null
        val args = argTexts.map { javaSourceType(it, names, typeParams) }
        return KotlinType(fqn, if (args.any { it == null }) emptyList() else args.filterNotNull(), context = this)
    }

    /** [text]'s top-level comma-separated parts (`Map<K, List<V>>`'s inside → `K`, `List<V>`). */
    private fun splitTypeArguments(text: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var start = 0
        for (i in text.indices) when (text[i]) {
            '<' -> depth++
            '>' -> depth--
            ',' -> if (depth == 0) { out += text.substring(start, i).trim(); start = i + 1 }
        }
        text.substring(start).trim().takeIf { it.isNotEmpty() }?.let { out += it }
        return out
    }

    /**
     * A type name written in a Java source file, resolved by Java's rules: a type nested in the declaring type or
     * one enclosing it, a single-type import, the file's own package, an on-demand import, `java.lang`. A dotted
     * name resolves its first segment that way and keeps the rest, else is taken as fully qualified.
     */
    private fun resolveJavaSourceName(name: String, names: JavaSourceNames): String? {
        if ('.' in name) {
            val first = name.substringBefore('.')
            return resolveJavaSourceName(first, names)?.let { "$it.${name.substringAfter('.')}" } ?: name
        }
        // Nested in the declaring type or an enclosing one (innermost first), or a top-level type of the file.
        var scope: String? = names.path
        while (scope != null) {
            val candidate = "$scope.$name"
            if (candidate in names.type.fileTypes) return names.inFile(candidate)
            scope = scope.substringBeforeLast('.', "").ifEmpty { null }
        }
        if (name in names.type.fileTypes) return names.inFile(name)
        names.type.imports.firstOrNull { it.substringAfterLast('.') == name }?.let { return it }
        val samePackage = names.inFile(name)
        if (javaSourceNameExists(samePackage)) return samePackage
        for (star in names.type.starImports) {
            val candidate = "$star.$name"
            if (javaSourceNameExists(candidate)) return candidate
        }
        val lang = "java.lang.$name"
        if (name in JAVA_LANG_COMMON || javaSourceNameExists(lang)) return lang
        return null
    }

    /** Whether a class named [fqn] exists, by name only (no shape is built, so resolving one Java class's names
     *  never recurses into building another's). */
    private fun javaSourceNameExists(fqn: String): Boolean {
        if (model().classByFqn.containsKey(fqn)) return true
        if (javaSourceMemberProvider(fqn) != null) return true
        return index?.exactAll<ClassNameValue>(CLASS_NAMES, fqn.substringAfterLast('.'))?.any { it.fqn == fqn } == true
    }

    /** Whether [fqn] is a project JAVA SOURCE class (no `.class`) — an open buffer the host serves, or a
     *  SOURCE-origin entry in the shared `java.classNames` index. Such a class's members are VOLATILE (an edit
     *  or save must show), so its enumeration is never pinned in the session-stable classpath memos. The index
     *  probe is a single exact lookup, done only on a memo MISS (mirrors the uncached SOURCE lookups in
     *  [isKnownType] / [resolveTypeName]); a Kotlin source class never reaches here (the source model owns it). */
    private fun isJavaSourceType(fqn: String): Boolean {
        if (javaSourceMemberProvider(fqn) != null) return true
        return index?.exact<ClassNameValue>(JAVA_CLASS_NAMES, fqn.substringAfterLast('.'))
            ?.any { it.fqn == fqn && it.origin == IndexOrigin.SOURCE } == true
    }

    /**
     * The supertypes a source declaration has WITHOUT writing them — as (fqn, type arguments) pairs, to walk
     * alongside its declared ones. A classpath binary carries these explicitly (a Kotlin `@Metadata` enum lists
     * `kotlin.Enum<E>`, every JVM class lists `java.lang.Object`), which is why a LIBRARY enum's `name`
     * resolved all along while a source `enum class` reported "Unresolved reference: name":
     *  - an `enum class` extends `kotlin.Enum<Self>` — `name`, `ordinal`, `compareTo(other: E)`. The self type
     *    is passed as the argument so `compareTo` binds to the enum rather than staying an unbound `E`.
     *  - every classifier extends `kotlin.Any` — `equals`, `hashCode`, `toString`. Interfaces and objects
     *    included: `Any`'s members are callable on any reference.
     * The shared `visited` set makes this idempotent — a class that already reaches `Any` through a declared
     * supertype (or an enum, which reaches it through `Enum`) enumerates it once.
     */
    private fun implicitSupertypes(rc: RawClass, fqn: String): List<Pair<String, List<TypeRef>>> =
        if (rc.isEnum) listOf("kotlin.Enum" to listOf(typeByFqn(fqn)), "kotlin.Any" to emptyList())
        else listOf("kotlin.Any" to emptyList())

    /** The compiler-synthesized static members of a (source) enum [fqn]: `values(): Array<E>`,
     *  `valueOf(value: String): E`, and `entries: List<E>` (the `EnumEntries<E>`, modeled as a `List` for member
     *  access). STATIC, so they surface on type access (`Color.values()`) and resolve like a Java enum's. */
    private fun enumSyntheticMembers(fqn: String): List<KotlinSymbol> {
        val simple = fqn.substringAfterLast('.')
        val enumType = typeByFqn(fqn)
        val owner = KotlinSymbol(simple, SymbolKind.CLASS, origin = SOURCE)
        val static = setOf(Modifier.STATIC)
        return listOf(
            KotlinSymbol(
                "values", SymbolKind.METHOD, type = typeByFqn("kotlin.Array", listOf(enumType)),
                owner = owner, modifiers = static, origin = SOURCE, signature = "(): Array<$simple>"
            ),
            KotlinSymbol(
                "valueOf",
                SymbolKind.METHOD,
                type = enumType,
                owner = owner,
                modifiers = static,
                origin = SOURCE,
                signature = "(value: String): $simple",
                paramTypes = listOf(typeByFqn("kotlin.String")),
                paramNames = listOf("value")
            ),
            KotlinSymbol(
                "entries",
                SymbolKind.FIELD,
                type = typeByFqn("kotlin.collections.List", listOf(enumType)),
                owner = owner,
                modifiers = static,
                origin = SOURCE,
                signature = ": EnumEntries<$simple>"
            ),
        )
    }

    /** Rebuild a Java SOURCE member ([MemberValue] carrying a [JavaSourceMemberCodec]-encoded shape) into a
     *  full [KotlinSymbol]: `static` -> [Modifier.STATIC] (so a static method surfaces on `Type.` and resolves
     *  a `Type.m(...)` call), real parameter types/names + return type mapped to Kotlin, and `paramHasDefault`
     *  all-false (Java has no default arguments — so the applicability check validates arity precisely instead
     *  of backing off). An empty/legacy signature degrades to a bare name + kind. */
    private fun memberFromIndex(mv: MemberValue): KotlinSymbol {
        val ownerSym = KotlinSymbol(mv.owner.substringAfterLast('.'), SymbolKind.CLASS, origin = SOURCE)
        if (mv.kind == "method") {
            val m = JavaSourceMemberCodec.decodeMethod(mv.signature)
                ?: return KotlinSymbol(mv.name, SymbolKind.METHOD, owner = ownerSym, origin = SOURCE, signature = "()")
            // A vararg parameter's type is its ELEMENT type (`vararg xs: String`, not `Array<String>`) — matching
            // [KotlinSymbol.paramTypes]'s contract; the `...` is dropped so the element text maps straight through.
            val paramTypes = m.paramTypes.mapIndexed { i, t ->
                javaTypeTextToKotlin(if (i == m.varargIndex) t.removeSuffix("...").trim() else t)
            }
            val returnType = javaTypeTextToKotlin(m.returnType)
            return KotlinSymbol(
                name = mv.name,
                kind = SymbolKind.METHOD,
                type = returnType,
                owner = ownerSym,
                modifiers = if (m.static) setOf(Modifier.STATIC) else emptySet(),
                origin = SOURCE,
                paramTypes = paramTypes,
                paramNames = m.paramNames,
                // Java has no default parameters — a full false-mask (size == arity) lets the applicability
                // check judge arity precisely rather than back off on "unknown defaults".
                paramHasDefault = List(paramTypes.size) { false },
                varargParamIndex = m.varargIndex,
                signature = javaMethodDisplaySignature(m, returnType),
            )
        }
        val f = JavaSourceMemberCodec.decodeField(mv.signature)
        val fieldType = f?.type?.let { javaTypeTextToKotlin(it) }
        return KotlinSymbol(
            name = mv.name,
            kind = SymbolKind.FIELD,
            type = fieldType,
            owner = ownerSym,
            modifiers = if (f?.static == true) setOf(Modifier.STATIC) else emptySet(),
            origin = SOURCE,
            signature = fieldType?.let { ": $it" },
        )
    }

    /** Map a Java type TEXT as written (`String[]`, `int`, `List<String>`, `String...`) to a [KotlinType]:
     *  arrays / var-args -> `Array<E>` (primitives -> their specialised `*Array`), primitives -> their Kotlin
     *  classifier, otherwise the generic-aware [typeFromText] (with no file context — resolves built-ins,
     *  same-package/imported project types via the index). Null when the text is blank or doesn't resolve; the
     *  caller keeps the (null) slot so arity is preserved. */
    private fun javaTypeTextToKotlin(raw: String?): KotlinType? {
        if (raw.isNullOrBlank()) return null
        var t = raw.trim()
        if (t.endsWith("...")) t = t.removeSuffix("...").trim() + "[]" // a var-arg's element is an array here
        if (t.endsWith("[]")) {
            val element = t.removeSuffix("[]").trim()
            JAVA_PRIMITIVE_ARRAYS[element]?.let { return typeByFqn(it) }
            return typeByFqn("kotlin.Array", listOfNotNull(javaTypeTextToKotlin(element)))
        }
        JAVA_PRIMITIVES[t]?.let { return typeByFqn(it) }
        return typeFromText(t, null)
    }

    /** A Kotlin-style display signature for a decoded Java method: `(name: Type, vararg xs: E): Ret`. */
    private fun javaMethodDisplaySignature(m: JavaSourceMemberCodec.Method, returnType: KotlinType?): String {
        val params = m.paramNames.indices.joinToString(", ") { i ->
            val name = m.paramNames[i].ifEmpty { "p$i" }
            val isVararg = i == m.varargIndex
            val typeText = m.paramTypes.getOrNull(i)?.let { if (isVararg) it.removeSuffix("...").trim() else it }
            val rendered = typeText?.let { javaTypeTextToKotlin(it)?.toString() ?: it } ?: "Any"
            (if (isVararg) "vararg " else "") + "$name: $rendered"
        }
        return "($params)" + (returnType?.let { ": $it" } ?: "")
    }

    /** The name of the callable's own type parameter its extension receiver IS (`fun <T> T.twice()` -> `T`),
     *  or null when the receiver is a concrete type. */
    /** The upper bound of [ownerFqn]'s type parameter [name] as an FQN, `kotlin.Any` when it has none. */
    private fun classTypeParamBoundFqn(ownerFqn: String?, name: String): String {
        val cls = ownerFqn?.let { model().classByFqn[it] } ?: return "kotlin.Any"
        val bound = cls.typeParameterBounds.getOrNull(cls.typeParameterNames.indexOf(name))?.takeIf { it.isNotBlank() }
        return bound?.let { resolveTypeName(it, cls.ctx, headerScopeOwner(cls.fqn)) } ?: "kotlin.Any"
    }

    private fun sourceReceiverTypeParam(rc: RawCallable): String? {
        val text = rc.receiverText ?: return null
        val bare = text.substringBefore('<').removeSuffix("?").trim()
        return bare.takeIf { it in rc.typeParameterNames }
    }

    /**
     * The FQN a SOURCE extension's receiver is keyed under. A receiver that is the callable's own type parameter
     * (`fun <T> T.twice()`, `fun <T : CharSequence> T.len()`) is keyed under its upper bound, or `kotlin.Any`
     * when unbounded, the same convention @Metadata extensions follow. Resolving the bare `T` as a type name
     * found nothing, so every such source extension read as an unresolved reference.
     */
    private fun sourceReceiverFqn(rc: RawCallable, ownerFqn: String?): String? {
        val text = rc.receiverText ?: return null
        // A function-type receiver (`infix fun (() -> Unit).foo(...)`, `fun (suspend () -> T).bar()`) is keyed
        // under its `kotlin.FunctionN`, which the type-text reader assembles; read as a plain name it resolved to
        // nothing and the extension was never found on a lambda.
        if ("->" in text) return typeFromText(text, rc.ctx, ownerFqn)?.qualifiedName
        // An extension on a project TYPEALIAS (`typealias Stroke = List<Offset>`, `fun Stroke.extendedWith(…)`) is
        // an extension on the alias's target, so it is keyed there; under the alias name no value ever finds it.
        // A function-type receiver (`infix fun (() -> Unit).foo(...)`) is keyed under its `kotlin.FunctionN`.
        if ("->" in text) return typeFromText(text, rc.ctx, ownerFqn)?.qualifiedName
        val tp = sourceReceiverTypeParam(rc)
            ?: return typeAliasTargetFqn(text.substringBefore('<').removeSuffix("?").trim(), rc.ctx)
                ?: resolveTypeName(text, rc.ctx, ownerFqn)
        val bound = rc.typeParameterBounds.getOrNull(rc.typeParameterNames.indexOf(tp))?.takeIf { it.isNotBlank() }
        return bound?.let { resolveTypeName(it, rc.ctx, ownerFqn) } ?: "kotlin.Any"
    }

    fun extensionsFor(
        fqnRaw: String,
        typeArgs: List<TypeRef> = emptyList(),
        namePrefix: String = "",
        /** EXACT-name mode for resolution probes; see [membersForCompletion]. */
        exactName: Boolean = false,
    ): List<KotlinSymbol> {
        // A JVM receiver type maps to its Kotlin classifier so the Kotlin-keyed extensions apply (a value typed
        // `java.lang.String` still gets `String.uppercase`, a `java.util.List` gets `Iterable.map`).
        val fqn = Builtins.kotlinTypeFor(fqnRaw) ?: fqnRaw
        // Always include kotlin.Any: `T.let`/`also`/`run`/`apply`/… (unbounded type-param receiver) are keyed
        // there and apply to every instance, and a builtin supertype chain may not list Any explicitly.
        // Plus the JVM type a Kotlin TYPEALIAS stands for. `kotlin.text.StringBuilder` is an alias for
        // `java.lang.StringBuilder`, and the stdlib's extensions on it (`clear`, `setRange`) are keyed by the
        // JVM name -- while a value declared `sb: StringBuilder` resolves to the ALIAS, whose supertype chain
        // is `CharSequence`/`Any` and never mentions the JVM type. So the two sides were keyed under different
        // names and `sb.clear()` read as an unresolved reference. `isNotEmpty` hid it: that one IS keyed under
        // the alias, which is why the alias, inline-only declarations and the `set` prefix each looked
        // innocent when tried on their own.
        val aliased = listOfNotNull(Builtins.javaTypeFor(fqn))
        val targets = (listOf(fqn, "kotlin.Any") + aliased + kotlinSupertypesMemo(fqn)).toHashSet()
        val m = PrefixMatcher(namePrefix)
        fun matches(name: String) = when {
            namePrefix.isEmpty() -> true
            exactName -> name == namePrefix
            else -> m.matches(name)
        }
        // Classpath extensions: from the persistent `kotlin.callables` index when wired (prefix-queried per
        // receiver, so the large per-receiver + `kotlin.Any` buckets stay on disk and only the prefix matches
        // load), else the in-memory scan fallback (standalone / tests with no index). Either way the prefix
        // is applied BEFORE bindExtensionReceiver, which allocates a fresh symbol per generic receiver.
        // A camel-hump prefix pushes only its guaranteed first character into the packed key
        // ([PrefixMatcher.indexPrefix]); the matcher then narrows the bucket before symbols materialize.
        val idx = queryIndex
        val fromClasspath = if (idx != null) {
            // Progressive while indexing ("dumb mode"): the query runs over whatever segments are already
            // open — partial results instead of a blackout — and [classpathCacheUsable] keeps those partial
            // answers OUT of the session memos until the index is ready. Never a live jar scan.
            val cacheable = classpathCacheUsable(idx) // false while building / before ready
            run {
                // The stdlib's extensions (`Iterable.map`, `String.trim`) are in the index too — the host adds
                // the bundled stdlib jar to the index scope — so a single prefix query per receiver covers them.
                // The `.kotlin_builtins` extensions (`String?.plus`, `Any?.toString`) have no `.class` facade, so
                // they are in their own index, keyed the same way.
                fun query(t: String) = listOf(KotlinCallableIndex.id, KotlinBuiltinCallableIndex.id).flatMap { id ->
                    idx.prefix<CallableShape>(id, KotlinCallableIndex.extPrefix(t, m.indexPrefix), EXTENSION_QUERY_LIMIT)
                        .filter { matches(it.value.name) }
                        .map { it.value.toSymbol(this) }.toList()
                }
                KotlinPerf.span("ext.index") {
                    targets.flatMap { t ->
                        // The mode rides the key: an exact probe's narrow result must never serve a lenient query.
                        val key = (if (exactName) "=" else "~") + t + ' ' + namePrefix
                        if (cacheable) classpathExtMemo.getOrPut(key) { query(t) } else query(t)
                    }
                }
            }
        } else {
            val scan = reader.scan(this)
            targets.flatMap { scan.extensionsByReceiver[it].orEmpty() }.filter { matches(it.name) } +
                // `reader` scans only `.class`; the `.kotlin_builtins` extensions come from the live decode.
                builtins.topLevelCallables().filter { it.receiverTypeFqn in targets && matches(it.name) }
        }
        val fromSource = sourceExtensionsOn(targets, ::matches)
        // Cross-file source extensions from the persistent `kotlin.callables.source` index — available as
        // soon as the file is index-synced, without waiting on the in-memory source model to warm. The
        // completion dedup folds an entry together with its model twin once both exist.
        val fromSourceIndex = if (idx != null) {
            targets.flatMap { t ->
                idx.prefix<CallableShape>(
                    KotlinSourceCallableIndex.id,
                    KotlinCallableIndex.extPrefix(t, m.indexPrefix),
                    EXTENSION_QUERY_LIMIT
                )
                    .filter { matches(it.value.name) }
                    .map { it.value.toSymbol(this, SOURCE) }
            }
        } else emptyList()
        // Drop compiler/runtime-implementation callables (e.g. `kotlin.jvm.internal.PrimitiveSpreadBuilder`'s
        // `getSize`, mis-keyed as a `kotlin.Any` extension) — never user-visible. Then bind the extension
        // receiver's type params (Iterable<T>.map, T.also) from the actual receiver.
        return (fromClasspath + fromSource + fromSourceIndex)
            .filterNot { isImplementationCallable(it) }
            .map { bindExtensionReceiver(it, fqn, typeArgs) }
    }

    /**
     * The model's top-level source extensions whose receiver is one of [targets] and whose name [matches], in
     * declaration order. Resolving an extension's receiver text is the expensive half (type names, typealias
     * expansion through the file's imports), and it used to be redone for EVERY source extension on EVERY
     * receiver lookup: the analyzer's hottest path on a project with many extensions. The receiver of each is
     * now resolved once per source model (a model is rebuilt whenever a declaration can have changed) and per
     * classpath epoch, and only while the classpath answers are stable ([classpathCacheUsable]); before that,
     * each lookup resolves them afresh as it did.
     */
    private fun sourceExtensionsOn(targets: Set<String>, matches: (String) -> Boolean): List<KotlinSymbol> {
        val model = model()
        val all = model.extensions
        if (all.isEmpty()) return emptyList()
        val stable = queryIndex?.let { classpathCacheUsable(it) } ?: true
        if (!stable) return all.filter { matches(it.name) && sourceReceiverFqn(it, null) in targets }.map { toSymbol(it, null) }
        // A receiver can name a project JAVA class, which the source model does not cover: its stamp keys it too.
        val javaStamp = javaSourceStamp()
        val memo = sourceExtReceiverMemo.let { memo ->
            if (memo != null && memo.model === model && memo.epoch == classpathEpoch && memo.javaStamp == javaStamp) memo
            else {
                val epoch = classpathEpoch
                val map = HashMap<String, MutableList<Int>>()
                all.forEachIndexed { i, rc -> sourceReceiverFqn(rc, null)?.let { map.getOrPut(it) { ArrayList(2) } += i } }
                SourceExtReceivers(model, epoch, javaStamp, map, arrayOfNulls(all.size)).also { sourceExtReceiverMemo = it }
            }
        }
        val byReceiver = memo.byReceiver
        var picked: MutableList<Int>? = null
        for (t in targets) byReceiver[t]?.let { (picked ?: ArrayList<Int>().also { picked = it }).addAll(it) }
        val indices = picked ?: return emptyList()
        if (indices.size > 1) indices.sort()
        val out = ArrayList<KotlinSymbol>(indices.size)
        var last = -1
        for (i in indices) {
            if (i == last) continue
            last = i
            val rc = all[i]
            // The unbound symbol is the same for every lookup under one model; binding to the receiver is the
            // caller's, per lookup.
            if (matches(rc.name)) out += memo.symbols[i] ?: toSymbol(rc, null).also { memo.symbols[i] = it }
        }
        return out
    }

    private class SourceExtReceivers(
        val model: ModuleSourceModel,
        val epoch: Long,
        val javaStamp: Long,
        val byReceiver: Map<String, List<Int>>,
        /** Each extension's unbound symbol, built on first use. */
        val symbols: Array<KotlinSymbol?>,
    )

    @Volatile
    private var sourceExtReceiverMemo: SourceExtReceivers? = null

    /**
     * Member extensions an `import` can bring into scope, applicable to a receiver in [receiverTargets] and
     * matching [namePrefix]: those declared in a PROJECT-SOURCE singleton container, an `object` (incl. a
     * nested one) or a `companion object`. That is the only member-extension shape an import reaches (a plain
     * class's needs a dispatch receiver), and it is how the widespread "extensions namespaced in an object"
     * idiom is meant to be used:
     *
     * ```
     * object StringUtils { fun String.twice() = this + this }   // one file
     * import util.StringUtils.twice                             // another
     * "a".twice()
     * ```
     *
     * COMPLETION-ONLY: these are NOT in scope until the import exists, so resolution/diagnostics must keep
     * flagging an un-imported call (the offer carries the import edit, which is what makes accepting it
     * resolve; see `KotlinResolver.scopeMemberExtensions` case (c) for the in-scope path). Each symbol
     * carries its container as [KotlinSymbol.declaringClassFqn]: the import line is spelled from it.
     *
     * A CLASSPATH container's member extensions are deliberately absent, since they are already receiver-keyed in
     * `kotlin.callables`, so [extensionsFor] returns them and only the import edit was missing.
     */
    fun importableSingletonExtensions(
        receiverTargets: Set<String>,
        namePrefix: String,
    ): List<KotlinSymbol> {
        val candidates = model().singletonExtensions
        if (candidates.isEmpty() || receiverTargets.isEmpty()) return emptyList()
        val m = PrefixMatcher(namePrefix)
        val out = ArrayList<KotlinSymbol>()
        for ((rc, mem) in candidates) {
            // Name first: the receiver-text resolution below is the expensive half, and a keystroke's prefix
            // rules out nearly every candidate.
            if (namePrefix.isNotEmpty() && !m.matches(mem.name)) continue
            val recvFqn = sourceReceiverFqn(mem, rc.fqn) ?: continue
            if (recvFqn !in receiverTargets) continue
            out += toSymbol(mem, rc.fqn, rc.typeParameterNames, declaringFqn = rc.fqn)
        }
        return out
    }

    /** True for a callable in a Kotlin compiler/runtime *implementation* package (`kotlin.jvm.internal`,
     *  `kotlin.coroutines.jvm.internal`, `kotlin.internal`, `kotlin.reflect.jvm.internal`). These are public in
     *  bytecode (so not flagged `internal`) but are never user-facing API, so they must not appear in
     *  completion / member resolution. */
    private fun isImplementationCallable(s: KotlinSymbol): Boolean {
        // Perf counter: this is the CPU trace's #1 app frame — cheap per call but called per scored
        // extension/overload candidate, so its count is a direct readout of an overload-scoring blowup
        // (surfaced as `resolveOps=N` in the kotlin-perf trace lines). No-op unless timing is enabled.
        KotlinPerf.bump()
        // Read in place rather than through `substringBeforeLast` and a `"$it."` per package: this runs for every
        // extension and overload candidate, and those two strings were a measurable share of a pass's garbage.
        val pkg = s.packageName
        if (pkg != null) return IMPLEMENTATION_PACKAGES.any { inPackage(pkg, pkg.length, it) }
        val owner = s.declaringClassFqn ?: return false
        val end = owner.lastIndexOf('.')
        if (end <= 0) return false
        return IMPLEMENTATION_PACKAGES.any { inPackage(owner, end, it) }
    }

    /** Whether the first [length] chars of [text] are package [pkg] or a subpackage of it. */
    private fun inPackage(text: String, length: Int, pkg: String): Boolean =
        length >= pkg.length && text.startsWith(pkg) && (length == pkg.length || text[pkg.length] == '.')

    /**
     * What a bare `Type.` reference can see through [typeFqnRaw]'s companion object: the companion behaves as
     * an instance, so its own members (Compose's `Color.Black`/`White`), its inherited members, AND the
     * extensions applicable to it (`Modifier.Companion : Modifier` → `Modifier.padding`/`background`) are all
     * in scope. Empty when the type declares no companion object. Built-ins already flatten companion members
     * as statics, so this is the classpath-binary / project-source equivalent. Object methods are dropped as
     * noise (a `Type.` reference shouldn't surface `equals`/`hashCode`/`toString`).
     */
    fun companionMembersFor(typeFqnRaw: String, namePrefix: String = ""): List<KotlinSymbol> {
        val idx = index
        val fqn = Builtins.kotlinTypeFor(typeFqnRaw) ?: typeFqnRaw
        // Cache for a CLASSPATH type (session-stable); a source type — whose companion changes on edit — and a
        // mid-build index go uncached (mirrors [membersNamedForCheck]).
        if (idx == null || sourceClass(fqn) != null || !classpathCacheUsable(idx))
            return computeCompanionMembers(typeFqnRaw, namePrefix)
        return companionMembersMemo.getOrPut("$typeFqnRaw\u0000$namePrefix") {
            computeCompanionMembers(
                typeFqnRaw,
                namePrefix
            )
        }
    }

    private fun computeCompanionMembers(
        typeFqnRaw: String,
        namePrefix: String
    ): List<KotlinSymbol> {
        val fqn = Builtins.kotlinTypeFor(typeFqnRaw) ?: typeFqnRaw
        val companion = companionObjectFqn(typeFqnRaw)?.let { companionFqn ->
            membersForCompletion(
                companionFqn,
                emptyList(),
                namePrefix
            ).filter { it.name !in OBJECT_METHODS }
        } ?: emptyList()
        // A compiler-plugin's type-accessible synthetics (kotlinx.serialization's `Foo.serializer()`) surface here
        // too — even for a `@Serializable` class with NO explicit companion, whose companion the plugin synthesizes.
        return companion + syntheticStaticMembers(fqn, namePrefix)
    }

    /** The companion object of [typeFqnRaw] as a completion candidate — its declared simple name (`Companion`
     *  by default, or a named companion's name), reached statically through the type (`Test.Companion`). Null
     *  when the type has no companion object. Offered at a `Type.` reference alongside the companion's members. */
    fun companionObjectSymbol(typeFqnRaw: String): KotlinSymbol? {
        val companionFqn = companionObjectFqn(typeFqnRaw) ?: return null
        val fqn = Builtins.kotlinTypeFor(typeFqnRaw) ?: typeFqnRaw
        return KotlinSymbol(
            name = companionFqn.substringAfterLast('.'),
            kind = SymbolKind.CLASS,
            type = typeByFqn(companionFqn),
            modifiers = setOf(Modifier.STATIC),
            origin = if (sourceClass(fqn) != null) SOURCE else BINARY,
        )
    }

    /**
     * A member reachable by a fully-qualified import path — a companion-object member
     * (`import …MainActivity.Companion.TAG`), a plain `object` member (`import …Config.DEBUG`), or a companion
     * member imported through its enclosing class (`import …MainActivity.TAG`, which Kotlin also permits) —
     * resolved to its symbol so a bare reference to the imported simple name gets a type. Null when the
     * container declares no such member. The declared type/inference machinery treats the result exactly like a
     * top-level property, so a chain off it (`TAG.length`) resolves.
     */
    fun importedMemberSymbol(memberFqn: String): KotlinSymbol? {
        val container = memberFqn.substringBeforeLast('.', "")
        val name = memberFqn.substringAfterLast('.')
        if (container.isEmpty() || name.isEmpty()) return null
        // The container is itself an `object` / companion-object FQN (`…MainActivity.Companion`, `…Config`):
        // the member is declared directly on it.
        membersNamed(
            container,
            emptyList(),
            name
        ).firstOrNull { !it.isExtension && it.name == name }
            ?.let { return it }
        // The container is the ENCLOSING class of a companion member (`import Outer.member`): companion members
        // are also accessible statically through the class name.
        return companionMembersFor(container, name).firstOrNull { it.name == name }
    }

    /**
     * Whether [typeFqnRaw] is a Kotlin `object` singleton (`CardDefaults`, `MaterialTheme`). A bare reference
     * to it denotes the INSTANCE, so completion off `Obj.` lists its members like an instance's rather than
     * statics off a type. Checks the project source model first, then decoded classpath metadata.
     */
    fun isObject(typeFqnRaw: String): Boolean {
        val fqn = Builtins.kotlinTypeFor(typeFqnRaw) ?: typeFqnRaw
        model().classByFqn[fqn]?.let { return it.isObject && !it.isCompanion }
        // From the type-shape index (or live decode when no index is wired); null/false in dumb mode.
        return typeShape(fqn)?.isObject == true
    }

    /**
     * Whether [typeFqnRaw] is a singleton `object`, **including a companion object** (which [isObject]
     * deliberately excludes, since a bare `Foo.` reference there denotes the class, not the companion).
     *
     * Used to decide whether an imported member is reachable without a dispatch receiver: a member of a
     * singleton is, so `import okhttp3.MediaType.Companion.toMediaType` puts that member extension in scope,
     * whereas a member extension of a regular class can never be imported.
     */
    fun isSingletonObject(typeFqnRaw: String): Boolean {
        val fqn = Builtins.kotlinTypeFor(typeFqnRaw) ?: typeFqnRaw
        model().classByFqn[fqn]?.let { return it.isObject }
        if (typeShape(fqn)?.isObject == true) return true
        // A CLASSPATH companion's own shape does not come back with `isObject` set (bytecode/`@Metadata` model
        // it as a nested class), so ask the ENCLOSING class whether this is its companion. Exact rather than a
        // "the simple name is Companion" guess, so a named `companion object Factory` is recognized too.
        val outer = fqn.substringBeforeLast('.', "")
        return outer.isNotEmpty() && companionObjectFqn(outer) == fqn
    }

    /** The companion object's FQN for [typeFqnRaw] (`androidx…Color` → `androidx…Color.Companion`, a
     *  named one `kotlinx.coroutines.CoroutineName` → `kotlinx.coroutines.CoroutineName.Key`), or null if it
     *  has none. */
    internal fun companionObjectFqn(typeFqnRaw: String): String? {
        val fqn = Builtins.kotlinTypeFor(typeFqnRaw) ?: typeFqnRaw
        model().classByFqn[fqn]?.let { return it.companionObjectName?.let { name -> "$fqn.$name" } }
        return typeShape(fqn)?.companionObjectName?.let { "$fqn.$it" }
    }

    /**
     * The shape of a classpath BINARY type [fqn]: from the persistent `kotlin.typeShape` index when it has
     * been built (cross-launch, survives analyzer eviction), else a live decode/bytecode read so completion
     * degrades gracefully while the index is still building. Kotlin mapped types are routed to their JVM type
     * (`kotlin.collections.List` → `java.util.List`) for both, matching the live `javaShape` lookup. Returns
     * null for a non-classpath type (handled elsewhere: source model, built-ins, synthetic, Java source index).
     *
     * Memoized in [classpathShapeMemo], where the MISS matters as much as the hit: a simple name that is not a
     * type is probed once per default-imported package by [resolveTypeName]'s star-import loop, and each probe
     * is a segment read per classpath artifact. Bypassed (live query) when no index is wired or while one is
     * building — [classpathCacheUsable] — so a partial index is never cached. Alias chains re-enter through the
     * depth-carrying overload below, which is deliberately NOT memoized: the depth is part of its meaning, and
     * the chain is bounded and rare.
     */
    /** The shape of [fqn]: a classpath binary's, else a project Java source class's ([javaSourceShape]). */
    private fun typeShape(fqn: String): TypeShape? = classpathTypeShape(fqn) ?: javaSourceShape(fqn)

    private fun classpathTypeShape(fqn: String): TypeShape? {
        // The raw [index] here, not [queryIndex]: this gate is about whether the ANSWER is stable enough to
        // cache, which [classpathCacheUsable] already decides (a settled-but-partial index answers from the
        // live reader, and jars can't change under us, so those answers memoize too). Which source answers is
        // the inner overload's decision.
        val idx = index ?: return typeShape(fqn, aliasDepth = 0)
        if (!classpathCacheUsable(idx)) return typeShape(fqn, aliasDepth = 0)
        classpathShapeMemo[fqn]?.let { return it.value }
        val computed = typeShape(fqn, aliasDepth = 0)
        classpathShapeMemo[fqn] = Holder(computed)
        return computed
    }

    private fun typeShape(fqn: String, aliasDepth: Int): TypeShape? {
        // The type-shape index is keyed by dot-form FQNs, but a binary's supertype FQN arrives in bytecode
        // `$`-nested form (e.g. `FrameLayout.LayoutParams`'s super is `android.view.ViewGroup$MarginLayoutParams`).
        // Normalize so an inherited-member walk up a nested-class chain doesn't miss the index — otherwise it
        // used to drop everything inherited through a nested supertype (e.g. `FrameLayout.LayoutParams.MATCH_PARENT`,
        // which is declared two levels up on `ViewGroup.LayoutParams`). The live reader path already tolerates
        // `$` via classBytes's `.`↔`$` retry; only the index's exact-key lookup needs the dot form.
        val dotFqn = if ('$' in fqn) fqn.replace('$', '.') else fqn
        val lookupFqn = Builtins.javaTypeFor(dotFqn) ?: dotFqn
        queryIndex?.let { idx ->
            // The persistent `kotlin.typeShape` index is the SOLE source for classpath binaries once wired —
            // no live decode/bytecode read, ever (that's the index's job; it decoded these at build time).
            // Empty until the index is ready ("dumb mode"); a genuine post-ready miss simply doesn't resolve
            // until the next re-index rather than triggering a jar read.
            if (!idx.status.ready) return null
            idx.exact<TypeShape>(TYPE_SHAPE, lookupFqn).firstOrNull()?.let { return it.withContext(this) }
            return aliasedShape(lookupFqn, aliasDepth)
        }
        // No index wired (standalone / tests): live decode/bytecode is the only classpath source.
        reader.decoded(dotFqn, this)?.let { return TypeShape.of(it, this) }
        javaShape(lookupFqn)?.let { return TypeShape.of(it) }
        return aliasedShape(lookupFqn, aliasDepth)
    }

    /**
     * The shape a LIBRARY `typealias` named [fqn] stands for: its target's shape. A top-level typealias has no
     * `.class` of its own (it lives in its file facade's `@Metadata`), so no shape is stored under its own name
     * and `androidx.compose.ui.graphics.Shader` resolved to nothing. Its members, supertypes and very existence
     * come from `android.graphics.Shader`, the type it expands to. The alias target is carried
     * by the per-package [KotlinPackageDeclIndex] entry. Mirrors the mapped-type redirect one step up
     * ([Builtins.javaTypeFor]): the name changes, the type is the same. [aliasDepth] bounds an alias chain (and
     * a cyclic one, which a corrupt index could present).
     */
    private fun aliasedShape(fqn: String, aliasDepth: Int): TypeShape? {
        if (aliasDepth >= MAX_ALIAS_DEPTH) return null
        val target = libraryTypeAliasTarget(fqn) ?: return null
        if (target == fqn) return null
        return typeShape(target, aliasDepth + 1)
    }

    /**
     * The shape of a Kotlin BUILT-IN type [fqn] (`kotlin.collections.List`, `kotlin.Int`, …): from the
     * `kotlin.builtins` index when wired (built once from the stdlib's `.kotlin_builtins`), else the live
     * [BuiltinsReader] decode (standalone / tests). Null in dumb mode (index not ready) and for a non-built-in.
     * Like [typeShape], the index is the sole source once wired — no live `.kotlin_builtins` read.
     */
    private fun builtinShape(fqn: String): TypeShape? {
        val idx = queryIndex ?: return builtins.lookup(fqn, this)
        // Memoized (hit AND miss) like [typeShape]: the abstract-instantiation / non-instantiable / companion
        // probes each fall through to this for the same fqn, and a non-built-in name misses here every time.
        if (!classpathCacheUsable(idx)) {
            if (!idx.status.ready) return null
            return idx.exact<TypeShape>(BUILTINS, fqn).firstOrNull()?.withContext(this)
        }
        builtinShapeMemo[fqn]?.let { return it.value }
        val computed = idx.exact<TypeShape>(BUILTINS, fqn).firstOrNull()?.withContext(this)
        builtinShapeMemo[fqn] = Holder(computed)
        return computed
    }

    /** Enumerate one type level from its [shape]: own members (with the receiver's [typeArgs] bound into their
     *  generic signatures) plus members inherited from each generic supertype (the binding substituted into the
     *  supertype's arguments first, so `List<String> : Collection<String>` keeps `stream()` typed). */
    /**
     * Splice source-recovered parameter NAMES + javadoc/KDoc into a binary member symbol when sources are
     * attached (a no-op when none, or for source symbols). Java bytecode strips parameter names (only `p0`/`p1`
     * survive) and neither bytecode nor `@Metadata` carries doc comments, so the editor would otherwise show
     * `p0: View` and no docs; this fills the real names (rebuilding the display signature) and the doc text.
     * Provider lookups are cached per-type on the provider side, so calling per-member is cheap.
     */
    private fun enrich(s: KotlinSymbol): KotlinSymbol {
        if (sourceDoc === SourceDocProvider.NONE || s.origin.fromSource) return s
        if (s.kind != SymbolKind.METHOD && s.kind != SymbolKind.CONSTRUCTOR) return s
        val owner = s.declaringClassFqn ?: return s
        val md = sourceDoc.method(owner, s.name, s.paramTypes.size) ?: return s
        val needNames = s.paramNames.isEmpty() || s.paramNames.all { isSyntheticParamName(it) }
        val names = if (needNames && md.names.size == s.paramTypes.size) md.names else s.paramNames
        val sig = if (names !== s.paramNames) rewriteParamNames(s.signature, names) else s.signature
        val doc = s.documentation() ?: md.doc
        return if (names === s.paramNames && doc == s.documentation()) s
        else s.withSourceDoc(names = names, sig = sig, docText = doc)
    }

    /**
     * The platform API level of a BINARY symbol: a method or constructor by its declaring class, a Java
     * accessor property by its getter, a class by its name. Null for project code, for a module with no
     * table, and for an API the table does not list.
     */
    fun apiLevelOf(s: KotlinSymbol): ApiLevel? {
        if (s.origin.fromSource || s.isExtension) return null
        val levels = apiContext()?.levels ?: return null
        val owner = s.declaringClassFqn
        return when (s.kind) {
            SymbolKind.METHOD -> owner?.let { levels.methodLevel(it, s.name, null, s.paramTypes.size) }
            SymbolKind.CONSTRUCTOR -> owner?.let { levels.methodLevel(it, "<init>", null, s.paramTypes.size) ?: levels.classLevel(it) }
            SymbolKind.FIELD -> owner?.let {
                val getter = if (s.name.length > 2 && s.name.startsWith("is") && s.name[2].isUpperCase()) s.name
                else "get" + s.name.replaceFirstChar { c -> c.uppercaseChar() }
                levels.methodLevel(it, getter, null, 0)
            }
            SymbolKind.CLASS, SymbolKind.INTERFACE, SymbolKind.ENUM, SymbolKind.ANNOTATION_TYPE ->
                ((s.type as? KotlinType)?.qualifiedName ?: owner)?.let(levels::classLevel)
            else -> null
        }
    }

    /** [doc] with [s]'s API-level line in front ([ApiLevel.prependTo]), or [doc] itself when there is none. */
    fun withApiLevel(s: KotlinSymbol, doc: String?): String? {
        val level = apiLevelOf(s) ?: return doc
        return level.prependTo(doc, apiContext()?.platform ?: ApiPlatform.ANDROID).ifEmpty { doc }
    }

    /**
     * A BINARY symbol's doc comment from the attached sources, for the quick-doc popup: the raw comment (markup
     * kept) when the provider has one, else its cleaned text. Null for project code and when no source is
     * attached. Types are answered here and nowhere else, since [enrich] only reaches members, so a library
     * class like `ComponentActivity` used to hover with an empty doc even with its sources downloaded.
     */
    fun sourceDocOf(s: KotlinSymbol): SourceDocText? {
        if (sourceDoc === SourceDocProvider.NONE || s.origin.fromSource) return null
        val owner = s.declaringClassFqn
        return when (s.kind) {
            SymbolKind.METHOD, SymbolKind.CONSTRUCTOR -> owner?.let { o ->
                val arity = s.paramTypes.size
                sourceDoc.methodRaw(o, s.name, arity)?.let { SourceDocText(it, raw = true) }
                    ?: sourceDoc.method(o, s.name, arity)?.doc?.let { SourceDocText(it, raw = false) }
            }
            SymbolKind.CLASS, SymbolKind.INTERFACE, SymbolKind.ENUM, SymbolKind.ANNOTATION_TYPE, SymbolKind.RECORD ->
                ((s.type as? KotlinType)?.qualifiedName ?: owner)?.let { fqn ->
                    sourceDoc.classDocRaw(fqn)?.let { SourceDocText(it, raw = true) }
                        ?: sourceDoc.classDoc(fqn)?.let { SourceDocText(it, raw = false) }
                }
            else -> null
        }?.takeIf { it.text.isNotBlank() }
    }

    /**
     * A BINARY type's doc for the completion popup, cleaned of javadoc markup as a member's is in [enrich]
     * (which reaches members only, so a class like `ScrollView` completed with no docs at all). Null for project
     * code, non-types, and a type the attached sources or the bundled platform docs do not cover.
     */
    fun typeDocForCompletion(s: KotlinSymbol): String? {
        if (sourceDoc === SourceDocProvider.NONE || s.origin.fromSource) return null
        if (s.kind != SymbolKind.CLASS && s.kind != SymbolKind.INTERFACE && s.kind != SymbolKind.ENUM &&
            s.kind != SymbolKind.ANNOTATION_TYPE && s.kind != SymbolKind.RECORD
        ) return null
        // A class read back from the classpath index may carry neither a type nor a declaring class, only its
        // package: `android.widget` + `ScrollView`, which is how an unimported type reaches completion.
        val fqn = (s.type as? KotlinType)?.qualifiedName
            ?: s.declaringClassFqn?.let { "$it.${s.name}" }
            ?: s.packageName?.let { if (it.isEmpty()) s.name else "$it.${s.name}" }
            ?: return null
        return sourceDoc.classDoc(fqn)?.takeIf { it.isNotBlank() }
    }

    /** A doc comment recovered from sources; [raw] when it still carries its javadoc markup. */
    class SourceDocText(val text: String, val raw: Boolean)

    /** `p0`/`p1`/… — the placeholder names Java bytecode surfaces when real ones were stripped. */
    private fun isSyntheticParamName(n: String): Boolean =
        n.length >= 2 && n[0] == 'p' && n.drop(1).all { it.isDigit() }

    /** Swap the parameter NAMES in a `(p0: View, p1: Int): T` display for real ones, keeping the rendered type
     *  tokens (and the return type) byte-for-byte. Left unchanged on an arity mismatch or a malformed signature. */
    private fun rewriteParamNames(signature: String?, names: List<String>): String? {
        if (signature == null) return null
        val open = signature.indexOf('(');
        val close = signature.indexOf(')')
        if (open < 0 || close <= open) return signature
        val inner = signature.substring(open + 1, close)
        if (inner.isBlank()) return signature
        val parts = inner.split(", ")
        if (parts.size != names.size) return signature
        val rebuilt = parts.mapIndexed { i, p ->
            val colon = p.indexOf(": ")
            if (colon < 0) p else names[i] + p.substring(colon)
        }.joinToString(", ")
        return signature.substring(0, open + 1) + rebuilt + signature.substring(close)
    }

    private fun membersFromShape(
        shape: TypeShape,
        typeArgs: List<TypeRef>,
        visited: MutableSet<String>,
        synthesizeBeanProps: Boolean
    ): List<KotlinSymbol> {
        val bindings = classBindings(shape, typeArgs)
        val readBindings = capturedReadBindings(bindings, { shape.typeParameters }, { shape.typeParameterBounds })
        // A member that re-declares a class type-parameter name (a static `<E> of(E)` on `List<E>`) shadows it,
        // so its own parameters are excluded from the class binding (bound later from the call site).
        val own = shape.members.map { m ->
            enrich(
                substituteSymbol(
                    m,
                    if (m.typeParameters.isEmpty()) bindings else bindings - m.typeParameters.toSet(),
                    if (m.typeParameters.isEmpty()) readBindings else readBindings - m.typeParameters.toSet(),
                )
            )
        }
        // Kotlin exposes a Java class's bean accessors (`getText`/`isVisible`/`setText`) as synthetic properties
        // (`view.text`). The accessor methods stay too (both forms work; [KotlinSemanticChecks.usePropertyAccess]
        // nudges call sites toward the property). Gated by the caller to a GENUINE Java type — never a Kotlin
        // built-in or mapped type (else `"".bytes` etc. would appear, and every builtin enumeration would pay it).
        val synthetic = if (synthesizeBeanProps) syntheticAccessorProperties(own) else emptyList()
        val inherited = shape.supertypes.flatMap { st ->
            val sub = substitute(st, bindings) as? KotlinType ?: return@flatMap emptyList()
            // A function-type supertype (`KProperty0<V> : () -> V`) contributes its `invoke`, as it does for a
            // source class.
            functionTypeSupertypeMembers(sub.qualifiedName, sub.typeArguments, visited)
                ?: ownAndInherited(sub.qualifiedName, sub.typeArguments, visited)
        }
        // A JAVA class sees the default methods of a mapped JDK interface it implements in full (`ArrayList`
        // reaches `Collection.toArray(IntFunction)`), where the Kotlin built-in it maps to (`MutableCollection`)
        // declares only Kotlin's view. A Kotlin collection type keeps the built-in view: there those stay hidden.
        val jdkDefaults = if (shape.isKotlin) emptyList() else shape.supertypes.flatMap { st ->
            val sub = substitute(st, bindings) as? KotlinType ?: return@flatMap emptyList()
            if (!sub.qualifiedName.startsWith("java.") || Builtins.kotlinTypeFor(sub.qualifiedName) == null) return@flatMap emptyList()
            mappedInterfaceDefaults(sub.qualifiedName, sub.typeArguments, HashSet())
        }.let { extra ->
            if (extra.isEmpty()) extra
            else {
                // By erased signature: `toArray(IntFunction)` is not `toArray(Array)`.
                fun key(m: KotlinSymbol) = m.name + m.paramTypes.map { (it as? KotlinType)?.let { t -> if (t.isTypeParameter) "?" else Builtins.kotlinTypeFor(t.qualifiedName) ?: t.qualifiedName } }
                val taken = (own + inherited).mapTo(HashSet(), ::key)
                extra.filter { taken.add(key(it)) }
            }
        }
        // A KOTLIN class that lists a Kotlin collection interface itself (`AbstractMutableList : java.util.AbstractList,
        // MutableList`) has that interface's view of the JDK one: what Kotlin grafts onto it stays
        // ([Builtins.ADDITIONAL_JVM_MEMBERS]: `stream`, `removeIf`), the rest a Java superclass brings in from the
        // JDK interface is hidden (`ArrayDeque.getFirst()` is unresolved, `ArrayList.getFirst()` is not).
        val kotlinCollectionView = shape.isKotlin && shape.supertypes.any { Builtins.javaTypeFor(it.qualifiedName)?.startsWith("java.util.") == true }
        val visibleInherited = if (!kotlinCollectionView) inherited else inherited.filterNot { m ->
            val k = m.declaringClassFqn?.let { Builtins.kotlinTypeFor(it) } ?: return@filterNot false
            Builtins.ADDITIONAL_JVM_MEMBERS.none { (owner, names) -> m.name in names && (owner == k || owner == k.replace("Mutable", "")) }
        }
        return own + synthetic + visibleInherited + jdkDefaults
    }

    /** The default (non-abstract, non-static) methods the mapped JDK interface [javaFqn] declares itself, bound
     *  to [typeArgs]. See the caller in [membersFromShape]. */
    private fun mappedInterfaceDefaults(javaFqn: String, typeArgs: List<TypeRef>, seen: MutableSet<String>): List<KotlinSymbol> {
        if (!seen.add(javaFqn)) return emptyList()
        val shape = typeShape(javaFqn) ?: return emptyList()
        val bindings = classBindings(shape, typeArgs)
        val own = shape.members
            .filter { it.kind == SymbolKind.METHOD && Modifier.STATIC !in it.modifiers && Modifier.ABSTRACT !in it.modifiers }
            .map { substituteSymbol(it, if (it.typeParameters.isEmpty()) bindings else bindings - it.typeParameters.toSet()) }
        // And those of the JDK interfaces it extends in turn (`List` -> `Collection` -> `Iterable`).
        val inherited = shape.supertypes.flatMap { st ->
            val sub = substitute(st, bindings) as? KotlinType ?: return@flatMap emptyList()
            if (sub.qualifiedName.startsWith("java.") && Builtins.kotlinTypeFor(sub.qualifiedName) != null)
                mappedInterfaceDefaults(sub.qualifiedName, sub.typeArguments, seen)
            else emptyList()
        }
        return own + inherited
    }

    /**
     * The JDK methods Kotlin's `JvmBuiltInsCustomizer` grafts onto the mapped collection built-in [fqn]
     * (`MutableList.replaceAll`/`sort`, `MutableMap.putIfAbsent`, `Collection.stream`, …): callable Kotlin, yet
     * absent from the `.kotlin_builtins` shape, so completion/resolution would otherwise miss them. Pulled by
     * name ([names], from [Builtins.ADDITIONAL_JVM_MEMBERS]) off the mapped `java.util.*` bytecode shape, bound
     * to the receiver's [typeArgs] like any inherited member, and deduped by (name, arity) against the built-in
     * [existing] members so an overload the built-in already declares (`MutableMap.remove(key)`) isn't doubled.
     * Empty when the java type isn't on the classpath (dumb mode / no SDK) — a graceful degrade, not an error.
     */
    private fun additionalJvmMembers(
        fqn: String,
        names: Set<String>,
        typeArgs: List<TypeRef>,
        existing: List<KotlinSymbol>,
    ): List<KotlinSymbol> {
        val shape = typeShape(Builtins.javaTypeFor(fqn) ?: return emptyList()) ?: return emptyList()
        val bindings = classBindings(shape, typeArgs)
        val taken = existing.mapTo(HashSet()) { it.name to it.paramTypes.size }
        return shape.members
            .filter { it.kind == SymbolKind.METHOD && it.name in names }
            .map {
                substituteSymbol(
                    it,
                    if (it.typeParameters.isEmpty()) bindings else bindings - it.typeParameters.toSet()
                )
            }
            .filter { (it.name to it.paramTypes.size) !in taken }
    }

    /**
     * The synthetic Kotlin properties a Java type exposes from its bean accessors (Kotlin's
     * `SyntheticJavaPropertyDescriptor`): a `getX()`/`isX()` getter (no parameters) becomes a readable property,
     * a `setX(v)` setter (one parameter) a writable one. The property name follows Kotlin's rule — `getText` →
     * `text`, `isVisible` → `isVisible` (the `is` is kept), `getURL` → `url`, `getID` → `id` (see
     * [decapitalizeJavaAccessor]). A getter defines the type (the read side); a lone setter (no matching
     * getter) defines a write-only property. Skips names that already exist as a PUBLIC field, and static
     * accessors: a private or protected field is not what a caller outside the class reaches, so
     * `Calendar`'s `protected long time` must not hide `getTime(): Date`.
     */
    private fun syntheticAccessorProperties(methods: List<KotlinSymbol>): List<KotlinSymbol> {
        val existingFields = methods
            .filter { it.kind == SymbolKind.FIELD && Modifier.PRIVATE !in it.modifiers && Modifier.PROTECTED !in it.modifiers }
            .mapTo(HashSet()) { it.name }
        val getters = LinkedHashMap<String, KotlinSymbol>() // propName -> the getter method
        val setterNames =
            HashSet<String>()                  // candidate property names from setX (decap form)
        for (m in methods) {
            if (m.kind != SymbolKind.METHOD || Modifier.STATIC in m.modifiers) continue
            val n = m.name
            when {
                n.length > 3 && n.startsWith("get") && n[3].isUpperCase() && m.paramTypes.isEmpty() &&
                        (m.type as? KotlinType)?.qualifiedName != "kotlin.Unit" ->
                    getters.getOrPut(decapitalizeAccessor(n.substring(3))) { m }

                n.length > 2 && n.startsWith("is") && n[2].isUpperCase() && m.paramTypes.isEmpty() &&
                        (m.type as? KotlinType)?.qualifiedName == "kotlin.Boolean" ->
                    getters.getOrPut(n) { m } // isVisible -> property `isVisible`
                n.length > 3 && n.startsWith("set") && n[3].isUpperCase() && m.paramTypes.size == 1 ->
                    setterNames += decapitalizeAccessor(n.substring(3))
            }
        }
        val out = ArrayList<KotlinSymbol>()
        for ((prop, getter) in getters) {
            if (prop in existingFields) continue
            out += KotlinSymbol(
                prop, SymbolKind.FIELD, type = getter.type, origin = BINARY,
                signature = (getter.type as? KotlinType)?.let {
                    ": ${
                        it.qualifiedName.substringAfterLast(
                            '.'
                        )
                    }"
                },
                declaringClassFqn = getter.declaringClassFqn
            )
        }
        // A write-only property (a `setX` with no `getX`/`isX` getter) — typed from the setter parameter.
        for (m in methods) {
            if (m.kind != SymbolKind.METHOD || Modifier.STATIC in m.modifiers) continue
            if (!(m.name.length > 3 && m.name.startsWith("set") && m.name[3].isUpperCase() && m.paramTypes.size == 1)) continue
            val prop = decapitalizeAccessor(m.name.substring(3))
            // Skip if a getter already produced it (decap form OR the `is<Suffix>` form), or a real field exists.
            if (prop in getters || ("is" + m.name.substring(3)) in getters || prop in existingFields) continue
            out += KotlinSymbol(
                prop, SymbolKind.FIELD, type = m.paramTypes.firstOrNull(), origin = BINARY,
                signature = (m.paramTypes.firstOrNull() as? KotlinType)?.let {
                    ": ${
                        it.qualifiedName.substringAfterLast(
                            '.'
                        )
                    }"
                },
                declaringClassFqn = m.declaringClassFqn
            )
        }
        return out
    }

    private fun decapitalizeAccessor(suffix: String): String = decapitalizeJavaAccessor(suffix)

    /** Bind a type's parameters from the receiver's [typeArgs]; a parameter the receiver doesn't supply (a raw
     *  use) falls back to its erased bound when known (Java bytecode), so a member's generic return type still
     *  resolves to something concrete (`findViewById(): T` → its `View` bound). The metadata decode carries no
     *  bounds, so an uncovered parameter there is simply left unbound (its old behavior). */
    /**
     * The class bindings a member's RESULT is read through. A receiver argument projected `in X` captures a type
     * whose only known upper bound is the class's declared bound for that parameter (`Box<in String>` with
     * `class Box<T : CharSequence>` reads `value` as a `CharSequence`, `Foo<in C>` with `<T : A>` as an `A`, and an
     * unbounded parameter as `Any?`). Written out as an `out` projection of that bound, which an expression's type
     * then approximates to the bound itself. A parameter position keeps the plain bindings, where `in X` takes X.
     */
    private fun capturedReadBindings(
        bindings: Map<String, TypeRef>, tps: () -> List<String>, boundsOf: () -> List<TypeRef?>,
    ): Map<String, TypeRef> {
        // A star (`Proxy<*>`, `Box<*>`) reads the same way: its captured type is bounded above by the declared bound
        // only, so `x.t` with `class Proxy<T : I>(val t: T)` is an `I` and `box.t` an `Any?`.
        // (A star reaches here two ways: a type named `*` from Kotlin source text, `Any` projected `*` from Java.)
        fun captured(v: TypeRef) = (v as? KotlinType)?.let { it.projection == "in" || it.projection == "*" || it.qualifiedName == "*" } == true
        if (bindings.values.none(::captured)) return bindings
        val tps = tps()
        val bounds = boundsOf()
        return bindings.mapValues { (name, v) ->
            if (!captured(v)) v
            else ((bounds.getOrNull(tps.indexOf(name)) as? KotlinType) ?: KotlinType("kotlin.Any", nullable = true, context = this)).withProjection("out")
        }
    }

    private fun classBindings(shape: TypeShape, typeArgs: List<TypeRef>): Map<String, TypeRef> {
        if (shape.typeParameters.isEmpty()) return emptyMap()
        val out = HashMap<String, TypeRef>(shape.typeParameters.size)
        shape.typeParameters.forEachIndexed { i, name ->
            (typeArgs.getOrNull(i) ?: shape.typeParameterBounds.getOrNull(i))?.let {
                out[name] = it
            }
        }
        return out
    }

    /** The lambda-relevant signature of a functional [type]: its value-parameter types + result type, with the
     *  type's arguments substituted. Handles a Kotlin `FunctionN` and a single-abstract-method interface
     *  (`java.util.function.Function`, `Comparator`, a Kotlin `fun interface`) — so a lambda passed where
     *  either is expected can be typed. Null when [type] isn't functional. */
    fun functionalShape(type: KotlinType): FunctionalShape? {
        if (TypeRendering.isFunctionType(type.qualifiedName) && type.typeArguments.isNotEmpty()) {
            val params = type.typeArguments.dropLast(1).map(::unprojected)
            val inputs = if (type.isExtensionFunctionType) params.drop(1) else params
            return FunctionalShape(
                inputs, unprojected(type.typeArguments.last()), type.isExtensionFunctionType,
                receiverType = if (type.isExtensionFunctionType) params.firstOrNull() else null,
            )
        }
        // A SAM: the unique abstract, non-static instance method (Object's methods don't count).
        // Declared and inherited members only: an extension is never abstract, so listing the receiver's
        // extensions (and binding each) only to drop them all was wasted work on every lambda argument.
        val abstracts =
            ownAndInheritedCached(type.qualifiedName, type.typeArguments)
                .filter {
                    it.kind == SymbolKind.METHOD && Modifier.ABSTRACT in it.modifiers &&
                            Modifier.STATIC !in it.modifiers && it.name !in OBJECT_METHODS
                }
        val sam = abstracts.singleOrNull() ?: return if (abstracts.isEmpty()) functionSupertypeShape(type) else null
        // The `invoke` a function-type supertype contributes still speaks `Function1`'s own `P1`/`R`; the supertype
        // as written carries the arguments.
        if (sam.name == "invoke" && sam.declaringClassFqn?.let { TypeRendering.isFunctionType(it) } != false)
            functionSupertypeShape(type)?.let { return it }
        // A Kotlin `fun interface` may declare its abstract method as a member EXTENSION — Compose's
        // `MeasurePolicy` is `MeasureScope.measure(measurables, constraints)` — and then the lambda converted to
        // it has that receiver as its implicit `this`. Dropping it is what left `layout(…)` unresolved and
        // `Dp.roundToPx()` ambiguous inside `Layout { … }`: with no receiver in scope, nothing selects the
        // `Density` member. A Java SAM has no extension receiver, so this is null there.
        val samReceiver = sam.receiverTypeFqn?.let { typeByFqn(it, sam.receiverTypeArgs) }
        return FunctionalShape(
            sam.paramTypes.map { it?.let(::unprojected) }, sam.type?.let(::unprojected),
            isExtension = samReceiver != null, receiverType = samReceiver,
        )
    }

    /**
     * A lambda's parameter or result type without the use-site projection it was substituted with: a lambda
     * converted to `Comparator<in String>` (Java's `Comparator<? super T>`) or `(in K) -> out V` takes a `String`
     * and returns a `V` (K2 converts the projected functional type to its plain shape), so a projection kept here
     * would read as a captured type, approximated to its bound.
     */
    /** A project `fun interface` whose single abstract method is the `invoke` of a FUNCTION-TYPE supertype
     *  (`fun interface F : ((Int) -> String) -> String`): a lambda converted to it has that function type's shape. */
    private fun functionSupertypeShape(type: KotlinType): FunctionalShape? {
        val rc = model().classByFqn[type.qualifiedName] ?: return null
        val cls = (rc.node as? dev.ide.lang.kotlin.parse.KotlinDomNode)?.psi as? dev.ide.kotlin.syntax.psi.KtClass ?: return null
        if (!cls.isInterface() || !cls.hasModifier(dev.ide.kotlin.syntax.psi.KtTokens.FUN_KEYWORD)) return null
        val fn = rc.superTypeTexts.firstNotNullOfOrNull { text ->
            typeFromText(text, rc.ctx, rc.fqn)?.takeIf { TypeRendering.isFunctionType(it.qualifiedName) }
        } ?: return null
        return functionalShape(fn)
    }

    private fun unprojected(t: TypeRef): TypeRef =
        (t as? KotlinType)?.takeIf { it.projection == "in" || it.projection == "out" }?.withProjection("") ?: t

    /** Bind an extension's receiver type params from the actual receiver: `T.also` → T = the receiver type;
     *  `Iterable<T>.first()` on `List<String>` → T = String (positional from the receiver's args); a NESTED
     *  receiver arg (`Iterable<Iterable<T>>.flatten()` on `List<List<Int>>` → T = Int) binds by unifying the
     *  declared arg against the actual one structurally. */
    private fun bindExtensionReceiver(
        ext: KotlinSymbol,
        receiverFqn: String,
        receiverArgs: List<TypeRef>
    ): KotlinSymbol {
        val bindings = HashMap<String, TypeRef>()
        ext.receiverTypeParam?.let {
            bindings[it] = typeByFqn(receiverFqn, receiverArgs)
            // The receiver parameter's own bound may name other type parameters (`<C, A : InterfaceA<C>> A.impl`):
            // the receiver's instantiation of that bound (`RootA : InterfaceA<ContextImpl>`) binds them.
            val bound = ext.typeParameterBounds.getOrNull(ext.typeParameters.indexOf(it)) as? KotlinType
            if (bound != null && !bound.isTypeParameter && bound.typeArguments.isNotEmpty()) {
                val boundFqn = Builtins.kotlinTypeFor(bound.qualifiedName) ?: bound.qualifiedName
                val inst = if (boundFqn == receiverFqn) receiverArgs else receiverSupertypeArgs(receiverFqn, receiverArgs, boundFqn)
                inst?.let { args -> unifyReceiverArg(bound, typeByFqn(boundFqn, args), bindings) }
            }
        } // T.also(): T -> receiver
        // When the extension is declared on a SUPERTYPE of the actual receiver (`Iterable<T>.forEach` on an
        // `IntRange` or a `List<String>`), bind its receiver args from the receiver's INSTANTIATION of that
        // supertype — so a type parameter the receiver's OWN args don't supply positionally (a range carries
        // none; `IntRange : Iterable<Int>`) still resolves. Falls back to the receiver's own args when the
        // instantiation is unavailable (dumb mode) or the extension is on the receiver's exact type.
        val extRecvFqn = ext.receiverTypeFqn?.let { Builtins.kotlinTypeFor(it) ?: it }
        val recvArgs =
            if (extRecvFqn != null && extRecvFqn != receiverFqn && ext.receiverTypeArgs.isNotEmpty())
                receiverSupertypeArgs(receiverFqn, receiverArgs, extRecvFqn) ?: receiverArgs
            else receiverArgs
        // A type parameter the receiver fills at a COVARIANT position (`List<out E>`) is only bounded below by it:
        // `List<Sub>` is a `List<Super>` too, so `subs.indexOf(sup)` is `List<Super>.indexOf(Super)`, the
        // stdlib extension K2 falls through to when the member `indexOf(Sub)` does not apply. Left free (with
        // that lower bound) only where the result does not depend on it (`contains`, `indexOf`), so no return
        // type changes; everywhere else the receiver's argument binds it as before.
        val variance = if (extRecvFqn != null && ext.typeParameters.isNotEmpty()) classTypeParameterVariance(extRecvFqn) else emptyList()
        val lowerOnly = HashMap<String, TypeRef>()
        ext.receiverTypeArgs.forEachIndexed { i, ra ->
            val k = ra as? KotlinType ?: return@forEachIndexed
            val actual = recvArgs.getOrNull(i) ?: return@forEachIndexed
            if (k.isTypeParameter && !k.nullable && variance.getOrNull(i) == "out" &&
                covariantInputOnly(ext, k.qualifiedName)
            ) {
                lowerOnly[k.qualifiedName] = actual
                return@forEachIndexed
            }
            // Iterable<T> on List<String> -> T = String; `Iterable<T?>` on `List<String?>` -> T = String (the `?` is
            // the declaration's, so `filterNotNull()` gives a `List<String>`).
            if (k.isTypeParameter) bindings[k.qualifiedName] =
                if (k.nullable) (actual as? KotlinType)?.withNullable(false) ?: actual else actual
            else unifyReceiverArg(
                k,
                actual,
                bindings
            )                      // Iterable<Iterable<T>> on List<List<Int>> -> T = Int
        }
        if (bindings.isEmpty()) return if (lowerOnly.isEmpty()) ext else ext.withTypeParamLowerBounds(lowerOnly)
        // `T : R` propagation: a receiver-bound param `T` whose declared upper bound is a sibling param `R`
        // makes R a lower bound = T's binding (`Result<String>.getOrElse`, T : R, T = String ⇒ R ≥ String). The
        // call site (typeOfCall) widens R with the lambda result, so `getOrElse { null }` resolves to String?.
        val lowerBounds = HashMap<String, TypeRef>()
        for ((p, bound) in bindings) {
            val sibling = ext.typeParameters.indexOf(p).takeIf { it >= 0 }
                ?.let { ext.typeParamBoundNames.getOrNull(it) }
            if (sibling != null) lowerBounds[sibling] = bound
        }
        lowerBounds.putAll(lowerOnly)
        val sub = substituteSymbol(ext, bindings)
        return if (lowerBounds.isEmpty()) sub else sub.withTypeParamLowerBounds(lowerBounds)
    }

    /** Whether [tp], a type parameter of [ext], appears as a whole value-parameter type and nowhere in the result,
     *  the receiver's own type parameter, or another parameter's bound: the `contains(element: T): Boolean` shape. */
    private fun covariantInputOnly(ext: KotlinSymbol, tp: String): Boolean {
        fun mentions(t: TypeRef?): Boolean {
            val k = t as? KotlinType ?: return false
            return (k.isTypeParameter && k.qualifiedName == tp) || k.typeArguments.any(::mentions)
        }
        if (ext.receiverTypeParam == tp || mentions(ext.type)) return false
        if (ext.typeParameterBounds.any(::mentions)) return false
        if (ext.typeParamBoundNames.any { it == tp }) return false
        if (ext.receiverTypeArgs.count(::mentions) != 1) return false
        return ext.paramTypes.any { (it as? KotlinType)?.let { p -> p.isTypeParameter && p.qualifiedName == tp } == true } &&
            ext.paramTypes.none { p -> mentions(p) && !((p as KotlinType).isTypeParameter) }
    }

    /** Structurally unify a declared extension-receiver argument [declared] (which may nest type parameters,
     *  e.g. `Iterable<T>`) against the [actual] type argument at that position, recording any type-param
     *  bindings. Positional over type arguments, so `Iterable<T>` vs `List<String>` binds `T = String` and
     *  `Iterable<Iterable<T>>` vs `List<List<Int>>` binds `T = Int`. First binding wins. */
    private fun unifyReceiverArg(
        declared: KotlinType,
        actual: TypeRef,
        out: MutableMap<String, TypeRef>
    ) {
        if (declared.isTypeParameter) {
            out.getOrPut(declared.qualifiedName) { if (declared.nullable) (actual as? KotlinType)?.withNullable(false) ?: actual else actual }; return
        }
        val a = actual as? KotlinType ?: return
        declared.typeArguments.forEachIndexed { i, d ->
            (d as? KotlinType)?.let { dk ->
                a.typeArguments.getOrNull(i)?.let { av -> unifyReceiverArg(dk, av, out) }
            }
        }
    }

    /**
     * The type arguments `[subFqn]<[subArgs]>` supplies to its supertype [superFqn] — `IntRange`→`Iterable`
     * is `[Int]` (via `IntProgression : Iterable<Int>`), `ArrayList<String>`→`Iterable` is `[String]`. Null
     * when [superFqn] isn't a (transitive) supertype or its shape is unavailable (dumb mode). The walk is
     * memoized per (sub, super) as a template in [subFqn]'s type parameters; only the final substitution of
     * [subArgs] varies per receiver, keeping the completion hot path cheap.
     */
    internal fun receiverSupertypeArgs(
        subFqn: String,
        subArgs: List<TypeRef>,
        superFqn: String
    ): List<TypeRef>? {
        val sourceClass = model().classByFqn[subFqn]
        val params = (builtinShape(subFqn) ?: typeShape(subFqn))?.typeParameters
            ?: sourceClass?.typeParameterNames
            ?: return null
        val memo = if (sourceClass != null) sourceSupertypeArgTemplateMemo else supertypeArgTemplateMemo
        val key = "$subFqn $superFqn"
        // Not `getOrPut`: a non-supertype must NOT be cached, and bailing out of the computation needs a
        // `return` that crosses the lambda, which only an inline call allows. `run` is one; `getOrPut` on
        // the portable map is not.
        val template = memo[key] ?: run {
            val paramRefs = params.map { KotlinType(it, isTypeParameter = true, context = this) }
            val walked = walkSupertypeArgs(subFqn, paramRefs, superFqn, HashSet())
                ?: return null // don't cache a non-supertype
            walked.also { memo[key] = it }
        }
        if (subArgs.isEmpty() || params.isEmpty()) return template
        val subst = params.zip(subArgs).toMap()
        return template.map { substitute(it, subst) }
    }

    /** DFS over the supertype graph, substituting each level's declared type arguments through the running
     *  binding, until [superFqn] is reached (then its arguments in terms of the start type's parameters). */
    private fun walkSupertypeArgs(
        subFqn: String,
        subArgs: List<TypeRef>,
        superFqn: String,
        visited: MutableSet<String>
    ): List<TypeRef>? {
        if (subFqn == superFqn) return subArgs
        if (!visited.add(subFqn)) return null
        // A classpath/builtin type carries its supertypes pre-resolved WITH their arguments; a SOURCE type
        // records them as declaration text, so resolve those here — otherwise a project `object K : Key<Tag>`
        // projected onto nothing and a `Key<E>` parameter never bound E.
        val shape = builtinShape(subFqn) ?: typeShape(subFqn)
        val params = shape?.typeParameters ?: model().classByFqn[subFqn]?.typeParameterNames ?: return null
        val supertypes = shape?.supertypes ?: sourceSupertypeRefs(subFqn)
        val subst = if (subArgs.isEmpty() || params.isEmpty()) emptyMap()
        else params.zip(subArgs).toMap()
        for (sup in supertypes) {
            val supK = sup as? KotlinType ?: continue
            val supFqn = Builtins.kotlinTypeFor(supK.qualifiedName) ?: supK.qualifiedName
            val supArgs = if (subst.isEmpty()) supK.typeArguments else supK.typeArguments.map {
                substitute(
                    it,
                    subst
                )
            }
            walkSupertypeArgs(supFqn, supArgs, superFqn, visited)?.let { return it }
        }
        return null
    }

    /** A SOURCE class's supertypes as resolved refs, keeping their type ARGUMENTS (`: Key<Tag>` →
     *  `demo.Key<demo.Tag>`). The source model records a supertype as its declaration TEXT — the type-reference
     *  text only, so there is no constructor-argument list to strip. An argument naming one of the class's OWN
     *  type parameters is marked as such (`interface MutableStateFlow<T> : Flow<T>` → `Flow<T-as-parameter>`),
     *  which is what lets the walk substitute the receiver's arguments through it. */
    internal fun sourceSupertypeRefs(fqn: String): List<TypeRef> {
        val rc = model().classByFqn[fqn] ?: return emptyList()
        val tps = rc.typeParameterNames.toHashSet()
        return rc.superTypeTexts.mapNotNull { markTypeParameters(typeFromText(it, rc.ctx, headerScopeOwner(fqn)), tps) }
    }

    /** Apply type-parameter [bindings] to a symbol's return/param/receiver-arg types. */
    fun substituteSymbol(
        s: KotlinSymbol,
        bindings: Map<String, TypeRef>,
        /** The bindings for the RESULT type, where a captured type reads differently (see [capturedReadBindings]). */
        resultBindings: Map<String, TypeRef> = bindings,
    ): KotlinSymbol {
        if (bindings.isEmpty()) return s
        // A member extension whose receiver is the declaring CLASS's type parameter (`fun S.applyStyle()` in
        // `fun interface CustomStyle<S>`) takes the receiver the subtype binds it to (`Style : CustomStyle<StyleScope>`
        // → `StyleScope.applyStyle()`). The callable's OWN receiver parameter (`fun <T> T.also()`) stays as it is:
        // the call site binds that one from the actual receiver. Only a MEMBER can be on a class's parameter, and a
        // property does not list its own type parameters, so the owner check keeps `val <T> T.javaClass` out.
        val boundReceiver = s.receiverTypeParam?.takeIf { s.owner != null && it !in s.typeParameters }
            ?.let { bindings[it] as? KotlinType }?.takeIf { !it.isTypeParameter }
        return KotlinSymbol(
            name = s.name,
            kind = s.kind,
            type = s.type?.let { substitute(it, resultBindings) },
            owner = s.owner,
            modifiers = s.modifiers,
            origin = s.origin,
            receiverTypeFqn = boundReceiver?.qualifiedName ?: s.receiverTypeFqn,
            signature = s.signature,
            typeParameters = s.typeParameters,
            typeParameterBounds = s.typeParameterBounds,
            typeParamBoundNames = s.typeParamBoundNames,
            typeParamLowerBounds = s.typeParamLowerBounds.mapValues {
                substitute(
                    it.value,
                    bindings
                )
            },
            paramTypes = s.paramTypes.map { it?.let { p -> substitute(p, bindings) } },
            paramNames = s.paramNames,
            receiverTypeArgs = boundReceiver?.typeArguments ?: s.receiverTypeArgs.map { substitute(it, bindings) },
            receiverTypeParam = if (boundReceiver != null) null else s.receiverTypeParam,
            packageName = s.packageName,
            declaringClassFqn = s.declaringClassFqn,
            isInternal = s.isInternal,
            isComposable = s.isComposable,
            isInline = s.isInline,
            isInfix = s.isInfix,
            isSuspend = s.isSuspend,
            isDeprecated = s.isDeprecated,
            varargParamIndex = s.varargParamIndex,
            paramHasDefault = s.paramHasDefault,
            contract = s.contract,
            receiverNullable = s.receiverNullable,
            declarationNode = s.declaration(),
            doc = s.documentation(),
        )
    }

    /**
     * Mark any reference to one of the declaration's own type-parameter [names] in [type] (recursing into type
     * arguments) as `isTypeParameter`. A type parsed from SOURCE text (`(T) -> Any`, `List<T>`) doesn't know
     * `T` is a type parameter — `resolveTypeName` returns it verbatim — so without this, generic inference
     * (`unify`/`substitute`) can't bind it and `it` in `key = { it.id }` types as a bogus concrete `T`.
     */
    /**
     * [markTypeParameters] for a type parsed from a declaration's written text, where a projected argument can
     * come back with its projection still in the name (`Array<out X?>` gives an argument named `out X`): the
     * projection is moved to where it belongs, so the variable under it is recognised.
     */
    internal fun markDeclaredTypeParameters(type: KotlinType?, names: Set<String>): KotlinType? {
        if (type == null) return null
        val args = type.typeArguments.map { (it as? KotlinType)?.let { a -> markDeclaredTypeParameters(a, names) } ?: it }
        val q = type.qualifiedName
        val projection = when {
            q.startsWith("out ") -> "out"
            q.startsWith("in ") -> "in"
            else -> type.projection
        }
        val name = if (projection != type.projection) q.substringAfter(' ').trim() else q
        return KotlinType(
            name, args, type.nullable, this, type.isTypeParameter || name in names,
            type.isExtensionFunctionType, type.isComposable, projection,
        )
    }

    internal fun markTypeParameters(type: KotlinType?, names: Set<String>): KotlinType? {
        if (type == null || names.isEmpty()) return type
        val args = type.typeArguments.map {
            (it as? KotlinType)?.let { a -> markTypeParameters(a, names) } ?: it
        }
        val isTp = type.isTypeParameter || type.qualifiedName in names
        return KotlinType(
            type.qualifiedName,
            args,
            type.nullable,
            this,
            isTp,
            type.isExtensionFunctionType,
            type.isComposable,
            type.projection,
            type.definitelyNonNull,
        )
    }

    /** Recursively replace type-parameter references in [type] per [bindings]. */
    fun substitute(type: TypeRef, bindings: Map<String, TypeRef>): TypeRef {
        if (bindings.isEmpty()) return type
        val kt = type as? KotlinType ?: return type
        // Substituting a type parameter keeps the USE-SITE projection of its position: `List<out T>` with
        // `T = Int` is `List<out Int>` — the argument stays `out`, not bare.
        if (kt.isTypeParameter) {
            var bound = bindings[kt.qualifiedName] ?: return kt
            // `T & Any` keeps its non-null half through the substitution: `String?` for `T` is `String` there.
            if (kt.definitelyNonNull) (bound as? KotlinType)?.let { bound = it.definitelyNotNull() }
            // `T?` stays nullable whatever `T` is: `T?` with `T = Int` is `Int?`.
            else if (kt.nullable) (bound as? KotlinType)?.takeIf { !it.nullable }?.let { bound = it.withNullable(true) }
            return if (kt.projection.isEmpty()) bound else (bound as? KotlinType)?.withProjection(kt.projection)
                ?: bound
        }
        if (kt.typeArguments.isEmpty()) return kt
        return KotlinType(
            kt.qualifiedName,
            kt.typeArguments.map { substitute(it, bindings) },
            kt.nullable,
            this,
            kt.isTypeParameter,
            kt.isExtensionFunctionType,
            kt.isComposable,
            kt.projection
        )
    }

    private fun kotlinSupertypes(fqnRaw: String, visited: MutableSet<String>): List<String> {
        val fqn =
            Builtins.kotlinTypeFor(fqnRaw) ?: fqnRaw // walk the Kotlin hierarchy for a JVM type too
        if (!visited.add(fqn)) return emptyList()
        val direct = LinkedHashSet<String>()
        Builtins.builtinSupertypes(fqn).forEach { direct += it }
        // A function reference's `KFunctionN` is a `FunctionN` (and a `KFunction`); `KSuspendFunctionN` likewise.
        TypeRendering.reflectFunctionArity(fqn)?.let { n ->
            direct += if (fqn.startsWith("kotlin.reflect.KSuspend")) "kotlin.SuspendFunction$n" else "kotlin.Function$n"
            direct += "kotlin.reflect.KFunction"; direct += "kotlin.Function"; direct += "kotlin.Any"
        }
        builtinShape(fqn)?.supertypes?.forEach { (it as? KotlinType)?.let { k -> direct += k.qualifiedName } }
        model().classByFqn[fqn]?.let { rc ->
            // The enclosing class is the SCOPE the supertype was written in: `sealed interface Plan { object
            // Full : Plan }` names `Plan` by its simple name from inside `Plan` itself, which only resolves by
            // walking the owner chain. A TOP-LEVEL hierarchy hid this -- the same-package fallback found it --
            // so only a sealed family nested in an object or class lost its supertype, and with it every
            // `return Plan.Full` from a function declared to return `Plan`.
            rc.superTypeTexts.forEach { t -> sourceSupertypeFqn(t, rc.ctx, rc.fqn)?.let { direct += it } }
            // Every `enum class` extends `kotlin.Enum<Self>` without naming it: `val a: Enum<E> = E.A` and an
            // `Enum<*>` parameter both accept the entries.
            if (rc.isEnum) direct += "kotlin.Enum"
        }
        // Classpath supertypes (@Metadata Kotlin AND plain Java bytecode) via the type-shape index, or a live
        // decode when no index is wired — null in dumb mode, so the chain is empty until the index is ready.
        typeShape(fqn)?.supertypes?.forEach { (it as? KotlinType)?.let { k -> direct += k.qualifiedName } }
        // A JVM supertype and its Kotlin classifier denote the SAME type (`java.lang.Throwable` IS
        // `kotlin.Throwable`), but bytecode only ever writes the JVM name, so a chain read from a `.class`
        // names only that half. Every Kotlin-keyed lookup over the chain then misses: an extension's receiver
        // in `@Metadata` is always the Kotlin name, so a caught `java.lang.Exception` never reached
        // `Throwable.stackTraceToString`, and a `java.lang.StringBuilder` never reached `CharSequence.trim`.
        // Record BOTH names, the JVM one first so "nearest supertype" ordering (overload specificity, common
        // supertype) is unchanged. Only the name is added — the recursion below already walks the mapped
        // type's own supertypes, since it maps its input the same way.
        //
        // A LIBRARY TYPEALIAS is the same kind of second name: `class FakeResource : AutoCloseable` resolves the
        // bare name to the stdlib's `kotlin.AutoCloseable`, an alias of `java.lang.AutoCloseable`, and the alias
        // name alone is in no receiver key. `AutoCloseable.use` is keyed under the type it expands to, so the
        // call read as an unresolved reference on any class that named the supertype the Kotlin way. The target
        // is recorded next to the alias, and walked in its own right.
        val out = LinkedHashSet<String>()
        val aliasTargets = ArrayList<String>()
        direct.forEach { d ->
            out += d
            Builtins.kotlinTypeFor(d)?.let { out += it }
            libraryTypeAliasTarget(d)?.takeIf { it != d }?.let { target ->
                out += target
                Builtins.kotlinTypeFor(target)?.let { out += it }
                aliasTargets += target
            }
        }
        direct.forEach { out += kotlinSupertypes(it, visited) }
        aliasTargets.forEach { out += kotlinSupertypes(it, visited) }
        return out.toList()
    }

    private fun javaShape(fqn: String): JavaShape? =
        javaShapeCache.getOrPut(fqn) {
            Holder(reader.classBytes(fqn)?.let { JavaBytecode.read(it, this) })
        }.value

    // --- scope feeds: top-level callables + type names ---

    /**
     * Top-level callables visible by simple name (source + stdlib/classpath), filtered to those starting with
     * [prefix] (empty = all), for NAME completion. The prefix is pushed down so a keystroke doesn't flatten the
     * whole classpath's top-level universe (thousands of decls with Compose/AndroidX) only to drop all but a
     * few downstream — it walks the by-name map and keeps the matching buckets.
     */
    /** The PROJECT's top-level callables [prefix] fits, without the classpath's: for a caller that wants only
     *  declarations a user could have written (see [dev.ide.lang.kotlin.resolve.scopeSymbolsAt]'s
     *  `classpathTopLevel`), skipping the classpath query that an empty prefix leaves uncapped. */
    fun sourceTopLevelCallables(prefix: String = ""): List<KotlinSymbol> {
        val m = PrefixMatcher(prefix)
        return model().topLevel.filter { prefix.isEmpty() || m.matches(it.name) }.map { toSymbol(it, null) }
    }

    fun topLevelCallables(prefix: String = ""): List<KotlinSymbol> {
        val m = PrefixMatcher(prefix)
        // Private top-levels are NOT filtered here — this feeds RESOLUTION too, where a same-file reference to a
        // `private` top-level (`HaimiyaTheme` reading its own file's `private val lightColorScheme`) must still
        // resolve. Cross-file private visibility is enforced at the two USE sites instead: completion
        // (`scopeSymbolsAt`) and the unresolved-reference diagnostic (`bareNameResolves`).
        val src = model().topLevel
            .filter { prefix.isEmpty() || m.matches(it.name) }
            .map { toSymbol(it, null) }
        val idx = queryIndex
        val cp = if (idx != null) {
            run {
                // Prefix-query the persistent index; an empty prefix (the explicit "show all" / resolution path,
                // not per-keystroke) is uncapped so it stays complete, while a typed prefix is bounded by matches.
                // A camel-hump prefix pushes its first character AND the full prefix into the packed keys (see
                // [PrefixMatcher.indexPrefixes]): the first-char query's result cap could otherwise truncate a
                // plain-prefix match — `listOf`, once the caret passes the capital `O` — before it's reached, so
                // the narrow full-prefix query rescues the typed-in-full name; [distinctBy] folds the overlap.
                // While the index is still building this returns the already-open segments' callables —
                // progressive completion instead of a dumb-mode blackout.
                val limit = if (prefix.isEmpty()) Int.MAX_VALUE else CALLABLE_QUERY_LIMIT

                // The stdlib's top-level callables (`println`, `listOf`) are in the index too (the host adds the
                // bundled stdlib jar to the index scope), so the prefix query covers them.
                fun scan(id: IndexId, origin: SymbolOrigin): List<KotlinSymbol> {
                    val hits = m.indexPrefixes.flatMap { p ->
                        idx.prefix<CallableShape>(id, KotlinCallableIndex.topKey(p), limit)
                            .filter { prefix.isEmpty() || m.matches(it.value.name) }
                            .map { it.value.toSymbol(this, origin) }
                    }
                    return if (m.indexPrefixes.size > 1) hits.distinctBy { it.name + "|" + it.signature } else hits
                }
                scan(KotlinCallableIndex.id, BINARY) +
                        // Cross-file source top-levels straight from the source index (available before the
                        // in-memory model warms; the completion dedup folds them with their model twins).
                        scan(KotlinSourceCallableIndex.id, SOURCE) +
                        // The builtin intrinsics (`arrayOf`/`intArrayOf`/…) — top-level functions in `.kotlin_builtins`
                        // with no `.class` facade, so absent from the `.class`-scanning KotlinCallableIndex above.
                        scan(KotlinBuiltinCallableIndex.id, BINARY)
            }
        } else {
            val byName = reader.scan(this).topLevelByName
            val fromReader = if (prefix.isEmpty()) byName.values.flatten()
            else {
                val acc = ArrayList<KotlinSymbol>()
                for ((name, syms) in byName) if (m.matches(name)) acc += syms
                acc
            }
            // `reader` scans only `.class`; the builtin intrinsics live in `.kotlin_builtins`, so add them
            // from the live decode (the IDE path reads them from KotlinBuiltinCallableIndex above).
            fromReader + builtins.topLevelCallables()
                .filter { it.receiverTypeFqn == null && (prefix.isEmpty() || m.matches(it.name)) }
        }
        return src + cp
    }

    /**
     * Fully-qualified names worth importing for an unresolved simple [name]: the importable callables
     * ([importableCallablesNamed] — functions/properties, `androidx.compose.runtime.remember`,
     * `…mutableStateOf`) plus types (classes/objects/interfaces). De-duplicated and sorted; powers the
     * "Import …" quick-fix on a `kt.unresolved` reference. Best-effort — a candidate without a derivable
     * package is dropped.
     */
    fun importCandidates(name: String): List<String> {
        if (name.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        importableCallablesNamed(name).forEach { (fqn, _) -> out += fqn }
        typeNamesByPrefix(name).forEach { s ->
            val fqn = s.type?.qualifiedName
            if (fqn != null && '.' in fqn && fqn.substringAfterLast('.') == name) out += fqn
        }
        return out.sorted()
    }

    /**
     * The `import` lines that would bring a Java class's STATIC named [name] into scope: `org.junit.Assert.assertEquals`
     * for a bare `assertEquals(…)`. Kotlin imports a Java static by simple name, as it does an `object`'s member,
     * and a test written against JUnit has no other way to call one unqualified.
     *
     * Read from the `java.staticMembers` index: the public statics of public top-level library classes, by name.
     * A name more than [MAX_STATIC_OWNERS] classes declare (`valueOf`, `of`) offers nothing, since a list that
     * long is not a choice. A project `.java` class's statics are not in that index and are not offered yet.
     */
    fun javaStaticImportCandidates(name: String): List<String> {
        if (name.isEmpty()) return emptyList()
        val idx = index ?: return emptyList()
        val owners = idx.exact<String>(JAVA_STATIC_MEMBERS, name)
            .filter { owner -> excludedTypePrefixes.none { owner.startsWith(it) } }.toSet()
        if (owners.isEmpty() || owners.size > MAX_STATIC_OWNERS) return emptyList()
        return owners.map { "$it.$name" }.sorted()
    }

    /**
     * The CALLABLE half of [importCandidates], each candidate paired with its [KotlinSymbol]: every importable
     * function/property named exactly [name] (top-level, extension, or singleton member), with the FQN an
     * `import` line would spell.
     *
     * The symbol is the point. A caller that must judge whether importing a candidate could ACTUALLY fix the
     * code — the argument-mismatch fix asking "would this overload's receiver and parameters accept this
     * call?" — cannot answer that from an FQN string. [importCandidates] itself only needs the names, so it
     * keeps returning them (sorted + de-duplicated, types included). Not de-duplicated here: two overloads
     * share one FQN and must stay separately judgeable.
     */
    fun importableCallablesNamed(name: String): List<Pair<String, KotlinSymbol>> {
        if (name.isEmpty()) return emptyList()
        val out = ArrayList<Pair<String, KotlinSymbol>>()
        topLevelByName(name).forEach { s ->
            // A `private` top-level is file-scoped: it can't be imported (or qualified) from another file, so
            // never offer it as an import candidate. [topLevelByName] deliberately keeps private for same-file
            // resolution and defers the visibility rule to its use sites (completion, the unresolved check);
            // this is one of them. `internal` stays: same-module-visible, hence importable.
            if (Modifier.PRIVATE in s.modifiers) return@forEach
            val pkg =
                s.packageName ?: s.declaringClassFqn?.substringBeforeLast('.', "")?.ifEmpty { null }
            if (pkg != null) out += "$pkg.$name" to s
        }
        // Project-source EXTENSIONS: receiver-keyed in the model, so [topLevelByName]'s `top:`-only view never
        // holds one, and the `name:` index keys below only answer once the file has been re-indexed. Without
        // this, the Import fix on an unresolved use of a just-written extension had nothing to offer.
        model().extensions.forEach { rc ->
            if (rc.name == name && rc.visibility != "private")
                rc.ctx.packageName.ifEmpty { null }?.let { out += "$it.$name" to toSymbol(rc, null) }
        }
        // Extensions named [name] regardless of receiver (the receiver-blind `name:` keys) — so an
        // unresolved `x.shout()` can offer `import demo.shout` even though extensions are receiver-keyed.
        index?.let { idx ->
            (idx.exact<CallableShape>(KotlinCallableIndex.id, KotlinCallableIndex.nameKey(name)) +
                    idx.exact<CallableShape>(
                        KotlinSourceCallableIndex.id,
                        KotlinCallableIndex.nameKey(name)
                    ))
                .forEach { shape ->
                    shape.packageName?.let { out += "$it.$name" to shape.toSymbol(this) }
                }
        }
        // Members of a project SINGLETON, a `companion object` (`import …MainActivity.Companion.TAG`) or a
        // plain `object` (`import util.Config.DEBUG`, `import util.StringUtils.twice`), are importable by
        // their simple name through the container, so a bare unresolved `TAG` / an unresolved `"a".twice()`
        // can offer that import. A member EXTENSION is included on purpose: importing it through its
        // singleton is the only way to reach it (the "extensions namespaced in an object" idiom).
        model().classByFqn.values.forEach { rc ->
            if (!rc.isObject || rc.isLocal || rc.isPrivate) return@forEach
            rc.members.forEach { mem ->
                if (mem.name == name && mem.visibility != "private")
                    out += "${rc.fqn}.$name" to toSymbol(mem, rc.fqn, rc.typeParameterNames, declaringFqn = rc.fqn)
            }
        }
        return out
    }

    /**
     * The callables a bare name reaches only through an import of their container, by name: the members of every
     * project `object` and `companion object`, and the statics of Java classes (the `java.staticMembers` index).
     * Each comes with the FQN its import line spells. This is what IntelliJ's completion adds on a SECOND
     * invocation (`K2CallableCompletionContributor.getAllTopLevelCallablesFromIndex`), which it runs by itself
     * when the first one finds nothing; the caller asks only then, so it is off the per-keystroke path.
     *
     * [matches] filters by name BEFORE any symbol is made. A member that is `private`, or sits in a container
     * that is (a file-private top-level class seen from another file), is left out, as is a local object.
     */
    fun staticCallablesByName(
        prefix: String, currentPath: String?, currentPackage: String, matches: (String) -> Boolean,
    ): List<Pair<KotlinSymbol, String>> {
        if (prefix.isEmpty()) return emptyList()
        val out = ArrayList<Pair<KotlinSymbol, String>>()
        val classes = model().classByFqn
        for (rc in classes.values) {
            if (!rc.isObject || rc.isLocal) continue
            var hidden = false
            var fqn: String? = rc.fqn
            while (fqn != null && !hidden) {
                val c = classes[fqn]
                if (c != null && c.isPrivate && c.ctx.path != currentPath) hidden = true
                fqn = fqn.substringBeforeLast('.', "").ifEmpty { null }
            }
            if (hidden) continue
            for (mem in rc.members) {
                if (mem.receiverText != null || mem.visibility == "private" || !matches(mem.name)) continue
                out += toSymbol(mem, rc.fqn, rc.typeParameterNames, declaringFqn = rc.fqn) to "${rc.fqn}.${mem.name}"
            }
        }
        val idx = index ?: return out
        // One hit per class: the index ranks its hits by value, and a value is the class.
        for (hit in idx.prefix<String>(JAVA_STATIC_MEMBERS, prefix, limit = MAX_STATIC_HITS)) {
            val owner = hit.value
            if (excludedTypePrefixes.any { owner.startsWith(it) }) continue
            // A Kotlin class's JVM statics (a file facade's functions, a companion's `const`s) are not Java statics.
            if (hasKotlinMetadata(owner)) continue
            val samePackage = owner.substringBeforeLast('.', "") == currentPackage
            for (s in membersForCompletion(owner, emptyList(), prefix)) {
                if (Modifier.STATIC !in s.modifiers || Modifier.PRIVATE in s.modifiers || !matches(s.name)) continue
                // Package-private and protected statics are seen from their own package only.
                if (Modifier.PUBLIC !in s.modifiers && !samePackage) continue
                out += s to "$owner.${s.name}"
            }
        }
        return out
    }

    /**
     * Whether the classpath carries a LIBRARY (binary) type with simple [name] — one a file could `import` but
     * may not have. Distinguishes a genuine missing-import reference (`FontWeight.Bold` with no
     * `import androidx.compose.ui.text.font.FontWeight`) from a package segment (`androidx.…` — no such type) or
     * a same-module SOURCE / synthetic class (Android `R`/`BuildConfig`), which resolve without an import and so
     * must never be flagged unresolved. Exact (not fuzzy), so it needs no built trigram dictionary.
     */
    fun hasLibraryType(name: String): Boolean =
        name.isNotEmpty() &&
                index?.exactAll<ClassNameValue>(CLASS_NAMES, name)
                    ?.any { it.origin == IndexOrigin.LIBRARY } == true

    /**
     * Whether a contributed SYNTHETIC top-level class has simple [name] (Android `R`/`BuildConfig`, a
     * ViewBinding). The counterpart of [hasLibraryType] for classes that exist in the editor without existing
     * on the classpath: they are never in the class-name index, so the index-backed evidence misses them.
     *
     * A generated class resolves bare only from its OWN package, exactly like a source class, so this is the
     * evidence that separates `R.string.app_name` in a file the namespace package (fine) from the same line in
     * a subpackage or a different package (which needs `import <namespace>.R` and does not compile without it).
     * Contribution is the whole signal: when no provider contributed an `R`, nothing here claims to know
     * whether the name is real, and the caller backs off.
     */
    fun hasSyntheticType(name: String): Boolean =
        name.isNotEmpty() && synthetic().topLevelFqns.any { it.substringAfterLast('.') == name }

    /**
     * Whether a project SOURCE type with simple [name] exists that a file could `import` (Kotlin from the
     * module model, Java from the SOURCE-origin class-name index). The third evidence predicate beside
     * [hasLibraryType] and [hasSyntheticType], and the one that covers a type declared right there in the
     * project: a different-package project type needs an import exactly as a library type does, so
     * `Holder.TAG` from a sibling package does not compile without `import demo.Holder`.
     *
     * Restricted to types that are actually importable, so the evidence matches what the "Import …" quick-fix
     * can offer: a `private` top-level is file-scoped, a local class is body-scoped, and a companion is reached
     * through its owner. Callers reach this only after the name failed to resolve in scope, so a same-package
     * or imported type never gets here.
     */
    fun hasProjectSourceType(name: String): Boolean {
        if (name.isEmpty()) return false
        if (model().classByFqn.values.any {
                it.simpleName == name && !it.isCompanion && !it.isLocal && !it.isPrivate
            }
        ) return true
        // A project JAVA source class: no `.class` on disk while editing, so the index (SOURCE origin) is the
        // only place it exists. Empty until the index is ready, which lands on the back-off side.
        return index?.exactAll<ClassNameValue>(CLASS_NAMES, name)
            ?.any { it.origin == IndexOrigin.SOURCE && it.fqn.substringAfterLast('.') == name } == true
    }

    /**
     * Whether the classpath/source knows a type with exactly this [fqn], resolved by NAME (index-backed). Unlike
     * [isKnownType] this is satisfied by a name-only class-name index entry (no type shape / bytecode needed), so
     * it stays reliable for a library type the index holds by name only — the existence signal the import check
     * needs (an explicitly-imported `androidx.activity.ComponentActivity` is real even when its shape isn't read).
     */
    fun typeFqnKnown(fqn: String): Boolean {
        if (isKnownType(fqn)) return true
        if (index?.exactAll<ClassNameValue>(CLASS_NAMES, fqn.substringAfterLast('.'))
                ?.any { it.fqn == fqn } == true
        ) return true
        return libraryClassifierInPackage(fqn)
    }

    /**
     * Whether a LIBRARY package declares a top-level classifier with this [fqn] according to the per-package
     * [KotlinPackageDeclIndex]. The class-name index is built one `.class` entry at a time, and a top-level
     * `typealias` has no `.class` of its own (it lives in its file facade's `@Metadata`), so a library alias is
     * absent from it: `import androidx.compose.ui.graphics.Shader` (`actual typealias Shader =
     * android.graphics.Shader`) read as a dead import. `kotlin.pkgDecls` does enumerate such aliases, as
     * classifiers carrying their facade. Package-keyed, so the answer stays package-precise: an alias declared
     * in `kotlinx.coroutines` does not make `kotlinx.coroutines.flow.<same name>` resolve.
     */
    private fun libraryClassifierInPackage(fqn: String): Boolean =
        libraryClassifier(fqn) != null

    /** The FQN a LIBRARY `typealias` [fqn] expands to, or null when [fqn] is not a library alias (or its
     *  expansion names no classifier). See [aliasedShape]. */
    private fun libraryTypeAliasTarget(fqn: String): String? = libraryClassifier(fqn)?.aliasTarget

    /** The [KotlinPackageDeclIndex] entry for the top-level classifier [fqn], or null when the library packages
     *  declare no such classifier. Package-keyed, hence package-precise. */
    private fun libraryClassifier(fqn: String): PkgDecl? {
        val idx = index ?: return null
        val pkg = fqn.substringBeforeLast('.', "")
        if (pkg.isEmpty()) return null
        val name = fqn.substringAfterLast('.')
        // A partial (mid-build) answer must not be kept, so only memoize while the classpath memos are usable.
        if (!classpathCacheUsable(idx)) {
            return idx.exact<PkgDecl>(KotlinPackageDeclIndex.id, pkg).firstOrNull { it.classifier && it.name == name }
        }
        val byName = libraryClassifiersMemo[pkg] ?: HashMap<String, PkgDecl>().also { m ->
            for (d in idx.exact<PkgDecl>(KotlinPackageDeclIndex.id, pkg)) if (d.classifier && d.name !in m) m[d.name] = d
            libraryClassifiersMemo[pkg] = m
        }
        return byName[name]
    }

    /**
     * Packages declaring a top-level OR extension callable (function/property) named [name] — the existence
     * signal an unresolved-callable-IMPORT check needs: `import a.b.c.foo` names something real iff `a.b.c` is
     * in this set. Package-PRECISE (unlike the name-only [typeFqnKnown]/[topLevelByName]), so
     * `import kotlin.collections.println` — `println` lives in `kotlin.io` — is correctly seen as dead. Unions
     * the project source model (top-levels + extensions), the library/source/builtin callable indexes (top-level
     * `top:` keys via [topLevelByName] + the receiver-blind extension `name:` keys), each carrying its package.
     * Callable MEMBERS of a type are deliberately absent (they import through the owning type, checked by the
     * caller via [typeFqnKnown]); this only answers "is there a package-level callable [name] in package X".
     */
    fun callablePackages(name: String): Set<String> {
        if (name.isEmpty()) return emptySet()
        val out = HashSet<String>()
        // Top-level callables (functions + properties) — `topLevelByName` queries only the `top:` keys, so its
        // results are exactly the non-extension top-levels; each carries its package (or its facade FQN).
        topLevelByName(name).forEach { s ->
            (s.packageName ?: s.declaringClassFqn?.substringBeforeLast('.', "")
                ?.ifEmpty { null })?.let { out += it }
        }
        // Project-source EXTENSIONS (receiver-keyed; absent from `topLevelByName`'s `top:`-only query).
        model().extensions.filter { it.name == name }
            .forEach { rc -> rc.ctx.packageName.ifEmpty { null }?.let { out += it } }
        // Library + cross-file-source + builtin extensions via the receiver-blind name key.
        index?.let { idx ->
            for (id in listOf(
                KotlinCallableIndex.id,
                KotlinSourceCallableIndex.id,
                KotlinBuiltinCallableIndex.id
            )) {
                idx.exact<CallableShape>(id, KotlinCallableIndex.nameKey(name)).forEach { shape ->
                    shape.packageName?.let { out += it }
                }
            }
        }
        return out
    }

    /**
     * The package-level callables named [name] declared in package [pkg] — exactly what `import pkg.name`
     * brings into scope: top-level functions/properties AND extensions (also package-level). The symbol-level
     * counterpart of [callablePackages], which answers only "which packages"; the import line's semantic
     * highlighting needs the symbol itself, so `import kotlinx.coroutines.withContext` can color its leaf as
     * the `suspend` FUNCTION it names rather than leaving it to the lexer's shape guess. Same three sources
     * (project model, the callable indexes, the index-free scan) as [callablePackages].
     */
    fun packageCallables(pkg: String, name: String): List<KotlinSymbol> {
        if (name.isEmpty()) return emptyList()
        val out = ArrayList<KotlinSymbol>()
        topLevelByName(name).filterTo(out) { packageOf(it) == pkg }
        model().extensions.filter { it.name == name && it.ctx.packageName == pkg }
            .forEach { out += toSymbol(it, null) }
        val idx = index
        if (idx != null) {
            for (id in listOf(
                KotlinCallableIndex.id,
                KotlinSourceCallableIndex.id,
                KotlinBuiltinCallableIndex.id
            )) {
                idx.exact<CallableShape>(id, KotlinCallableIndex.nameKey(name))
                    .forEach { if (it.packageName == pkg) out += it.toSymbol(this) }
            }
        } else {
            reader.scan(this).extensionsByReceiver.values.forEach { syms ->
                syms.forEach { if (it.name == name && packageOf(it) == pkg) out += it }
            }
        }
        return out
    }

    /** A callable's declaring package: its own [KotlinSymbol.packageName], else the package of the JVM facade
     *  it compiles into (`kotlinx.coroutines.BuildersKt` → `kotlinx.coroutines`). Null when neither is known. */
    private fun packageOf(sym: KotlinSymbol): String? =
        sym.packageName ?: sym.declaringClassFqn?.substringBeforeLast('.', "")?.ifEmpty { null }

    /**
     * Packages declaring an EXTENSION callable (function/property) named [name] — the extension-only half of
     * [callablePackages] (which unions the non-extension top-levels too). Lets the unresolved-reference check
     * confirm POSITIVELY that an `import p.name` names a pure extension (usable only WITH a receiver), so a bare
     * `name` with no applicable receiver is flagged unresolved, while a type / object-or-enum member / typealias
     * / non-extension top-level import (none of which land here) is never mistaken for one.
     */
    fun extensionPackages(name: String): Set<String> {
        if (name.isEmpty()) return emptySet()
        val out = HashSet<String>()
        model().extensions.filter { it.name == name }
            .forEach { rc -> rc.ctx.packageName.ifEmpty { null }?.let { out += it } }
        val idx = index
        if (idx != null) {
            for (id in listOf(
                KotlinCallableIndex.id,
                KotlinSourceCallableIndex.id,
                KotlinBuiltinCallableIndex.id
            )) {
                idx.exact<CallableShape>(id, KotlinCallableIndex.nameKey(name)).forEach { shape ->
                    shape.packageName?.let { out += it }
                }
            }
        } else {
            // No wired index (standalone / tests): the reader scans `.class` extensions keyed by receiver, so
            // collect the package of any extension named [name]. Bounded by the (small) non-indexed classpath.
            reader.scan(this).extensionsByReceiver.values.forEach { syms ->
                syms.forEach { s ->
                    if (s.name == name) {
                        (s.packageName ?: s.declaringClassFqn?.substringBeforeLast('.', "")?.ifEmpty { null })
                            ?.let { out += it }
                    }
                }
            }
        }
        return out
    }

    /** Whether a WIRED classpath index has finished building — the gate for negative conclusions that need a
     *  complete classpath view (the unresolved-import check). False when no index is wired or it's still in
     *  "dumb mode", so those runs never draw a false conclusion. Distinct from [classpathReady], which treats a
     *  missing index as ready (for checks that degrade gracefully without one). */
    fun classpathIndexReady(): Boolean = index?.status?.ready == true

    /**
     * The declaring files (paths) of the project-source top-level declarations named by [fqn] when EVERY one of
     * them is `private`, so only its own file can see it; null when any is visible beyond its file, when [fqn]
     * names a nested or local class, or when the source declares nothing by that name.
     */
    fun privateTopLevelSourceFiles(fqn: String): Set<String>? {
        val pkg = fqn.substringBeforeLast('.', "")
        val leaf = fqn.substringAfterLast('.')
        val m = model()
        val files = HashSet<String>()
        m.classByFqn[fqn]?.let { c ->
            if (c.isLocal || c.isCompanion || c.ctx.packageName != pkg || !c.isPrivate) return null
            files += c.ctx.path
        }
        for (t in m.topLevel) {
            if (t.name != leaf || t.ctx.packageName != pkg) continue
            if (t.visibility != "private") return null
            files += t.ctx.path
        }
        return files.takeIf { it.isNotEmpty() }
    }

    fun topLevelByName(name: String): List<KotlinSymbol> {
        // Not filtered by visibility — see [topLevelCallables]; cross-file private is enforced at the use sites
        // (completion / the unresolved-reference diagnostic), so same-file private resolution keeps working.
        val src = model().topLevel.filter { it.name == name }.map { toSymbol(it, null) }
        val idx = queryIndex
        val cp = if (idx != null) {
            // Index only — the stdlib (`println`, `listOf`) is indexed alongside every other library jar.
            // While building this sees the already-open segments (partial, progressive); resolution-driven
            // NEGATIVE conclusions gate on [classpathReady] separately. The library + builtin scans hit disk
            // segments and are session-stable, so memoize them (the hot re-query under inference recursion);
            // the project-source scan is in-memory + edit-sensitive, so it stays live. Order is preserved.
            val usable = classpathCacheUsable(idx)
            val lib = if (usable) topLevelLibMemo.getOrPut(name) {
                topLevelLibScan(
                    idx,
                    name
                )
            } else topLevelLibScan(idx, name)
            // The source index answers for every project file, this module's included, which [src] already has
            // from the live model with its types resolved. Keeping both made each project top-level two
            // candidates, so every call to one ran overload inference over a declaration and its own copy (and
            // Find Usages paid it once per scanned file). Only the files the model does not cover remain.
            val modelKeys = if (src.isEmpty()) emptySet() else src.mapTo(HashSet()) { sourceDuplicateKey(it) }
            val srcIdx = idx.exact<CallableShape>(
                KotlinSourceCallableIndex.id,
                KotlinCallableIndex.topKey(name)
            ).map { it.toSymbol(this, SOURCE) }.filterNot { sourceDuplicateKey(it) in modelKeys }.toList()
            val bi = if (usable) topLevelBuiltinMemo.getOrPut(name) {
                topLevelBuiltinScan(
                    idx,
                    name
                )
            } else topLevelBuiltinScan(idx, name)
            lib + srcIdx + bi
        } else reader.scan(this).topLevelByName[name].orEmpty() +
                builtins.topLevelCallables()
                    .filter { it.receiverTypeFqn == null && it.name == name }
        return src + cp
    }

    /** What makes a source-index entry the same declaration as a live-model one: where it lives and its shape as
     *  written (parameter NAMES, which the index keeps even where it could not resolve a parameter's type). */
    private fun sourceDuplicateKey(s: KotlinSymbol): String =
        "${s.packageName}|${s.name}|${s.kind}|${s.receiverTypeFqn}|${s.paramNames.joinToString(",")}"

    /** The library callable-index (`kotlin.callables`) half of [topLevelByName] — a disk-segment `exact` scan. */
    private fun topLevelLibScan(idx: IndexQueries, name: String): List<KotlinSymbol> =
        idx.exact<CallableShape>(KotlinCallableIndex.id, KotlinCallableIndex.topKey(name))
            .map { it.toSymbol(this) }.toList()

    /** The Kotlin-builtins callable-index half of [topLevelByName] — a disk-segment `exact` scan. */
    private fun topLevelBuiltinScan(idx: IndexQueries, name: String): List<KotlinSymbol> =
        idx.exact<CallableShape>(KotlinBuiltinCallableIndex.id, KotlinCallableIndex.topKey(name))
            .map { it.toSymbol(this) }.toList()

    /**
     * Completion candidates under a dotted package prefix [packageFqn]: its immediate sub-packages + the
     * public types declared directly in it (classpath via the `java.packages`/`java.packageTypes` indices,
     * plus same-project source classes), each filtered by [prefix]. Powers `java.<caret>` / `java.ut<caret>`.
     */
    /** The annotation classes declared directly in [packageFqn] whose name matches [prefix], from the index's
     *  per-package type lists (annotation completion's default-import set). */
    fun annotationTypesIn(packageFqn: String, prefix: String): List<KotlinSymbol> {
        val idx = index ?: return emptyList()
        val m = PrefixMatcher(prefix)
        return idx.exactAll<ClassNameValue>(PACKAGE_TYPES, packageFqn).mapNotNull { v ->
            if (classNameKind(v.kind) != SymbolKind.ANNOTATION_TYPE) return@mapNotNull null
            val simple = v.fqn.substringAfterLast('.')
            if (prefix.isNotEmpty() && !m.matches(simple)) return@mapNotNull null
            KotlinSymbol(simple, SymbolKind.ANNOTATION_TYPE, typeByFqn(v.fqn), origin = BINARY)
        }.toList()
    }

    fun packageMembers(packageFqn: String, prefix: String, limit: Int = 100): List<KotlinSymbol> {
        val m = PrefixMatcher(prefix)
        val out = LinkedHashMap<String, KotlinSymbol>()
        index?.let { idx ->
            // Sub-packages: query everything under `packageFqn.` and keep the next path segment (only the
            // matcher-guaranteed first characters ride the packed key, so camel-hump prefixes still match).
            val full = if (prefix.isEmpty()) "$packageFqn." else "$packageFqn.${m.indexPrefix}"
            idx.prefixAll<String>(PACKAGES, full, 500).forEach { hit ->
                if (!hit.value.startsWith("$packageFqn.")) return@forEach
                val seg = hit.value.removePrefix("$packageFqn.").substringBefore('.')
                if (seg.isNotEmpty() && (prefix.isEmpty() || m.matches(seg))) {
                    out.getOrPut("pkg:$seg") {
                        KotlinSymbol(
                            seg,
                            SymbolKind.PACKAGE,
                            origin = BINARY
                        )
                    }
                }
            }
            // Public types directly in the package.
            idx.exactAll<ClassNameValue>(PACKAGE_TYPES, packageFqn).forEach { v ->
                val simple = v.fqn.substringAfterLast('.')
                if (prefix.isNotEmpty() && !m.matches(simple)) return@forEach
                if (v.origin != IndexOrigin.SOURCE && isKotlinFacade(v.fqn, simple)) return@forEach
                out.getOrPut(v.fqn) {
                    KotlinSymbol(
                        simple,
                        classNameKind(v.kind),
                        typeByFqn(v.fqn),
                        origin = BINARY
                    )
                }
            }
            // Classpath (library/SDK) top-level callables + extensions declared in the package — so import
            // completion after a package dot offers `map`/`collect`/`stateIn`, not just types (same-project
            // source callables are added from the live model below).
            classpathPackageCallables(
                idx,
                packageFqn,
                m,
                limit
            ).forEach { s -> out.getOrPut("cbl:" + s.name) { s } }
        }
        // Same-project source classes declared in this package (the index lags the live buffer).
        model().classByFqn.values
            .filter {
                it.fqn.substringBeforeLast(
                    '.',
                    ""
                ) == packageFqn && (prefix.isEmpty() || m.matches(it.simpleName))
            }
            .forEach {
                out.getOrPut(it.fqn) {
                    KotlinSymbol(
                        it.simpleName,
                        SymbolKind.CLASS,
                        typeByFqn(it.fqn),
                        origin = SOURCE,
                        declarationNode = it.node
                    )
                }
            }
        // Same-project source TOP-LEVEL CALLABLES (functions + properties, extensions included) declared in this
        // package: they are importable by name (`import com.foo.Test`) and callable fully-qualified, so they
        // belong here alongside the types — a package-member completion that offered only types omitted them.
        // A `private` top-level is file-scoped: it can't be imported (or qualified) from another file, so it is
        // dropped here — matching the classpath half (whose callable index omits private/internal) and the
        // bare-name filter in [KotlinScopeResolution.scopeSymbolsAt]. `internal` stays: it is same-module-visible,
        // hence importable within the project.
        (model().topLevel.asSequence() + model().extensions.asSequence())
            .filter { it.visibility != "private" && it.ctx.packageName == packageFqn && (prefix.isEmpty() || m.matches(it.name)) }
            .forEach { rc -> out.getOrPut("cbl:" + rc.name) { toSymbol(rc, null) } }
        return out.values.take(limit)
    }

    /**
     * Classpath (library/SDK) top-level callables + extensions declared directly in [packageFqn], matching
     * [m] — the classpath half of import completion after a package dot. The candidate NAMES come from the
     * package-keyed [KotlinPackageDeclIndex] (the only per-package enumeration); each is then SHAPED and
     * VISIBILITY-FILTERED through the callable index (its public `top:`/`name:` entries — a private/internal
     * library callable isn't indexed there, so it's dropped, matching completion's visibility rule that
     * `kotlin.pkgDecls` itself doesn't apply), keeping only an entry actually declared in [packageFqn].
     */
    private fun classpathPackageCallables(
        idx: IndexQueries,
        packageFqn: String,
        m: PrefixMatcher,
        limit: Int
    ): List<KotlinSymbol> {
        val out = ArrayList<KotlinSymbol>()
        val seen = HashSet<String>()
        for (decl in idx.exact<PkgDecl>(KotlinPackageDeclIndex.id, packageFqn)) {
            if (decl.classifier) continue // types are served by the PACKAGE_TYPES scan
            val name = decl.name
            if ((m.prefix.isNotEmpty() && !m.matches(name)) || !seen.add(name)) continue
            val sym = (idx.exact<CallableShape>(
                KotlinCallableIndex.id,
                KotlinCallableIndex.topKey(name)
            ) +
                    idx.exact<CallableShape>(
                        KotlinCallableIndex.id,
                        KotlinCallableIndex.nameKey(name)
                    ))
                .firstOrNull { it.packageName == packageFqn }?.toSymbol(this)
            if (sym != null) {
                out += sym
                if (out.size >= limit) break
            }
        }
        return out
    }

    /** Top-level package segments (`androidx`, `kotlin`, `com`, `java`, …) matching [prefix] — the candidates
     *  for a bare `import <caret>` (before any dot). Drilling into one (`androidx.<caret>`) then routes through
     *  [packageMembers]. */
    fun rootPackages(prefix: String, limit: Int = 200): List<KotlinSymbol> {
        // The index answers no empty-prefix query, so with nothing typed the usual roots are probed by name.
        if (prefix.isEmpty()) return knownRootPackages(prefix).take(limit)
        val m = PrefixMatcher(prefix)
        val out = LinkedHashMap<String, KotlinSymbol>()
        index?.prefixAll<String>(PACKAGES, m.indexPrefix, 1000)?.forEach { hit ->
            val seg = hit.value.substringBefore('.')
            if (seg.isNotEmpty() && (prefix.isEmpty() || m.matches(seg)))
                out.getOrPut(seg) { KotlinSymbol(seg, SymbolKind.PACKAGE, origin = BINARY) }
        }
        // Same-project source packages (the index lags the live buffer).
        model().classByFqn.keys.forEach { fqn ->
            val seg = fqn.substringBefore('.')
            if (seg.isNotEmpty() && seg != fqn && (prefix.isEmpty() || m.matches(seg)))
                out.getOrPut(seg) { KotlinSymbol(seg, SymbolKind.PACKAGE, origin = SOURCE) }
        }
        return out.values.take(limit)
    }

    /**
     * The root packages matching [prefix] that a bare name in code or in a type can start (`kotlin.`, `java.`),
     * bounded for a per-keystroke call: the common classpath roots are probed by exact key, as is the typed
     * prefix itself (an unusual library root once it is spelled out), and the project's own roots come from
     * the source model. No prefix scan of the package index.
     */
    fun knownRootPackages(prefix: String): List<KotlinSymbol> {
        val m = PrefixMatcher(prefix)
        // The first letter's case counts, as IntelliJ matches it: `Testin` names the class, not `testing.`.
        fun fits(seg: String) = prefix.isEmpty() || (seg[0] == prefix[0] && m.matches(seg))
        val out = LinkedHashMap<String, KotlinSymbol>()
        val idx = index
        if (idx != null) {
            for (root in COMMON_ROOT_PACKAGES) {
                if (fits(root) && idx.exactAll<String>(PACKAGES, root).any()) {
                    out[root] = KotlinSymbol(root, SymbolKind.PACKAGE, origin = BINARY)
                }
            }
            if (prefix.isNotEmpty() && prefix !in out && '.' !in prefix && idx.exactAll<String>(PACKAGES, prefix).any()) {
                out[prefix] = KotlinSymbol(prefix, SymbolKind.PACKAGE, origin = BINARY)
            }
        }
        model().classByFqn.keys.forEach { fqn ->
            val seg = fqn.substringBefore('.')
            if (seg.isNotEmpty() && seg != fqn && fits(seg))
                out.getOrPut(seg) { KotlinSymbol(seg, SymbolKind.PACKAGE, origin = SOURCE) }
        }
        return out.values.toList()
    }

    /**
     * Whether [name] is a known ROOT package segment (`kotlin`, `kotlinx`, `androidx`, `com`, a project source
     * package root) — the "this bare name qualifies a package, not a value" signal. The leftmost segment of a
     * fully-qualified reference (`kotlinx.coroutines.delay(1)`) parses as a qualified expression's RECEIVER, so
     * the unresolved-reference check consults this before flagging one. Classpath packages come from the
     * `java.packages`/`kotlin.packages` indexes — which key EVERY package prefix, so the root segment is a
     * key of its own — and project ones from the live model (the index lags the buffer). An exact-key query,
     * not [rootPackages]' prefix/camel-hump matching.
     */
    fun isRootPackage(name: String): Boolean {
        if (name.isEmpty()) return false
        if (index?.exactAll<String>(PACKAGES, name)?.any() == true) return true
        return model().classByFqn.keys.any { it.startsWith("$name.") }
    }

    /**
     * Whether a BINARY classpath class [fqn] is a Kotlin file/multi-file **facade** (`FooKt`, `StringsKt`,
     * `StringsKt__StringsJVMKt`) — the synthetic class top-level functions/properties compile into. It is not a
     * referenceable type, so it must never surface as a class-completion candidate. The bytecode-name-only
     * `java.classNames` index can't tell (it reads only the public flag), but `kotlin.typeShape` holds every
     * real classpath type and excludes facades by construction — so a `…Kt`-named binary class with no shape
     * entry is a facade. A persisted index lookup (no live decode), gated by the naming convention so only the
     * handful of suspects pay it. (Caller restricts this to BINARY hits: a project SOURCE class also has no
     * shape, but isn't a facade.)
     */
    private fun isKotlinFacade(fqn: String, simpleName: String): Boolean {
        if (!simpleName.endsWith("Kt") && "__" !in simpleName) return false
        return index?.exact<TypeShape>(TYPE_SHAPE, fqn)?.firstOrNull() == null
    }

    /** A type-name completion page plus whether it was capped (more matches exist than [symbols] holds). */
    class TypeNameCandidates(val symbols: List<KotlinSymbol>, val capped: Boolean)

    /** Every project-source type visible from [currentFilePath] by simple name, with no prefix: for a caller that
     *  matches on something other than the name's start (parameter name-and-type completion matches a camel
     *  tail, `bar` -> `FooBar`). Same visibility as [typeNameCandidates]' source half. */
    fun sourceTypeSymbols(currentFilePath: String? = null): List<KotlinSymbol> {
        val currentFileName = currentFilePath?.substringAfterLast('/')
        return model().classByFqn.values.filter {
            !it.isCompanion && !it.isLocal &&
                !(it.isPrivate && currentFileName != null && it.ctx.path.substringAfterLast('/') != currentFileName)
        }.map { KotlinSymbol(it.simpleName, rawClassKind(it), typeByFqn(it.fqn), origin = SOURCE, declarationNode = it.node) }
    }

    /** Type-name candidates by prefix: source classes + defaults + the classpath `classNames` index. */
    fun typeNamesByPrefix(prefix: String, limit: Int = 100): List<KotlinSymbol> =
        typeNameCandidates(prefix, limit).symbols

    /** [typeNamesByPrefix] plus whether the classpath `classNames` query was TRUNCATED at [limit] — i.e. more
     *  types match the prefix than were returned. Completion needs this: the index answers a prefix with the
     *  top-[limit] fuzzy-scored hits, so a broad prefix (`S`, `St`) returns a capped page that a type like
     *  `StringBuilder` only scores into at a longer prefix. Marking such a result incomplete makes the engine
     *  RE-QUERY as the prefix narrows instead of client-side-narrowing the stale page (which permanently hides
     *  those types until the completion session is restarted). */
    fun typeNameCandidates(prefix: String, limit: Int = 100, currentFilePath: String? = null): TypeNameCandidates {
        val m = PrefixMatcher(prefix)
        val out = LinkedHashMap<String, KotlinSymbol>()
        // The declaring file's basename of the completion's current file (the model stores absolute paths, the
        // resolver a bare name — compare by basename so a private class matches its own file either way).
        val currentFileName = currentFilePath?.substringAfterLast('/')
        model().classByFqn.values.filter {
            // A `private` TOP-LEVEL class is FILE-private — visible only in its own declaring file. Offer it as a
            // type-name candidate ONLY when completing in that same file; never cross-file (that surfaced a
            // sample's `private enum class BoxState` in sibling files, labelled "same package", with no usable import).
            !it.isCompanion && !it.isLocal &&
                !(it.isPrivate && currentFileName != null && it.ctx.path.substringAfterLast('/') != currentFileName) &&
                (prefix.isEmpty() || m.matches(it.simpleName))
        }
            .forEach {
                out[it.fqn] = KotlinSymbol(
                    it.simpleName,
                    rawClassKind(it),
                    typeByFqn(it.fqn),
                    origin = SOURCE,
                    declarationNode = it.node
                )
            }
        // Top-level synthetic classes (Android `R`/`BuildConfig`, …) complete by simple name like any type.
        synthetic().let { idx ->
            idx.topLevelFqns.filter { prefix.isEmpty() || m.matches(it.substringAfterLast('.')) }
                .forEach { fqn ->
                    out.getOrPut(fqn) {
                        KotlinSymbol(
                            fqn.substringAfterLast('.'),
                            syntheticKind(idx.byFqn.getValue(fqn).kind),
                            typeByFqn(fqn),
                            origin = SOURCE
                        )
                    }
                }
        }
        Builtins.DEFAULT_SIMPLE_TYPES.filter { prefix.isEmpty() || m.matches(it.key) }
            .forEach { (s, fqn) ->
                out.getOrPut(fqn) {
                    KotlinSymbol(
                        s,
                        SymbolKind.CLASS,
                        typeByFqn(fqn),
                        origin = BINARY
                    )
                }
            }
        // The classNames segments carry a trigram dictionary, so the fuzzy path answers camel-hump
        // (`NPE`, `mDL`) and case-insensitive queries the byte-prefix scan cannot; the matcher then drops
        // the loose subsequence tier the fuzzy scorer keeps.
        // Materialized (not a lazy Sequence) so the hit count is available for the cap check below AND the
        // query runs once, not again per traversal.
        val classHits = index?.let { idx ->
            if (prefix.isEmpty()) idx.prefixAll<ClassNameValue>(CLASS_NAMES, prefix, limit)
            else idx.fuzzyAll<ClassNameValue>(CLASS_NAMES, prefix, limit)
        }?.toList()
        classHits?.forEach { hit ->
            val v = hit.value
            val simple = v.fqn.substringAfterLast('.')
            if (prefix.isNotEmpty() && !m.matches(simple)) return@forEach
            // Don't offer `android.*` to auto-import in a non-Android module (the shared index holds it).
            if (excludedTypePrefixes.any { v.fqn.startsWith(it) }) return@forEach
            if (v.origin != IndexOrigin.SOURCE && isKotlinFacade(v.fqn, simple)) return@forEach
            out.getOrPut(v.fqn) {
                KotlinSymbol(simple, classNameKind(v.kind), typeByFqn(v.fqn), origin = BINARY)
            }
        }
        // Capped when the index page filled OR the merged set overflowed the take — either way a matching type
        // may have been dropped, so the caller must not treat the page as the complete match set.
        val capped = (classHits?.size ?: 0) >= limit || out.size > limit
        return TypeNameCandidates(out.values.take(limit), capped)
    }

    /**
     * The classes [ctx] imports by name (`import java.util.Date`), each as the classifier it is: the explicit-import
     * scope IntelliJ's classifier contributor lists at an empty prefix, where the index is not asked. One exact
     * index lookup per import; an alias, a star import or a name that is no class is skipped.
     */
    fun explicitlyImportedTypes(ctx: FileContext): List<KotlinSymbol> {
        var out: ArrayList<KotlinSymbol>? = null
        val m = model()
        for (imp in ctx.imports) {
            if (imp.isStar || imp.alias != null) continue
            val rc = m.classByFqn[imp.fqn]
            val symbol = if (rc != null) {
                if (rc.isCompanion || rc.isLocal) continue
                KotlinSymbol(rc.simpleName, rawClassKind(rc), typeByFqn(rc.fqn), origin = SOURCE, declarationNode = rc.node)
            } else {
                val v = index?.exactAll<ClassNameValue>(CLASS_NAMES, imp.lastSegment)?.firstOrNull { it.fqn == imp.fqn } ?: continue
                KotlinSymbol(imp.lastSegment, classNameKind(v.kind), typeByFqn(v.fqn), origin = BINARY)
            }
            (out ?: ArrayList<KotlinSymbol>(4).also { out = it }) += symbol
        }
        return out ?: emptyList()
    }

    /** The classifiers of the default-import packages, read once per classpath state (see [defaultScopeTypes]). */
    private var defaultScopeTypesMemo: Pair<Long, List<ClassNameValue>>? = null

    /**
     * The library classifiers the default imports put in scope (`kotlin.*`, `kotlin.collections.*`, …,
     * `java.lang.*`) whose simple name [accepts]. These are scope classifiers, which IntelliJ matches against the
     * typed name anywhere in it (`S` finds `IllegalStateException`, K2's `scopeNameFilter`), unlike the index,
     * which it asks for start matches only; the caller passes that matcher. The per-package lists are read once
     * per classpath state (a few hundred names), and only the accepted names become symbols.
     */
    fun defaultScopeTypes(accepts: (String) -> Boolean): List<KotlinSymbol> {
        val idx = index ?: return emptyList()
        val usable = classpathCacheUsable(idx)
        val all = defaultScopeTypesMemo?.takeIf { usable && it.first == classpathEpoch }?.second ?: run {
            val values = DefaultImports.STAR_PACKAGES.flatMap { p ->
                idx.exactAll<ClassNameValue>(PACKAGE_TYPES, p).filter { v ->
                    val simple = v.fqn.substringAfterLast('.')
                    v.origin != IndexOrigin.SOURCE && !isKotlinFacade(v.fqn, simple) &&
                        excludedTypePrefixes.none { v.fqn.startsWith(it) }
                }.toList()
            }
            if (usable) defaultScopeTypesMemo = classpathEpoch to values
            values
        }
        val out = ArrayList<KotlinSymbol>()
        for (v in all) {
            val simple = v.fqn.substringAfterLast('.')
            if (accepts(simple)) out += KotlinSymbol(simple, classNameKind(v.kind), typeByFqn(v.fqn), origin = BINARY)
        }
        return out
    }

    /** The [SymbolKind] a project-source [rc] completes as — so type-name completion (and its annotation-only
     *  filter for `@…`) and the item icon reflect enum/interface/annotation instead of a blanket CLASS. */
    private fun rawClassKind(rc: RawClass): SymbolKind = when {
        rc.isAnnotation -> SymbolKind.ANNOTATION_TYPE
        rc.isEnum -> SymbolKind.ENUM
        rc.isInterface -> SymbolKind.INTERFACE
        else -> SymbolKind.CLASS
    }

    /** The constructors declared by a classpath type [fqn] (own shape only — constructors aren't inherited),
     *  for validating a constructor call's arguments. Served from the `kotlin.typeShape` index when built.
     *  [enrich]ed like members, so signature help and hints show `NotificationChannel(id: String, …)`. */
    /**
     * Whether the project class [fqn], or a project supertype of it, declares a non-extension function [name] that
     * can take [argCount] arguments, read off the raw source model without typing anything. Null when [fqn] or one of
     * its supertypes is not a project class, so the caller asks the full member model.
     */
    fun sourceMethodTakes(fqn: String, name: String, argCount: Int): Boolean? {
        val classes = model().classByFqn
        val rc = classes[fqn] ?: return null
        fun takes(c: RawCallable) = c.isFunction && c.name == name && c.receiverText == null &&
            (c.varargParamIndex >= 0 || argCount in c.paramHasDefault.count { !it }..c.paramTexts.size)
        if (rc.members.any(::takes)) return true
        for (sup in kotlinSupertypesMemo(fqn)) {
            if (sup == "kotlin.Any" || sup == "java.lang.Object") continue
            val s = classes[sup] ?: return null
            if (s.members.any(::takes)) return true
        }
        return false
    }

    fun constructorsOf(fqn: String): List<KotlinSymbol> =
        // A built-in declared only in `.kotlin_builtins` (`kotlin.Array`, `kotlin.concurrent.atomics.AtomicArray`)
        // has no class file, so its constructors come from its built-in shape.
        (typeShape(fqn) ?: builtinShape(fqn))?.members?.filter { it.kind == SymbolKind.CONSTRUCTOR }?.map(::enrich) ?: emptyList()

    /** A class's own type-parameter names (`Box<T>` → `["T"]`), from the project source model or a classpath
     *  binary's shape. Empty for a non-generic or unknown type. Drives constructor type-argument inference. */
    fun classTypeParameters(fqn: String): List<String> {
        model().classByFqn[fqn]?.let { return it.typeParameterNames }
        return typeShape(fqn)?.typeParameters ?: emptyList()
    }

    /** Each type parameter's resolved upper bound (positional with [classTypeParameters]), or null where the bound
     *  is absent/unknown. Source classes parse the declared bound text; classpath classes use the type-shape's
     *  erased bounds (empty for a Kotlin-metadata class, whose decode doesn't carry them). */
    /**
     * Each of a source class's type parameters bounded by ALL its upper bounds, the inline one and every `where`
     * constraint on it (`where T : A, T : B` is `A & B`): what a value of a captured type (`Inv<*>.value`) is known to
     * be. [classTypeParameterBounds] keeps one bound each, which reads such a value as only one of them.
     */
    private fun capturedUpperBounds(rc: RawClass): List<KotlinType?> {
        val cls = (rc.node as? dev.ide.lang.kotlin.parse.KotlinDomNode)?.psi as? dev.ide.kotlin.syntax.psi.KtClass
            ?: return classTypeParameterBounds(rc.fqn)
        return cls.typeParameters.map { tp ->
            val texts = listOfNotNull(tp.extendsBound?.text) + cls.typeConstraints
                .filter { it.subjectTypeParameterName?.getReferencedName() == tp.name }
                .mapNotNull { it.boundTypeReference?.text }
            val types = texts.mapNotNull { typeFromText(it, rc.ctx) }
            types.firstOrNull()?.withIntersection(types.drop(1))
        }
    }

    fun classTypeParameterBounds(fqn: String): List<KotlinType?> {
        model().classByFqn[fqn]?.let { rc ->
            return rc.typeParameterBounds.map { b ->
                if (b.isBlank()) null else typeFromText(
                    b,
                    rc.ctx
                )
            }
        }
        return typeShape(fqn)?.typeParameterBounds?.map { it as? KotlinType } ?: emptyList()
    }

    /** Each type parameter's declaration-site variance (positional with [classTypeParameters]): `"out"`, `"in"`,
     *  or `""` for invariant. From the project source model (PSI), else the Kotlin built-in shape (`List<out E>`,
     *  `Comparator<in T>` — decoded from `.kotlin_builtins`), else a classpath binary's `@Metadata`/type-shape
     *  variance. An empty list for a class WITH type arguments means "unknown" (a plain-Java type — Java has no
     *  declaration-site variance), distinct from an invariant Kotlin class (which returns `["", ...]`); the
     *  variance-aware subtyping treats "unknown" conservatively (see [KotlinConstraintSystem]). */
    fun classTypeParameterVariance(fqn: String): List<String> {
        model().classByFqn[fqn]?.let { return it.typeParameterVariance }
        // A function type is `FunctionN<in P1..Pn, out R>` (params contravariant, result covariant); its arity
        // is variable, so it's computed rather than tabled.
        functionTypeVariance(fqn)?.let { return it }
        Builtins.DECLARATION_VARIANCE[fqn]?.let { return it }             // JVM-erased variance (Comparator)
        val builtin = if (queryIndex == null) builtins.variances(fqn) else builtinShape(fqn)?.typeParameterVariances
        builtin?.takeIf { it.isNotEmpty() }?.let { return it }
        return typeShape(fqn)?.typeParameterVariances ?: emptyList()
    }

    /** `kotlin.FunctionN`'s declaration-site variance: `n` contravariant parameter positions then one covariant
     *  result (`Function1<in P1, out R>`). Null when [fqn] isn't a function type. */
    private fun functionTypeVariance(fqn: String): List<String>? {
        val tail = fqn.substringAfterLast('.')
        if (!tail.startsWith("Function")) return null
        val n = tail.removePrefix("Function").toIntOrNull() ?: return null
        return List(n) { "in" } + "out"
    }

    /**
     * The parameter types of the constructor of [fqn] whose arity accepts [argCount] (the unique one when a
     * source class has several), with the CLASS's type parameters marked so a call site can bind them from the
     * argument types (`Box(value: T)` → its `T` is bindable). Null when [fqn] has no such constructor or its
     * shape is unknown. Source classes come from the primary/secondary constructors in the model; binary
     * classes from the type-shape index (whose constructor param types already carry the marked parameters).
     */
    fun constructorParamTypes(fqn: String, argCount: Int): List<TypeRef?>? {
        model().classByFqn[fqn]?.let { rc ->
            if (rc.typeParameterNames.isEmpty()) return null // non-generic: nothing to infer
            val tps = rc.typeParameterNames.toHashSet()

            // Prefer the constructor whose required..max arity accepts the call (defaults make the upper end), then
            // an exact match, then the first — positional unification only reads the supplied arguments anyway.
            fun accepts(c: RawCallable) =
                argCount in c.paramTexts.indices.count { c.paramHasDefault.getOrElse(it) { false } }
                    .let { defaults -> (c.paramTexts.size - defaults)..c.paramTexts.size }

            val ctor = rc.constructors.firstOrNull(::accepts)
                ?: rc.constructors.firstOrNull { it.paramTexts.size == argCount }
                ?: rc.constructors.firstOrNull()
                ?: return if (argCount == 0) emptyList() else null
            return ctor.paramTexts.map { (_, t) ->
                markTypeParameters(
                    typeFromText(t, ctor.ctx),
                    tps
                )
            }
        }
        // A library's `private` or `internal` constructor is not callable from here, so it cannot be the one a call
        // binds to (`AtomicArray(array)` beside its internal same-arity one).
        val ctors = constructorsOf(fqn).let { all ->
            all.filter { Modifier.PRIVATE !in it.modifiers && !it.isInternal }.ifEmpty { all }
        }
        val ctor = ctors.firstOrNull { it.paramTypes.size == argCount } ?: ctors.firstOrNull()
        ?: return null
        return ctor.paramTypes
    }

    /** The enum constants of [fqn] — source `enum class` entries and binary enums (`@Metadata` Kotlin enums
     *  surface entries as ENUM_CONSTANT members; Java enums as static fields typed to the enum). Empty when
     *  [fqn] is not an enum. Powers expected-type completion offering `Enum.CONSTANT`. */
    fun enumConstantsOf(fqn: String): List<KotlinSymbol> {
        model().classByFqn[fqn]?.let { rc ->
            if (rc.enumEntries.isEmpty()) return emptyList()
            return rc.enumEntries.map {
                KotlinSymbol(
                    it,
                    SymbolKind.ENUM_CONSTANT,
                    type = typeByFqn(fqn),
                    modifiers = setOf(Modifier.STATIC),
                    origin = SOURCE
                )
            }
        }
        // Entries and static fields are declared members; the type's extensions can be neither.
        return ownAndInheritedCached(fqn, emptyList()).filter {
            it.kind == SymbolKind.ENUM_CONSTANT ||
                    (it.kind == SymbolKind.FIELD && Modifier.STATIC in it.modifiers && (it.type as? KotlinType)?.qualifiedName == fqn)
        }
    }

    /**
     * The DIRECT nested types of the SOURCE type [fqn] (`Outer.Nested` — a nested `class`/`object`/`interface`,
     * a sealed type's nested subclasses), prefix-filtered, as STATIC type candidates. `SourceIndex` keeps a
     * nested type OUT of its outer's member list (registering it as its own top-level [RawClass] by FQN), so
     * — unlike a classpath binary, whose nested types arrive as STATIC members of its shape ([KotlinMetadata])
     * and thus flow through [membersForCompletion] — a source type's nested types would otherwise never appear
     * at `Outer.`. This surfaces them there, matching the binary behavior. Companion objects (offered via
     * [companionObjectSymbol]) and local/anonymous types are excluded; empty for a non-source / unknown [fqn].
     */
    fun nestedTypesOf(fqn: String, namePrefix: String = ""): List<KotlinSymbol> {
        val m = model()
        m.classByFqn[fqn] ?: return emptyList()
        val matcher = PrefixMatcher(namePrefix)
        val outerPrefix = "$fqn."
        return m.classByFqn.values.mapNotNull { rc ->
            if (rc.isCompanion || rc.isLocal) return@mapNotNull null
            if (!rc.fqn.startsWith(outerPrefix)) return@mapNotNull null
            if ('.' in rc.fqn.substring(outerPrefix.length)) return@mapNotNull null // direct child only
            if (namePrefix.isNotEmpty() && !matcher.matches(rc.simpleName)) return@mapNotNull null
            KotlinSymbol(
                rc.simpleName, rawClassKind(rc), typeByFqn(rc.fqn),
                modifiers = setOf(Modifier.STATIC), origin = SOURCE, declarationNode = rc.node,
            )
        }
    }

    /**
     * The DIRECT subclasses (FQNs) of the SOURCE `sealed` class/interface [fqn] — gathered across the whole
     * project model, so it is COMPLETE (a sealed type's subclasses must be in the same module, hence all in the
     * source model). Returns null when [fqn] isn't a known source sealed type (a library sealed class would need
     * its metadata `sealedSubclasses`, which isn't decoded — the caller then backs off). Drives cross-file
     * `when`-exhaustiveness.
     */
    fun sealedSubclassesOf(fqn: String): List<String>? {
        val m = model()
        val sealed = m.classByFqn[fqn]
        if (sealed != null) {
            if (!sealed.isSealed) return null
            val out = ArrayList<String>()
            for (rc in m.classByFqn.values) {
                if (rc.fqn == fqn) continue
                if (rc.superTypeTexts.any { superHeadFqn(it, rc.ctx, headerScopeOwner(rc.fqn)) == fqn }) out += rc.fqn
            }
            return out
        }
        // A LIBRARY (classpath) sealed type: its direct subclasses come from the `@Metadata` `sealedSubclasses`
        // (decoded into the type shape). Non-empty ⟹ it is sealed (only sealed types carry the list).
        return typeShape(fqn)?.sealedSubclasses?.takeIf { it.isNotEmpty() }
    }

    /** The sealed subtypes of [fqn] as type-name completion candidates — name/kind/type/import shape identical
     *  to [typeNameCandidates] (source classes carry their declaration node + real kind, library ones a plain
     *  CLASS), prefix-filtered. Null when [fqn] is not a known sealed type (mirrors [sealedSubclassesOf]). Drives
     *  `when (subject) { is <caret> }` on a sealed subject. */
    fun sealedSubtypeCandidates(fqn: String, prefix: String): List<KotlinSymbol>? {
        val subs = sealedSubclassesOf(fqn) ?: return null
        val m = model()
        val matcher = PrefixMatcher(prefix)
        return subs.mapNotNull { sub ->
            val simple = sub.substringAfterLast('.')
            if (prefix.isNotEmpty() && !matcher.matches(simple)) return@mapNotNull null
            val rc = m.classByFqn[sub]
            if (rc != null) KotlinSymbol(
                rc.simpleName,
                rawClassKind(rc),
                typeByFqn(rc.fqn),
                origin = SOURCE,
                declarationNode = rc.node
            )
            else KotlinSymbol(simple, SymbolKind.CLASS, typeByFqn(sub), origin = BINARY)
        }
    }

    /**
     * The DIRECT inheritors (subtypes) of ANY type [superFqn] — the reverse direction of [supertypesOf] and the
     * generalization of [sealedSubclassesOf] to non-sealed types. Reads the [SubtypeIndex] family
     * (its binary / Java-source / Kotlin-source producers, all already built + registered), merged and
     * de-duplicated by subtype FQN. The index is keyed by the supertype's SHORT name (a resolution-free source
     * parse can't reliably qualify `: Base`), so this filters the bucket by the recorded
     * [SubtypeValue.supertype]: an exact FQN match (binary / resolved source), the JVM⇄Kotlin
     * mapped alias (`kotlin.Throwable`⇄`java.lang.Throwable`), or a bare short-name match when the source
     * producer left it unresolved (an unqualified `: Base` still matches — a possible homonym the caller can
     * confirm through resolution). Empty when no index is wired. Reflects the LAST-BUILT index (a just-typed
     * subclass appears after the source side reindexes), so it suits navigation, not exhaustiveness (which
     * stays on the always-complete [sealedSubclassesOf] model walk).
     */
    fun directInheritors(superFqn: String): List<SubtypeValue> {
        val short = superFqn.substringAfterLast('.')
        // Match either FQN form: bytecode records `java.lang.Throwable`, source may resolve to `kotlin.Throwable`.
        val targets =
            setOfNotNull(superFqn, Builtins.javaTypeFor(superFqn), Builtins.kotlinTypeFor(superFqn))
        val seen = HashSet<String>()
        val out = ArrayList<SubtypeValue>()
        fun admit(v: SubtypeValue) {
            val sup = v.supertype.substringBefore('<').trim()
            val matches = sup in targets || ('.' !in sup && sup == short)
            if (matches && seen.add(v.fqn)) out += v
        }
        // The module's own SOURCE first, and deliberately first: it is the LIVE truth for project types. A class
        // that gained a supertype one keystroke ago is in the model and is in no segment yet, so where both
        // answer, the fresher one is the one that lands. It is also the only answer on a host that indexes the
        // CLASSPATH and nothing else -- iOS -- where every project type's gutter marker was blank and
        // go-to-implementation found nothing, for want of a workspace indexer that will not port.
        for (v in sourceSubtypes()[short].orEmpty()) admit(v)
        val idx = index ?: return out
        for (id in SubtypeIndex.ALL) {
            for (v in idx.exact<SubtypeValue>(id, SubtypeIndex.key(superFqn))) admit(v)
        }
        return out
    }

    // Memoized against the MODEL INSTANCE rather than cleared by hand. The other memos here depend on the file
    // scope, the synthetics and the classpath index as well, so they are dropped explicitly wherever any of
    // those move; this one has exactly one input, and a model rebuild makes the previous map unreachable by
    // construction. [subtypeMemo] is published BEFORE [subtypeModel], so a reader that sees the new model
    // identity cannot then read the old map.
    @Volatile
    private var subtypeModel: ModuleSourceModel? = null

    @Volatile
    private var subtypeMemo: Map<String, List<SubtypeValue>> = emptyMap()

    /**
     * The subtype relation of the module's OWN SOURCE, keyed the way the index keys it: by the supertype's
     * SHORT name ([SubtypeIndex.key]), with the value carrying the best-effort RESOLVED supertype so a
     * consumer can tell `demo.Base` from `other.Base`.
     *
     * This is not a second copy of what the index holds; it is the half the index cannot be relied on for.
     * A binary subtype relation (one library class extending another) only ever comes from the classpath
     * index, and a SOURCE one only ever comes from a workspace pass that may not have run, may be stale by a
     * keystroke, or may not exist at all. The model already carries both halves of the source answer -- every
     * class and the supertype texts it declares -- so deriving it costs one pass over the model per rebuild.
     *
     * Local and anonymous types are skipped: their FQN is a synthetic key, so nothing can navigate to one.
     */
    private fun sourceSubtypes(): Map<String, List<SubtypeValue>> {
        val m = model()
        if (subtypeModel === m) return subtypeMemo
        val out = HashMap<String, MutableList<SubtypeValue>>()
        for (rc in m.classByFqn.values) {
            if (rc.isLocal) continue
            val kind = when {
                rc.isObject -> "object"
                rc.isInterface -> "interface"
                rc.isEnum -> "enum"
                rc.isAnnotation -> "annotation"
                else -> "class"
            }
            for (text in rc.superTypeTexts) {
                // `Base<T>()` and `Base<T>` both name `Base`; the constructor call and the type arguments are
                // not part of the key, exactly as the index producer strips them.
                val bare = text.substringBefore('<').substringBefore('(').trim()
                if (bare.isEmpty()) continue
                out.getOrPut(SubtypeIndex.key(bare)) { ArrayList() } +=
                    SubtypeValue(rc.fqn, kind, superHeadFqn(text, rc.ctx) ?: bare)
            }
        }
        subtypeMemo = out
        subtypeModel = m
        return out
    }

    /**
     * The TRANSITIVE inheritor closure of [superFqn] (direct + indirect subtypes), breadth-first from
     * [superFqn] with a visited guard (cycle-safe) and a [limit] cap (a pathological hierarchy can't spin).
     * De-duplicated by FQN; deterministic BFS order. Built on [directInheritors], so the same freshness caveat
     * applies.
     */
    fun allInheritors(superFqn: String, limit: Int = 500): List<SubtypeValue> {
        val seen = hashSetOf(superFqn)
        val out = ArrayList<SubtypeValue>()
        val queue = ArrayDeque<String>().apply { add(superFqn) }
        while (queue.isNotEmpty() && out.size < limit) {
            for (v in directInheritors(queue.removeFirst())) {
                if (seen.add(v.fqn)) {
                    out += v; queue.add(v.fqn)
                }
            }
        }
        return out
    }

    /** The resolved classifier FQN of a supertype-list entry's text (`State`, `State<T>`, `State()`,
     *  `pkg.State`); falls back to the raw head when it can't be resolved (so an already-qualified text still
     *  compares equal to a candidate FQN, and an unresolvable simple name just won't match → safe miss). */
    /**
     * The classifier a SOURCE supertype's declaration text names, for the supertype walk. A function type
     * (`class F : (Int) -> Unit`, `String.() -> Unit`) is `kotlin.FunctionN`, but [resolveTypeName] reads a plain
     * name and handed that text back unchanged, and a bare `Function1` came back as just `Function1`: the
     * synthetic `kotlin.FunctionN` is never an indexed type, so the import-and-default-package lookup misses it.
     * Either way the chain named no function type, so an `F()` passed where `(Int) -> Unit` is expected read as
     * "inferred type is F but (Int) -> Unit was expected".
     */
    /**
     * The class whose scope a source class [fqn]'s HEADER (its supertype list) is resolved in: the class around
     * it, or none for a top-level one. K2 resolves supertypes outside the class, so its own nested classifiers
     * are not visible there (`class MyClass : Base by prop { interface Base }` extends the outer `Base`).
     */
    private fun headerScopeOwner(fqn: String): String? {
        val m = model()
        // A local or anonymous type keeps its own key: its scope chain runs through the synthetic local keys,
        // which only it can reach.
        if (m.classByFqn[fqn]?.isLocal == true) return fqn
        return fqn.substringBeforeLast('.', "").takeIf { it.isNotEmpty() && m.classByFqn.containsKey(it) }
    }

    private fun sourceSupertypeFqn(text: String, ctx: FileContext?, ownerFqn: String?): String? {
        if ("->" in text) return typeFromText(text, ctx, ownerFqn)?.qualifiedName
        // An inner class of a generic outer (`Super<T1>.Inner()`): the classifier is the dotted path without the
        // outer's arguments, which the type-text reader assembles.
        val call = text.trim().let { t -> if (t.endsWith(")")) t.substringBefore('(') else t }
        if ('<' in call && '.' in call.substringAfterLast('>')) typeFromText(call, ctx, ownerFqn)?.qualifiedName?.let { return it }
        // A supertype written through a PROJECT typealias (`typealias TA = Foo<String>; class B : TA()`) is the
        // aliased class, and that class's members and nested types are what `B` inherits. Generic aliases
        // count too, since only the head classifier matters for the chain.
        val head = text.substringBefore('<').removeSuffix("?").trim()
        // `Super<T1>.Inner` (an inner class's supertype) is `Super.Inner`: the arguments sit on every segment.
        val written = if ('.' in text && '<' in text) withoutTypeArguments(text) else text
        val direct = if (ownerFqn == null || model().classByFqn[ownerFqn]?.isLocal == true) resolveTypeName(written, ctx, ownerFqn)
        else headerTypeName(written, ctx, ownerFqn)
        if (direct == null || direct !in model().classByFqn && !isKnownType(direct)) {
            // A NESTED typealias of the class around (`class SubNested : NestedTA()` beside `typealias NestedTA = Nested`).
            nestedTypeAlias(head.substringBefore('(').trim(), ownerFqn)?.takeIf { it.targetText.isNotBlank() }?.let { alias ->
                val target = alias.targetText.substringBefore('<').removeSuffix("?").trim()
                resolveTypeName(target, alias.ctx, alias.fqn.substringBeforeLast('.', "").ifEmpty { null })
                    ?.takeIf { it in model().classByFqn || isKnownType(it) }?.let { return it }
            }
            projectAliasClassifier(head, ctx)?.let { return it }
            // A local class extending another local class of the same function (`class DerivedLocal : BaseLocal()`).
            val localAt = ownerFqn?.lastIndexOf(".\$L") ?: -1
            if (localAt >= 0) {
                model().localClassesByOwnerAndName[ownerFqn!!.substring(0, localAt) + "#" + head.substringBefore('(').trim()]
                    ?.let { return it }
            }
        }
        val resolved = direct ?: return null
        if ('.' !in resolved && !isKnownType(resolved) && TypeRendering.isFunctionType("kotlin.$resolved")) {
            return "kotlin.$resolved"
        }
        return resolved
    }

    /**
     * [name] as written in the header of the class [ownerFqn] (its supertype list): resolved from the class's OUTER
     * scope, since a class's own nested classifiers, its companion's included, are not in scope there
     * (`class MyClass : Base { interface Base }` names the outer `Base`; `companion object : B() { class B }` the
     * outer `B`). A scope that still answers with something nested in [ownerFqn] is left for the next one out.
     */
    fun headerTypeName(name: String, ctx: FileContext?, ownerFqn: String): String? {
        val classes = model().classByFqn
        fun outer(fqn: String?): String? = fqn?.substringBeforeLast('.', "")?.ifEmpty { null }?.takeIf { it in classes }
        var scope = outer(ownerFqn)
        while (true) {
            val r = resolveTypeName(name, ctx, scope)
            if (r == null || !r.startsWith("$ownerFqn.") || scope == null) return r
            scope = outer(scope)
        }
    }

    /** The classifier a project typealias named [name] finally denotes, following alias-of-alias chains, or
     *  null when [name] is not a visible project alias or its target is unknown. */
    private fun projectAliasClassifier(name: String, ctx: FileContext?, depth: Int = 0): String? {
        if (depth > 8) return null
        val alias = visibleTypeAlias(name, ctx)?.takeIf { it.targetText.isNotBlank() } ?: return null
        val target = alias.targetText.substringBefore('<').removeSuffix("?").trim()
        resolveTypeName(target, alias.ctx)?.takeIf { it in model().classByFqn || isKnownType(it) }?.let { return it }
        return projectAliasClassifier(target, alias.ctx, depth + 1)
    }

    private fun superHeadFqn(superText: String, ctx: FileContext?, enclosingClassFqn: String? = null): String? {
        val head = superText.substringBefore('<').substringBefore('(').trim()
        return resolveTypeName(head, ctx, enclosingClassFqn) ?: head
    }

    /** Whether [fqn] is a Kotlin BINARY (`@Metadata`) class. Its constructors may have default arguments that
     *  the metadata decode doesn't surface, so an argument-count check against them would be unsound. */
    fun hasKotlinMetadata(fqn: String): Boolean = typeShape(fqn)?.isKotlin == true

    /** A source class's declaration node, for go-to-definition on a type. */
    fun classDeclaration(fqn: String): DomNode? = model().classByFqn[fqn]?.node

    fun isSourceClass(fqn: String): Boolean = fqn in model().classByFqn
    fun sourceClass(fqn: String): RawClass? = model().classByFqn[fqn]

    /** The companion object's FQN when [fqn] is a PROJECT-SOURCE class that declares one; null otherwise (no
     *  companion, or a classpath type, whose companion the binary paths already cover). One model-map lookup,
     *  so the per-keystroke member-extension scope walk can ask it per enclosing class. */
    fun sourceCompanionFqn(fqn: String): String? =
        model().classByFqn[fqn]?.companionObjectName?.let { "$fqn.$it" }

    /**
     * A user-facing display name for a synthetic local/anonymous type key (`$L<ordinal>`): a local
     * `class`/`object`'s real name, or `<anonymous>` (with its single declared supertype — `<anonymous :
     * Doc>` — when it has one) for an anonymous `object`. Null when [typeFqn] isn't a known synthetic local
     * type, so the renderer falls back to its own handling. Keeps the internal ordinal key out of type-mismatch
     * messages / inlay hints while still naming a `class Local` as `Local`.
     */
    override fun localTypeDisplayName(typeFqn: String): String? {
        val rc = model().classByFqn[typeFqn]?.takeIf { it.isLocal } ?: return null
        // A local NAMED class/object carries its real simple name; an anonymous object's is the `$L` key.
        if (rc.simpleName.isNotEmpty() && !TypeRendering.isSyntheticLocalName(rc.simpleName)) return rc.simpleName
        val superName = rc.superTypeTexts.firstOrNull()
            ?.substringBefore('<')?.substringAfterLast('.')?.trim()?.removeSuffix("()")?.trim()
        return if (superName.isNullOrEmpty()) "<anonymous>" else "<anonymous : $superName>"
    }

    /**
     * Whether [fqn] is a LOCAL/anonymous source type at least one of whose declared supertypes does not
     * resolve (`object : ViewOutlineProvider() { }` before the import is added). Its supertype closure is then
     * incomplete, so nothing can be concluded about what it is assignable to: the missing reference is the
     * real finding, and a caller asking about assignability must back off rather than report a second error
     * on top of it. False for a type that isn't a known local one, and for one whose supertypes all resolve.
     */
    fun hasUnresolvedSupertype(fqn: String): Boolean {
        val rc = model().classByFqn[fqn]?.takeIf { it.isLocal } ?: return false
        return rc.superTypeTexts.any { text ->
            // A supertype text carries its constructor call and type arguments (`Adapter()`, `Comparator<Int>`).
            val name = text.substringBefore('<').substringBefore('(').trim()
            if (name.isEmpty()) false else resolveTypeName(name, rc.ctx, headerScopeOwner(rc.fqn))?.let { !isKnownType(it) } ?: true
        }
    }

    /**
     * Whether [fqn] is a type that CANNOT be created with a constructor call (`Foo()`) — an `interface` or an
     * `abstract`/`sealed` class. Returns `null` when it can't be decided (the type doesn't resolve in any
     * source/classpath/built-in source, or the classpath index is in dumb mode), so the caller MUST back off
     * rather than flag — the abstract-instantiation check never fires on an unknown type. Project source first
     * (a freshly-edited class resolves before the index catches up), then classpath binaries + built-ins.
     */
    fun isNonInstantiableType(fqn: String): Boolean? {
        sourceClass(fqn)?.let { return it.isInterface || it.isAbstract }
        (typeShape(fqn) ?: builtinShape(fqn))?.let { return it.isInterface || it.isAbstract }
        return null
    }

    /** Whether [fqn] is an INTERFACE (as opposed to a class) — an interface is bare in a supertype list, a class
     *  (even abstract) has a constructor that must be initialized. Null when [fqn] is unknown (→ back off). */
    fun isInterfaceType(fqn: String): Boolean? {
        sourceClass(fqn)?.let { return it.isInterface }
        (typeShape(fqn) ?: builtinShape(fqn))?.let { return it.isInterface }
        return null
    }

    /**
     * Whether [fqn] is a plain FINAL class that CANNOT be extended (`class Cow : Animal()` where `Animal` is a
     * final class — Kotlin's FINAL_SUPERTYPE). True only for a real class (not interface/enum/annotation/object)
     * with no `open`/`abstract`/`sealed` modality; a non-final Java class is `open` from Kotlin's view (false).
     * Returns `null` when it can't be decided (the type doesn't resolve in any source/classpath/built-in source,
     * or the classpath index is in dumb mode), so the caller MUST back off rather than flag. Project source first
     * (a freshly-edited class resolves before the index catches up), then classpath binaries + built-ins (which
     * carry no modality, so an unrecorded built-in stays `false` → the check simply doesn't fire on it).
     */
    fun isFinalType(fqn: String): Boolean? {
        sourceClass(fqn)?.let { return it.isFinalClass }
        (typeShape(fqn) ?: builtinShape(fqn))?.let { return it.isFinalClass }
        return null
    }

    /** Whether [fqn] declares a companion object — where an `operator fun invoke` could make `Type()` a valid
     *  CALL rather than a (forbidden) constructor invocation. The abstract-instantiation check backs off when
     *  this is true, so it never false-positives on the companion-invoke factory pattern. */
    fun typeHasCompanionObject(fqn: String): Boolean =
        sourceClass(fqn)?.companionObjectName != null ||
            // The built-in's own shape as well as the classpath one: `kotlin.Int` routes to `java.lang.Integer`,
            // which has no companion, while `Int.Companion` (MIN_VALUE, MAX_VALUE) is real and `val i = Int` is it.
            builtinShape(fqn)?.companionObjectName != null || typeShape(fqn)?.companionObjectName != null

    /** Whether [fqn] is a plain JAVA type (classpath binary, not a Kotlin `@Metadata` class, not a project
     *  Kotlin source class, not a mapped built-in). Java types expose synthetic bean properties + drive the
     *  use-property-access inspection; a Kotlin `fun getX()` is a real function, so its type is excluded. */
    fun isJavaType(fqn: String): Boolean {
        if (fqn.startsWith("kotlin.") || Builtins.kotlinTypeFor(fqn) != null) return false
        if (isSourceClass(fqn) || hasKotlinMetadata(fqn)) return false
        return isKnownType(fqn)
    }

    /** Whether [fqn] names a real class/object (source, a default stdlib type, or on the classpath). Used to
     *  tell a TYPE receiver (`String.`, `Locale.`) from a value receiver (`listOf("").`). */
    fun isKnownType(fqn: String): Boolean {
        if (synthetic().byFqn.containsKey(fqn)) return true
        if (isSourceClass(fqn)) return true
        if (fqn in Builtins.DEFAULT_SIMPLE_TYPES.values) return true
        if (builtinShape(fqn) != null) return true
        // Classpath BINARY existence (type-shape index / live read) — session-stable, so memoized per fqn.
        if (classpathTypeExists(fqn)) return true
        // A project Java SOURCE class (no `.class` on disk while editing) — known via the index, SOURCE origin.
        // A miss is remembered only until the source memos next drop, so a class added mid-edit still resolves
        // without waiting for an index rebuild.
        if (!isQualifiedName(fqn)) return false
        val idx = index ?: return false
        if (sourceTypeMissMemo[fqn] == true) return false
        val found = idx.exactAll<ClassNameValue>(CLASS_NAMES, fqn.substringAfterLast('.'))
            .any { it.fqn == fqn && it.origin == IndexOrigin.SOURCE }
        if (!found) sourceTypeMissMemo[fqn] = true
        return found
    }

    /** Whether [s] can name a class at all: callers also pass expression text (`xs.map { it }`), which cannot. */
    private fun isQualifiedName(s: String): Boolean {
        if (s.isEmpty()) return false
        for (c in s) if (!(c.isLetterOrDigit() || c == '.' || c == '_' || c == '$')) return false
        return true
    }

    /** Classpath-binary existence of [fqn] (the [typeShape] presence test), memoized for a wired+ready index. */
    private fun classpathTypeExists(fqn: String): Boolean {
        val idx = index ?: return typeShape(fqn) != null
        if (!classpathCacheUsable(idx)) return typeShape(fqn) != null
        return classpathTypeExistsMemo.getOrPut(fqn) { typeShape(fqn) != null }
    }

    /** Whether [simpleName] is a `typealias` declared anywhere in the project source — the unresolved-TYPE
     *  diagnostic backs off on these (the source model resolves classes, not aliases, so an alias use would
     *  otherwise be a false positive). Same-file aliases are also checked against the live buffer at the call site. */
    /**
     * The FQN a non-generic project `typealias` names, or null.
     *
     * [typeFromText] expands an alias when it parses a TYPE, so `val f: DiskFile` always resolved. A
     * CONSTRUCTOR call resolves its callee through [resolveTypeName], which names classifiers only, so
     * `DiskFile(path)` where `typealias DiskFile = DiskVirtualFile` read as an unresolved reference from every
     * file in the package except the one declaring the alias.
     *
     * Deliberately NOT folded into [resolveTypeName]: that would make every reference to an alias resolve to
     * its target, and Go to Declaration on `Table` would land in the stdlib's `Map` rather than on the
     * `typealias` line -- worse than the nothing it does today (see
     * KotlinNavigationTest.theseResolveButHaveNoNavigableDeclarationYet, which is waiting for the alias to get
     * a location of its own).
     */
    /** The classifier the project typealias with FQN [fqn] denotes (`testPack.MyTypeAlias` = `AnnotationTarget`),
     *  or null when [fqn] is no non-generic project alias. An import through an alias reaches the target's members. */
    fun typeAliasClassifierByFqn(fqn: String): String? {
        val alias = model().typeAliasByFqn[fqn]?.takeIf { it.typeParamCount == 0 && it.targetText.isNotBlank() } ?: return null
        val target = alias.targetText.substringBefore('<').removeSuffix("?").trim()
        return resolveTypeName(target, alias.ctx)?.takeIf { isKnownType(it) }
    }

    fun typeAliasTargetFqn(simpleName: String, ctx: FileContext? = null): String? {
        if (aliasExpandDepth.get().value >= ALIAS_EXPAND_LIMIT) return null
        val alias = visibleTypeAlias(simpleName, ctx)
            ?.takeIf { it.typeParamCount == 0 && it.targetText.isNotBlank() } ?: return null
        aliasExpandDepth.get().value++
        return try {
            val target = alias.targetText.substringBefore('<').removeSuffix("?").trim()
            resolveTypeName(target, alias.ctx)?.takeIf { isKnownType(it) }
        } finally {
            aliasExpandDepth.get().value--
        }
    }

    /** [typeAliasTargetFqn] through a chain of aliases (`typealias AAA = AA`, `typealias AA = A`): the class the
     *  last one names, or null when [simpleName] is no alias visible in [ctx] or the chain ends in a generic or
     *  unknown type. */
    fun typeAliasChainTargetFqn(simpleName: String, ctx: FileContext?): String? {
        var name = simpleName
        var context = ctx
        repeat(ALIAS_EXPAND_LIMIT) {
            val alias = visibleTypeAlias(name, context)
                ?.takeIf { it.typeParamCount == 0 && it.targetText.isNotBlank() } ?: return null
            val target = alias.targetText.substringBefore('<').removeSuffix("?").trim()
            resolveTypeName(target, alias.ctx)?.takeIf { isKnownType(it) }?.let { return it }
            if ('.' in target) return null
            name = target
            context = alias.ctx
        }
        return null
    }

    fun isProjectTypeAlias(simpleName: String): Boolean = simpleName in model().typeAliasNames

    /**
     * The project's top-level typealiases whose name [prefix] fits, as type-name candidates (`typealias MyAlias =
     * MyClass` completes `MyAlias`): typed by the alias itself, so accepting one imports the alias, and of the
     * kind of the class it finally denotes (an alias of an annotation class completes after `@`). A source-model
     * walk, like [typeNameCandidates]' source half.
     */
    fun typeAliasCandidates(prefix: String): List<KotlinSymbol> {
        val m = PrefixMatcher(prefix)
        return model().typeAliasByFqn.values.filter { !it.isNested && (prefix.isEmpty() || m.matches(it.simpleName)) }.map { a ->
            val target = projectAliasClassifier(a.simpleName, a.ctx)?.let { model().classByFqn[it] }
            KotlinSymbol(a.simpleName, target?.let(::rawClassKind) ?: SymbolKind.CLASS, typeByFqn(a.fqn), origin = SOURCE)
        }
    }

    /** Whether [fqn] names a project typealias, a nested one (`Outer.TA`) included. */
    fun isProjectTypeAliasFqn(fqn: String): Boolean = fqn in model().typeAliasByFqn

    /** A typealias nested in [enclosingClassFqn] or one of its outer classes, reached by its simple [name] from
     *  inside them, innermost first. */
    /** Whether [name] is a typealias nested in [enclosingClassFqn] or an outer class of it. */
    fun isNestedTypeAliasInScope(name: String, enclosingClassFqn: String?): Boolean = nestedTypeAlias(name, enclosingClassFqn) != null

    private fun nestedTypeAlias(name: String, enclosingClassFqn: String?): TypeAliasDecl? {
        val byFqn = model().typeAliasByFqn
        if (byFqn.isEmpty()) return null
        val classes = model().classByFqn
        var owner = enclosingClassFqn
        while (!owner.isNullOrEmpty()) {
            byFqn["$owner.$name"]?.let { return it }
            // Inherited from a superCLASS, as nested classes are (`typealias/inheritedNestedTypeAlias.kt`).
            for (sup in kotlinSupertypesMemo(owner)) {
                if (classes[sup]?.isInterface == true) continue
                byFqn["$sup.$name"]?.let { return it }
            }
            owner = owner.substringBeforeLast('.', "").ifEmpty { null }
        }
        return null
    }

    /**
     * The project typealias that [simpleName] denotes in the file [ctx], by Kotlin's scope order: an explicit
     * import binding the name decides outright (the alias it names, or nothing when it names a class, so
     * `import …drawscope.Stroke` hides a `typealias Stroke` elsewhere); then an alias in the file's own package;
     * then one in a star-imported package. Matching by simple name alone let one file's
     * `typealias Stroke = List<Offset>` turn `Stroke(width = 4f)` in every other package into a `List`.
     * Without a file context (a library's type text), the name's only alias, if it has exactly one.
     */
    private fun visibleTypeAlias(simpleName: String, ctx: FileContext?): TypeAliasDecl? {
        val m = model()
        val candidates = m.typeAliasesBySimpleName[simpleName]
        if (ctx == null) return candidates?.singleOrNull()
        ctx.explicitImportsBySimpleName[simpleName]?.let { return m.typeAliasByFqn[it.fqn] }
        if (candidates == null) return null
        // The file's own declaration first: two files of one package may each declare a `private typealias TA`,
        // and each file sees only its own.
        // The model records a file by its full path and a resolver by its name, so a file is matched by name
        // within the package (which is what makes two same-named files one file here).
        candidates.firstOrNull {
            !it.isNested && it.ctx.packageName == ctx.packageName &&
                it.ctx.path.substringAfterLast('/') == ctx.path.substringAfterLast('/')
        }?.let { return it }
        candidates.firstOrNull { it.fqn.substringBeforeLast('.', "") == ctx.packageName }?.let { return it }
        val stars = ctx.starImportPackages
        if (stars.isEmpty()) return null
        return candidates.firstOrNull { a -> a.fqn.substringBeforeLast('.', "") in stars }
    }

    /**
     * Whether [fqnRaw]'s supertype closure is completely known — so "X is NOT a subtype of Y" can be
     * concluded, rather than merely not proven.
     *
     * The distinction matters because a partially-indexed classpath yields a SHORT chain, and reading a
     * short chain as a complete one turns every not-yet-indexed supertype into a false diagnostic. Three
     * cases are trustworthy:
     * - `kotlin.Any`, which has no supertypes by definition;
     * - anything in [Builtins]' table, which is compiled in and complete regardless of index state;
     * - a PROJECT SOURCE class whose every declared supertype resolves, recursively. Half-typed code
     *   (`class Foo : Ba`) fails to resolve and so backs off, which is what it should do.
     *
     * A classpath type that is neither builtin nor source answers false: its chain comes from the type-shape
     * index, which is legitimately incomplete while that index builds (see [kotlinSupertypesMemo]).
     */
    fun supertypeClosureKnown(fqnRaw: String): Boolean = closureKnown(fqnRaw, HashSet())

    private fun closureKnown(fqnRaw: String, visited: MutableSet<String>): Boolean {
        val fqn = Builtins.kotlinTypeFor(fqnRaw) ?: fqnRaw
        if (!visited.add(fqn)) return true // a cycle: the chain above is already being proven
        if (fqn == "kotlin.Any") return true
        if (Builtins.builtinSupertypes(fqn).isNotEmpty()) return true
        // A classpath class, once the index is complete: its class file lists every direct supertype, so the
        // chain is known when each of theirs is (`java.lang.Exception` -> `Throwable` -> `Any`).
        val declared = model().classByFqn[fqn] ?: run {
            if (!classpathReady()) return false
            val shape = typeShape(fqn) ?: return false
            return shape.supertypes.all { st -> (st as? KotlinType)?.qualifiedName?.let { closureKnown(it, visited) } == true }
        }
        for (text in declared.superTypeTexts) {
            val resolved = resolveTypeName(text, declared.ctx, headerScopeOwner(declared.fqn))
            if (resolved == null) return false
            if (!closureKnown(resolved, visited)) return false
        }
        return true
    }

    // --- raw -> neutral symbol ---

    private fun toSymbol(
        rc: RawCallable,
        ownerFqn: String?,
        ownerTypeParams: List<String> = emptyList(),
        /** Sets [KotlinSymbol.declaringClassFqn], normally null for a source member (nothing has compiled it
         *  into a class yet), but the CONTAINER is load-bearing for a singleton's member extension: it is what
         *  the `import util.StringUtils.twice` line is spelled from. See [importableSingletonExtensions]. */
        declaringFqn: String? = null,
    ): KotlinSymbol {
        // Mark BOTH the callable's own type parameters AND the enclosing class's (`class Box<T> { val value: T }`):
        // a member type that references the class's `T` must be a type parameter so a `Box<String>` receiver can
        // bind it (see [ownAndInherited]'s source-class substitution). The callable's own params win on a clash.
        val tps = (rc.typeParameterNames + ownerTypeParams).toHashSet()
        // Resolve the member's types with [ownerFqn] as the enclosing class, so a member typed as a NESTED class of
        // the owner (`var pending: Plan?` inside `class Game { private class Plan }`) resolves by simple name.
        val type = markTypeParameters(
            typeFromText(rc.returnText, rc.ctx, ownerFqn)
                ?: inferInitializerType(rc.initializerText)
                ?: inferReturnFromBody(rc, ownerFqn),
            tps,
        )
        // A member extension on the declaring class's own type parameter (`fun interface CustomStyle<S : Scope> {
        // fun S.applyStyle() }`) is keyed under that parameter's bound and remembers its name, the way @Metadata
        // decodes it, so a subtype's binding (`Style : CustomStyle<StyleScope>`) reaches the receiver.
        val classReceiverParam = rc.receiverText?.substringBefore('<')?.removeSuffix("?")?.trim()
            ?.takeIf { it in ownerTypeParams && it !in rc.typeParameterNames }
        val receiverFqn = if (classReceiverParam != null) classTypeParamBoundFqn(ownerFqn, classReceiverParam)
            else sourceReceiverFqn(rc, ownerFqn)
        val receiverTypeParam = classReceiverParam ?: sourceReceiverTypeParam(rc)
        // The receiver's own type arguments (`List<T>` in `fun <T> List<T>.second(): T`), so the actual
        // receiver's arguments bind them ([bindExtensionReceiver]); without them `l.second()` typed as a bare `T`.
        val receiverTypeArgs = if (receiverTypeParam == null && rc.receiverText?.contains('<') == true)
            markTypeParameters(typeFromText(rc.receiverText, rc.ctx, ownerFqn), tps)?.typeArguments.orEmpty()
        else emptyList()
        val sig = if (rc.isFunction) {
            "(" + rc.paramTexts.joinToString(", ") { (n, t) -> "$n: ${t ?: "?"}" } + ")" +
                    (rc.returnText?.let { ": $it" } ?: "")
        } else {
            rc.returnText?.let { ": $it" } ?: ""
        }
        return KotlinSymbol(
            name = rc.name,
            kind = if (rc.isFunction) SymbolKind.METHOD else SymbolKind.FIELD,
            type = type,
            owner = ownerFqn?.let {
                KotlinSymbol(
                    it.substringAfterLast('.'),
                    SymbolKind.CLASS,
                    origin = SOURCE
                )
            },
            origin = SOURCE,
            receiverTypeFqn = receiverFqn,
            receiverTypeArgs = receiverTypeArgs,
            receiverTypeParam = receiverTypeParam,
            signature = sig,
            typeParameters = rc.typeParameterNames,
            // Each type parameter's upper bound (unbounded → `Any`, matching the Java-bytecode convention), for the
            // explicit-type-argument bound check and unbound-parameter erasure. Only when bounds were captured.
            typeParameterBounds = if (rc.typeParameterBounds.any { it.isNotBlank() })
                rc.typeParameterBounds.map { b ->
                    // A bound naming a sibling parameter (`A : InterfaceA<C>`) keeps it a type parameter.
                    (if (b.isBlank()) null else markTypeParameters(typeFromText(
                        b,
                        rc.ctx
                    ), tps)) ?: typeByFqn("kotlin.Any") ?: KotlinType("kotlin.Any")
                }
            else emptyList(),
            paramTypes = if (rc.isFunction) rc.paramTexts.map { (_, t) ->
                markTypeParameters(
                    typeFromText(t, rc.ctx, ownerFqn),
                    tps
                )
            } else emptyList(),
            paramNames = if (rc.isFunction) rc.paramTexts.map { (n, _) -> n } else emptyList(),
            modifiers = when (rc.visibility) {
                "private" -> setOf(Modifier.PRIVATE)
                "protected" -> setOf(Modifier.PROTECTED)
                else -> emptySet()
            } + if (rc.isAbstract) setOf(Modifier.ABSTRACT) else emptySet(),
            isInternal = rc.visibility == "internal",
            isComposable = rc.isComposable,
            isInline = rc.isInline,
            isInfix = rc.isInfix,
            isSuspend = rc.isSuspend,
            isDeprecated = rc.isDeprecated,
            annotationFqns = rc.annotationFqns,
            varargParamIndex = if (rc.isFunction) rc.varargParamIndex else -1,
            paramHasDefault = if (rc.isFunction) rc.paramHasDefault else emptyList(),
            // Top-level callables (no owner) carry their package for import-visibility; members don't.
            packageName = if (ownerFqn == null) rc.ctx.packageName.ifEmpty { null } else null,
            declaringClassFqn = declaringFqn,
            declarationNode = rc.node,
        )
    }

    /**
     * The return type of expression-body declaration with no explicit type (`fun String.trimmed() =
     * this.trim().toString()`, `val x = something()`) that [inferInitializerType]'s text heuristic couldn't
     * type — resolved by running the real [KotlinResolver] over the body PSI. This is what lets a chain off
     * such a function (`s.trimmed().uppercase()`) resolve and the function show a return type in the editor,
     * instead of degrading to no-type. Only EXPRESSION bodies are inferred (a block body's return type needs
     * return-statement analysis Kotlin requires to be declared anyway); non-source nodes are skipped. The
     * result is memoized; a re-entrant request (a body whose own type is needed to type it — self/mutual
     * recursion, which Kotlin rejects) returns null to break the cycle without caching a misleading value.
     */
    private fun inferReturnFromBody(rc: RawCallable, ownerFqn: String? = null): KotlinType? {
        val dom = rc.node as? KotlinDomNode ?: return null
        // What to type: an expression body / property initializer (inferred directly), or a `by` delegate
        // (resolved through its `value` member — the State/Lazy convention, matching [KotlinResolver.localVar]
        // and [sameFileProperty]; the initializer is null on a delegated property, the value lives in `by`).
        val body: KtExpression
        val delegate: KtExpression?
        when (val psi = dom.psi) {
            is KtNamedFunction -> {
                if (psi.hasBlockBody()) return null
                body = psi.bodyExpression ?: return null; delegate = null
            }

            is KtProperty -> {
                val init = psi.initializer
                val getterBody = psi.getter?.takeIf { !it.hasBlockBody() }?.bodyExpression
                if (init != null) {
                    body = init; delegate = null
                } else if (psi.delegateExpression == null && getterBody != null) {
                    // `val A.impl get() = ABuilder<…>()`: no initializer, the getter's expression body is the value.
                    body = getterBody; delegate = null
                } else {
                    delegate = psi.delegateExpression ?: return null; body = delegate
                }
            }

            else -> return null
        }
        inferredBodyTypeMemo[rc]?.let { return it.value }
        val guard = inferringBody.get()
        // The guard set's SIZE is the current nesting depth, so the cycle break and the depth cap read off the
        // same structure.
        //
        // The cycle break alone is not enough, and the shape that proved it is ordinary: an `object` holding a
        // hundred `val x = build(…)` properties. Typing ONE of them resolves `build`, which walks the file
        // scope, which enumerates the object's members, which types the next property, which resolves `build`
        // again. Every step is a DIFFERENT callable, so nothing is re-entrant and the guard never fires; the
        // descent is as deep as the file has properties, and each level costs a dozen frames plus a PSI walk.
        // `CaIcons.kt` in this repository overflowed the stack on it -- the analysis runs on every keystroke,
        // so that is a dead editor pane, and on ART a swallowed overflow can take the process with it.
        //
        // Past the cap the answer is "unknown", which is what the re-entrant case already returns and what
        // every check is built to back off from. See [MAX_BODY_INFERENCE_DEPTH] for where the number is from.
        if (!guard.add(rc)) return null // re-entrant (self/mutual recursion) → break the cycle, don't cache
        if (guard.size > MAX_BODY_INFERENCE_DEPTH) { guard.remove(rc); return null }
        // Mark this member's owner in-flight so enumerating that class's OWN members ([ownAndInheritedCached])
        // doesn't pin a partial list in which this member is re-entrant-null (the generic-delegate case).
        if (ownerFqn != null) pushInferringOwner(ownerFqn)
        val result = try {
            val resolver =
                KotlinResolver(dom.owner.ktFile, dom.owner, this, bodyResolverCachesFor(dom.owner))
            val inferred =
                if (delegate != null) resolver.delegatedValueType(delegate) else resolver.inferType(
                    body
                )
            // An anonymous-object body escaping via a NON-local, NON-private declaration is approximated to its
            // denotable supertype (Kotlin's rule — the anonymous type isn't nameable outside its scope), so
            // `fun giveMe() = object { val player = … }` returns `Any` and `giveMe().player` is unresolved.
            val decl = dom.psi as? KtDeclaration
            if (inferred != null && decl != null) resolver.approximateEscapingLocalType(
                inferred,
                decl
            ) else inferred
        } catch (e: EngineCanceledException) {
            throw e // preemption is control flow, not a body that failed to type
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            // Out of stack or heap says nothing about this body, and the memo write below would cache the
            // resulting null for the rest of the session: one transient overflow (a deep chain of
            // expression-body declarations resolved on a shallow stack) would leave every declaration it
            // unwound through permanently untyped, so a member chain off them stays unresolved until the
            // source model is rebuilt. Propagate instead, leaving the memo untouched.
            if (isResourceExhaustion(t)) throw t
            null
        } finally {
            guard.remove(rc)
            if (ownerFqn != null) popInferringOwner(ownerFqn)
        }
        inferredBodyTypeMemo[rc] = Holder(result)
        return result
    }

    /**
     * Cheap, SOUND typing of an initializer — the fast path before the resolver-based [inferReturnFromBody].
     * Only returns a type it is confident about: a constructor call `Foo(...)` whose name is a KNOWN type, or a
     * pure literal that IS the whole initializer. Anything else (`this.trim()`, `make()`, `"x".length`, `a.b()`)
     * returns null so real resolution runs — earlier this branch returned a bogus type for any `name(...)` text
     * (e.g. `this.trim` parsed as a type), which masked the real return type.
     */
    /**
     * A cheap, RESOLUTION-FREE type for a property/expression-body initializer — used only as a fast-path so a
     * literal `const`/property needs no resolver. It types ONLY the sound literal cases; anything STRUCTURAL (a
     * constructor call, a builder chain, a member/factory call) returns null and is deferred to
     * [inferReturnFromBody], which runs the real [KotlinResolver] over the initializer PSI. A text heuristic
     * cannot tell `Foo()` (Foo) from `Foo().bar()` (bar's return) from `foo()` (not a constructor) and would
     * DROP generics (`MutableStateFlow(Key())` → raw), so guessing structure here only ever shadows correct PSI
     * inference — the top-level-property builder-chain bug (`Retrofit.Builder().…​.build()` → `Retrofit.Builder`).
     */
    private fun inferInitializerType(text: String?): KotlinType? {
        val e = text?.trim() ?: return null
        return when {
            // A pure string literal/template that is the ENTIRE initializer (`= "x"`, `= "v=$v"`) — not `"x".y`
            // (doesn't end in `"`) nor `"a" + "b"` (an inner quote), which would mistype as String.
            e.startsWith("\"") && e.indexOf('"', 1) == e.length - 1 -> typeByFqn("kotlin.String")
            e.toIntOrNull() != null -> typeByFqn("kotlin.Int")
            e.toLongOrNull() != null -> typeByFqn("kotlin.Long")
            e.toDoubleOrNull() != null -> typeByFqn("kotlin.Double")
            e == "true" || e == "false" -> typeByFqn("kotlin.Boolean")
            else -> null
        }
    }

    override fun close() {
        reader.close()
        javaShapeCache.clear()
        fileCache.clear()
    }

    private fun classNameKind(kind: String): SymbolKind = when (kind.uppercase()) {
        "INTERFACE" -> SymbolKind.INTERFACE
        "ENUM" -> SymbolKind.ENUM
        "ANNOTATION" -> SymbolKind.ANNOTATION_TYPE
        "RECORD" -> SymbolKind.RECORD
        else -> SymbolKind.CLASS
    }

    private fun splitTopLevel(args: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        val sb = StringBuilder()
        for ((i, ch) in args.withIndex()) {
            when (ch) {
                // Parentheses nest too: a function-type argument (`Map<(A, B) -> C, D>`) holds commas of its own.
                '<', '(' -> {
                    depth++; sb.append(ch)
                }

                // The `>` of a function type's `->` closes nothing.
                '>', ')' -> {
                    if (!(ch == '>' && args.getOrNull(i - 1) == '-')) depth--; sb.append(ch)
                }

                ',' -> if (depth == 0) {
                    out += sb.toString(); sb.clear()
                } else sb.append(ch)

                else -> sb.append(ch)
            }
        }
        if (sb.isNotBlank()) out += sb.toString()
        return out.map { it.trim() }
    }

    companion object {
        // Public Object methods don't count toward a functional interface's single abstract method.
        private val OBJECT_METHODS = setOf("equals", "hashCode", "toString")

        // Kotlin compiler/runtime implementation packages: public in bytecode but never user-facing API, so
        // their callables (e.g. `kotlin.jvm.internal.PrimitiveSpreadBuilder.getSize`) are hidden from completion.
        private val IMPLEMENTATION_PACKAGES = listOf(
            "kotlin.jvm.internal",
            "kotlin.coroutines.jvm.internal",
            "kotlin.internal",
            "kotlin.reflect.jvm.internal",
        )

        // Per-receiver extension query cap and per-prefix top-level cap (the consumer ranks + takes ~100).
        // Generous so a non-trivial bucket isn't truncated below what ranking needs; a prefix query is bounded
        // by matches anyway. The empty-prefix top-level path is uncapped (see topLevelCallables).
        private const val EXTENSION_QUERY_LIMIT = 2000
        private const val CALLABLE_QUERY_LIMIT = 2000
        // Java + Kotlin source producers merged (see [ClassNameIndex]); binary/SDK types ride the Java id.
        private val CLASS_NAMES = ClassNameIndex.ALL
        // The Java-only class-name id, for the "is this a project Java SOURCE class?" probe (a Kotlin source
        // class is handled by the source model, not this branch).
        private val JAVA_CLASS_NAMES = ClassNameIndex.JAVA
        private val TYPE_SHAPE = IndexId("kotlin.typeShape")

        /** How far a library `typealias` chain is followed to a real shape (see [aliasedShape]). */
        private const val MAX_ALIAS_DEPTH = 3
        private val BUILTINS = IndexId("kotlin.builtins")
        private val PACKAGES = PackagesIndex.ALL

        /** The root packages a classpath commonly has, probed by exact key (see [knownRootPackages]). */
        private val COMMON_ROOT_PACKAGES = listOf(
            "android", "androidx", "com", "dalvik", "io", "java", "javax", "jdk", "junit", "kotlin", "kotlinx",
            "net", "okhttp3", "okio", "org", "retrofit2", "sun",
        )
        private val PACKAGE_TYPES = PackageTypesIndex.ALL
        private val MEMBERS_BY_OWNER = IndexId("java.membersByOwner")
        private val JAVA_STATIC_MEMBERS = IndexId("java.staticMembers")

        /** Past this many classes declaring a member of one name, [javaStaticImportCandidates] offers nothing. */
        private const val MAX_STATIC_OWNERS = 40

        /** How many `java.staticMembers` entries [staticCallablesByName] reads for one prefix. */
        private const val MAX_STATIC_HITS = 200
        private val SOURCE = SymbolOrigin(fromSource = true, file = null)
        private val BINARY = SymbolOrigin(fromSource = false, file = null)

        // Java primitive type text -> its Kotlin classifier, for mapping a Java SOURCE member's parameter/return
        // type (`int`, `void`, …) to a resolvable [KotlinType]. `void` -> Unit (a Java `void` return is Unit).
        private const val JAVA_OBJECT = "java.lang.Object"

        // `java.lang` names a Java file uses unimported, resolved even before the index can confirm them.
        private val JAVA_LANG_COMMON = setOf(
            "Object", "String", "Integer", "Long", "Short", "Byte", "Character", "Boolean", "Float", "Double",
            "Number", "CharSequence", "Comparable", "Iterable", "Runnable", "Throwable", "Exception",
            "RuntimeException", "Error", "Class", "Enum", "Void", "StringBuilder", "Thread", "AutoCloseable",
        )

        private val JAVA_PRIMITIVES = mapOf(
            "int" to "kotlin.Int", "long" to "kotlin.Long", "short" to "kotlin.Short", "byte" to "kotlin.Byte",
            "char" to "kotlin.Char", "boolean" to "kotlin.Boolean", "float" to "kotlin.Float",
            "double" to "kotlin.Double", "void" to "kotlin.Unit",
        )
        // A Java primitive ARRAY (`int[]`) maps to Kotlin's specialised array type, not `Array<Int>`.
        private val JAVA_PRIMITIVE_ARRAYS = mapOf(
            "int" to "kotlin.IntArray", "long" to "kotlin.LongArray", "short" to "kotlin.ShortArray",
            "byte" to "kotlin.ByteArray", "char" to "kotlin.CharArray", "boolean" to "kotlin.BooleanArray",
            "float" to "kotlin.FloatArray", "double" to "kotlin.DoubleArray",
        )
    }
}

/** How long [KotlinSymbolService]'s walk of its source roots is reused before the tree is walked again. */
/** One identity object per thread, for [KotlinSymbolService]'s body-inference caches to tell threads apart. A bare
 *  object, so the thread-local holds nothing that could keep a service alive. */
private val THREAD_TOKEN = ThreadLocalValue { Any() }

private val SOURCE_WALK_TTL = 2.seconds
private val SOURCE_WALK_MAX_AGE = 30.seconds

/**
 * Kotlin's name for a Java accessor's property, from the suffix after `get`/`set` (the compiler's
 * `decapitalizeSmart`): a single leading capital is lowered (`Text` -> `text`), and a leading run of capitals is
 * lowered up to the start of the next word (`ID` -> `id`, `URL` -> `url`, `URLConnection` -> `urlConnection`).
 * Keeping such a run verbatim made `timeZone.id` and `connection.url` unresolved.
 */
internal fun decapitalizeJavaAccessor(suffix: String): String {
    if (suffix.isEmpty() || !suffix[0].isUpperCase()) return suffix
    if (suffix.length == 1 || !suffix[1].isUpperCase()) return suffix.replaceFirstChar { it.lowercaseChar() }
    val firstLower = suffix.indexOfFirst { !it.isUpperCase() }
    if (firstLower < 0) return suffix.lowercase()
    val wordStart = firstLower - 1
    return suffix.substring(0, wordStart).lowercase() + suffix.substring(wordStart)
}
