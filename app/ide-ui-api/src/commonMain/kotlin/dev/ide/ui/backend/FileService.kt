package dev.ide.ui.backend

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The workspace file tree and file/directory operations. */
interface FileService {
    /** The workspace as a tree, shaped by [mode] (curated project view or the raw filesystem). */
    fun fileTree(mode: TreeViewMode = TreeViewMode.Project): TreeNode

    /**
     * The tree-node ids the user last left expanded for [mode], persisted per project, or null if none has
     * been persisted yet (the caller then applies the default expansion). Ids are the stable, path-based
     * [TreeNode.id]s from [fileTree], so they survive restarts and refreshes.
     */
    fun expandedTreeState(mode: TreeViewMode = TreeViewMode.Project): List<String>? = null

    /** Persist the expanded tree-node [ids] for [mode] (per project) so [fileTree] reopens the same way. */
    fun saveExpandedTreeState(mode: TreeViewMode, ids: List<String>) {}

    /** Read a file's current on-disk text. */
    fun readFile(path: String): String

    /** Name of the module owning [path], or null if outside the project. */
    fun moduleNameForFile(path: String): String?

    /** Create `[dirPath]/[fileName]` with [content]; returns the new path or null. Bumps [fileSystemEpoch]. */
    fun createFile(dirPath: String, fileName: String, content: String): String? = null

    /** Like [createFile] but writes raw [bytes] (for binary imports). */
    fun createFileBytes(dirPath: String, fileName: String, bytes: ByteArray): String? = null

    /** Create a file under [dirPath] where [name] may include nested folders; content scaffolded by extension. */
    fun createFileSmart(dirPath: String, name: String): String? = null

    /** Create a typed source file [name] under [dirPath] from [template]; package resolved from the location. */
    fun createSourceFile(dirPath: String, name: String, template: UiNewFileTemplate): String? = null

    /** Create `[parentPath]/[name]` (intermediate dirs included). Bumps [fileSystemEpoch]. */
    fun createDirectory(parentPath: String, name: String): String? = null

    /** Delete a file or directory/package (recursively). Bumps [fileSystemEpoch]. */
    fun deletePath(path: String): Boolean = false

    /** Immediate children of [dirPath] for the move/copy directory browser. */
    fun listDirectory(dirPath: String): List<UiDirEntry> = emptyList()

    /** Rename a file/dir in place to [newName] (for a Java public type, renames the type + references). */
    suspend fun renamePath(path: String, newName: String): UiRenameResult =
        UiRenameResult(false, "Rename is not supported by this backend")

    /**
     * Write the Kotlin conversion of a Java source file beside it (`Foo.kt` next to `Foo.java`); returns the
     * new path, or null when it could not be converted. The Java file is left for the caller to delete.
     * Bumps [fileSystemEpoch].
     */
    suspend fun convertJavaToKotlin(path: String): String? = null

    /** Move a file/dir into [destDir]; returns the new path or null. Bumps [fileSystemEpoch]. */
    fun movePath(path: String, destDir: String): String? = null

    /** Copy a file/dir into [destDir]; returns the new path or null. Bumps [fileSystemEpoch]. */
    fun copyPath(path: String, destDir: String): String? = null

    /**
     * The [paths] whose names are already taken in [destDir], so the UI can ask what to do before
     * [transferPaths]. A move into the folder an item is already in is no conflict (it is skipped); a copy there
     * is (it lands next to itself).
     */
    fun conflictsIn(kind: UiTransferKind, paths: List<String>, destDir: String): List<String> {
        val existing = listDirectory(destDir).map { it.path }.toSet()
        val names = existing.map(::pathLeafName).toSet()
        return paths.filter { p ->
            pathLeafName(p) in names && !(kind == UiTransferKind.Move && p in existing)
        }
    }

    /**
     * Move or copy every item into [destDir] in one call: one reindex, one import sweep for the moved sources,
     * and one undo step for the lot. Each item's [UiTransferItem.onConflict] says what happens when its name is
     * taken. Bumps [fileSystemEpoch] once when anything changed.
     *
     * The default goes item by item through [movePath]/[copyPath]: Replace deletes the existing item for good,
     * and Keep both is not available.
     */
    fun transferPaths(kind: UiTransferKind, items: List<UiTransferItem>, destDir: String): UiTransferResult {
        val done = LinkedHashMap<String, String>()
        val skipped = ArrayList<String>()
        val failed = LinkedHashMap<String, String>()
        for (item in items) {
            val existing = listDirectory(destDir).firstOrNull { it.name == pathLeafName(item.path) }
            if (existing != null && existing.path == item.path && kind == UiTransferKind.Move) {
                skipped += item.path; continue
            }
            if (existing != null) when (item.onConflict) {
                UiConflictChoice.Skip -> { skipped += item.path; continue }
                UiConflictChoice.KeepBoth -> { failed[item.path] = "Keep both is not supported here."; continue }
                UiConflictChoice.Replace -> if (existing.path == item.path || !deletePath(existing.path)) {
                    failed[item.path] = "Could not replace '${existing.name}'."; continue
                }
            }
            val landed = if (kind == UiTransferKind.Move) movePath(item.path, destDir) else copyPath(item.path, destDir)
            if (landed != null) done[item.path] = landed else failed[item.path] = "Could not transfer it."
        }
        return UiTransferResult(done, skipped, failed)
    }

    /**
     * Delete every path, recoverably where the backend can (the result's undo token restores them). Bumps
     * [fileSystemEpoch] once. The default deletes each one for good through [deletePath].
     */
    fun deletePaths(paths: List<String>): UiDeleteResult {
        val deleted = ArrayList<String>()
        val failed = LinkedHashMap<String, String>()
        for (p in paths) if (deletePath(p)) deleted += p else failed[p] = "Could not delete it."
        return UiDeleteResult(deleted, failed)
    }

    /** True when [deletePaths] keeps what it deletes in a trash, so [undoFileOperation] can bring it back. */
    val supportsUndo: Boolean get() = false

    /** Reverse the [transferPaths] or [deletePaths] call that returned [token]. A token undoes once. */
    fun undoFileOperation(token: String): UiUndoResult = UiUndoResult(false, "Undo is not supported here.")

    /** Bumps whenever a file is created/imported/removed, so the UI re-reads [fileTree]. */
    val fileSystemEpoch: StateFlow<Int> get() = MutableStateFlow(0)
}
