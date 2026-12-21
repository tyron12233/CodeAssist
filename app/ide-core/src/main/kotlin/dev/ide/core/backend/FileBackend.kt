package dev.ide.core.backend

import dev.ide.core.BackendContext
import dev.ide.core.TreeRootInfo
import dev.ide.model.ContentRole
import dev.ide.model.PlatformKind
import dev.ide.model.IconTarget
import dev.ide.model.Module
import dev.ide.ui.backend.FileService
import dev.ide.ui.backend.NodeKind
import dev.ide.ui.backend.PackageSegment
import dev.ide.ui.backend.TreeNode
import dev.ide.ui.backend.TreeViewMode
import dev.ide.ui.backend.UiConflictChoice
import dev.ide.ui.backend.UiDeleteResult
import dev.ide.ui.backend.UiDirEntry
import dev.ide.ui.backend.UiTransferItem
import dev.ide.ui.backend.UiTransferKind
import dev.ide.ui.backend.UiTransferResult
import dev.ide.ui.backend.UiUndoResult
import dev.ide.core.ConflictChoice
import dev.ide.ui.backend.UiNewFileTemplate
import dev.ide.ui.backend.UiRenameResult
import dev.ide.ui.backend.UiSourceRootRole
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.stream.Collectors
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/** Above this size a file is treated as too big to open as editor text (see [FileBackend.readFile]). */
private const val MAX_TEXT_BYTES = 5_000_000L

/** [FileService] over the engine: the workspace tree (curated + raw views) and file/directory operations.
 *  Tree-changing mutations bump the file-system epoch via [BackendContext.bumpFileSystemEpoch]. */
internal class FileBackend(private val ctx: BackendContext) : FileService {

    override val fileSystemEpoch: StateFlow<Int> get() = ctx.fileSystemEpoch

    override fun fileTree(mode: TreeViewMode): TreeNode {
        // Picker-safe: with no project open (the lazy-start path), the engine-backed tree builders would hit
        // the non-null `services` accessor. Hand back an empty root so the shared UI state can be constructed
        // before a project is opened; it is rebuilt for real once `openProject` bumps the epoch.
        if (ctx.servicesOrNull == null) return emptyTree()
        return try {
            when (mode) {
                TreeViewMode.Project -> projectTree()
                TreeViewMode.AllFiles -> allFilesTree()
            }
        } catch (e: IllegalStateException) {
            // The tree is built off the main thread, and closing the project mid-walk makes the next
            // `ctx.services` read throw "No project is open" (seen in the field from IdeUiState.loadTree). There
            // is no tree to show then; anything else is a real failure and still propagates.
            if (ctx.servicesOrNull == null) emptyTree() else throw e
        }
    }

    private fun emptyTree() = TreeNode(id = "empty", name = "", kind = NodeKind.Workspace, filePath = null, iconId = "module")

    // File-tree expansion is remembered per project + view mode in the project's generic settings store
    // (`.platform/settings.properties`), keyed by the stable path-based TreeNode ids. Empty stored value =
    // "user collapsed everything" (a real state); absent key = "never persisted" → null → caller defaults.
    // `v2`: the tree stopped flattening source roots and folder chains, so the rows the old ids named are gone
    // (`src`, `main` are rows of their own now). Starting from the defaults opens the way down to the sources;
    // the old set would reopen with those new folders closed and the sources out of sight.
    private fun treeStateKey(mode: TreeViewMode) = "tree.expanded.v2.${mode.name}"

    override fun expandedTreeState(mode: TreeViewMode): List<String>? {
        val raw = ctx.servicesOrNull?.projectPref(treeStateKey(mode)) ?: return null
        return raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
    }

    override fun saveExpandedTreeState(mode: TreeViewMode, ids: List<String>) {
        ctx.servicesOrNull?.setProjectPref(treeStateKey(mode), ids.joinToString("\n"))
    }

    /** module-root dir → module name, for surfacing `module.toml` as a "open module settings" node. */
    private fun moduleRoots(): Map<Path, String> =
        ctx.services.modules().mapNotNull { m -> ctx.services.moduleRoot(m)?.let { it.normalize() to m.name } }.toMap()

