package dev.ide.deps.impl

import dev.ide.deps.ArtifactKind
import dev.ide.deps.ArtifactlessDependency
import dev.ide.deps.ConflictPolicy
import dev.ide.deps.DependencyResolver
import dev.ide.deps.Repository
import dev.ide.deps.ResolutionResult
import dev.ide.deps.ResolvedArtifact
import dev.ide.deps.VersionConflict
import dev.ide.model.Coordinate
import dev.ide.model.Exclusion
import dev.ide.platform.ProgressReporter
import dev.ide.platform.log.Log
import dev.ide.vfs.VirtualFile
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import dev.ide.platform.ConcurrentMap
import dev.ide.platform.ioDispatcher
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/** A search hit from a repository's index: a coordinate plus its declared packaging (`jar`/`aar`/`pom`). */
data class ArtifactCandidate(val coordinate: Coordinate, val packaging: String)

/**
 * The outcome of an artifact search: what matched, and whether any index could be read.
 *
 * [indexUnavailable] is only true when NOTHING was reachable and there is therefore nothing to show — the
 * caller can then say so instead of reporting an absence it has no evidence for.
 */
data class ArtifactSearch(val hits: List<ArtifactCandidate>, val indexUnavailable: Boolean = false)

/**
 * The Maven resolver behind deps-api. Fetches/parses POMs (merging the parent chain + imported BOMs for
 * properties and dependencyManagement), walks the transitive graph with Maven scope-narrowing and
 * exclusions, resolves version conflicts per [ConflictPolicy], extracts `classes.jar` from `.aar`s, and
 * caches everything on disk (so the same coordinate resolves offline next time). All I/O is through the
 * injected [fetcher]; [fileFor] turns a cached path into a [VirtualFile] for the result (the caller
 * owns the concrete VFS, so the engine stays free of any filesystem impl).
 *
 * Paths are strings throughout — see [ResolverCache].
 */
