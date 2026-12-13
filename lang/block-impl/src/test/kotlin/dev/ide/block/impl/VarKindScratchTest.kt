package dev.ide.block.impl

import dev.ide.block.BlockNode
import dev.ide.block.BlockTree
import dev.ide.lang.dom.NodeKind
import dev.ide.lang.dom.ParsedFile
import dev.ide.lang.jdt.dom.JdtSyntaxParser
import dev.ide.vfs.VirtualFile
import kotlin.test.Test

/** A [VirtualFile] identified by a path with optional in-memory content. */
class VarKindScratchTest {

    private val engine = BlockProjectionEngine.withJava()

    @Test
    fun traceVarDeclarationSlotKinds() {
        val src = """
            class A {
                void m() {
                    var n = 1;
                    var s = "x";
                    int k = 2;
                    java.lang.String q = "y";
                }
            }
        """.trimIndent()
        val tree = project(src)
        // dump every LOCAL_VAR block's slots
        for (b in tree.root.descendants()) {
            if (b.kind == NodeKind.LOCAL_VAR) {
                println("LOCAL_VAR block '${b.range}' text-ish slots:")
                b.slots.forEachIndexed { i, s ->
                    println("  slot[$i] cat=${s.category} valueKind=${s.valueKind} children=${s.children.map { c -> "${c.kind.id}/${c.valueKind}" }}")
                }
            }
        }
    }

    private fun project(src: String): BlockTree = engine.project(parse(src))

    private fun parse(src: String): ParsedFile {
        val file = StubFile("/src/A.java", src)
        return JdtSyntaxParser.parse(file, src, documentVersion = 1)
    }

    private fun BlockNode.descendants(): Sequence<BlockNode> = sequence {
        yield(this@descendants)
        for (s in slots) for (c in s.children) yieldAll(c.descendants())
    }
}