    /** Curated module view: manifest + code/res/assets roots, plus each module's root config files, then the
     *  workspace root's own files (a top-level README/LICENSE/config). Falls back to the raw tree for a
     *  project with no modules, which has nothing to curate. */
    private fun projectTree(): TreeNode {
        val root = ctx.services.workspaceRoot
        // Nothing to curate without modules, and the curated view would show only the root's loose files:
        // a project adopted from an unrecognized folder (a clone) would look almost empty while its sources
        // sit one directory down. Show the real tree instead, which is what the user came for.
        if (ctx.services.modules().isEmpty()) return allFilesTree()
        val moduleDirs = ctx.services.modules().mapNotNull { ctx.services.moduleRoot(it)?.normalize() }.toSet()
        // Directories the view draws as something else (a module, a content root): never listed as plain folders.
        val claimed = HashSet<Path>().apply {
            moduleDirs.forEach { add(pathKey(it)) }
            ctx.services.modules().forEach { m -> ctx.services.treeRootsDetailed(m).forEach { add(pathKey(it.path)) } }
        }
        val moduleNodes = ctx.services.modules().sortedBy { it.name }.map { module ->
            val moduleDir = ctx.services.moduleRoot(module)
            val moduleDirKey = moduleDir?.let(::pathKey)
            val children = ArrayList<TreeNode>()
            // Code/resources/assets roots. Two roles declared on one directory draw it once, as the role that
            // ranks first (sources before resources, res and assets).
            val roots = ctx.services.treeRootsDetailed(module)
                .filter { Files.isDirectory(it.path) }
                .sortedWith(compareBy({ it.roles.rootRank() }, { it.path.toString() }))
                .distinctBy { pathKey(it.path) }
            // A root that IS the module's directory (a language with no source folder: the project folder is
            // the source root) gets no node of its own. The module node already stands for that directory, so
            // its folders and files are listed straight under it, once.
            val (inPlace, others) = roots.partition { pathKey(it.path) == moduleDirKey }
            val (nested, outside) = others.partition { moduleDirKey != null && pathKey(it.path).startsWith(moduleDirKey) }
            // A root outside the module's directory (sources shared from elsewhere) has no folder to nest under,
            // so it hangs off the module, as IntelliJ draws an extra content root.
            outside.forEach { info -> children.add(sourceRootNode(info, module)) }
            // The directories drawn on the way down to a root; the build outputs land in `build/` when it is one.
            val walked = HashSet<Path>()
            val buildDir = moduleDirKey?.resolve("build")
            val moduleAsRoot = inPlace.firstOrNull()
            if (moduleDirKey != null && moduleAsRoot != null) {
                // The roots inside this one get the folders that lead to them; the rest of the directory is the
                // root's own listing, minus those folders and `build/`, which the build outputs cover.
                val toRoots = rootPathDirs(moduleDirKey, nested, module, buildDir, excluded = false, walked, claimed)
                val drawn = toRoots.mapNotNullTo(HashSet()) { n -> n.dirPath?.let { pathKey(Paths.get(it)) } }
                buildDir?.let { drawn.add(it) }
                val listing = rootChildren(moduleAsRoot, module).filterNot { n ->
                    n.kind != NodeKind.File && n.dirPath?.let { topDirUnder(moduleDirKey, it) in drawn } == true
                }
                children.addAll((toRoots + listing.filter { it.kind != NodeKind.File }).sortedBy { it.name })
                children.addAll(listing.filter { it.kind == NodeKind.File })
            } else if (moduleDirKey != null) {
                // Real nested folders, as in IntelliJ's Project view: `src ▸ main ▸ kotlin`, with `test ▸ java`
                // beside `main`. Only the folders that lead to a root are drawn; the module's own files (module.toml,
                // build scripts, README) follow, and `module.toml` opens the Module Settings editor.
                val toRoots = rootPathDirs(moduleDirKey, nested, module, buildDir, excluded = false, walked, claimed)
                // The output folders the module declares (`bin/`, `obj/`) that no root above already draws.
                val drawn = toRoots.mapNotNullTo(HashSet()) { n -> n.dirPath?.let { pathKey(Paths.get(it)) } }
                val outputs = declaredOutputDirs(module)
                    .filter { dir -> pathKey(dir) !in drawn && roots.none { pathKey(dir).startsWith(pathKey(it.path)) } }
                    .map { excludedDirNode(it) }
                // Every other folder in the module (`libs/`, one the user just made), as IntelliJ lists it. `build/`
                // is left to the build-outputs node below.
                outputs.forEach { n -> n.dirPath?.let { drawn.add(pathKey(Paths.get(it))) } }
                buildDir?.let { drawn.add(it) }
                val plain = plainDirs(moduleDirKey, module, claimed, skip = drawn)
                children.addAll((toRoots + outputs + plain).sortedBy { it.name })
                children.addAll(moduleRootFiles(moduleDirKey, module))
            }
            // An Android manifest in a folder the tree does not draw (a custom location) is still surfaced.
            ctx.services.manifestPath(module)?.takeIf { Files.isRegularFile(it) }
                ?.takeIf { mf -> mf.parent?.let(::pathKey).let { it != moduleDirKey && it !in walked } }
                ?.let { mf -> children.add(0, fileNode(mf, module)) }
            // A curated, dimmed "build outputs" node (APK/AAB/jar/mapping) at the bottom, like Studio's, so the
            // user can locate and export the artifacts without leaving the project view. When `build/` is drawn
            // already (a generated root lives in it), they are listed in that folder instead.
            if (buildDir == null || buildDir !in walked) buildOutputsNode(module)?.let { children.add(it) }
            TreeNode(
                id = "module:${module.name}",
                name = module.name,
                kind = NodeKind.Module,
                filePath = null,
                iconId = ctx.services.iconFor(IconTarget.ModuleNode(module)) ?: "module",
                children = children,
                // The module node itself opens its settings (the touch path; the gear icon is hover-only).
                moduleConfigName = module.name,
                dirPath = moduleDir?.toString(),
            )
        }
        // Files directly at the workspace root (README, LICENSE, top-level config) that aren't already shown
        // as a module's own root files — so a top-level README/doc is visible in the curated view, not only
        // under All Files. Skipped when a module IS the workspace root (its `moduleRootFiles` covers them).
        val rootIsModule = root.normalize() in moduleDirs
        val rootFiles = if (rootIsModule) emptyList()
        else childPartition(root).second.map { fileNode(it, ctx.services.moduleForFile(it)) }
        // Likewise the workspace root's own folders that are not modules (`docs/`, one the user just made).
        val rootDirs = if (rootIsModule) emptyList() else plainDirs(pathKey(root), null, claimed)
        return TreeNode(
            id = "workspace",
            name = root.fileName?.toString() ?: "workspace",
            kind = NodeKind.Workspace,
            filePath = null,
            iconId = "workspace",
            children = moduleNodes + rootDirs + rootFiles,
            dirPath = root.toString(),
        )
    }

