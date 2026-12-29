package dev.ide.lang.kotlin.compile

import dev.ide.testkit.withTempDir
import dev.ide.testkit.writeSource
import dev.ide.lang.kotlin.parse
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Incremental Kotlin compilation: editing a method body recompiles only the changed file and leaves every
 * other `.class` byte-for-byte (the fast path), while a change to a public signature falls back to a full
 * module recompile. Runs the real K2 compiler on desktop.
 */
class IncrementalKotlinCompilerTest {

    private val stdlib: Path = Path.of(Unit::class.java.protectionDomain.codeSource.location.toURI())

    /**
     * Mirror production: the editor parse-host keeps the shared Kotlin/IntelliJ application environment
     * alive, so the K2 codegen run below never tears it down. Without this pin, when this codegen test
     * shares a JVM with the parser-host tests the compiler's environment-dispose can race the shared
     * singleton and surface as an intermittent `NoClassDefFoundError`.
     */
    @BeforeTest
    fun pinParserHost() { parse("package warmup\nfun warmup() {}") }

    private fun write(root: Path, rel: String, content: String): Path = root.writeSource(rel, content)

    private fun bytes(p: Path): ByteArray = Files.readAllBytes(p)

    @Test
    fun bodyEditRecompilesOnlyTheChangedFile() {
        withTempDir("kt-ic") { dir ->
            val src = dir.resolve("src"); val out = dir.resolve("out")
            // B depends on A: B.compute() calls A().value(). A body edit must not recompile B.
            val a = write(src, "demo/A.kt", "package demo\nclass A {\n  fun value(): Int = 41\n  fun helper(): Int = 1\n}")
            write(src, "demo/B.kt", "package demo\nclass B {\n  fun compute(): Int = A().value() + 1\n}")

            val ic = IncrementalKotlinCompiler()
            val cp = listOf(stdlib)
            val first = ic.compile(listOf(a, src.resolve("demo/B.kt")), emptyList(), cp, out)
            assertTrue(first.success, "initial compile failed: ${first.messages}")
            assertEquals(IncrementalKotlinCompiler.Mode.FULL, first.mode)
            assertEquals(42, invoke(out, "demo.B", "compute"), "B().compute() should be A.value()+1 = 42")

            val aClass = out.resolve("demo/A.class"); val bClass = out.resolve("demo/B.class")
            val bBefore = bytes(bClass)
            val aBefore = bytes(aClass)

            // Body-only edit: same signature, different return value.
            write(src, "demo/A.kt", "package demo\nclass A {\n  fun value(): Int = 42\n  fun helper(): Int = 1\n}")
            val second = ic.compile(listOf(a, src.resolve("demo/B.kt")), emptyList(), cp, out)
            assertTrue(second.success, "incremental compile failed: ${second.messages}")
            assertEquals(IncrementalKotlinCompiler.Mode.INCREMENTAL, second.mode, "a body edit must take the fast path")
            assertContentEquals(listOf(a), second.recompiledSources.map { it.toAbsolutePath().normalize() })

            assertContentEquals(bBefore, bytes(bClass), "B.class must be untouched (not recompiled)")
            assertFalse(aBefore.contentEquals(bytes(aClass)), "A.class must have been recompiled")
            // Runtime is still correct: B (unchanged bytecode) calls the rebuilt A → 42 + 1 = 43.
            assertEquals(43, invoke(out, "demo.B", "compute"), "B().compute() should reflect the new A.value() = 42")
        }
    }

