package dev.ide.build.kotlinc

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** [ComposeSelectionCrossedPass] against the real Compose foundation classes, with the method run on the JVM. */
class ComposeSelectionCrossedPassTest {

    private val pass = ComposeSelectionCrossedPass()

    @Test
    fun handlesOnlyTheMultiSelectionLayout() {
        assertTrue(pass.handles(TARGET))
        assertFalse(pass.handles("$PACKAGE.SingleSelectionLayout"))
        assertTrue(ArtPatchPasses.handles(TARGET))
    }

    @Test
    fun theUnpatchedMethodThrowsOnAMismatchedSelection() {
        val compose = Compose(patched = false)
        val thrown = assertFailsWith<InvocationTargetException> { compose.subSelection(start = 9, end = 4, crossed = false) }
        assertIs<IllegalStateException>(thrown.cause)
    }

    @Test
    fun aMismatchedSelectionComesOutWithItsFlagMatchingItsOffsets() {
        val compose = Compose(patched = true)
        compose.subSelection(start = 9, end = 4, crossed = false).let { (_, result) ->
            assertEquals(Triple(9, 4, true), compose.read(result))
        }
        compose.subSelection(start = 4, end = 9, crossed = true).let { (_, result) ->
            assertEquals(Triple(4, 9, false), compose.read(result))
        }
    }

    @Test
    fun aConsistentSelectionIsReturnedAsItIs() {
        val compose = Compose(patched = true)
        for ((start, end, crossed) in listOf(Triple(4, 9, false), Triple(9, 4, true), Triple(5, 5, false), Triple(5, 5, true))) {
            val (given, result) = compose.subSelection(start, end, crossed)
            assertSame(given, result)
        }
    }

    /** Compose foundation's selection classes in a loader of their own, with the pass applied or not. */
    private inner class Compose(patched: Boolean) {
        private val loader = object : ClassLoader(ComposeSelectionCrossedPassTest::class.java.classLoader) {
            override fun findClass(name: String): Class<*> {
                val original = classFiles[name.replace('.', '/') + ".class"] ?: throw ClassNotFoundException(name)
                val bytes = if (patched && pass.handles(name)) rewrite(name, original) else original
                return defineClass(name, bytes, 0, bytes.size)
            }
        }
        private val selection = loader.loadClass("$PACKAGE.Selection")
        private val anchor = loader.loadClass("$PACKAGE.Selection\$AnchorInfo")
        private val layout = loader.loadClass(TARGET)

        /** The selection passed in and the one the layout stores for its text. */
        fun subSelection(start: Int, end: Int, crossed: Boolean): Pair<Any, Any> {
            val given = selection.constructors.first { it.parameterCount == 3 }.newInstance(anchorAt(start), anchorAt(end), crossed)
            // A selection inside one text reads nothing from the layout itself, so its fields hold placeholders.
            // It asks for at least two texts when it is created.
            val constructor = layout.constructors.minBy { it.parameterCount }
            val arguments = constructor.parameterTypes.map<_, Any?> { type ->
                when (type) {
                    Int::class.javaPrimitiveType -> 0
                    Boolean::class.javaPrimitiveType -> false
                    List::class.java -> listOf(Any(), Any())
                    else -> null
                }
            }
            val method = layout.getMethod("createSubSelections", selection).apply { isAccessible = true }
            val map = method.invoke(constructor.apply { isAccessible = true }.newInstance(*arguments.toTypedArray()), given)
            return given to map.javaClass.getMethod("get", Long::class.javaPrimitiveType).invoke(map, SELECTABLE_ID)
        }

        fun read(value: Any): Triple<Int, Int, Boolean> {
            fun offset(getter: String) = anchor.getMethod("getOffset").invoke(selection.getMethod(getter).invoke(value)) as Int
            return Triple(offset("getStart"), offset("getEnd"), selection.getMethod("getHandlesCrossed").invoke(value) as Boolean)
        }

        private fun anchorAt(offset: Int): Any =
            anchor.constructors.first { it.parameterCount == 3 }.newInstance(null, offset, SELECTABLE_ID)
    }

    private fun rewrite(name: String, bytes: ByteArray): ByteArray {
        val writer = ClassWriter(0)
        ClassReader(bytes).accept(pass.visitor(name, writer), 0)
        return writer.toByteArray()
    }

    private companion object {
        const val PACKAGE = "androidx.compose.foundation.text.selection"
        const val TARGET = "$PACKAGE.MultiSelectionLayout"
        const val SELECTABLE_ID = 7L

        /** Compose's class files, by entry name. */
        val classFiles: Map<String, ByteArray> by lazy {
            System.getProperty("composeAars").split(File.pathSeparator).flatMap(::classesOf).toMap()
        }

        private fun classesOf(aar: String): List<Pair<String, ByteArray>> = ZipFile(aar).use { zip ->
            ZipInputStream(zip.getInputStream(zip.getEntry("classes.jar"))).use { jar ->
                generateSequence { jar.nextEntry }
                    .filter { it.name.endsWith(".class") }
                    .map { it.name to jar.readBytes() }
                    .toList()
            }
        }
    }
}
