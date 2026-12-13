package dev.ide.core.services

import dev.ide.block.BLOCK_MAPPING_EP
import dev.ide.block.BlockEdit
import dev.ide.block.BlockTree
import dev.ide.block.impl.BlockProjectionEngine
import dev.ide.block.impl.JavaBlockMapping
import dev.ide.core.EngineContext
import dev.ide.lang.LanguageId
import dev.ide.lang.dom.ParsedFile
import dev.ide.lang.incremental.DocumentEdit
import dev.ide.lang.jdt.dom.JdtSyntaxParser
import dev.ide.vfs.local.fileFor
import java.nio.file.Path

/**
 * WORKSPACE-scoped engine service: the projectional (block) editor. Projects a buffer into a [BlockTree] and
 * compiles a [BlockEdit] back to surgical document edits. Carved out of [dev.ide.core.IdeServices].
 *
 * A block tree is a projection of a tolerant DOM, so this service depends only on a parse plus its own
 * [BlockProjectionEngine] (built from the `platform.blockMapping` EP, so a plugin can contribute its own
 * decomposition). Kotlin projects the tree the editor and analyzer use ([EngineContext.parse]). Java does not:
 * [JavaBlockMapping] is written against JDT's syntax tree (its statement kinds are JDT's class names, and a
 * declared name is a node there), which is not the tree `:lang-java` hands the editor, so a Java buffer is
 * parsed for projection by [JdtSyntaxParser]. That parse resolves nothing and reads no classpath.
 *
 * Projection is deterministic for identical text, so the ids it assigns round-trip a block edit (which
 * re-projects the same text to resolve them) without holding any session state.
 */
internal class BlockService(private val ctx: EngineContext) {

    private val mappings = ctx.platform.extensions.extensions(BLOCK_MAPPING_EP)
    private val engine = BlockProjectionEngine(mappings)

    /** Whether Java is projected by the built-in mapping, and so needs the tree that mapping reads. */
    private val javaReadsJdtTree = mappings.any { it === JavaBlockMapping }

    /**
     * Whether the block editor is available — i.e. at least one block-mapping is registered on
     * [BLOCK_MAPPING_EP]. Disabling the `blocks` built-in plugin drops the only mapping, so this goes false and
     * the UI hides the Blocks view-mode segment. With no mapping the projection would be an inert opaque tree.
     */
    val enabled: Boolean get() = mappings.isNotEmpty()

    /** Whether some mapping covers [file]'s language. Without one the projection has nothing to show. */
    fun supports(file: Path): Boolean {
        val language = ctx.languageFor(file)
        return mappings.any { language in it.languages }
    }

    /** Project [file]'s live buffer [text] into a [BlockTree], or null if [file] is outside the project. */
    fun projectBlocks(file: Path, text: String): BlockTree? =
        parse(file, text)?.let { engine.project(it) }

    private fun parse(file: Path, text: String): ParsedFile? {
        if (!javaReadsJdtTree || ctx.languageFor(file) != JAVA) return ctx.parse(file, text)
        if (ctx.moduleForFile(file) == null) return null
        return JdtSyntaxParser.parse(ctx.store.vfs.fileFor(file), text)
    }

    /** Compile a [BlockEdit] against [file]'s buffer [text] into surgical document edits (empty if N/A). */
    fun computeBlockEdit(file: Path, text: String, edit: BlockEdit): List<DocumentEdit> {
        val tree = projectBlocks(file, text) ?: return emptyList()
        return engine.computeEdit(tree, text, edit)
    }
}

private val JAVA = LanguageId("java")