    @Test
    fun signatureChangeFallsBackToFullRecompile() {
        withTempDir("kt-ic-abi") { dir ->
            val src = dir.resolve("src"); val out = dir.resolve("out")
            val a = write(src, "demo/A.kt", "package demo\nclass A {\n  fun value(): Int = 1\n}")
            val b = write(src, "demo/B.kt", "package demo\nclass B {\n  fun compute(): Int = A().value()\n}")
            val ic = IncrementalKotlinCompiler()
            val cp = listOf(stdlib)

            assertEquals(IncrementalKotlinCompiler.Mode.FULL, ic.compile(listOf(a, b), emptyList(), cp, out).mode)
            // Re-running with no change is a no-op.
            assertEquals(IncrementalKotlinCompiler.Mode.NOOP, ic.compile(listOf(a, b), emptyList(), cp, out).mode)

            // Add a public method → A's ABI changes → must rebuild the module (conservative dependent handling).
            write(src, "demo/A.kt", "package demo\nclass A {\n  fun value(): Int = 1\n  fun added(): Int = 2\n}")
            val r = ic.compile(listOf(a, b), emptyList(), cp, out)
            assertTrue(r.success, "rebuild failed: ${r.messages}")
            assertEquals(IncrementalKotlinCompiler.Mode.FULL, r.mode, "a public-signature change must force a full recompile")
        }
    }

    @Test
    fun rewrittenButIdenticalJavaKeepsTheFastPath() {
        withTempDir("kt-ic-java") { dir ->
            val src = dir.resolve("src"); val out = dir.resolve("out")
            // Generated Java (KSP output, R.java) is rewritten on every run that regenerates it, with a new mtime
            // even when the content is the same. That must not count as a change to the compile context.
            val gen = write(src, "demo/Gen.java", "package demo;\npublic final class Gen { public static int seed() { return 40; } }")
            val a = write(src, "demo/A.kt", "package demo\nclass A {\n  fun value(): Int = Gen.seed() + 1\n}")
            val ic = IncrementalKotlinCompiler()
            val cp = listOf(stdlib)
            val javaSources = listOf(gen)

            val first = ic.compile(listOf(a), javaSources, cp, out)
            assertTrue(first.success, "initial compile failed: ${first.messages}")
            assertEquals(IncrementalKotlinCompiler.Mode.FULL, first.mode)

            fun regenerate(content: String) {
                write(src, "demo/Gen.java", content)
                Files.setLastModifiedTime(gen, FileTime.fromMillis(Files.getLastModifiedTime(gen).toMillis() + 5_000))
            }

            regenerate("package demo;\npublic final class Gen { public static int seed() { return 40; } }")
            assertEquals(IncrementalKotlinCompiler.Mode.NOOP, ic.compile(listOf(a), javaSources, cp, out).mode)

            regenerate("package demo;\npublic final class Gen { public static int seed() { return 40; } }")
            write(src, "demo/A.kt", "package demo\nclass A {\n  fun value(): Int = Gen.seed() + 2\n}")
            val edit = ic.compile(listOf(a), javaSources, cp, out)
            assertTrue(edit.success, "incremental compile failed: ${edit.messages}")
            assertEquals(IncrementalKotlinCompiler.Mode.INCREMENTAL, edit.mode, "identical regenerated Java must not force a full recompile")

            // A real change to the Java still invalidates the baseline.
            regenerate("package demo;\npublic final class Gen { public static int seed() { return 50; } }")
            assertEquals(IncrementalKotlinCompiler.Mode.FULL, ic.compile(listOf(a), javaSources, cp, out).mode)
        }
    }

    /**
     * Issue #1818: kotlinc finds a binary package's top-level functions through `META-INF/<module>.kotlin_module`
     * (package → facade class). The fast path's clean classpath held only `.class`, so a changed file calling a
     * top-level (extension) function from an unchanged file failed with "Unresolved reference" and every edit
     * fell back to a full module compile.
     */
    @Test
    fun bodyEditCallingTopLevelFunctionOfAnUnchangedFileKeepsTheFastPath() {
        withTempDir("kt-ic-toplevel") { dir ->
            val src = dir.resolve("src"); val out = dir.resolve("out")
            val util = write(src, "demo/ui/Util.kt", "package demo.ui\nfun Int.sceneButton(): Int = this + 1\nfun base(): Int = 40")
            val card = write(src, "demo/Card.kt", "package demo\nimport demo.ui.sceneButton\nimport demo.ui.base\nclass Card {\n  fun compute(): Int = base().sceneButton()\n}")
            val ic = IncrementalKotlinCompiler()
            val cp = listOf(stdlib)

            val first = ic.compile(listOf(util, card), emptyList(), cp, out)
            assertTrue(first.success, "initial compile failed: ${first.messages}")
            assertEquals(41, invoke(out, "demo.Card", "compute"))

            write(src, "demo/Card.kt", "package demo\nimport demo.ui.sceneButton\nimport demo.ui.base\nclass Card {\n  fun compute(): Int { val local = base() + 1\n return local.sceneButton() }\n}")
            val edit = ic.compile(listOf(util, card), emptyList(), cp, out)
            assertTrue(edit.success, "incremental compile failed: ${edit.messages}")
            assertEquals(IncrementalKotlinCompiler.Mode.INCREMENTAL, edit.mode, "calling an unchanged file's top-level function must not force a full recompile")
            assertEquals(42, invoke(out, "demo.Card", "compute"))
        }
    }