@OptIn(ExperimentalAtomicApi::class)
class MavenDependencyResolver(
    private val cache: ResolverCache,
    private val fileFor: (String) -> VirtualFile,
    private val fetcher: ArtifactFetcher = HttpArtifactFetcher(),
    /**
     * Maven Central's search hosts, tried in order until one answers.
     *
     * More than one because the legacy host is not dependable: `search.maven.org` rate-limits hard and then
     * stops answering ENTIRELY rather than returning a status, so the picker sat on a hung socket and
     * reported "no results" for artifacts that plainly exist. `central.sonatype.com` is the current host and
     * serves the same Solr API with the same document shape.
     */
    private val searchEndpoints: List<String> = MAVEN_CENTRAL_SEARCH_HOSTS,
    /**
     * Base URL of Google's Maven repo. Unlike Maven Central it has no Solr search endpoint, but it does
     * publish a crawlable `master-index.xml` (all group ids) + per-group `group-index.xml` (artifacts +
     * versions) that [search] reads — it is the ONLY place `androidx.*` / `com.google.android.*` artifacts
     * live (they are not mirrored to Central), so search would never surface them otherwise.
     */
    private val googleMavenBase: String = GOOGLE_MAVEN_BASE,
    /**
     * Concurrency is split because the two phases have opposite profiles. POM fetches are tiny and
     * latency-bound (the graph walk is a chain of small round-trips), so a high fan-out keeps the pipe full;
     * artifact downloads are bandwidth-bound, where too many parallel large transfers just thrash the link.
     */
    private val pomConcurrency: Int = 24,
    private val downloadConcurrency: Int = 8,
    /**
     * Consumer attributes for Gradle Module Metadata variant selection (which artifact variant of a
     * KMP/multi-variant library to pick). Defaults to an Android compile classpath, so a KMP library
     * resolves to its `-android` variant. A pure-JVM consumer can pass a `jvm` request.
     */
    private val variantRequest: VariantRequest = VariantRequest(),
) : DependencyResolver {

    private val log = Log.logger("deps.resolver")


    /**
     * Effective-POM cache, keyed by coordinate and shared across `resolve` calls (released POMs are
     * immutable, so this is safe). A single Compose graph re-fetches the same AndroidX parent POMs and
     * the Compose BOM hundreds of times; memoizing the *effective* POM collapses that to one fetch+parse
     * each. `Memo(null)` records a genuinely-absent POM so we don't keep re-probing the network.
     */
    private val effCache = ConcurrentMap<Coordinate, Memo<EffPom>>()

    /** Resolved version RANGES, keyed `group:name:<spec>` ([selectVersion]). A range costs a `maven-metadata.xml`
     *  read, and one range edge (e.g. OneSignal's AppCompat) is re-seen at every node that declares it. */
    private val rangeCache = ConcurrentMap<String, Memo<String>>()

    /** A `-SNAPSHOT` version directory's `maven-metadata.xml`, per repository, read once a session. It names the
     *  timestamped files the repository keeps for the snapshot (see [MavenSnapshots]); `Memo(null)` is none. */
    private val snapshotMetadata = ConcurrentMap<String, Memo<String>>()

    /** Published-version index per artifact, backing [publishedVersions]. */
    private val versionIndex = ConcurrentMap<GA, List<String>>()

    /** Gradle Module Metadata (`*.module`) cache, sibling to [effCache] — also immutable once released.
     *  `Memo(null)` records a coordinate with no `.module` so we don't re-probe (it took the POM path). */
    private val moduleCache = ConcurrentMap<Coordinate, Memo<GradleModule>>()

    // ---- Google Maven index-search caches (session-lived; the index is small and changes slowly) ---------
    /** Google Maven's `master-index.xml` (every group id), fetched once per session. Null until the first
     *  successful fetch; a failed fetch is NOT memoized so the next search retries. */
    @Volatile private var googleGroupIds: List<String>? = null
    /** Parsed `group-index.xml` per group id → its (artifact, versions) list. Only successful fetches cached. */
    private val googleGroupIndex = ConcurrentMap<String, List<Pair<String, List<String>>>>()
    /** Packaging (`jar`/`aar`) per coordinate, read from its POM. Released POMs are immutable, so this is safe. */
    private val googlePackaging = ConcurrentMap<Coordinate, String>()

    /**
     * Forget the memoized ABSENCES — the `Memo(null)` entries meaning "this coordinate has no POM" /
     * "no Gradle module metadata". Both caches are keyed by coordinate ALONE and live for the session, so an
     * absence recorded against one repository set stays wrong after that set changes: adding the very
     * repository that carries an artifact wouldn't find it, because the lookup never reaches the network
     * again. Call this whenever the repository list changes.
     *
     * Positive entries are deliberately kept — a released POM is immutable, so what was found stays valid,
     * and dropping them would re-fetch the hundreds of AndroidX parent POMs a Compose graph shares.
     */
    fun forgetAbsentArtifacts() {
        for (k in effCache.keys) if (effCache[k]?.value == null) effCache.remove(k)
        for (k in moduleCache.keys) if (moduleCache[k]?.value == null) moduleCache.remove(k)
    }

    override suspend fun resolve(
        coordinates: List<Coordinate>,
        repositories: List<Repository>,
        conflict: ConflictPolicy,
        progress: ProgressReporter,
        platforms: List<Coordinate>,
        exclusions: Map<Coordinate, List<Exclusion>>,
    ): ResolutionResult {
        val repos = repositories.ifEmpty { DEFAULT_REPOSITORIES }
        log.info(
            "resolve: ${coordinates.size} coordinate(s) ${coordinates.joinToString { it.toString() }} " +
                "over ${repos.size} repo(s) ${repos.joinToString { it.url }}" +
                if (platforms.isNotEmpty()) " · platforms ${platforms.joinToString { it.toString() }}" else "",
        )

        val seenVersions = LinkedHashMap<GA, MutableSet<String>>()  // every requested version, per artifact
        val directVersions = HashMap<GA, String>()                  // the version the user declared (for PINNED)
        val chosen = LinkedHashMap<GA, String>()                    // winning version, per artifact
        val edges = LinkedHashMap<GA, LinkedHashSet<GA>>()          // dependsOn graph (by artifact)
        val packagingByGa = HashMap<GA, String>()
        // The artifacts each module was asked for, `classifier -> file extension`. The `""` key is the
        // module's MAIN artifact (its extension comes from packaging / Gradle Module Metadata below); any
        // other key is a Maven classifier: a secondary file published under the same `group:name:version`,
        // which is the only artifact some modules publish at all (`gdx-platform` ships one jar per ABI and
        // no main jar). Conflict resolution still runs per `group:name`, so every classifier of a module is
        // fetched at the one version the graph chose for it.
        val classifiersByGa = LinkedHashMap<GA, LinkedHashMap<String, String>>()
        fun requestArtifact(ga: GA, classifier: String?, type: String) {
            classifiersByGa.getOrPut(ga) { LinkedHashMap() }[classifier.orEmpty()] =
                if (classifier.isNullOrEmpty()) "" else type.ifBlank { "jar" }
        }
        // GMM variant selection can redirect an artifact to a different file/coordinate (a KMP root's
        // `-android` platform module) and publish more than one file. Keyed by the ORIGINAL ga (so
        // version/edges/alignment stay coherent); the download pass fetches these instead of the default path.
        val gmmArtifacts = HashMap<GA, List<ArtifactRef>>()
        val gmmSources = HashMap<GA, ArtifactRef>()
        // The version each ga's metadata (artifacts/packaging/edges) was captured at during the walk. When a
        // post-walk alignment/constraint bumps `chosen[ga]` to a version NOT equal to this, the captured
        // gmmArtifacts point at the OLD version's files; the download re-loads the chosen version's metadata.
        val metaVersion = HashMap<GA, String>()
        // The capabilities each chosen module provides — for cross-module capability conflict resolution
        // (two modules providing the same capability → evict the loser, e.g. google-collections vs guava).
        val capabilitiesByGa = HashMap<GA, List<GmmCapability>>()
        // GMM `dependencyConstraints` (atomic-group / BOM-style alignment) and `strictly` pins, applied after
        // the walk: constraints align a GA *only if it is in the graph*; a strict version forces it.
        val constraints = LinkedHashMap<GA, LinkedHashSet<String>>()
        val strictVersions = HashMap<GA, String>()
        val walked = HashSet<Coordinate>()
        val unresolved = LinkedHashSet<Coordinate>()

        // Imported BOMs (Gradle `platform(...)`): merge their dependencyManagement into one version source
        // for versionless coordinates. Earlier platforms win on overlap (the first binding stays); a BOM that can't be
        // fetched is surfaced as unresolved so the caller can flag it.
        val platformManaged = LinkedHashMap<GA, String>()
        for (p in platforms) {
            val eff = loadEffective(p, repos, HashSet())
            if (eff == null) { unresolved += p; continue }
            eff.managed.forEach { (ga, v) -> platformManaged.getOrPut(ga) { v } }
        }

        val queue = ArrayDeque<Req>()
        for (c0 in coordinates) {
            // A JVM-irrelevant KMP metadata module (kotlin-stdlib-common) is provided by the platform stdlib —
            // never fetch it (it 404s in modern Kotlin) or flag it unresolved. See [METADATA_ONLY_MODULES].
            if (c0.ga in METADATA_ONLY_MODULES) continue
            // A blank version means "take it from a platform BOM" — fill it, or record it unresolved.
            val c = if (c0.version.isBlank()) {
                val v = platformManaged[c0.ga] ?: run { unresolved += c0; continue }
                c0.copy(version = v)
            } else c0
            directVersions[c.ga] = c.version
            requestArtifact(c.ga, c.classifier, "jar")
            // Seed this direct dependency's subtree with the caller's declared exclusions (keyed by the
            // as-passed coordinate, so a versionless one matches its blank-version form). They merge with the
            // POM-declared exclusions accumulated below, exactly like Gradle/Maven per-declaration excludes.
            val seedExclusions = exclusions[c0].orEmpty().mapTo(HashSet()) { GA(it.group, it.name) }
            queue.add(Req(c, seedExclusions, direct = true))
        }

        fun pick(ga: GA): String {
            // A `strictly` pin forces the version (unless the user explicitly PINNED it themselves).
            strictVersions[ga]?.let { if (!(conflict == ConflictPolicy.PINNED && ga in directVersions)) return it }
            val versions = seenVersions[ga]!!
            return when (conflict) {
                ConflictPolicy.PINNED -> directVersions[ga] ?: MavenVersion.newest(versions)!!
                ConflictPolicy.NEWEST, ConflictPolicy.FAIL_ON_CONFLICT -> MavenVersion.newest(versions)!!
            }
        }

        // --- transitive walk ---------------------------------------------------------------------
        // BFS, but processed one *frontier wave* at a time: all graph bookkeeping (version pick, edges,
        // exclusions, the `walked` dedup) stays single-threaded — only the blocking POM fetch/parse of a
        // wave's coordinates runs in parallel. Folding the whole frontier's versions before picking is
        // equivalent to (and on diamonds, slightly tighter than) the old node-at-a-time walk: a GA still
        // resolves to the newest version requested, and the first req to reach a chosen (ga,version) owns
        // its exclusions — so resolution outcomes are unchanged, just far less wall-clock on big graphs.
        val processed = AtomicInt(0)
        coroutineScope {
            val sem = Semaphore(pomConcurrency)
            while (queue.isNotEmpty() && chosen.size < MAX_NODES) {
                progress.checkCanceled()
                val frontier = ArrayList<Req>(queue.size)
                while (queue.isNotEmpty()) frontier += queue.removeFirst()

                // Record every version this frontier requests before picking, so a wave-mate's newer
                // version wins immediately (Maven newest-wins) rather than being walked redundantly.
                for (req in frontier) {
                    val ga = req.coord.ga
                    seenVersions.getOrPut(ga) { linkedSetOf() }.add(req.coord.version)
                    edges.getOrPut(ga) { linkedSetOf() }
                }

                // Pick winners; collect the not-yet-walked coordinates (first req to reach each owns it).
                val toWalk = LinkedHashMap<Coordinate, Req>()
                for (req in frontier) {
                    if (chosen.size >= MAX_NODES) break
                    val ga = req.coord.ga
                    val chosenCoord = Coordinate(ga.group, ga.name, pick(ga))
                    chosen[ga] = chosenCoord.version
                    if (chosenCoord in walked) continue
                    walked += chosenCoord
                    toWalk.getOrPut(chosenCoord) { req }
                }
                if (toWalk.isEmpty()) continue

                // Fetch + parse this wave's metadata in parallel (the actual bottleneck). [loadNode] reads
                // Gradle Module Metadata when present (variant selection), falling back to the POM otherwise.
                val loaded = toWalk.entries.map { (coord, req) ->
                    async(ioDispatcher) { sem.withPermit { Triple(coord, req, loadNode(coord, repos)) } }
                }.awaitAll()

                // Fold the results back into the graph single-threaded, in frontier order.
                for ((coord, req, node) in loaded) {
                    val ga = coord.ga
                    if (node == null) {
                        if (req.direct) unresolved += req.coord
                        continue
                    }
                    packagingByGa[ga] = node.packaging
                    metaVersion[ga] = coord.version
                    node.artifacts.takeIf { it.isNotEmpty() }?.let { gmmArtifacts[ga] = it }
                    node.sources?.let { gmmSources[ga] = it }
                    capabilitiesByGa[ga] = node.capabilities
                    // Constraints align a GA only if it ends up in the graph — collect them, don't enqueue.
                    for (c in node.constraints) {
                        val cga = GA(c.group, c.name)
                        c.version?.let { constraints.getOrPut(cga) { linkedSetOf() }.add(it) }
                        c.strictly?.let { v -> strictVersions.getOrPut(cga) { v } }
                    }
                    for (d in node.transitives) {
                        val childGa = GA(d.group, d.name)
                        // A JVM-irrelevant KMP metadata module (kotlin-stdlib-common) pulled transitively (e.g.
                        // by kotlinx-serialization) is provided by the platform stdlib — never walk/fetch it
                        // (it 404s in modern Kotlin, surfacing as unresolved). See [METADATA_ONLY_MODULES].
                        if (childGa in METADATA_ONLY_MODULES) continue
                        // The version this edge resolves to. A concrete `strictly`/`requires` on the edge is used
                        // as-is; a VERSIONLESS edge (one whose own metadata left the version to alignment) is
                        // placeable when a version SOURCE can supply one: a GMM `dependencyConstraint` seen so far
                        // (a same-module or already-walked one — Gradle's platform-in-a-library / atomic-group
                        // alignment, incl. its `strictly` form), an imported BOM, or a version another edge has
                        // already required for this GA. Post-walk alignment then snaps it to the group's newest.
                        // Without this, an intra-group AndroidX edge versioned only by constraints — e.g.
                        // compose-ui → androidx.savedstate:savedstate-compose — is dropped, so the class is absent
                        // at runtime (NoClassDefFoundError: androidx.savedstate.compose.LocalSavedStateRegistryOwnerKt).
                        // A bare constraint with NO edge is still never pulled (this only fires inside the edge loop).
                        val version = d.strictly?.ifBlank { null }
                            ?: d.version?.ifBlank { null }
                            ?: strictVersions[childGa]
                            ?: constraints[childGa]?.let { MavenVersion.newest(it) }
                            ?: platformManaged[childGa]
                            ?: seenVersions[childGa]?.let { MavenVersion.newest(it) }
                            ?: continue
                        if (childGa.excludedBy(req.exclusions)) continue
                        d.strictly?.ifBlank { null }?.let { v -> strictVersions.getOrPut(childGa) { v } }
                        edges.getOrPut(ga) { linkedSetOf() }.add(childGa)
                        if (d.type.equals("aar", ignoreCase = true)) packagingByGa.getOrPut(childGa) { "aar" }
                        requestArtifact(childGa, d.classifier, d.type)
                        queue.add(Req(Coordinate(d.group, d.name, version, d.classifier), req.exclusions + d.exclusions, direct = false))
                    }
                    if (processed.incrementAndFetch() % 4 == 0) progress.report(-1.0, "Resolving ${coord.name}…")
                }
            }
        }

        log.info("graph walk done: ${chosen.size} node(s) chosen, ${unresolved.size} POM(s) unresolved so far")

        // --- version alignment -------------------------------------------------------------------
        // Members of an alignment group that ended up in the graph all snap to the newest version any of
        // them requested. Done AFTER the full walk so it sees every requested version regardless of the
        // order members were discovered in (a sibling's newer version may surface waves later than the one
        // that pulled in the member being aligned). Rewriting `chosen` is enough: the download pass below
        // and the `dependsOn` edges both read the per-`ga` version from `chosen`, so the bumped member is
        // fetched at the aligned version and its edges point at the aligned closure. See [ALIGNMENT_GROUPS].
        for (group in ALIGNMENT_GROUPS) {
            val present = group.filter { it in chosen }
            if (present.size < 2) continue   // a single member can't collide with a sibling — nothing to align
            val aligned = MavenVersion.newest(present.flatMap { seenVersions[it].orEmpty() }) ?: continue
            for (ga in present) {
                // Under PINNED the user's explicit declaration wins over alignment (a transitively-pulled
                // sibling still aligns, which is what removes the duplicate class).
                if (conflict == ConflictPolicy.PINNED && ga in directVersions) continue
                val cur = chosen[ga]
                if (cur != aligned) {
                    log.info("align $ga: $cur -> $aligned (alignment group)")
                    chosen[ga] = aligned
                }
            }
        }

        // GMM `dependencyConstraints`: align a GA that ended up in the graph to the newest of its requested
        // and constrained versions — the atomic-group / BOM-style alignment Gradle applies (e.g. all
        // `androidx.datastore:*` snap together), so two versions of one artifact can't collide at dex.
        for ((ga, cvs) in constraints) {
            if (ga !in chosen || ga in strictVersions) continue
            if (conflict == ConflictPolicy.PINNED && ga in directVersions) continue
            val aligned = MavenVersion.newest(seenVersions[ga].orEmpty() + cvs) ?: continue
            if (chosen[ga] != aligned) { log.info("constrain $ga: ${chosen[ga]} -> $aligned (dependencyConstraint)"); chosen[ga] = aligned }
        }
        // `strictly` pins force the version (unless the user PINNED it). Done last so a strict wins over alignment.
        for ((ga, v) in strictVersions) {
            if (ga !in chosen || (conflict == ConflictPolicy.PINNED && ga in directVersions)) continue
            if (chosen[ga] != v) { log.info("strict $ga: ${chosen[ga]} -> $v (strictly)"); chosen[ga] = v }
        }

        // --- cross-module capability conflict resolution -----------------------------------------
        // Two modules can provide the SAME Gradle capability — a module that absorbed/relocated another (guava
        // declares `com.google.collections:google-collections`; an old `-ktx` companion folded into its main
        // artifact). Gradle picks ONE (the highest capability version, like `selectHighestVersion`) and evicts
        // the loser entirely; the loser is substituted by the winner everywhere it was depended on. We record
        // the substitution so an evicted *direct* dependency still resolves to its winner during the prune below.
        val substitutions = HashMap<GA, GA>()
        run {
            fun caps(ga: GA): List<GmmCapability> =
                capabilitiesByGa[ga] ?: listOf(GmmCapability(ga.group, ga.name, chosen[ga]))
            val providers = LinkedHashMap<GA, LinkedHashMap<GA, String?>>()   // capability ga -> (provider ga -> cap version)
            for (ga in chosen.keys) for (c in caps(ga)) providers.getOrPut(GA(c.group, c.name)) { LinkedHashMap() }.getOrPut(ga) { c.version }
            val evicted = LinkedHashSet<GA>()
            for ((capGa, provMap) in providers) {
                if (provMap.size < 2) continue   // only one provider — no conflict
                fun capVersion(p: GA) = provMap[p] ?: chosen[p] ?: "0"
                val winner = provMap.keys.reduce { a, b ->
                    val cmp = MavenVersion.compare(capVersion(a), capVersion(b))
                    when {
                        cmp != 0 -> if (cmp > 0) a else b                        // newest capability version wins
                        (a in directVersions) != (b in directVersions) -> if (a in directVersions) a else b  // prefer a declared dep
                        else -> if (a.toString() <= b.toString()) a else b       // deterministic
                    }
                }
                for (loser in provMap.keys) if (loser != winner) {
                    evicted += loser
                    substitutions[loser] = winner
                    log.info("capability $capGa: $winner supersedes $loser (evicted)")
                }
            }
            if (evicted.isNotEmpty()) {
                chosen.keys.removeAll(evicted)
                evicted.forEach { gmmArtifacts.remove(it); gmmSources.remove(it) }
            }
        }

        // --- prune to the reachable graph --------------------------------------------------------
        // Gradle's resolved graph is the closure REACHABLE from the roots through the chosen edges: when a module
        // is evicted (capability conflict) or superseded, its now-unreachable transitives drop out. Roots are the
        // directly-declared coordinates, redirected through any capability substitution (an evicted direct dep
        // resolves to its winner). (Edges accumulate across the versions a `ga` was walked at, so this prunes
        // conservatively — an evicted module's exclusive subtree goes, while a stale transitive of a
        // version-superseded module may linger; it never drops a still-reachable node.)
        run {
            val roots = directVersions.keys.map { substitutions[it] ?: it }.filter { it in chosen }
            val reachable = LinkedHashSet<GA>()
            val stack = ArrayDeque(roots)
            while (stack.isNotEmpty()) {
                val ga = stack.removeLast()
                if (!reachable.add(ga)) continue
                for (child in edges[ga].orEmpty()) {
                    val s = substitutions[child] ?: child
                    if (s in chosen) stack.addLast(s)
                }
            }
            val pruned = chosen.keys.filter { it !in reachable }
            if (pruned.isNotEmpty()) {
                chosen.keys.removeAll(pruned.toSet())
                pruned.forEach { gmmArtifacts.remove(it); gmmSources.remove(it) }
                log.info("pruned ${pruned.size} unreachable node(s): ${pruned.joinToString()}")
            }
        }

        // --- download + assemble results ---------------------------------------------------------
        // Two passes, so the build-critical jars/aars all land first at full concurrency and editor-only
        // sources never share a download slot with (or queue ahead of) a jar something is waiting to build
        // against. Pass 1 fetches + AAR-explodes every chosen artifact in parallel; pass 2 fetches the
        // matching `-sources.jar`s (optional, often absent → a 404 we don't want on the critical path) and
        // grafts them onto the already-resolved artifacts.
        // One download slot per (module, artifact) pair, not per module: a module asked for several
        // classifiers contributes one file each (the six `gdx-platform-1.14.2-natives-*.jar`).
        val requests = chosen.entries.flatMap { (ga, ver) ->
            (classifiersByGa[ga] ?: linkedMapOf("" to "")).entries.map { (cls, ext) -> Triple(ga, ver, cls to ext) }
        }
        val total = requests.size.coerceAtLeast(1)
        val downloaded = AtomicInt(0)
        // Per-artifact byte fraction (0..1) of the downloads currently in flight, so the resolve bar advances
        // smoothly WITHIN each download instead of only jumping as whole artifacts finish. Global fraction =
        // (completed + sum of in-flight byte fractions) / total. Concurrent — many artifacts stream in parallel.
        val inflight = ConcurrentMap<String, Double>()
        val outcomes = coroutineScope {
            val sem = Semaphore(downloadConcurrency)
            requests.map { (ga, ver, artifact) ->
                val (classifier, declaredExt) = artifact
                async(ioDispatcher) {
                    sem.withPermit {
                        progress.checkCanceled()
                        val coord = Coordinate(ga.group, ga.name, ver, classifier.ifEmpty { null })
                        // A post-walk alignment/constraint can bump `chosen[ga]` to a version we never walked, so
                        // the captured gmmArtifacts/packaging point at the OLD version's files (e.g. lifecycle-
                        // runtime-ktx chosen at 2.10.0 but captured at 2.6.1 → downloading the 2.6.1 aar under a
                        // 2.10.0 label, duplicating FlowExtKt against lifecycle-runtime-android). Re-load the
                        // chosen version's metadata so we fetch ITS file and follow ITS `available-at`.
                        val bumpedNode = if (metaVersion[ga]?.let { it != ver } == true) loadNode(coord.copy(classifier = null), repos) else null
                        // GMM variant selection may have redirected this artifact (a KMP `-android` module) and
                        // may publish more than one file; otherwise fetch by the default packaging URL (POM path).
                        // A CLASSIFIER request never takes the GMM path: variant metadata describes the module's
                        // main artifact, while a classifier addresses a file by its Maven name directly.
                        val gmm = if (classifier.isNotEmpty()) emptyList()
                            else (bumpedNode?.artifacts ?: gmmArtifacts[ga]).orEmpty()
                        val packaging = (bumpedNode?.packaging ?: packagingByGa[ga]) ?: "jar"
                        // `pom` packaging means the module publishes no main artifact: a BOM, or a
                        // metadata-only/classifier-only module. Its CLASSIFIER artifacts still exist and are
                        // still what was asked for, so only the main-artifact request is skipped here.
                        if (gmm.isEmpty() && classifier.isEmpty() && packaging.equals("pom", ignoreCase = true))
                            return@withPermit null  // BOM/metadata-only
                        val primary = gmm.firstOrNull()
                        val ext = if (classifier.isEmpty()) packaging else declaredExt
                        val kind = primary?.kind
                            ?: if (ext.equals("aar", ignoreCase = true)) ArtifactKind.AAR else ArtifactKind.JAR

                        // Byte-level progress: as this artifact streams, publish its fraction into `inflight` and
                        // recompute the global bar. The first callback also logs the "Downloading …" line once.
                        val key = coord.toString()
                        val onBytes: (Long, Long) -> Unit = { readB, totalB ->
                            // One download coroutine owns this key, so "no entry yet" is exactly "this is its
                            // first callback" and the log line lands once.
                            val first = inflight[key] == null
                            inflight[key] = if (totalB > 0) (readB.toDouble() / totalB).coerceIn(0.0, 1.0) else 0.0
                            val frac = ((downloaded.load() + inflight.values.sum()) / total).coerceIn(0.0, 0.999)
                            progress.report(frac, if (first) "Downloading ${coord.name}…" else null)
                        }
                        val fetch = if (primary != null) fetchRel(primary.coord, primary.rel, repos, onBytes)
                            else fetchArtifact(
                                coord, if (kind == ArtifactKind.AAR) "aar" else "jar", repos,
                                classifier = classifier.ifEmpty { null }, onBytes = onBytes,
                            )
                        // Streaming for this artifact is over (success or failure) → drop it from the in-flight set
                        // so a partial/failed download can't leave its fraction inflating the bar.
                        inflight.remove(key)
                        // A failed fetch of ANY chosen artifact — direct OR transitive — is recorded as
                        // unresolved. Previously only direct failures were surfaced, so a flaky-network drop of
                        // a transitive (e.g. `androidx.activity:activity`, ComponentActivity's home, pulled by
                        // `activity-compose`) silently vanished from the closure and got persisted as if the
                        // library were complete — invisible until completion couldn't resolve the type.
                        if (fetch == null) return@withPermit DownloadOutcome(coord, null, failed = true)
                        // A corrupt/unreadable artifact (e.g. a truncated download, or a non-zip body from a
                        // captive portal) must not abort the WHOLE resolve — treat just this one as unresolved.
                        val classesRoot = runCatching {
                            classRootOf(kind, primary?.coord ?: coord, fetch.path)
                        }.getOrElse {
                            log.warn("artifact unusable: $coord (${it::class.simpleName}: ${it.message})")
                            return@withPermit DownloadOutcome(coord, null, failed = true)
                        }
                        // Extra files of a multi-file GMM variant join the classpath (rare; usually none).
                        val extraRoots = gmm.drop(1).mapNotNull { a ->
                            fetchRel(a.coord, a.rel, repos)?.let { f -> runCatching { classRootOf(a.kind, a.coord, f.path) }.getOrNull() }
                        }
                        val dependsOn = edges[ga].orEmpty().mapNotNull { c -> chosen[c]?.let { Coordinate(c.group, c.name, it) } }
                        // Settle the bar as this artifact completes: advance the completed count. A network
                        // download already streamed its byte-level fraction (and logged its "Downloading …" line)
                        // via onBytes above; a cache hit fired no callbacks, so it just advances the count silently
                        // (null message) — a fully-cached re-resolve reports no "downloading" activity at all.
                        val frac = (downloaded.incrementAndFetch().toDouble() / total).coerceIn(0.0, 1.0)
                        progress.report(frac, null)
                        DownloadOutcome(coord, ResolvedArtifact(coord, kind, classesRoot, sourcesRoot = null, dependsOn, extraClassesRoots = extraRoots), failed = false)
                    }
                }
            }.awaitAll()
        }
        val resolved = ArrayList<ResolvedArtifact>()
        for (o in outcomes) {
            if (o == null) continue
            if (o.artifact != null) resolved += o.artifact else if (o.failed) unresolved += o.coord
        }
        log.info("downloads done: ${resolved.size} artifact(s) fetched")

        // Pass 2: editor-only sources, off the build-critical path. Failures are ignored (sources are best-
        // effort) and never affect `unresolved`. A GMM-derived sources file (the KMP case, where the sources
        // jar lives under the `-android` coordinate / a non-default name) is preferred over the classifier guess.
        if (resolved.isNotEmpty()) coroutineScope {
            val sem = Semaphore(downloadConcurrency)
            val withSources = resolved.map { art ->
                async(ioDispatcher) {
                    sem.withPermit {
                        progress.checkCanceled()
                        // A classifier artifact has no sources jar of its own (there is no
                        // `-natives-arm64-v8a-sources.jar` convention), so don't spend a 404 probing for one.
                        if (art.coordinate.classifier != null) return@withPermit art
                        val src = gmmSources[art.coordinate.ga]
                        val sources = runCatching {
                            if (src != null) fetchRel(src.coord, src.rel, repos) else fetchArtifact(art.coordinate, "jar", repos, classifier = "sources")
                        }.getOrNull()?.let { fileFor(it.path) } ?: return@withPermit art
                        art.copy(sourcesRoot = sources)
                    }
                }
            }.awaitAll()
            resolved.clear()
            resolved.addAll(withSources)
        }

        val conflicts = seenVersions
            .filterKeys { it in chosen }   // don't report a conflict for an evicted/pruned module
            .filterValues { it.size > 1 }
            .map { (ga, versions) -> VersionConflict(ga.toString(), versions.sortedWith(MavenVersion), chosen[ga] ?: versions.first()) }

        // A coordinate is RETRIABLE when it's unresolved yet NOT recorded as a hard 404 (in the negative
        // cache) — i.e. it failed transiently (network/timeout), so a later online resolve may succeed.
        // When every failure is a known 404, re-walking won't help (the caller can stop retrying every open).
        val retriable = unresolved.any { c ->
            !cache.isKnownMissing(cache.relativePath(c, "pom")) &&
                !cache.isKnownMissing(cache.relativePath(c, "jar", c.classifier)) &&
                !cache.isKnownMissing(cache.relativePath(c, "aar", c.classifier))
        }

        // --- declarations that resolved to NOTHING -----------------------------------------------
        // A declared coordinate can resolve perfectly and still contribute nothing: `pom` packaging (so no
        // artifact of its own), no dependencies to pull in, and no classifier asked for. That is not a
        // failure the code above can see (every fetch it attempted succeeded), so it used to be dropped in
        // silence, and the declaration sat in the Dependencies screen looking healthy while the classpath
        // stayed empty. Name it instead, once per declaration.
        val withArtifact = resolved.mapTo(HashSet()) { it.coordinate.ga }
        val artifactless = directVersions.keys
            .filter { ga ->
                ga in chosen && ga !in withArtifact && edges[ga].isNullOrEmpty() &&
                    unresolved.none { it.ga == ga }
            }
            .map { ga -> ArtifactlessDependency(Coordinate(ga.group, ga.name, chosen.getValue(ga)), ARTIFACTLESS_REASON) }

        if (unresolved.isEmpty()) log.info("resolve done: ${resolved.size} artifact(s) resolved, none unresolved")
        else log.warn("resolve done: ${resolved.size} resolved, ${unresolved.size} UNRESOLVED${if (retriable) " (retriable)" else " (all hard 404)"}: ${unresolved.joinToString { it.toString() }}")
        for (a in artifactless) log.warn("resolved to NO artifact: ${a.coordinate} (${a.reason})")
        return ResolutionResult(resolved, unresolved.toList(), conflicts, retriable = retriable, artifactless = artifactless)
    }

    /**
     * Repository index search powering the "Add dependency" picker. Queries BOTH Maven Central's Solr index
     * AND Google's Maven repo index, merging the hits (Central first, then Google, deduped by group:name).
     * The Google side is essential: `androidx.*` / `com.google.android.*` artifacts live only on Google
     * Maven, so a Central-only search returns nothing for them even though they resolve fine once added.
     */
    suspend fun search(query: String, limit: Int = 25): List<ArtifactCandidate> =
        searchWithStatus(query, limit).hits

    /**
     * [search], plus whether the indexes could be READ at all.
     *
     * The picker needs the difference. An index that cannot be reached and an index with nothing to say
     * both arrive as an empty list, and answering "no results" for the first tells the user their artifact
     * does not exist when what happened is that a search host did not answer.
     */
    suspend fun searchWithStatus(query: String, limit: Int = 25): ArtifactSearch {
        val q = query.trim()
        if (q.isBlank()) return ArtifactSearch(emptyList())
        // A bare name ("gson", "retrofit") also asks Central for the artifacts named exactly that: its full-text
        // relevance buries the canonical library under forks that mention the word (com.google.code.gson:gson
        // came 8th for "gson", com.squareup.retrofit2:retrofit past the 50th for "retrofit").
        val bareName = BARE_ARTIFACT_NAME.matches(q)
        val (byName, central, google) = coroutineScope {
            val byName = async { if (bareName) searchCentral("a:$q", EXACT_NAME_ROWS) else emptyList<RankedHit>() to false }
            val central = async { searchCentral(q, limit) }
            val google = async { searchGoogle(q, limit) }
            Triple(byName.await(), central.await(), google.await())
        }
        val seen = HashSet<GA>()
        val merged = (byName.first + central.first + google.first.map { RankedHit(it, 0L) })
            .filter { seen.add(it.candidate.coordinate.ga) }
        val hits = rankSearchHits(q, merged).take(limit)
        return ArtifactSearch(hits, indexUnavailable = hits.isEmpty() && !byName.second && !central.second && !google.second)
    }

    /**
     * The artifacts on Maven Central that contain the class [fqn] (Solr's `fc:` full-class-name field), for an
     * editor fix that offers the library behind an unresolved import. Null when no search host answered, so
     * the caller can tell "nothing contains it" from "could not ask". Central only: Google Maven has no class
     * index, which is why the editor keeps a bundled table for AndroidX.
     */
    suspend fun searchByClass(fqn: String, limit: Int = 20): List<ArtifactCandidate>? {
        if (fqn.isBlank()) return emptyList()
        val (hits, answered) = searchCentral("fc:\"$fqn\"", limit)
        return if (answered) hits.map { it.candidate } else null
    }

    /**
     * Download [coord]'s `.aar` into the shared cache (or find it there) and return its path, so a caller can
     * read the archive's manifest and `aar-metadata.properties` BEFORE adding it, to pick a version the module
     * can build with. Null when no repository has an `.aar` for it (a plain jar library) or it is unreachable.
     * The file stays cached, so adding that version afterwards does not download it again.
     */
    suspend fun fetchAar(coord: Coordinate, repos: List<Repository>): String? =
        withContext(ioDispatcher) { runCatching { fetchArtifact(coord, "aar", repos)?.path }.getOrNull() }

    /**
     * Maven Central's Solr search (full-text over group/artifact), from the first host that answers.
     *
     * Returns the hits and whether any host was actually READ: a host that answers with zero documents is a
     * real (empty) answer, while one that times out or refuses is not, and the two must not look alike.
     * Each attempt is bounded by [SEARCH_TIMEOUT_MS] rather than by the fetcher's read timeout, which is
     * sized for downloading artifacts — a hung search host would otherwise hold the picker for 30 seconds
     * before it even tried the next one.
     */
    private suspend fun searchCentral(query: String, limit: Int): Pair<List<RankedHit>, Boolean> {
        val encoded = percentEncode(query)
        for (endpoint in searchEndpoints) {
            val url = "$endpoint?q=$encoded&rows=$limit&wt=json"
            val bytes = withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                withContext(ioDispatcher) { runCatching { fetcher.fetch(url) }.getOrNull() }
            } ?: continue
            val root = runCatching { Json.parse(bytes.decodeToString()) }.getOrNull() as? Map<*, *>
                ?: continue
            val docs = (root["response"] as? Map<*, *>)?.get("docs") as? List<*> ?: continue
            return docs.mapNotNull { doc ->
                val d = doc as? Map<*, *> ?: return@mapNotNull null
                val g = d["g"] as? String ?: return@mapNotNull null
                val a = d["a"] as? String ?: return@mapNotNull null
                val v = (d["latestVersion"] ?: d["v"]) as? String ?: return@mapNotNull null
                val published = (d["timestamp"] as? Number)?.toLong() ?: 0L
                RankedHit(ArtifactCandidate(Coordinate(g, a, v), (d["p"] as? String) ?: "jar"), published)
            } to true
        }
        return emptyList<RankedHit>() to false
    }

    /**
     * Google Maven "search": there is no Solr endpoint, so match the query against the crawlable index.
     * Fetch `master-index.xml` (all group ids, cached per session), rank the groups whose id matches the
     * query's group part (exact > prefix > substring), fetch each matching group's `group-index.xml` for its
     * artifacts + versions, then resolve each hit's packaging from its POM. All I/O is bounded ([MAX_GROUPS]
     * groups, [limit] artifacts) and concurrent; the master + per-group indexes and POM packaging are cached.
     */
    private suspend fun searchGoogle(query: String, limit: Int): Pair<List<ArtifactCandidate>, Boolean> {
        val groups = fetchGoogleGroupIds() ?: return emptyList<ArtifactCandidate>() to false
        // Accept "group", "group:name", or a fully-typed "group:name:version" (the version is ignored for
        // matching — the picker defaults to the newest and lets the user change it).
        val parts = query.lowercase().split(':')
        val groupNeedle = parts[0].trim()
        val nameNeedle = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        if (groupNeedle.isEmpty() && nameNeedle == null) return emptyList<ArtifactCandidate>() to true

        // Rank matching groups: exact(0) > prefix(1) > substring(2); non-matches dropped, shortest id first.
        val matched = groups.mapNotNull { gid ->
            val g = gid.lowercase()
            val score = when {
                groupNeedle.isEmpty() -> 2
                g == groupNeedle -> 0
                g.startsWith(groupNeedle) -> 1
                g.contains(groupNeedle) -> 2
                else -> return@mapNotNull null
            }
            gid to score
        }.sortedWith(compareBy({ it.second }, { it.first.length })).take(MAX_GOOGLE_GROUPS)
        if (matched.isEmpty()) return emptyList<ArtifactCandidate>() to true

        val perGroup = coroutineScope {
            matched.map { (gid, gs) -> async(ioDispatcher) { Triple(gid, gs, fetchGoogleGroupIndex(gid)) } }.awaitAll()
        }

        // Prefer an artifact whose name equals the searched name (or the group's last segment for a bare query).
        val exactName = nameNeedle ?: groupNeedle.substringAfterLast('.')
        data class Cand(val coord: Coordinate, val rank: Int)
        val cands = ArrayList<Cand>()
        for ((gid, gs, arts) in perGroup) {
            for ((artifact, versions) in arts) {
                if (nameNeedle != null && !artifact.lowercase().contains(nameNeedle)) continue
                val version = newestGoogleVersion(versions) ?: continue
                val exact = if (artifact.equals(exactName, ignoreCase = true)) 0 else 1
                cands += Cand(Coordinate(gid, artifact, version), gs * 2 + exact)
            }
        }
        val top = cands.sortedWith(compareBy({ it.rank }, { it.coord.name.length })).take(limit)

        return coroutineScope {
            top.map { c -> async(ioDispatcher) { ArtifactCandidate(c.coord, googlePackagingOf(c.coord)) } }.awaitAll()
        } to true
    }

    /** All group ids from Google Maven's `master-index.xml` (self-closing `<group.id/>` entries), or null on
     *  a fetch failure (not memoized, so a later online search retries). */
    private fun fetchGoogleGroupIds(): List<String>? {
        googleGroupIds?.let { return it }
        val bytes = runCatching { fetcher.fetch("${googleMavenBase.removeSuffix("/")}/master-index.xml") }.getOrNull()
            ?: return null
        val ids = GOOGLE_GROUP_ENTRY.findAll(bytes.decodeToString()).map { it.groupValues[1] }.toList()
        return ids.also { googleGroupIds = it }
    }

    /** A group's `(artifact, versions)` pairs from its `group-index.xml` (`<artifact versions="a,b,c"/>`);
     *  empty on a fetch failure (not cached). */
    private fun fetchGoogleGroupIndex(gid: String): List<Pair<String, List<String>>> {
        googleGroupIndex[gid]?.let { return it }
        val rel = gid.replace('.', '/') + "/group-index.xml"
        val bytes = runCatching { fetcher.fetch("${googleMavenBase.removeSuffix("/")}/$rel") }.getOrNull() ?: return emptyList()
        val arts = GOOGLE_ARTIFACT_ENTRY.findAll(bytes.decodeToString()).map { m ->
            m.groupValues[1] to m.groupValues[2].split(',').map { it.trim() }.filter { it.isNotEmpty() }
        }.toList()
        return arts.also { if (it.isNotEmpty()) googleGroupIndex[gid] = it }
    }

    /** Packaging (`jar`/`aar`) read from [coord]'s POM (`<packaging>`, defaulting to `jar` per Maven when the
     *  element is absent, e.g. `androidx.annotation`). Falls back to `aar` when the POM can't be fetched, since
     *  Google Maven is overwhelmingly AAR; that guess is not cached so a later online search can correct it. */
    private fun googlePackagingOf(coord: Coordinate): String {
        googlePackaging[coord]?.let { return it }
        val rel = "${coord.group.replace('.', '/')}/${coord.name}/${coord.version}/${coord.name}-${coord.version}.pom"
        val bytes = runCatching { fetcher.fetch("${googleMavenBase.removeSuffix("/")}/$rel") }.getOrNull() ?: return "aar"
        val p = GOOGLE_PACKAGING.find(bytes.decodeToString())?.groupValues?.get(1)?.trim()?.lowercase()
            ?.ifBlank { null } ?: "jar"
        return p.also { googlePackaging[coord] = it }
    }

    /** The newest version to default to: the highest STABLE version (no `-` qualifier) if any, else the
     *  highest overall — so an artifact with only pre-releases still returns one. */
    private fun newestGoogleVersion(versions: List<String>): String? {
        if (versions.isEmpty()) return null
        val stable = versions.filter { '-' !in it }
        return (stable.ifEmpty { versions }).maxWithOrNull(MavenVersion)
    }

    /**
     * List the published versions of [group]:[name] across [repos], newest-first — powers the Dependencies
     * screen's version picker / update flow. Reads each repo's `maven-metadata.xml` (the Maven version index)
     * directly via the [fetcher], NOT through the artifact cache: metadata is mutable (a new release rewrites
     * it), so a cached copy would hide newer versions. Versions are merged across repos and ordered by
     * [MavenVersion]. Empty when no repo carries the artifact or the network is unreachable.
     */
    suspend fun availableVersions(group: String, name: String, repos: List<Repository>): List<String> =
        fetchVersionIndex(group, name, repos).sortedWith(MavenVersion.reversed())

    /** Every version `group:name` publishes, merged across [repos] in repo order. Uncached: see the callers. */
    private fun fetchVersionIndex(group: String, name: String, repos: List<Repository>): List<String> {
        if (group.isBlank() || name.isBlank()) return emptyList()
        val rel = "${group.replace('.', '/')}/$name/maven-metadata.xml"
        val merged = LinkedHashSet<String>()
        for (repo in reposFor(Coordinate(group, name, ""), repos)) {
            val url = repo.url.removeSuffix("/") + "/" + rel
            val bytes = runCatching { fetcher.fetch(url) }.getOrNull() ?: continue
            merged += parseMetadataVersions(bytes)
        }
        return merged.toList()
    }

    /** Extract the `<version>`s inside `maven-metadata.xml`'s `<versions>` block (falling back to the whole
     *  document if the block markers are absent). Regex-only so it works the same on the JVM and ART. */
    private fun parseMetadataVersions(bytes: ByteArray): List<String> {
        val text = bytes.decodeToString()
        val block = text.substringAfter("<versions>", "").substringBefore("</versions>")
        val src = block.ifBlank { text }
        return METADATA_VERSION.findAll(src).map { it.groupValues[1].trim() }.filter { it.isNotEmpty() }.toList()
    }

    // --- effective POM (parent chain + imported BOM merge) -------------------------------------

    private data class EffPom(
        val coordinate: Coordinate,
        val packaging: String,
        val properties: Map<String, String>,
        val managed: Map<GA, String>,
        /** The SCOPE half of dependencyManagement, which supplies a scope to any `<dependency>` that omits one.
         *  Kept beside [managed] because a managed `provided`/`test` entry is exactly what holds a build-only
         *  artifact OFF the consumer's classpath: drop it and the artifact resolves as `compile`. */
        val managedScopes: Map<GA, String>,
        val dependencies: List<PomDependency>,
        /** Where a `<relocation>` moved this artifact to (null = not relocated). Followed as a compile edge. */
        val relocation: Coordinate? = null,
    )

    private fun loadEffective(coord: Coordinate, repos: List<Repository>, visiting: MutableSet<Coordinate>): EffPom? {
        effCache[coord]?.let { return it.value }   // immutable released POMs → safe to memoize
        if (!visiting.add(coord)) return null   // parent/import cycle — return without caching the broken result
        try {
            val raw = parseRawPom(coord, repos) ?: run { effCache[coord] = Memo(null); return null }

            val props = LinkedHashMap<String, String>()
            val managed = LinkedHashMap<GA, String>()
            val managedScopes = LinkedHashMap<GA, String>()

            raw.parent?.let { parent ->
                loadEffective(parent, repos, visiting)?.let { p ->
                    props.putAll(p.properties)
                    managed.putAll(p.managed)
                    managedScopes.putAll(p.managedScopes)
                }
            }
            props.putAll(raw.properties)

            for (m in raw.managed) {
                val g = resolveProperties(m.ga.group, props, coord) ?: continue
                val a = resolveProperties(m.ga.name, props, coord) ?: continue
                val v = selectVersion(g, a, resolveProperties(m.version, props, coord), repos)
                if (m.scope.equals("import", ignoreCase = true) && v != null) {
                    loadEffective(Coordinate(g, a, v), repos, visiting)?.let { bom ->
                        bom.managed.forEach { (ga, ver) -> managed.getOrPut(ga) { ver } }
                        bom.managedScopes.forEach { (ga, sc) -> managedScopes.getOrPut(ga) { sc } }
                    }
                } else {
                    // Local management overrides inherited, independently for the version and the scope, since
                    // a managed entry may carry either alone (a scope-only override, or a version from a property).
                    if (v != null) managed[GA(g, a)] = v
                    m.scope?.let { managedScopes[GA(g, a)] = it }
                }
            }

            val deps = raw.dependencies.mapNotNull { d ->
                val g = resolveProperties(d.groupId, props, coord) ?: return@mapNotNull null
                val a = resolveProperties(d.artifactId, props, coord) ?: return@mapNotNull null
                val v = selectVersion(g, a, resolveProperties(d.version, props, coord), repos) ?: managed[GA(g, a)]
                d.copy(
                    groupId = g,
                    artifactId = a,
                    version = v,
                    scope = d.scope ?: managedScopes[GA(g, a)],
                    type = resolveProperties(d.type, props, coord) ?: "jar",
                )
            }
            // A `<relocation>` redirects to a new coordinate; any field it omits keeps this POM's value. Kept
            // as a target here and followed as a compile edge in [toResolvedNode] so the moved-to closure
            // joins the classpath (the stub itself is usually an artifact-less `pom`).
            val relocation = raw.relocation?.let { r ->
                val g = resolveProperties(r.groupId, props, coord) ?: coord.group
                val a = resolveProperties(r.artifactId, props, coord) ?: coord.name
                val v = selectVersion(g, a, resolveProperties(r.version, props, coord), repos) ?: coord.version
                Coordinate(g, a, v).takeIf { it != coord }
            }
            val eff = EffPom(coord, raw.packaging, props, managed, managedScopes, deps, relocation)
            effCache[coord] = Memo(eff)
            return eff
        } finally {
            visiting.remove(coord)
        }
    }

    // --- Gradle Module Metadata (variant selection) -------------------------------------------

    /** A resolved per-coordinate metadata node: its transitives + version constraints, its packaging, the
     *  explicit GMM artifact file(s) (empty = the POM path → fetch by the default packaging URL), and an
     *  optional GMM-derived sources jar (so KMP libs attach sources instead of a root-coordinate guess). */
    private data class ResolvedNode(
        val packaging: String,
        val transitives: List<ChildDep>,
        val constraints: List<ChildDep>,
        val artifacts: List<ArtifactRef>,
        val sources: ArtifactRef?,
        /** The Gradle capabilities this module provides — its implicit `group:name` plus any declared extras
         *  (e.g. guava also provides `com.google.collections:google-collections`). Drives conflict eviction. */
        val capabilities: List<GmmCapability>,
    )

    /** A transitive edge / constraint in resolver-neutral form. [strictly] (a Gradle `strictly` pin) forces
     *  the version, so conflict resolution must not bump it. [classifier] names a SECONDARY artifact of the
     *  target module (a POM `<classifier>`); the edge still resolves one version for the whole module. */
    private data class ChildDep(
        val group: String, val name: String, val version: String?, val strictly: String?,
        val exclusions: Set<GA>, val type: String, val classifier: String? = null,
    )

    /** A GMM-selected artifact to download in place of the requesting coordinate's default file. */
    private data class ArtifactRef(val coord: Coordinate, val rel: String, val kind: ArtifactKind)

    /** GMM-first metadata load: read the `.module` and select a variant, else fall back to the effective POM
     *  (so libraries without Gradle Module Metadata resolve exactly as before). */
    private fun loadNode(coord: Coordinate, repos: List<Repository>): ResolvedNode? {
        loadModule(coord, repos)?.let { gmm ->
            materializeModule(coord, coord, gmm, repos, hashSetOf(coord))?.let { return it }
        }
        return loadEffective(coord, repos, HashSet())?.toResolvedNode()
    }

    private fun loadModule(coord: Coordinate, repos: List<Repository>): GradleModule? {
        moduleCache[coord]?.let { return it.value }
        val bytes = fetchBytes(cache.relativePath(coord, "module"), reposFor(coord, repos))
        val module = bytes?.let { GradleModuleParser.parse(it) }
        moduleCache[coord] = Memo(module)
        return module
    }

    /**
     * Turn a parsed [gmm] into a [ResolvedNode] for [requestCoord]: pick the variant, follow an
     * `available-at` redirect to the platform module that carries the files ([finalCoord]; cycle-guarded by
     * [visited]), and read that variant's dependencies + primary artifact. An override is emitted whenever the
     * chosen file isn't the default the download pass would build for [requestCoord] (the KMP `-android`
     * case). Null when no variant matches → the caller falls back to the POM.
     */
    private fun materializeModule(
        requestCoord: Coordinate, finalCoord: Coordinate, gmm: GradleModule,
        repos: List<Repository>, visited: MutableSet<Coordinate>,
    ): ResolvedNode? {
        val variant = GmmVariantSelector.select(gmm, variantRequest) ?: return null
        variant.availableAt?.let { at ->
            val target = Coordinate(at.group, at.name, at.version)
            if (!visited.add(target)) return null
            val targetGmm = loadModule(target, repos) ?: return null
            val node = materializeModule(requestCoord, target, targetGmm, repos, visited) ?: return null
            // `available-at` redirects only WHERE THE FILES live; the redirecting variant keeps its own identity,
            // so ITS capabilities belong to this module. AndroidX declares the relocation capability on exactly
            // this variant (e.g. `lifecycle-runtime`'s published variant declares it provides
            // `lifecycle-runtime-ktx`, the merged `-ktx` artifact); the target (`-android`) GMM doesn't re-declare
            // it. Union them in, else cross-module capability conflict resolution never sees the substitution and
            // the superseded standalone `-ktx` artifact isn't evicted — its classes then dex twice.
            if (variant.capabilities.isEmpty()) return node
            return node.copy(capabilities = (variant.capabilities + node.capabilities).distinctBy { GA(it.group, it.name) })
        }
        // Follow the api variant's deps AND the runtime variant's runtime-ONLY deps. GMM has no scope: a
        // runtime-only transitive (e.g. AppCompat's `emoji2-views-helper`, which auto-enables EmojiCompat in
        // AppCompatTextView) lives solely in the runtime variant's `dependencies`, and a packaged/dexed app
        // needs it — resolving only the api variant drops it, so both the built APK and the preview crash with
        // `NoClassDefFoundError`. Deduped by group:name (the api entry wins when both list it). A runtime
        // variant that itself redirects via `available-at` (rare) carries no direct deps, so it adds nothing.
        val apiDeps = variant.dependencies
        val runtimeVar = GmmVariantSelector.runtimeVariant(gmm, variantRequest)?.takeIf { it !== variant }
        val runtimeOnly = runtimeVar
            ?.dependencies
            ?.filter { rd -> apiDeps.none { it.group == rd.group && it.name == rd.name } }
            ?: emptyList()
        // A GMM `requires` is just as often a RANGE as a POM `<version>` is (OneSignal declares AppCompat as
        // `[1.0.0, 1.3.99]`), so it needs the same range resolution the POM path gets. Without it the raw
        // range string is used as a literal version, its POM 404s, and the edge is silently dropped.
        val transitives = (apiDeps + runtimeOnly).map {
            ChildDep(
                it.group, it.name,
                selectVersion(it.group, it.name, it.version, repos, it.prefers),
                selectVersion(it.group, it.name, it.strictly, repos), it.excludes, "jar",
            )
        }
        // Constraints from BOTH the api and runtime variants (deduped by GA). AGP publishes the group-alignment
        // block on every variant, but a runtime-only edge's aligning version can live on the runtime variant —
        // and the version SOURCE for a versionless edge is looked up from these (see the transitive walk), so
        // reading only the api variant's constraints would drop such an edge (the savedstate-compose case).
        val constraints = (variant.dependencyConstraints + runtimeVar?.dependencyConstraints.orEmpty())
            .distinctBy { GA(it.group, it.name) }
            .map {
                ChildDep(
                    it.group, it.name,
                    selectVersion(it.group, it.name, it.version, repos, it.prefers),
                    selectVersion(it.group, it.name, it.strictly, repos), emptySet(), "jar",
                )
            }
        // The artifact's real path is the file's `url` (relative to the module dir), NOT its `name`: AGP
        // publishes an AAR with a logical name like `datastore-preferences-release.aar` but a url of
        // `datastore-preferences-android-1.1.1.aar`. All primary files are kept (a variant rarely ships more
        // than one jar/aar; the extras join the classpath).
        val artifacts = variant.files.filter { isPrimaryArtifact(it.url) }.map { f ->
            val kind = if (f.url.substringAfterLast('.', "jar").equals("aar", ignoreCase = true)) ArtifactKind.AAR else ArtifactKind.JAR
            ArtifactRef(finalCoord, relForFile(finalCoord, f.url), kind)
        }
        val packaging = if (artifacts.firstOrNull()?.kind == ArtifactKind.AAR) "aar" else "jar"
        val sources = findSourcesFile(gmm)?.let { ArtifactRef(finalCoord, relForFile(finalCoord, it), ArtifactKind.JAR) }
        // A variant with no declared capabilities provides only the module's implicit `group:name` (keyed by the
        // logical request coordinate, not the redirected platform artifact).
        val capabilities = variant.capabilities.ifEmpty {
            listOf(GmmCapability(requestCoord.group, requestCoord.name, requestCoord.version))
        }
        return ResolvedNode(packaging, transitives, constraints, artifacts, sources, capabilities)
    }

    private fun EffPom.toResolvedNode(): ResolvedNode = ResolvedNode(
        packaging = packaging,
        // A `<relocation>` is followed by prepending the moved-to coordinate as a compile edge: the stub keeps
        // its (usually artifact-less `pom`) identity while its whole new closure joins the classpath — e.g.
        // com.itextpdf:itext7-core relocates to :itext-core, whose aggregator pom pulls the real kernel/io/… jars.
        transitives = listOfNotNull(relocation?.let { ChildDep(it.group, it.name, it.version, null, emptySet(), "jar") }) +
            dependencies.filter { it.isTransitivelyIncluded() }
                .map { ChildDep(it.groupId, it.artifactId, it.version?.ifBlank { null }, null, it.exclusions, it.type, it.classifier?.ifBlank { null }) },
        constraints = emptyList(),
        artifacts = emptyList(),   // no GMM → fetch by the default packaging-based URL
        sources = null,
        capabilities = listOf(GmmCapability(coordinate.group, coordinate.name, coordinate.version)),  // implicit only
    )

    /** Whether [name] is a variant's primary jar/aar (not a `-sources`/`-javadoc` companion). */
    private fun isPrimaryArtifact(name: String): Boolean {
        val lower = name.lowercase()
        if (!lower.endsWith(".jar") && !lower.endsWith(".aar")) return false
        return !lower.endsWith("-sources.jar") && !lower.endsWith("-javadoc.jar")
    }

    /** The url of a sources jar from a GMM sources variant (docstype=sources, JVM/android, real not fake),
     *  preferring the android variant. Null when the module publishes none → fall back to the classifier guess. */
    private fun findSourcesFile(gmm: GradleModule): String? {
        val v = gmm.variants.filter {
            val a = it.attributes
            a["org.gradle.docstype"] == "sources" &&
                a["org.jetbrains.kotlin.platform.type"].let { p -> p == null || p == "androidJvm" || p == "jvm" }
        }.maxByOrNull { v -> if (v.attributes["org.jetbrains.kotlin.platform.type"] == "androidJvm") 2 else 1 }
        return v?.files?.firstOrNull { it.url.endsWith(".jar", ignoreCase = true) }?.url
    }

    /** Maven-layout relative path for an explicit file name under [coord]'s directory. */
    private fun relForFile(coord: Coordinate, fileName: String): String =
        "${coord.group.replace('.', '/')}/${coord.name}/${coord.version}/$fileName"

    /**
     * Reduce a Maven version *specification* to a single concrete version this resolver can fetch, WITHOUT
     * consulting the network. A plain version (`1.9.3`) passes through. A hard-pin (`[1.9.3]`, how AndroidX
     * pins every same-group dependency) becomes `1.9.3`; a genuine range collapses to its lower bound (else
     * upper). This is the offline fallback for [selectVersion], which prefers the newest *published* version
     * inside the range. Without either, `[1.9.3]` is treated as a literal version, its POM URL 404s, and the
     * whole subtree (e.g. `androidx.activity:activity`, which carries `ComponentActivity`) is silently dropped.
     */
    private fun normalizeVersion(raw: String?): String? {
        val v = raw?.trim()?.ifBlank { null } ?: return null
        if (v.first() != '[' && v.first() != '(') return v
        val inner = v.trim('[', ']', '(', ')', ' ')
        if (inner.isEmpty()) return null
        if (!inner.contains(',')) return inner          // hard pin: [V]
        val (lower, upper) = inner.split(',', limit = 2).let { it[0].trim() to it.getOrElse(1) { "" }.trim() }
        return lower.ifBlank { upper.ifBlank { null } }
    }

    /**
     * Pick the concrete version to resolve for a `group:name` edge whose declared version may be a RANGE.
     *
     * Maven and Gradle both resolve a range to the NEWEST published version inside it; taking the lower bound
     * (what [normalizeVersion] alone does) silently downgrades the edge to the oldest version the publisher
     * ever allowed. OneSignal declares every external dependency this way (`androidx.appcompat:appcompat`
     * as `[1.0.0, 1.3.99]`, `com.google.firebase:firebase-messaging` as `[21.0.0, 23.4.99]`), so the lower
     * bound would pull an eight-year-old AppCompat into a modern app.
     *
     * So: a range is matched against the artifact's published versions ([publishedVersions], read from each
     * repo's `maven-metadata.xml`) and the newest STABLE version inside it wins (a prerelease only if the
     * range admits nothing else). When the index is unreachable (offline) or lists nothing in range, fall
     * back to Gradle Module Metadata's companion [prefers], the version the publisher actually expects,
     * and finally to [normalizeVersion]'s bound, so resolution degrades instead of dropping the edge.
     */
    private fun selectVersion(
        group: String, name: String, raw: String?, repos: List<Repository>, prefers: String? = null,
    ): String? {
        val spec = raw?.trim()?.ifBlank { null }
            ?: return prefers?.trim()?.ifBlank { null }?.let { normalizeVersion(it) }
        if (spec.first() != '[' && spec.first() != '(') return spec        // already concrete
        // A hard pin (`[V]`) is already an exact answer and outranks any `prefers`; only a genuine range
        // needs resolving, and only IT may fall back to what the publisher prefers.
        val range = VersionRange.parse(spec) ?: return normalizeVersion(spec)
        val fallback = normalizeVersion(prefers) ?: normalizeVersion(spec)
        val key = "$group:$name:$spec"
        rangeCache[key]?.let { return it.value }
        val inRange = publishedVersions(group, name, repos).filter { range.contains(it) }
        val picked = MavenVersion.newest(inRange.filter { '-' !in it }.ifEmpty { inRange }) ?: fallback
        if (picked != null) log.info("range $group:$name $spec -> $picked")
        rangeCache[key] = Memo(picked)
        return picked
    }

    /**
     * The versions `group:name` publishes, merged across [repos] (unordered). Session-cached per artifact;
     * an empty result is NOT cached, so a transient network failure doesn't pin every range in the graph to
     * its lower bound for the rest of the session. Unlike [availableVersions] (the UI version picker) this
     * is a plain blocking read: the resolver's graph walk is already off the main thread.
     */
    private fun publishedVersions(group: String, name: String, repos: List<Repository>): List<String> {
        val ga = GA(group, name)
        versionIndex[ga]?.let { return it }
        return fetchVersionIndex(group, name, repos).also { if (it.isNotEmpty()) versionIndex[ga] = it }
    }

    /** A parsed Maven version range: `[1.0,2.0)`, `[1.0,)`, `(,2.0]`. A `[V]` hard pin is NOT a range. */
    private data class VersionRange(
        val lower: String?, val lowerInclusive: Boolean,
        val upper: String?, val upperInclusive: Boolean,
    ) {
        fun contains(v: String): Boolean {
            lower?.let {
                val c = MavenVersion.compare(v, it)
                if (c < 0 || (c == 0 && !lowerInclusive)) return false
            }
            upper?.let {
                val c = MavenVersion.compare(v, it)
                if (c > 0 || (c == 0 && !upperInclusive)) return false
            }
            return true
        }

        companion object {
            fun parse(spec: String): VersionRange? {
                val s = spec.trim()
                if (s.length < 3) return null
                val lowerInclusive = when (s.first()) { '[' -> true; '(' -> false; else -> return null }
                val upperInclusive = when (s.last()) { ']' -> true; ')' -> false; else -> return null }
                val inner = s.substring(1, s.length - 1)
                if (',' !in inner) return null      // `[V]` hard pin: a single version, not a range
                val (lo, hi) = inner.split(',', limit = 2).let { it[0].trim() to it[1].trim() }
                if (lo.isBlank() && hi.isBlank()) return null
                return VersionRange(lo.ifBlank { null }, lowerInclusive, hi.ifBlank { null }, upperInclusive)
            }
        }
    }

    private fun parseRawPom(coord: Coordinate, repos: List<Repository>): RawPom? {
        val bytes = fetchBytes(cache.relativePath(coord, "pom"), reposFor(coord, repos)) ?: return null
        return runCatching { PomParser.parse(bytes) }.getOrNull()
    }

    // --- download helpers ----------------------------------------------------------------------

    /**
     * Returns the cached path for an artifact, fetching it if absent. Null when no repo carries it. Unlike
     * the POM path ([fetchBytes]), the bytes stream socket → disk (never resident in heap) — jars/aars are
     * large and many download in parallel.
     */
    /** The outcome of [fetchArtifact]: the cached path plus whether it was just downloaded ([fromNetwork]) or
     *  already on disk — so the resolver only reports "Downloading…" for real network work (honest progress). */
    private data class ArtifactFetch(val path: String, val fromNetwork: Boolean)

    private fun fetchArtifact(
        coord: Coordinate, ext: String, repos: List<Repository>, classifier: String? = null,
        onBytes: (Long, Long) -> Unit = { _, _ -> },
    ): ArtifactFetch? =
        fetchRel(coord, cache.relativePath(coord, ext, classifier), repos, onBytes)

    /**
     * Fetch the artifact at an explicit Maven-layout [rel]ative path (cache-first, then each repo), streaming
     * socket → disk. [coord] only orders the repos ([reposFor]) — the path is taken verbatim, so a GMM
     * variant override can fetch a file whose name/coordinate differs from the requesting coordinate.
     */
    private fun fetchRel(
        coord: Coordinate, rel: String, repos: List<Repository>,
        onBytes: (Long, Long) -> Unit = { _, _ -> },
    ): ArtifactFetch? {
        if (cache.exists(rel)) return ArtifactFetch(cache.fileFor(rel), fromNetwork = false)
        // A recent confirmed 404 (e.g. a library with no -sources.jar) — don't re-probe the network for it. A
        // snapshot is probed again: older versions asked for its plain `-SNAPSHOT` name and recorded that miss.
        val snapshot = MavenSnapshots.isSnapshot(rel)
        if (!snapshot && cache.isKnownMissing(rel)) return null
        val ordered = reposFor(coord, repos)
        var transient = false
        val path = cache.writeStreaming(rel) { tmp ->
            ordered.any { repo ->
                val url = repo.url.removeSuffix("/") + "/" + remoteRel(repo, rel)
                log.debug("GET jar: $url")
                val outcome = runCatching { fetcher.fetchTo(url, tmp, onBytes) }
                // A thrown error (not a 404, which returns false) is the real "why it failed": host
                // unreachable, TLS, timeout, a 5xx. Log it so an on-device resolution failure is diagnosable.
                outcome.exceptionOrNull()?.let { transient = true; log.warn("download failed: $url (${it::class.simpleName}: ${it.message})") }
                outcome.getOrDefault(false)
            }
        }
        if (path != null) return ArtifactFetch(path, fromNetwork = true)
        // No repo carried it. A clean miss (404 everywhere, no transient error) is genuinely absent → remember
        // it so the next open skips the network; a transient failure is NOT recorded (it may succeed online).
        if (!transient && !snapshot) cache.recordMissing(rel)
        return null
    }

    /**
     * Order [repos] by where [coord] most likely lives, so the first probe is usually a hit instead of a
     * wasted 404. AndroidX / Google / Firebase artifacts only exist on Google Maven — trying Maven Central
     * first for the whole Compose graph burns one round-trip per artifact. Stable: a non-Google coordinate
     * keeps the caller's order. The fallthrough still tries every repo, so nothing becomes unresolvable.
     */
    private fun reposFor(coord: Coordinate, repos: List<Repository>): List<Repository> {
        val g = coord.group
        val googleHosted = g.startsWith("androidx.") || g.startsWith("com.android") ||
            g.startsWith("com.google.android") || g.startsWith("com.google.firebase")
        if (!googleHosted) return repos
        return repos.sortedByDescending { it.url.contains("dl.google.com") }   // stable: Google repos move to front
    }

    /** Cache-first byte fetch of a Maven-layout [rel]ative path: try the disk store, then each repo. */
    private fun fetchBytes(rel: String, repos: List<Repository>): ByteArray? {
        cache.read(rel)?.let { return it }
        val snapshot = MavenSnapshots.isSnapshot(rel)
        // A recent 404 (e.g. an absent parent POM): don't re-probe. Not for a snapshot, which a version that read
        // its plain `-SNAPSHOT` name recorded as missing everywhere.
        if (!snapshot && cache.isKnownMissing(rel)) return null
        var transient = false
        for (repo in repos) {
            val url = repo.url.removeSuffix("/") + "/" + remoteRel(repo, rel)
            log.debug("GET pom: $url")
            val outcome = runCatching { fetcher.fetch(url) }
            // A thrown error (not a 404, which returns null) is the real cause of an unresolvable POM:
            // host unreachable, TLS, timeout, a 5xx. Log it so an on-device failure is diagnosable.
            outcome.exceptionOrNull()?.let { transient = true; log.warn("POM fetch failed: $url (${it::class.simpleName}: ${it.message})") }
            val bytes = outcome.getOrNull()
            if (bytes != null) { cache.write(rel, bytes); return bytes }
        }
        // Confirmed absent across every repo (and no transient error) → remember the miss; a transient failure
        // is left unrecorded so it's retried online.
        if (!transient && !snapshot) cache.recordMissing(rel)
        return null
    }

    /**
     * [rel] as [repo] names it: a `-SNAPSHOT` file under the timestamped name the version directory's
     * `maven-metadata.xml` gives it, anything else (and a snapshot the repository keeps under its plain name)
     * as it is.
     */
    private fun remoteRel(repo: Repository, rel: String): String {
        val dir = MavenSnapshots.snapshotDir(rel) ?: return rel
        val base = repo.url.removeSuffix("/")
        val metadata = snapshotMetadata.getOrPut("$base/$dir") {
            Memo(runCatching { fetcher.fetch("$base/$dir/maven-metadata.xml") }.getOrNull()?.decodeToString())
        }.value ?: return rel
        return MavenSnapshots.remoteRel(rel, metadata) ?: rel
    }

    /** The class root for a downloaded [artifact]: an AAR is exploded to its `classes.jar`; a jar is itself. */
    private fun classRootOf(kind: ArtifactKind, coord: Coordinate, artifact: String): VirtualFile {
        if (kind != ArtifactKind.AAR) return fileFor(artifact)
        // Null means this platform has no AAR reader. Throwing rather than returning is deliberate: the
        // caller already treats an unusable artifact as this one coordinate being unresolved (logged, the
        // rest of the graph unaffected), which is exactly the right outcome and the only one it has a
        // channel for.
        val classes = explodeAar(artifact, cache.explodedDir(coord))
            ?: error("no .aar reader on this platform, so $coord contributes no classes")
        return fileFor(classes)
    }

    private data class Req(val coord: Coordinate, val exclusions: Set<GA>, val direct: Boolean)

    /** Result of one parallel download slot: a resolved artifact, or a coord whose artifact [failed] to fetch
     *  (any such failure — direct or transitive — is surfaced as unresolved, never silently dropped). */
    private data class DownloadOutcome(val coord: Coordinate, val artifact: ResolvedArtifact?, val failed: Boolean)

    private companion object {
        const val MAX_NODES = 4000

        /** Why a `pom`-packaged, dependency-less declaration adds nothing, and what to do about it. Such a
         *  module publishes its real files under Maven CLASSIFIERS (`gdx-platform` ships one jar per ABI and
         *  no main jar), which the four-part coordinate addresses. */
        const val ARTIFACTLESS_REASON =
            "This module publishes no artifact of its own (packaging is 'pom') and declares no dependencies, " +
                "so it adds nothing to the classpath. Modules like this publish their files under Maven " +
                "classifiers: declare the one you need as group:name:version:classifier. Android native " +
                "libraries belong in the 'natives' configuration."

        /** A `<version>X</version>` entry in `maven-metadata.xml`. */
        val METADATA_VERSION = Regex("<version>([^<]+)</version>")

        /**
         * Version-alignment groups (Gradle BOM / `kotlin-bom`-style alignment). Every member of a group
         * present in the graph resolves to ONE shared version: the newest requested across the group. This
         * is the POM-only equivalent of the Gradle Module Metadata *capability* the published `.module`
         * files carry (which a pure-POM resolver never sees).
         *
         * The load-bearing case is the Kotlin stdlib family. As of Kotlin 1.8.0 the contents of
         * `kotlin-stdlib-jdk7`/`-jdk8` were folded into the main `kotlin-stdlib` artifact (the jdk7/jdk8
         * modules became near-empty shims). So a graph that mixes `kotlin-stdlib:1.8.x` (which now carries
         * `kotlin.collections.jdk8.CollectionsJDK8Kt`) with an older `kotlin-stdlib-jdk8:1.6.x` (which still
         * carries it) defines that class twice — harmless on the JVM (first-on-classpath wins) but FATAL to
         * D8/R8, which abort on a type defined more than once. These are DISTINCT artifacts (different
         * `group:name`), so plain newest-wins per-coordinate dedup can't collapse them. Aligning the family
         * to a single version does: at any one version exactly one member carries the class.
         */
        val ALIGNMENT_GROUPS: List<Set<GA>> = listOf(
            setOf(
                GA("org.jetbrains.kotlin", "kotlin-stdlib"),
                GA("org.jetbrains.kotlin", "kotlin-stdlib-jdk7"),
                GA("org.jetbrains.kotlin", "kotlin-stdlib-jdk8"),
                GA("org.jetbrains.kotlin", "kotlin-stdlib-common"),
            ),
        )

        /**
         * KMP metadata-only modules that must NOT be fetched as JVM artifacts. `kotlin-stdlib-common` carries
         * only common-module metadata (no JVM bytecode); since Kotlin 1.9.20 it is published through Gradle
         * Module Metadata / a `.klib`, not a plain `.jar`, so a POM-only JVM resolve (e.g. of
         * kotlinx-serialization) pulls it transitively and then 404s fetching `kotlin-stdlib-common-<v>.jar` —
         * surfacing as an unresolved dependency. On a JVM/Android classpath the platform `kotlin-stdlib` (here,
         * the IDE's injected bundled stdlib) provides the real classes, so this module is redundant: prune it
         * from the graph rather than fetch it or flag it unresolved.
         */
        val METADATA_ONLY_MODULES: Set<GA> = setOf(GA("org.jetbrains.kotlin", "kotlin-stdlib-common"))
    }
}