    /**
     * The folders directly in [dir] that are, or lead down to, one of [roots] (each strictly below [dir]): a root
     * is drawn as itself, named by its own directory, and any other folder as a real folder holding its files and
     * the next folders down. Nothing here is compacted; IntelliJ only compacts packages inside a source root.
     * A folder in [buildDir] or any other output folder is dimmed as output, and `build/` itself also lists the
     * module's build outputs. Every folder drawn on the way is added to [walked].
     */
    private fun rootPathDirs(
        dir: Path,
        roots: List<TreeRootInfo>,
        module: Module,
        buildDir: Path?,
        excluded: Boolean,
        walked: MutableSet<Path>,
        claimed: Set<Path>,
    ): List<TreeNode> {
        val byChild = LinkedHashMap<Path, MutableList<TreeRootInfo>>()
        for (info in roots) {
            val path = pathKey(info.path)
            if (path == dir || !path.startsWith(dir)) continue
            byChild.getOrPut(dir.resolve(dir.relativize(path).getName(0))) { ArrayList() }.add(info)
        }
        return byChild.entries.sortedBy { it.key.fileName.toString() }.map { (child, under) ->
            under.firstOrNull { pathKey(it.path) == child }?.let { return@map sourceRootNode(it, module) }
            walked.add(child)
            val derived = excluded || child == buildDir || isOutputDir(child)
            val (_, files) = childPartition(child)
            val fileNodes = files.map { f -> fileNode(f, module).let { if (derived) it.copy(styleHint = "excluded") else it } }
            val outputs = if (child == buildDir) buildOutputChildren(module) else emptyList()
            // The folders here that lead to no root (`src/shared`, a new one), drawn as plain folders. Not inside
            // output, whose bulk the build-outputs listing already summarizes.
            val plain = if (derived) emptyList() else childPartition(child).first
                .filter { d -> under.none { pathKey(it.path).startsWith(pathKey(d)) } }
                .mapNotNull { plainDirNode(it, module, claimed) }
            TreeNode(
                id = "dir:$child",
                name = child.fileName.toString(),
                kind = NodeKind.Folder,
                filePath = null,
                iconId = if (derived) "build-output"
                else ctx.services.iconFor(IconTarget.Directory(child.fileName.toString(), emptySet())) ?: "folder",
                children = (rootPathDirs(child, under, module, buildDir, derived, walked, claimed) + outputs + plain)
                    .sortedBy { it.name } + fileNodes,
                dirPath = child.toString(),
                styleHint = if (derived) "excluded" else null,
            )
        }
    }

    /** The directory directly in [base] that [path] sits in (or is), for matching a row against drawn folders. */
    private fun topDirUnder(base: Path, path: String): Path? {
        val p = pathKey(Paths.get(path))
        if (p == base || !p.startsWith(base)) return null
        return base.resolve(base.relativize(p).getName(0))
    }

    /** Regular files directly in a module's root dir (config/docs), excluding ones already shown as roots. */
    private fun moduleRootFiles(moduleDir: Path, module: Module): List<TreeNode> {
        val (_, files) = childPartition(moduleDir)
        return files.map { fileNode(it, module) }
    }

    /** [path] as the tree compares directories: absolute and normalized, the form of [IdeServices.excludedDirs]. */
    private fun pathKey(path: Path): Path = path.toAbsolutePath().normalize()

    /** Whether [dir] holds derived output (a declared `excluded` root, or a module's `build/`). */
    private fun isOutputDir(dir: Path): Boolean = pathKey(dir) in ctx.services.excludedDirs()

    /** The existing directories [module] declares as derived output ([ContentRole.EXCLUDED] roots). */
    private fun declaredOutputDirs(module: Module): List<Path> =
        module.sourceSets.flatMap { it.contentRoots }.filter { ContentRole.EXCLUDED in it.roles }
            .mapNotNull { runCatching { Paths.get(it.dir.path) }.getOrNull() }
            .filter { Files.isDirectory(it) }.distinctBy(::pathKey).sortedBy { it.toString() }

    /**
     * Whether [module]'s source roots are package trees: directories that spell a dotted package, compacted
     * (`com.acme.app`) and offered as typed new-class targets. True for the platforms the IDE owns (JVM,
     * Android). A plugin module type that declares its own [dev.ide.model.PlatformKind] gets plain folders:
     * `Models/Dto` in a C# project is two folders, not a package `Models.Dto`.
     */
    private fun hasPackageLayout(module: Module): Boolean = module.type.platform in PlatformKind.entries

    /**
     * A curated, dimmed "build outputs" node for a module: the deliverables under `<module>/build/` — the
     * `outputs/` tree (APK/AAB/`mapping.txt`) and `libs/` (jars) — read live from disk so it always reflects
     * the latest build (no stale paths). Null until the module has been built. Every node is marked
     * `styleHint = "excluded"` so the UI renders it as derived output, IntelliJ-style.
     */
    private fun buildOutputsNode(module: Module): TreeNode? {
        val buildDir = moduleBuildDir(module) ?: return null
        val children = buildOutputChildren(module).flatMap { it.children }
        if (children.isEmpty()) return null
        return TreeNode(
            id = "build-outputs:${module.name}",
            name = "build outputs",
            kind = NodeKind.Folder,
            filePath = null,
            iconId = "build-output",
            children = children,
            dirPath = buildDir.toString(),
            styleHint = "excluded",
        )
    }

    /** `<module>/build`, the anchor of the module's build outputs (the same one AndroidBuildSystem uses). */
    private fun moduleBuildDir(module: Module): Path? = runCatching { Paths.get(module.dir.path).resolve("build") }.getOrNull()