    /**
     * A recompiled file that gains top-level declarations adds a facade the output's module mapping must list,
     * or a later recompile of a dependent (or a downstream module) cannot resolve them.
     */
    @Test
    fun newTopLevelFacadeIsKeptInTheModuleMapping() {
        withTempDir("kt-ic-facade") { dir ->
            val src = dir.resolve("src"); val out = dir.resolve("out")
            val a = write(src, "demo/A.kt", "package demo\nclass A {\n  fun value(): Int = 1\n}")
            val b = write(src, "demo/B.kt", "package demo\nclass B {\n  fun compute(): Int = A().value()\n}")
            val ic = IncrementalKotlinCompiler()
            val cp = listOf(stdlib)
            assertTrue(ic.compile(listOf(a, b), emptyList(), cp, out).success)

            // A brand-new file with a top-level function: a new class, so it does not trip the ABI check.
            val helpers = write(src, "demo/Helpers.kt", "package demo\nfun helper(): Int = 7")
            val added = ic.compile(listOf(a, b, helpers), emptyList(), cp, out)
            assertTrue(added.success, "compile failed: ${added.messages}")

            // Now a body edit in B that starts calling it: B is recompiled against the rest as binaries.
            write(src, "demo/B.kt", "package demo\nclass B {\n  fun compute(): Int = A().value() + helper()\n}")
            val edit = ic.compile(listOf(a, b, helpers), emptyList(), cp, out)
            assertTrue(edit.success, "compile failed: ${edit.messages}")
            assertEquals(IncrementalKotlinCompiler.Mode.INCREMENTAL, edit.mode, "a facade added by an earlier recompile must stay resolvable")
            assertEquals(8, invoke(out, "demo.B", "compute"))
        }
    }

    // ---- edits no other file can see (#1818) -------------------------------------------------------------

    /** A library file with one of each kind of declaration a caller reaches differently from compiled code. */
    private val uiSource = """
        package demo.ui
        internal fun internalTop(): Int = 1
        fun Int.sceneButton(): Int = this + 1
        val Int.doubled: Int get() = this * 2
        const val LIMIT = 10
        typealias Handler = (Int) -> Int
        inline fun <reified T> describe(v: T): String = T::class.java.simpleName + ":" + v
        sealed class Shape { class Circle(val r: Int) : Shape(); object Dot : Shape() }
        class Service { internal fun secret(): Int = 5; fun open(x: Int = 3): Int = x }
        enum class Mode { A, B }
    """.trimIndent()

    /** The file being edited: it uses all of [uiSource], and `User` in a third file uses it. */
    private fun cardSource(statements: String = "", members: String = "", fileLevel: String = "") = """
        package demo
        import demo.ui.*
        class Card {
            fun compute(): Int {
                $statements
                val h: Handler = { it + internalTop() }
                return h(LIMIT).sceneButton().doubled + Service().secret() + Service().open() + describe(Mode.A).length +
                    when (Shape.Dot as Shape) { is Shape.Circle -> 1; Shape.Dot -> 2 }
            }
            $members
        }
        fun cardTop(): Int = Card().compute()
        $fileLevel
    """.trimIndent()

    private val userSource = "package demo\nclass User { fun go(): Int = cardTop() + Card().compute() }"