private val Coordinate.ga: GA get() = GA(group, name)

private fun PomDependency.isTransitivelyIncluded(): Boolean {
    val effective = scope ?: "compile"   // declared by neither the entry nor dependencyManagement
    return !optional && (effective.equals("compile", true) || effective.equals("runtime", true))
}

private fun GA.excludedBy(exclusions: Set<GA>): Boolean = exclusions.any {
    (it.group == "*" || it.group == group) && (it.name == "*" || it.name == name)
}

/** Version of the AAR-explosion layout written into each exploded dir's `.extracted` marker. Bump whenever
 *  [MavenDependencyResolver.extractClassesJar] changes WHAT it lays down (e.g. the res/assets/jni unpacking
 *  added after the initial classes.jar-only explosion), so a dir left by an older build is treated as stale
 *  and re-extracted instead of reused missing its `res/`. Folded into the dependency-reconcile fingerprint so
 *  a bump forces a one-time re-resolve that heals existing caches on the next open.
 *
 *  5: `baseline-prof.txt` is unpacked too, for release builds' Baseline Profile.
 *  6: `proguard.txt` is unpacked too: a minified build ran R8 without any Maven AAR's consumer keep rules.
 *  7: an AAR's `libs/` jars are merged into its `classes.jar`: their classes were in no build at all. */