    /** The module's `build/outputs` and `build/libs` folders that exist, drawn as output. */
    private fun buildOutputChildren(module: Module): List<TreeNode> {
        val buildDir = moduleBuildDir(module) ?: return emptyList()
        return listOf(buildDir.resolve("outputs"), buildDir.resolve("libs")).filter { Files.isDirectory(it) }.map(::excludedDirNode)
    }

    /** Real files/dirs under [dir], recursively, every node tagged as derived output (dimmed + output icon). */
    private fun excludedChildren(dir: Path): List<TreeNode> {
        val (dirs, files) = childPartition(dir)
        return dirs.map { excludedDirNode(it) } + files.map { fileNode(it, ctx.services.moduleForFile(it)).copy(styleHint = "excluded") }
    }

    /** The plain folders directly in [dir] (see [plainDirNode]), minus the paths in [skip]. */
    private fun plainDirs(dir: Path, module: Module?, claimed: Set<Path>, skip: Set<Path> = emptySet()): List<TreeNode> =
        childPartition(dir).first.filter { pathKey(it) !in skip }.mapNotNull { plainDirNode(it, module, claimed) }

    /**
     * A folder outside every content root, drawn as itself with all it holds, so a folder the user creates (or
     * copies in) anywhere shows up. Null for one the view draws as something else ([claimed]: a module or a
     * root), and for one that only leads to those, which would otherwise be an empty-looking duplicate. `build/`
     * and declared output folders are dimmed as output. [module] owns the files; null looks each one up.
     */
    private fun plainDirNode(dir: Path, module: Module?, claimed: Set<Path>): TreeNode? {
        val key = pathKey(dir)
        if (key in claimed) return null
        if (dir.fileName?.toString() == "build" || isOutputDir(dir)) return excludedDirNode(dir)
        val (_, files) = childPartition(dir)
        val dirs = plainDirs(dir, module, claimed)
        if (dirs.isEmpty() && files.isEmpty() && claimed.any { it.startsWith(key) }) return null
        val name = dir.fileName.toString()
        return TreeNode(
            id = "dir:$dir",
            name = name,
            kind = NodeKind.Folder,
            filePath = null,
            iconId = ctx.services.iconFor(IconTarget.Directory(name, emptySet())) ?: "folder",
            children = dirs + files.map { fileNode(it, module ?: ctx.services.moduleForFile(it)) },
            dirPath = dir.toString(),
        )
    }

    /** The directory [dir] and everything under it as derived output: real folders, dimmed, never compacted. */
    private fun excludedDirNode(dir: Path): TreeNode = TreeNode(
        id = "dir:$dir",
        name = dir.fileName.toString(),
        kind = NodeKind.Folder,
        filePath = null,
        iconId = "build-output",
        children = excludedChildren(dir),
        dirPath = dir.toString(),
        styleHint = "excluded",
    )

    /** IntelliJ "Project Files"-style raw tree from the workspace root — everything but bulky derived output. */
    private fun allFilesTree(): TreeNode {
        val root = ctx.services.workspaceRoot
        return TreeNode(
            id = "workspace",
            name = root.fileName?.toString() ?: "workspace",
            kind = NodeKind.Workspace,
            filePath = null,
            iconId = "workspace",
            children = rawChildren(root, moduleRoots(), rawDirIcons()),
            dirPath = root.toString(),
        )
    }

    /**
     * The icons IntelliJ's Project Files view gives directories that mean something to the model: a module's
     * directory its module icon, and a source, resource or res root the icon of its role. Keyed by normalized path.
     */
    private fun rawDirIcons(): Map<Path, String> {
        val icons = HashMap<Path, String>()
        for (module in ctx.services.modules()) {
            for (info in ctx.services.treeRootsDetailed(module)) {
                val leaf = info.path.fileName?.toString() ?: ""
                ctx.services.iconFor(IconTarget.SourceRoot(info.sourceSetName, info.roles, module, leaf))
                    ?.let { icons.putIfAbsent(info.path.normalize(), it) }
            }
            // Last, so a module directory that is also a declared root still shows as the module.
            ctx.services.moduleRoot(module)?.let { dir ->
                icons[dir.normalize()] = ctx.services.iconFor(IconTarget.ModuleNode(module)) ?: "module"
            }
        }
        return icons
    }

    /**
     * Recursive raw-filesystem children, skipping transient dirs (`.gradle`/`.idea`/platform caches). The
     * `build/` tree IS shown here (so an APK is locatable) but dimmed IntelliJ-style: once inside a `build/`
     * dir, [excluded] propagates so the whole derived subtree renders muted with the output icon.
     */
    private fun rawChildren(
        dir: Path,
        moduleRoots: Map<Path, String>,
        dirIcons: Map<Path, String> = emptyMap(),
        excluded: Boolean = false,
    ): List<TreeNode> {
        val (dirs, files) = rawPartition(dir)
        return dirs.map { d -> rawDirNode(d, moduleRoots, dirIcons, excluded) } + files.map { f ->
            val node = fileNode(f, ctx.services.moduleForFile(f), moduleRoots)
            if (excluded) node.copy(styleHint = "excluded") else node
        }
    }