    /**
     * Compiles the three files with `Card.kt` as [from], rewrites it as [to], compiles again and returns that
     * second result with the output dir, having checked that the program still gives the same answer.
     */
    private fun editCard(dir: Path, from: String, to: String, check: (IncrementalKotlinCompiler.Result, Path) -> Unit) {
        val src = dir.resolve("src"); val out = dir.resolve("out")
        val sources = listOf(write(src, "demo/ui/Util.kt", uiSource), write(src, "demo/Card.kt", from), write(src, "demo/User.kt", userSource))
        val ic = IncrementalKotlinCompiler()
        val first = ic.compile(sources, emptyList(), listOf(stdlib), out)
        assertTrue(first.success, "initial compile failed: ${first.messages}")
        val expected = invoke(out, "demo.User", "go")

        write(src, "demo/Card.kt", to)
        val second = ic.compile(sources, emptyList(), listOf(stdlib), out)
        assertTrue(second.success, "compile after the edit failed: ${second.messages}")
        assertEquals(expected, invoke(out, "demo.User", "go"), "the program still works after the edit")
        check(second, out)
        // The state must describe the output exactly, or the next build distrusts it and compiles everything.
        assertEquals(IncrementalKotlinCompiler.Mode.NOOP, ic.compile(sources, emptyList(), listOf(stdlib), out).mode)
    }

    /**
     * Each of these edits changes the file's `@kotlin.Metadata` or its set of classes, and nothing another file
     * can refer to. They used to compile the whole module (258 s for the reporter's 651 files), both when the
     * declaration was added and when it was taken away again.
     */
    @Test
    fun editsNoOtherFileCanSeeKeepTheFastPath() {
        val edits = mapOf(
            "a private function" to cardSource(members = "private fun helper(): Int = 7"),
            "a private property" to cardSource(members = "private val cache = HashMap<Int, Int>()"),
            "a private top-level function" to cardSource(fileLevel = "private fun fileHelper(): Int = 7"),
            "a private class" to cardSource(fileLevel = "private class Scratch { fun a(): Int = 1 }"),
            "a local delegated property" to cardSource(statements = "val lz by lazy { 4 }\n lz.hashCode()"),
            "an anonymous object" to cardSource(statements = "val r = object : Runnable { override fun run() {} }\n r.run()"),
            "a local function" to cardSource(statements = "fun local(): Int = 3\n local()"),
            "a suspend lambda" to cardSource(statements = "val s: suspend () -> Int = { 1 }\n s.hashCode()"),
            "a when over an enum" to cardSource(statements = "val w = when (Mode.A as Mode) { Mode.A -> 1; Mode.B -> 2 }\n w.hashCode()"),
        )
        withTempDir("kt-ic-private") { dir ->
            for ((what, withIt) in edits) {
                val tag = what.filter { it.isLetterOrDigit() }
                editCard(dir.resolve("add-$tag"), cardSource(), withIt) { r, _ ->
                    assertEquals(IncrementalKotlinCompiler.Mode.INCREMENTAL, r.mode, "adding $what must not recompile the module")
                }
                editCard(dir.resolve("remove-$tag"), withIt, cardSource()) { r, _ ->
                    assertEquals(IncrementalKotlinCompiler.Mode.INCREMENTAL, r.mode, "removing $what must not recompile the module")
                }
            }
        }
    }

    /**
     * A nested class reaches its outer class's private member through a synthetic `access$…` method, which is
     * not private in the bytecode. It appears with the first such use and belongs to this file alone.
     */
    @Test
    fun aNestedClassStartingToUseAPrivateMemberKeepsTheFastPath() {
        withTempDir("kt-ic-accessor") { dir ->
            val before = cardSource(members = "private fun secret(): Int = 7\n class Inner { fun peek(c: Card): Int = 0 }")
            val after = cardSource(members = "private fun secret(): Int = 7\n class Inner { fun peek(c: Card): Int = c.secret() }")
            editCard(dir.resolve("use"), before, after) { r, _ -> assertEquals(IncrementalKotlinCompiler.Mode.INCREMENTAL, r.mode) }
            editCard(dir.resolve("stop"), after, before) { r, _ -> assertEquals(IncrementalKotlinCompiler.Mode.INCREMENTAL, r.mode) }
        }
    }