const val AAR_EXPLODE_VERSION = "7"

/**
 * Version of the resolved GRAPH's semantics. Bump whenever a resolver change makes the same declared set
 * resolve to a different closure, so projects resolved by the old rules re-walk once instead of keeping a
 * stale graph. Folded into the dependency-reconcile fingerprint beside [AAR_EXPLODE_VERSION], but separate
 * from it on purpose: this re-runs only the walk, where bumping the explosion version also re-extracts every
 * cached AAR.
 *
 * 2 (the first bump; every graph resolved before this constant existed is a 1):
 * `<dependencyManagement>`'s `<scope>` is honoured. A `<dependency>` that declares no scope of its own
 * takes the managed one, so a managed `provided`/`test` entry (com.google.zxing:android-core's
 * `com.google.android:android`, a 2012 API-16 android.jar plus the seven legacy jars behind it)
 * stops resolving as `compile` onto the classpath.
 *
 * 3: a build variant's declaration (`releaseImplementation`) is partitioned against its own variant only
 * ([DependencyPartition]). Two variant declarations sharing a transitive used to give it to the first, so the
 * other variant's build had it on no classpath at all (a Flutter app's release embedding without AndroidX).
 */
const val RESOLVER_GRAPH_VERSION = "3"

/** A search hit with what ranking needs beyond the coordinate: when it was last published (0 when unknown). */
internal data class RankedHit(val candidate: ArtifactCandidate, val publishedAt: Long)

