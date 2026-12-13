package dev.ide.ui.backend

/** The projectional (block) editor projection + edit compilation. */
interface BlockService {
    /**
     * Whether the block editor is available at all — false when the `blocks` plugin is disabled (no block
     * mapping is registered). The shell reads this once to decide whether to offer the Blocks view-mode
     * segment; when false the toggle omits it and a persisted `blocks` tab restores as plain text. Defaults to
     * false so a backend that wires no block editor never shows the toggle.
     */
    fun blocksEnabled(): Boolean = false

    /**
     * Whether [path] is in a language the block editor can show. The Blocks segment is offered per file on
     * this, so a file with no block form (a layout, a manifest) does not lead to an empty view.
     */
    fun blocksSupport(path: String): Boolean = blocksEnabled()

    /** Project the live buffer [text] of [path] into a block tree, or null when unsupported. */
    suspend fun projectBlocks(path: String, text: String): UiBlockNode? = null

    /** Compile a block edit against [path]'s current buffer [text] into surgical text edits. */
    suspend fun applyBlockEdit(path: String, text: String, edit: UiBlockEdit): List<UiTextEdit> = emptyList()

    /**
     * The block view's scratch stacks for [path]: blocks left loose on the canvas, kept beside the file
     * rather than in it, in the editor's own serialized form. Null when there are none or nothing is stored.
     */
    suspend fun loadScratchStacks(path: String): String? = null

    /** Persist [path]'s scratch stacks ([data] from the block view); null or blank removes them. */
    suspend fun saveScratchStacks(path: String, data: String?) {}
}