    /** A class only its own file can name is deleted with the code that made it, not left for the dexer. */
    @Test
    fun theClassOfADeletedLambdaIsRemovedFromTheOutput() {
        withTempDir("kt-ic-gone") { dir ->
            val withObject = cardSource(statements = "val r = object : Runnable { override fun run() {} }\n r.run()")
            editCard(dir, withObject, cardSource()) { r, out ->
                assertEquals(IncrementalKotlinCompiler.Mode.INCREMENTAL, r.mode)
                val left = Files.walk(out).use { s -> s.map { it.fileName.toString() }.filter { it.startsWith("Card$") }.toList() }
                assertTrue(left.none { "compute" in it }, "the anonymous class is gone from the output: $left")
            }
        }
    }

    /** What another file CAN see still recompiles the module: there is no record of who uses what. */
    @Test
    fun editsAnotherFileCanSeeStillRecompileTheModule() {
        val edits = mapOf(
            "a new public function" to (cardSource() to cardSource(members = "fun added(): Int = 7")),
            "a private function made public" to (cardSource(members = "private fun helper(): Int = 7") to cardSource(members = "fun helper(): Int = 7")),
            "a public function made private" to (cardSource(members = "fun helper(): Int = 7") to cardSource(members = "private fun helper(): Int = 7")),
            "a new internal function" to (cardSource() to cardSource(members = "internal fun added(): Int = 7")),
            "a removed nested class" to (cardSource(members = "class Inner") to cardSource()),
            "a changed constant" to (cardSource(members = "companion object { const val N = 1 }") to cardSource(members = "companion object { const val N = 2 }")),
        )
        withTempDir("kt-ic-visible") { dir ->
            for ((what, edit) in edits) {
                editCard(dir.resolve(what.filter { it.isLetterOrDigit() }), edit.first, edit.second) { r, _ ->
                    assertEquals(IncrementalKotlinCompiler.Mode.FULL, r.mode, "$what is visible to other files")
                }
            }
        }
    }

    /**
     * A caller of an inline function carries a copy of the anonymous classes that function creates, when they
     * use a `crossinline` lambda or a reified type. Such a class is its own class file with an unchanged
     * signature, so editing its method body looked like a body edit: the file was recompiled alone and the
     * caller in the other file kept running its old copy.
     */
    @Test
    fun aBodyInsideAnInlineFunctionsObjectReachesItsCallers() {
        withTempDir("kt-ic-inline-object") { dir ->
            val src = dir.resolve("src"); val out = dir.resolve("out")
            fun a(n: Int) = "package demo\ninterface Op { fun run(): Int }\ninline fun op(crossinline f: () -> Int): Op = object : Op { override fun run(): Int = f() + $n }"
            val sources = listOf(write(src, "demo/A.kt", a(1)), write(src, "demo/B.kt", "package demo\nclass B { fun compute(): Int = op { 40 }.run() }"))
            val ic = IncrementalKotlinCompiler()
            assertTrue(ic.compile(sources, emptyList(), listOf(stdlib), out).success)
            assertEquals(41, invoke(out, "demo.B", "compute"))

            write(src, "demo/A.kt", a(2))
            val edit = ic.compile(sources, emptyList(), listOf(stdlib), out)
            assertTrue(edit.success, "compile failed: ${edit.messages}")
            assertEquals(42, invoke(out, "demo.B", "compute"), "B must run the edited body, not the copy it was compiled with")
            assertEquals(IncrementalKotlinCompiler.Mode.FULL, edit.mode)
        }
    }

    /** Load [fqcn] from [outDir] (+ the stdlib) and invoke its no-arg [method], returning the result. */
    private fun invoke(outDir: Path, fqcn: String, method: String): Any? {
        val loader = URLClassLoader(arrayOf(outDir.toUri().toURL(), stdlib.toUri().toURL()), javaClass.classLoader)
        loader.use {
            val cls = it.loadClass(fqcn)
            val instance = cls.getDeclaredConstructor().newInstance()
            return cls.getMethod(method).invoke(instance)
        }
    }
}