/** A query that could be an artifact id on its own (no group, no version): what gets the exact-name search. */
private val BARE_ARTIFACT_NAME = Regex("[A-Za-z0-9][A-Za-z0-9_-]+")

/** Rows asked for in the exact-name search; a common name has dozens of same-named forks to rank among. */
private const val EXACT_NAME_ROWS = 100

/**
 * Publishers whose artifact is the one people mean when they type its name: a same-named artifact from one of
 * these outranks forks and repackagings. Kept to long-standing, widely used publishers; a group matches an
 * entry equal to it or under it.
 */
private val WELL_KNOWN_PUBLISHERS = listOf(
    "androidx", "com.android", "com.google", "org.jetbrains", "io.ktor", "app.cash", "com.squareup",
    "com.jakewharton", "com.github.bumptech", "io.coil-kt", "com.airbnb", "io.insert-koin", "io.reactivex",
    "junit", "org.junit", "org.mockito", "io.mockk", "org.robolectric", "org.hamcrest", "org.assertj",
    "io.kotest", "org.apache", "commons-io", "commons-codec", "commons-lang", "com.fasterxml", "org.slf4j",
    "ch.qos", "org.jsoup", "org.json", "org.greenrobot", "com.facebook", "io.realm", "io.grpc", "io.netty",
    "org.projectlombok", "org.xerial", "org.yaml", "org.bouncycastle", "io.jsonwebtoken", "com.auth0",
    "com.github.ben-manes", "com.github.PhilJay", "com.patrykandpatrick", "org.lwjgl", "com.badlogicgames",
    "io.sentry", "com.microsoft", "software.amazon", "com.amazonaws", "org.springframework", "org.hibernate",
    "org.postgresql", "com.mysql", "com.h2database", "com.journeyapps", "org.ow2", "io.arrow-kt",
)