    /**
     * A raw directory row: one row per directory, never a merged chain, as in IntelliJ's Project Files view. A
     * directory with its own meaning (a module, a source or res root) carries that meaning's icon, and `build/`
     * or a declared output folder is dimmed with everything under it.
     */
    private fun rawDirNode(
        dir: Path,
        moduleRoots: Map<Path, String>,
        dirIcons: Map<Path, String>,
        excluded: Boolean,
    ): TreeNode {
        val derived = excluded || dir.fileName?.toString() == "build" || isOutputDir(dir)
        return TreeNode(
            id = "dir:$dir",
            name = dir.fileName.toString(),
            kind = NodeKind.Folder,
            filePath = null,
            iconId = when {
                derived -> "build-output"
                else -> dirIcons[dir.normalize()]
                    ?: ctx.services.iconFor(IconTarget.Directory(dir.fileName.toString(), emptySet())) ?: "folder"
            },
            children = rawChildren(dir, moduleRoots, dirIcons, derived),
            dirPath = dir.toString(),
            styleHint = if (derived) "excluded" else null,
        )
    }

    /** What the All-Files view lists in [dir]: (subdirectories minus [isDerivedDir], files), each sorted by name. */
    private fun rawPartition(dir: Path): Pair<List<Path>, List<Path>> {
        val entries = runCatching { Files.list(dir).use { it.collect(Collectors.toList()) } }.getOrDefault(emptyList())
        val dirs = entries.filter { Files.isDirectory(it) && !isDerivedDir(it) }.sortedBy { it.fileName.toString().lowercase() }
        val files = entries.filter { Files.isRegularFile(it) }.sortedBy { it.fileName.toString().lowercase() }
        return dirs to files
    }

    /** Bulky/derived directories not worth showing even in the All-Files view. (`build/` IS shown — dimmed.) */
    private fun isDerivedDir(dir: Path): Boolean {
        val name = dir.fileName?.toString() ?: return false
        if (name == ".gradle" || name == ".idea") return true
        // The platform caches can be large + transient; keep `.platform/workspace.json` etc. visible though.
        return dir.parent?.fileName?.toString() == ".platform" && (name == "caches" || name == "local-history" || name == "trash")
    }

    /**
     * A surfaced content root, named by its own directory (`kotlin`, `java`, `res`) and told apart by its icon,
     * which names its role (sources, test sources, resources, Android res, assets), as IntelliJ marks a root by
     * its folder icon rather than its label. `SOURCE`/`GENERATED`/`AIDL` roots are package contexts (compacted,
     * new-file targets); everything else (`res/`, `assets/`, resources) is a plain folder tree.
     */
    private fun sourceRootNode(info: TreeRootInfo, module: Module): TreeNode {
        // `.aidl` files are laid out by package exactly like Java, and AIDL resolves imports through that
        // layout, so an `aidl/` root reads far better compacted into packages than as nested folders.
        val aidl = ContentRole.AIDL in info.roles
        val packageRoot = isPackageRoot(info, module)
        val children = rootChildren(info, module)
        return TreeNode(
            id = "root:${info.path}",
            name = info.path.fileName?.toString() ?: info.path.toString(),
            kind = NodeKind.SourceRoot,
            filePath = null,
            iconId = ctx.services.iconFor(IconTarget.SourceRoot(info.sourceSetName, info.roles, module, info.path.fileName?.toString() ?: "")) ?: "sourceset.java",
            children = children,
            sourceRootPath = if (packageRoot) info.path.toString() else null,
            // The Android res root is an XML new-file target (the dialog routes into res/<kind>/).
            resDirPath = if (ContentRole.ANDROID_RES in info.roles) info.path.toString() else null,
            aidlRootPath = if (aidl) info.path.toString() else null,
            dirPath = info.path.toString(),
        )
    }

    /** Whether the root [info] is a package context (compacted, a typed new-file target) or a plain folder tree. */
    private fun isPackageRoot(info: TreeRootInfo, module: Module): Boolean =
        ContentRole.AIDL in info.roles ||
            ((ContentRole.SOURCE in info.roles || ContentRole.GENERATED in info.roles) && hasPackageLayout(module))

    /** What the root [info] holds, as tree nodes: packages for a package context, plain folders otherwise. */
    private fun rootChildren(info: TreeRootInfo, module: Module): List<TreeNode> =
        if (isPackageRoot(info, module)) packageChildren(info.path, info.path, module, ContentRole.AIDL in info.roles)
        else resourceChildren(info.path, info.roles, module)

    /** Direct children of a package context: package nodes + any default-package files. [aidl] marks the
     *  root as an `aidl/` one, so the nodes below it offer AIDL templates instead of Java/Kotlin ones. */
    private fun packageChildren(dir: Path, sourceRoot: Path, module: Module, aidl: Boolean): List<TreeNode> {
        val (dirs, files) = childPartition(dir)
        return dirs.map { if (isOutputDir(it)) excludedDirNode(it) else packageNode(it, sourceRoot, module, aidl) } +
            files.map { fileNode(it, module, sourceRoot = sourceRoot, aidlRoot = if (aidl) sourceRoot else null) }
    }

