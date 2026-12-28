package dev.ide.android.support.tasks

import dev.ide.android.support.tools.D8InProcessDexer
import dev.ide.build.TaskName
import dev.ide.build.TaskResult
import dev.ide.build.engine.SimpleTaskContext
import dev.ide.testkit.withTempDir
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A release APK must not define two classes with one name.
 *
 * R8 9.x names the class it synthesizes for a lambda in `Outer` `Outer$<n>`, and a release merge picks `<n>`
 * to be free among the classes of that one merge. The project merge runs as several bucket merges, and while a
 * class was bucketed apart from its anonymous classes a lambda was named `Outer$1` next to the real `Outer$1`.
 * On the device one of the two shadowed the other: `NoSuchMethodError: No direct method <init>(…) in class
 * Outer$2` in a Java app's release build, a `ClassCastException` inside `Outer$2.invoke` in a Kotlin one.
 *
 * Real javac output through the real D8, archived per class and merged by [DexMergeTask] as a build does it.
 */
class DexMergeSyntheticNamesTest {

    private val outers = listOf("Alpha", "Bravo", "Charlie", "Delta", "Echo", "Foxtrot")

    /** Three lambdas (three synthesized classes) and two anonymous classes (`$1`, `$2`) per outer class. */
    private fun source(name: String) = """
        package p;
        public class $name {
          interface L { void on(int v); }
          Runnable r1, r2, r3; L l1, l2;
          void go(int k) {
            r1 = () -> System.out.println("a" + k);
            r2 = () -> System.out.println("b" + k);
            r3 = () -> System.out.println("c" + this);
            l1 = new L() { public void on(int v) { System.out.println("x" + v + k); } };
            l2 = new L() { public void on(int v) { System.out.println("y" + v + k); } };
          }
        }
    """.trimIndent()

    private fun compile(tmp: Path): List<Path> {
        val srcDir = tmp.resolve("src/p"); Files.createDirectories(srcDir)
        val sources = outers.map { n -> srcDir.resolve("$n.java").also { Files.write(it, source(n).toByteArray()) } }
        val classes = tmp.resolve("classes"); Files.createDirectories(classes)
        val args = listOf("--release", "8", "-d", classes.toString()) + sources.map { it.toString() }
        check(ToolProvider.getSystemJavaCompiler().run(null, null, null, *args.toTypedArray()) == 0) { "javac failed" }
        return Files.list(classes.resolve("p")).use { s -> s.sorted().toList() }
    }

    /** The descriptors of the classes a dex file DEFINES (its `class_defs`), not the ones it merely mentions. */
    private fun definedClasses(dex: Path): List<String> {
        val b = ByteBuffer.wrap(Files.readAllBytes(dex)).order(ByteOrder.LITTLE_ENDIAN)
        val stringIds = b.getInt(0x3C); val typeIds = b.getInt(0x44)
        val classDefs = b.getInt(0x60); val classDefsOff = b.getInt(0x64)
        fun string(index: Int): String {
            var p = b.getInt(stringIds + 4 * index)
            while (b.get(p++).toInt() and 0x80 != 0) { /* skip the uleb128 length */ }
            val start = p
            while (b.get(p).toInt() != 0) p++
            return String(b.array(), start, p - start, Charsets.UTF_8)
        }
        return (0 until classDefs).map { i -> string(b.getInt(typeIds + 4 * b.getInt(classDefsOff + 32 * i))) }
    }

    @Test
    fun aReleaseMergeDefinesEveryClassOnce() = runBlocking {
        withTempDir("dexmerge-synthetic-names") { tmp ->
            val dexer = D8InProcessDexer()
            val androidJar = tmp.resolve("absent-android.jar")
            val archive = tmp.resolve("project-archives")
            val archived = dexer.dexArchive(compile(tmp), emptyList(), androidJar, minApi = 26, release = true, outDir = archive, threads = 1)
            assertTrue(archived.success, archived.log.joinToString("\n"))

            val out = tmp.resolve("project-dex")
            // mergeChunk = 1 forces the max bucket count whatever the machine's core count, as a large project gets.
            val task = DexMergeTask(TaskName("mergeProjectDex"), listOf(archive), androidJar, 26, true, out, dexer, groupPerBucket = false, mergeChunk = 1)
            assertEquals(TaskResult.Success, task.execute(SimpleTaskContext()))

            val groups = Files.walk(out).use { s -> s.filter { it.toString().endsWith(".dex") }.toList() }
            assertTrue(groups.size >= 2, "the project is split across several merges, or this proves nothing: $groups")
            val defined = groups.flatMap { definedClasses(it) }
            val twice = defined.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
            assertTrue(twice.isEmpty(), "classes defined by more than one merge, so one shadows the other on the device: $twice")
            // Per outer class: itself, its interface, two anonymous classes and one synthesized class per lambda.
            for (name in outers) {
                val nest = defined.filter { it == "Lp/$name;" || it.startsWith("Lp/$name\$") }
                assertEquals(7, nest.size, "classes of $name: $nest")
                assertTrue(nest.containsAll(listOf("Lp/$name;", "Lp/$name\$L;", "Lp/$name\$1;", "Lp/$name\$2;")), nest.toString())
            }
        }
    }
}