private fun isWellKnownPublisher(group: String): Boolean =
    WELL_KNOWN_PUBLISHERS.any { group == it || group.startsWith("$it.") }

/**
 * Orders search hits so the library a person means comes first. By how well the name matches [query] (the
 * artifact id equal to it AND a group segment starting with it, as in `com.google.code.gson:gson`; then the id
 * alone; then an id starting with it under such a group; an id starting with it; a group segment alone), with a
 * [WELL_KNOWN_PUBLISHERS] match on name or group lifted above everything else, then the most recently
 * published first (`com.squareup.okhttp3` over the abandoned `com.squareup.okhttp`). Ties keep the indexes'
 * own order. Not a bare name (`group:name`, a dotted group), the indexes' order already answers it.
 */
internal fun rankSearchHits(query: String, hits: List<RankedHit>): List<ArtifactCandidate> {
    val q = query.trim().lowercase()
    if (!BARE_ARTIFACT_NAME.matches(q)) return hits.map { it.candidate }
    fun matchClass(h: RankedHit): Int {
        val name = h.candidate.coordinate.name.lowercase()
        val segment = h.candidate.coordinate.group.lowercase().split('.', '-').any { it.startsWith(q) }
        return when {
            name == q && segment -> 0
            name == q -> 1
            segment && name.startsWith(q) -> 2
            name.startsWith(q) -> 3
            segment -> 4
            else -> 5
        }
    }
    return hits.withIndex().sortedWith(
        compareBy<IndexedValue<RankedHit>>(
            { if (matchClass(it.value) < 5 && isWellKnownPublisher(it.value.candidate.coordinate.group)) 0 else 1 },
            { matchClass(it.value) },
            { -it.value.publishedAt },
            { it.index },
        ),
    ).map { it.value.candidate }
}