    /**
     * A package node that **compacts middle packages**: starting at [startDir], it follows the chain while
     * each level has exactly one subdirectory and no files, so `com/ → tyron/ → codeassist/` becomes one
     * `com.tyron.codeassist` node. The chain's [PackageSegment]s (one per level, each with its dotted
     * package and directory) are kept so a New-Class action can target any intermediate level.
     */
    private fun packageNode(startDir: Path, sourceRoot: Path, module: Module, aidl: Boolean): TreeNode {
        val segments = ArrayList<PackageSegment>()
        var cur = startDir
        while (true) {
            val pkg = sourceRoot.relativize(cur).toString().replace(File.separatorChar, '.')
            segments.add(PackageSegment(pkg, cur.toString()))
            val (dirs, files) = childPartition(cur)
            // An output folder is never a package: it ends the chain and is drawn as output below.
            if (dirs.size == 1 && files.isEmpty() && !isOutputDir(dirs[0])) cur = dirs[0] else break
        }
        val displayName = (startDir.parent ?: sourceRoot).relativize(cur).toString().replace(File.separatorChar, '.')
        val (dirs, files) = childPartition(cur)
        val children = dirs.map { if (isOutputDir(it)) excludedDirNode(it) else packageNode(it, sourceRoot, module, aidl) } +
            files.map { fileNode(it, module, sourceRoot = sourceRoot, aidlRoot = if (aidl) sourceRoot else null) }
        return TreeNode(
            id = "pkg:$cur",
            name = displayName,
            kind = NodeKind.Package,
            filePath = null,
            iconId = ctx.services.iconFor(IconTarget.PackageDir(segments.last().packageName)) ?: "package",
            children = children,
            sourceRootPath = sourceRoot.toString(),
            aidlRootPath = if (aidl) sourceRoot.toString() else null,
            packageSegments = segments,
            dirPath = cur.toString(),
        )
    }

    /** Children of a non-package root (res/assets/resources): plain folders, no compaction. */
    private fun resourceChildren(dir: Path, roles: Set<ContentRole>, module: Module): List<TreeNode> {
        val (dirs, files) = childPartition(dir)
        return dirs.map { if (isOutputDir(it)) excludedDirNode(it) else resourceDirNode(it, roles, module) } +
            files.map { fileNode(it, module) }
    }

    private fun resourceDirNode(dir: Path, roles: Set<ContentRole>, module: Module): TreeNode = TreeNode(
        id = "dir:$dir",
        name = dir.fileName.toString(),
        kind = NodeKind.Folder,
        filePath = null,
        iconId = ctx.services.iconFor(IconTarget.Directory(dir.fileName.toString(), roles)) ?: "folder",
        children = resourceChildren(dir, roles, module),
        // A folder under an Android res root (layout/values/drawable/menu/…) is an XML new-file target.
        resDirPath = if (ContentRole.ANDROID_RES in roles) dir.toString() else null,
        dirPath = dir.toString(),
    )

    private fun fileNode(
        file: Path,
        module: Module?,
        moduleRoots: Map<Path, String> = emptyMap(),
        sourceRoot: Path? = null,
        aidlRoot: Path? = null,
    ): TreeNode {
        val name = file.fileName.toString()
        // A `module.toml` opens the Module Settings editor (not a text view) for the module it configures —
        // resolved via the prebuilt root map (All-Files view) or the owning module (Project view).
        val parent = file.parent?.normalize()
        val configModule = if (name == "module.toml" && parent != null) {
            moduleRoots[parent] ?: module?.takeIf { ctx.services.moduleRoot(it)?.normalize() == parent }?.name
        } else null
        return TreeNode(
            id = "file:$file",
            name = name,
            kind = NodeKind.File,
            filePath = file.toString(),
            iconId = ctx.services.iconFor(IconTarget.File(name, module)) ?: "file",
            moduleConfigName = configModule,
            // A file in a Java/Kotlin package carries its source root so the "New ▸" menu can offer a typed
            // class/file alongside it (created in the same package).
            sourceRootPath = sourceRoot?.toString(),
            aidlRootPath = aidlRoot?.toString(),
        )
    }

    /** Visible entries of [dir], split into (sorted subdirectories, sorted files); dotfiles dropped. */
    private fun childPartition(dir: Path): Pair<List<Path>, List<Path>> {
        val entries = runCatching { Files.list(dir).use { it.collect(Collectors.toList()) } }.getOrDefault(emptyList())
            .filterNot { it.fileName.toString().startsWith(".") }
        val dirs = entries.filter { Files.isDirectory(it) }.sortedBy { it.fileName.toString() }
        val files = entries.filter { Files.isRegularFile(it) }.sortedBy { it.fileName.toString() }
        return dirs to files
    }

    /** Sort key so a module's roots list sources first, then resources, android-res, assets, jniLibs. */
    private fun Set<ContentRole>.rootRank(): Int = when {
        ContentRole.SOURCE in this || ContentRole.GENERATED in this -> 0
        ContentRole.AIDL in this -> 1
        ContentRole.RESOURCE in this -> 2
        ContentRole.ANDROID_RES in this -> 3
        ContentRole.ASSETS in this -> 4
        ContentRole.JNI_LIBS in this -> 5
        else -> 6
    }

    override fun createFile(dirPath: String, fileName: String, content: String): String? =
        writeNewFile(dirPath, fileName) { it.writeText(content) }

    override fun createFileBytes(dirPath: String, fileName: String, bytes: ByteArray): String? =
        writeNewFile(dirPath, fileName) { Files.write(it, bytes) }

    override fun createFileSmart(dirPath: String, name: String): String? {
        // The name may carry intermediate folders (`a/b/Helper.kt`); split them off and create them.
        val rel = name.trim().replace('\\', '/').trim('/')
        if (rel.isEmpty()) return null
        val fileName = rel.substringAfterLast('/')
        val subDir = rel.substringBeforeLast('/', "")
        val targetDir = if (subDir.isEmpty()) Paths.get(dirPath) else Paths.get(dirPath).resolve(subDir)
        return writeNewFile(targetDir.toString(), fileName) { it.writeText(scaffoldContent(targetDir, fileName)) }
    }