/**
 * Maven Central's search hosts, in the order [MavenDependencyResolver] tries them.
 *
 * `central.sonatype.com` first: it is the current host, and the legacy `search.maven.org` throttles a normal
 * amount of picker traffic into silence — not a 429, but a socket that never answers — which is how
 * `org.mozilla:rhino` and `rhino-android` came to be unfindable in a project where the androidx searches
 * (served by Google's index) kept working. The legacy host stays as a fallback: it carries the same data, and
 * two hosts that have to fail before the picker goes quiet is better than one.
 */
val MAVEN_CENTRAL_SEARCH_HOSTS: List<String> = listOf(
    "https://central.sonatype.com/solrsearch/select",
    "https://search.maven.org/solrsearch/select",
)

/** How long ONE search host gets to answer before the next is tried. The fetcher's own read timeout is
 *  sized for downloading artifacts, which is far too long to leave a picker waiting on a hung index. */
private const val SEARCH_TIMEOUT_MS = 8_000L

/** Base URL of Google's Maven repo — the home of every `androidx.*` / `com.google.android.*` artifact. */
const val GOOGLE_MAVEN_BASE = "https://dl.google.com/android/maven2"

/** At most this many matching groups are drilled into per Google Maven search (bounds the group-index I/O). */
private const val MAX_GOOGLE_GROUPS = 12