    /** Starter content for a new file, chosen by extension: a class stub (with the resolved package) for
     *  `.java`/`.kt`, a root element for `.xml`, otherwise empty. */
    private fun scaffoldContent(dir: Path, fileName: String): String {
        val base = fileName.substringBeforeLast('.')
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val typeName = base.takeIf { it.isNotEmpty() && it.first().isLetter() && it.all { c -> c.isLetterOrDigit() || c == '_' } }
        return when (ext) {
            "java" -> {
                if (typeName == null) return ""
                val pkg = ctx.services.packageOf(dir).orEmpty()
                (if (pkg.isEmpty()) "" else "package $pkg;\n\n") + "public class $typeName {\n}\n"
            }
            "kt" -> {
                if (typeName == null) return ""
                val pkg = ctx.services.packageOf(dir).orEmpty()
                (if (pkg.isEmpty()) "" else "package $pkg\n\n") + "class $typeName {\n}\n"
            }
            "xml" -> "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<root>\n\n</root>\n"
            else -> ""
        }
    }

    override fun createSourceFile(dirPath: String, name: String, template: UiNewFileTemplate): String? {
        val typeName = name.trim()
        if (typeName.isEmpty() || !typeName.first().isLetter() || !typeName.all { it.isLetterOrDigit() || it == '_' }) return null
        val extension = when {
            template.name.startsWith("Kotlin") -> "kt"
            template.name.startsWith("Aidl") -> "aidl"
            else -> "java"
        }
        val dir = Paths.get(dirPath)
        val pkg = ctx.services.packageOf(dir).orEmpty()
        val content = sourceTemplate(template, typeName, pkg)
        return writeNewFile(dirPath, "$typeName.$extension") { it.writeText(content) }
    }

    /** The body for a typed [UiNewFileTemplate], with the resolved [pkg] declaration prepended. */
    private fun sourceTemplate(template: UiNewFileTemplate, name: String, pkg: String): String {
        val javaPkg = if (pkg.isEmpty()) "" else "package $pkg;\n\n"
        val ktPkg = if (pkg.isEmpty()) "" else "package $pkg\n\n"
        return when (template) {
            UiNewFileTemplate.JavaClass -> javaPkg + "public class $name {\n}\n"
            UiNewFileTemplate.JavaInterface -> javaPkg + "public interface $name {\n}\n"
            UiNewFileTemplate.JavaEnum -> javaPkg + "public enum $name {\n}\n"
            UiNewFileTemplate.JavaAbstractClass -> javaPkg + "public abstract class $name {\n}\n"
            UiNewFileTemplate.JavaAnnotation -> javaPkg + "public @interface $name {\n}\n"
            UiNewFileTemplate.KotlinFile -> ktPkg
            UiNewFileTemplate.KotlinClass -> ktPkg + "class $name {\n}\n"
            UiNewFileTemplate.KotlinInterface -> ktPkg + "interface $name {\n}\n"
            UiNewFileTemplate.KotlinDataClass -> ktPkg + "data class $name(\n)\n"
            UiNewFileTemplate.KotlinEnum -> ktPkg + "enum class $name {\n}\n"
            UiNewFileTemplate.KotlinObject -> ktPkg + "object $name\n"
            UiNewFileTemplate.AidlInterface -> javaPkg + "interface $name {\n}\n"
            // A bare `parcelable Foo;` declares that a hand-written Parcelable exists; that (not a structured
            // parcelable) is what an app almost always wants, so it is what the template scaffolds.
            UiNewFileTemplate.AidlParcelable -> javaPkg + "parcelable $name;\n"
        }
    }

    override fun createDirectory(parentPath: String, name: String): String? = runCatching {
        val target = Paths.get(parentPath).resolve(name)
        if (Files.exists(target)) null
        else {
            Files.createDirectories(target)
            // A conventionally-named folder under a source-set base (e.g. `src/main/resources`) becomes a
            // typed content root automatically, so the build engine + tree icon pick it up immediately.
            ctx.services.moduleService.maybeRegisterSourceRoot(target)
            ctx.services.events.fileCreated(target) // dir events are no-op locally; remote hints see them
            ctx.bumpFileSystemEpoch()
            target.toString()
        }
    }.getOrNull()

    /** Create `[dirPath]/[fileName]` via [write] (fails if it exists); publish the created-file event (the
     *  hub's reaction refreshes R for `res/`, invalidates analyzers + re-syncs for a source file), bump the
     *  fs epoch. */
    private fun writeNewFile(dirPath: String, fileName: String, write: (Path) -> Unit): String? = runCatching {
        val dir = Paths.get(dirPath)
        Files.createDirectories(dir)
        val target = dir.resolve(fileName)
        if (Files.exists(target)) null
        else {
            write(target)
            ctx.services.events.fileCreated(target)
            ctx.bumpFileSystemEpoch()
            target.toString()
        }
    }.getOrNull()

    override fun deletePath(path: String): Boolean {
        val ok = ctx.services.deletePath(Paths.get(path))
        if (ok) ctx.bumpFileSystemEpoch()
        return ok
    }

    override suspend fun renamePath(path: String, newName: String): UiRenameResult =
        withContext(ctx.engineDispatcher) {
            val r = ctx.services.renameFile(Paths.get(path), newName)
            if (r.success) ctx.bumpFileSystemEpoch()
            UiRenameResult(r.success, r.message, r.occurrences, r.filesChanged, r.newPath)
        }

    override suspend fun convertJavaToKotlin(path: String): String? =
        withContext(ctx.engineDispatcher) {
            ctx.services.convertJavaToKotlin(Paths.get(path))?.toString()?.also { ctx.bumpFileSystemEpoch() }
        }