/** A `master-index.xml` group entry: a self-closing `<group.id/>` (the `<metadata>` root is not self-closing). */
private val GOOGLE_GROUP_ENTRY = Regex("<([A-Za-z0-9_.-]+)\\s*/>")

/** A `group-index.xml` artifact entry: `<artifact versions="1.0.0,1.1.0,..."/>`. */
private val GOOGLE_ARTIFACT_ENTRY = Regex("<([A-Za-z0-9_.-]+)\\s+versions=\"([^\"]*)\"\\s*/?>")

/** A POM's `<packaging>` element. */
private val GOOGLE_PACKAGING = Regex("<packaging>\\s*([^<]+?)\\s*</packaging>")

/** The two repositories almost every Android/Java dependency lives in: Maven Central and Google Maven. */
val DEFAULT_REPOSITORIES = listOf(
    Repository("Maven Central", "https://repo1.maven.org/maven2"),
    Repository("Google", GOOGLE_MAVEN_BASE),
)

/**
 * Explode the `.aar` at [aar] into [dir], returning the path of its `classes.jar`, or null where this
 * platform has no reader for one.
 *
 * An AAR is a zip holding a zip, and unpacking it is the one part of resolution that is not "turn a
 * coordinate into a URL and write the answer to disk". It is also the one part that means nothing off
 * Android: an `.aar` carries Android resources and an Android manifest, and a platform with no Android
 * build has nothing to do with either. So this is where the resolver stops being platform-free, and it
 * stops here rather than higher up — a JVM/ART host resolves AndroidX exactly as before, and a host
 * without an AAR reader still resolves every plain `.jar` in the same graph.
 */
internal expect fun explodeAar(aar: String, dir: String): String?

/**
 * Percent-encode [value] for a query string.
 *
 * `URLEncoder` is a JVM class and this is the only place the resolver needs one: the artifact-search query
 * a user typed. Unreserved characters (RFC 3986) pass through, a space becomes `+` as a query component's
 * encoding demands, and everything else goes out as its UTF-8 bytes in hex.
 */
internal fun percentEncode(value: String): String = buildString {
    for (byte in value.encodeToByteArray()) {
        val c = byte.toInt().toChar()
        when {
            c.isLetterOrDigit() && c.code < 0x80 -> append(c)
            c == '-' || c == '_' || c == '.' || c == '~' -> append(c)
            c == ' ' -> append('+')
            else -> {
                val v = byte.toInt() and 0xFF
                append('%').append(HEX[v shr 4]).append(HEX[v and 0xF])
            }
        }
    }
}

private const val HEX = "0123456789ABCDEF"

/**
 * A memoized answer that may be "there is none".
 *
 * The resolver caches absences as hard as it caches hits — a coordinate with no `.pom`, or no `.module`,
 * must not be re-probed on every edge that reaches it — and a plain map cannot tell "absent" from "not
 * asked yet". `java.util.Optional` is what this used to be.
 */
internal class Memo<T : Any>(val value: T?)