    override fun movePath(path: String, destDir: String): String? =
        ctx.services.movePath(Paths.get(path), Paths.get(destDir))?.toString()?.also { ctx.bumpFileSystemEpoch() }

    override fun copyPath(path: String, destDir: String): String? =
        ctx.services.copyPath(Paths.get(path), Paths.get(destDir))?.toString()?.also { ctx.bumpFileSystemEpoch() }

    override fun transferPaths(kind: UiTransferKind, items: List<UiTransferItem>, destDir: String): UiTransferResult {
        val r = ctx.services.transferPaths(
            move = kind == UiTransferKind.Move,
            items = items.map { Paths.get(it.path) to it.onConflict.toCore() },
            destDir = Paths.get(destDir),
        )
        if (r.done.isNotEmpty() || r.undoToken != null) ctx.bumpFileSystemEpoch()
        // Report against the caller's own spellings of the sources, so it can match them back to its selection.
        val asGiven = items.associateBy({ Paths.get(it.path).toAbsolutePath().normalize() }, { it.path })
        fun given(p: Path) = asGiven[p] ?: p.toString()
        return UiTransferResult(
            done = r.done.entries.associate { (from, to) -> given(from) to to.toString() },
            skipped = r.skipped.map(::given),
            failed = r.failed.entries.associate { (p, why) -> given(p) to why },
            undoToken = r.undoToken,
        )
    }

    override fun deletePaths(paths: List<String>): UiDeleteResult {
        val r = ctx.services.deletePaths(paths.map { Paths.get(it) })
        if (r.deleted.isNotEmpty()) ctx.bumpFileSystemEpoch()
        return UiDeleteResult(r.deleted.map { it.toString() }, r.failed.mapKeys { it.key.toString() }, r.undoToken)
    }

    override val supportsUndo: Boolean get() = true

    override fun undoFileOperation(token: String): UiUndoResult {
        val r = ctx.services.undoFileOperation(token)
        if (r.moved.isNotEmpty() || r.removed.isNotEmpty() || r.restored.isNotEmpty()) ctx.bumpFileSystemEpoch()
        return UiUndoResult(
            ok = r.ok,
            message = r.message,
            moved = r.moved.entries.associate { (from, to) -> from.toString() to to.toString() },
            removed = r.removed.map { it.toString() },
            restored = r.restored.map { it.toString() },
        )
    }

    private fun UiConflictChoice.toCore(): ConflictChoice = when (this) {
        UiConflictChoice.Replace -> ConflictChoice.Replace
        UiConflictChoice.KeepBoth -> ConflictChoice.KeepBoth
        UiConflictChoice.Skip -> ConflictChoice.Skip
    }

    override fun listDirectory(dirPath: String): List<UiDirEntry> {
        val dir = Paths.get(dirPath)
        if (!Files.isDirectory(dir)) return emptyList()
        val entries = runCatching { Files.list(dir).use { it.collect(Collectors.toList()) } }.getOrDefault(emptyList())
            .filterNot { it.fileName.toString().startsWith(".") }
        val dirs = entries.filter { Files.isDirectory(it) && !isDerivedDir(it) }.sortedBy { it.fileName.toString().lowercase() }
        val files = entries.filter { Files.isRegularFile(it) }.sortedBy { it.fileName.toString().lowercase() }
        val module = ctx.services.moduleForFile(dir)
        return dirs.map {
            UiDirEntry(it.fileName.toString(), it.toString(), true,
                ctx.services.iconFor(IconTarget.Directory(it.fileName.toString(), emptySet())) ?: "folder")
        } + files.map {
            UiDirEntry(it.fileName.toString(), it.toString(), false,
                ctx.services.iconFor(IconTarget.File(it.fileName.toString(), module)) ?: "file")
        }
    }

    override fun readFile(path: String): String = runCatching {
        val p = Paths.get(path)
        val size = Files.size(p)
        val binary = looksBinary(p)
        // A binary or very large file (an APK/jar/dex, etc.) isn't decodable text — don't read megabytes into
        // the editor. Show a short placeholder pointing at Export instead (the file itself is untouched).
        if (binary || size > MAX_TEXT_BYTES) {
            val kind = if (binary) "binary" else "large"
            "${p.fileName} — $kind file (${humanSize(size)}).\n\n" +
                "Not shown in the text editor. Long-press it ▸ Export to save it out, or open it in your file manager."
        } else p.readText()
    }.getOrDefault("")

    /** True if [p]'s first block contains a NUL byte — a cheap, reliable "this isn't text" heuristic. */
    private fun looksBinary(p: Path): Boolean = runCatching {
        Files.newInputStream(p).use { ins ->
            val buf = ByteArray(8000)
            val n = ins.read(buf)
            if (n <= 0) return false
            for (i in 0 until n) if (buf[i].toInt() == 0) return true
            false
        }
    }.getOrDefault(false)

    private fun humanSize(bytes: Long): String = when {
        bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1_000_000.0)
        bytes >= 1_000 -> "%.0f KB".format(bytes / 1_000.0)
        else -> "$bytes B"
    }

    // The editable-file resolver (source OR res/ OR manifest), not the source-only [moduleForFile]: an open
    // XML resource under `res/` (e.g. a layout the preview's "prepare libraries" action must build for) has no
    // source root, so the narrow lookup returned null and the caller silently no-op'd.
    // Null with no project open: the editor's breadcrumb bar asks from a coroutine that can resume after the
    // project has closed, and the throwing `services` accessor crashed the app there.
    override fun moduleNameForFile(path: String): String? =
        ctx.servicesOrNull?.moduleForEditableFile(Paths.get(path))?.name
}
