package dev.ide.lang.java

import dev.ide.lang.java.convert.JavaToKotlin
import dev.ide.lang.java.env.JavaEnvironment
import dev.ide.psi.IntellijPsiHost
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class JavaToKotlinTest {
    private lateinit var env: JavaEnvironment
    private lateinit var srcRoot: File

    @BeforeTest
    fun setUp() {
        srcRoot = Files.createTempDirectory("j2k-src").toFile()
        File(srcRoot, "app").mkdirs()
        env = JavaEnvironment.create(emptyList(), listOf(srcRoot), File(System.getProperty("java.home")))
    }

    @AfterTest
    fun tearDown() {
        env.close()
        srcRoot.deleteRecursively()
    }

    private fun convert(java: String): String {
        val source = java.trimIndent() + "\n"
        File(srcRoot, "app/Sample.java").writeText(source)
        return IntellijPsiHost.withParseLock { JavaToKotlin.convert(env.parse("app/Sample.java", source)) }
    }

    @Test
    fun aClassWithFieldsSetInItsConstructorGetsAPrimaryConstructor() {
        assertEquals(
            """
            package app

            class Sample(private val name: String, age: Int) {
                private var years: Int = age
                private var nick: String? = null

                fun getName(): String {
                    return name
                }
            }
            """.trimIndent() + "\n",
            convert(
                """
                package app;
                public class Sample {
                    private final String name;
                    private int years;
                    private String nick;
                    public Sample(String name, int age) {
                        this.name = name;
                        this.years = age;
                    }
                    public String getName() { return name; }
                }
                """,
            ),
        )
    }

    @Test
    fun staticsMoveToACompanionAndConstantsBecomeConst() {
        val kotlin = convert(
            """
            package app;
            public class Sample {
                public static final String TAG = "s";
                static int count;
                public static int next() { return ++count; }
            }
            """,
        )
        assertContains(kotlin, "    companion object {\n        const val TAG: String = \"s\"\n")
        assertContains(kotlin, "        internal var count: Int = 0\n")
        assertContains(kotlin, "        @JvmStatic\n        fun next(): Int {\n            return ++count\n        }\n")
    }

    @Test
    fun membersKotlinMapsAreRewrittenByTheirResolvedOwner() {
        val kotlin = convert(
            """
            package app;
            import java.util.List;
            import java.util.Map;
            public class Sample {
                int length() { return 3; }
                String f(String s, List<String> xs, Map<String, String> m, int[] a, Exception e) {
                    int n = s.length() + xs.size() + a.length + length() + m.keySet().size();
                    char c = s.charAt(0);
                    return xs.get(0) + m.get("k") + e.getMessage() + s.equals("x") + n + c;
                }
            }
            """,
        )
        assertContains(kotlin, "s.length + xs.size + a.size + length() + m.keys.size")
        assertContains(kotlin, "val c = s[0]")
        assertContains(kotlin, "return xs[0] + m[\"k\"] + e.message + s == \"x\" + n + c")
        // The Java collection imports would shadow Kotlin's own names for them.
        assertTrue("import java.util.List" !in kotlin, kotlin)
    }

    @Test
    fun loopsBranchesAndOperatorsTakeTheirKotlinForms() {
        val kotlin = convert(
            """
            package app;
            public class Sample {
                long f(int n, Object o) {
                    long total = 0;
                    for (int i = 0; i < n; i++) { total += i; }
                    for (int i = n; i >= 0; i--) total -= i;
                    for (int i = 1; i < n; i *= 2) total++;
                    int k = n > 2 ? 1 : 2;
                    if (o instanceof String && !(o instanceof Integer)) { total = ((String) o).length(); }
                    switch (k) {
                        case 1: total = 5; break;
                        case 2:
                        case 3: return 7;
                        default: total = n >>> 1 | 4;
                    }
                    return total;
                }
            }
            """,
        )
        assertContains(kotlin, "for (i in 0 until n) {")
        assertContains(kotlin, "for (i in n downTo 0) {")
        assertContains(kotlin, "var i = 1\n        while (i < n) {\n            total++\n            i *= 2\n        }")
        assertContains(kotlin, "val k: Int = if (n > 2) 1 else 2")
        assertContains(kotlin, "if (o is String && !(o is Int)) {\n            total = (o as String).length.toLong()")
        assertContains(kotlin, "when (k) {\n            1 -> {\n                total = 5L\n            }\n            2, 3 -> {\n                return 7L\n            }")
        assertContains(kotlin, "total = (n ushr 1 or 4).toLong()")
    }

    @Test
    fun lambdasAnonymousClassesAndResourcesAreConverted() {
        val kotlin = convert(
            """
            package app;
            import java.io.StringReader;
            import java.util.List;
            public class Sample {
                void f(List<String> xs) throws Exception {
                    Runnable r = () -> System.out.println("hi");
                    xs.forEach(x -> { if (x.isEmpty()) return; System.out.println(x); });
                    Comparable<String> c = new Comparable<String>() {
                        @Override public int compareTo(String other) { return 0; }
                    };
                    try (StringReader reader = new StringReader("a")) {
                        reader.read();
                    }
                }
            }
            """,
        )
        assertContains(kotlin, "@Throws(Exception::class)\n    internal fun f(xs: MutableList<String>) {")
        assertContains(kotlin, "val r: Runnable = Runnable { println(\"hi\") }")
        assertContains(kotlin, "xs.forEach({ x ->\n            if (x.isEmpty()) {\n                return@forEach\n            }\n            println(x)\n        })")
        assertContains(kotlin, "val c: Comparable<String> = object : Comparable<String> {\n            override fun compareTo(other: String): Int {\n                return 0\n            }\n        }")
        assertContains(kotlin, "StringReader(\"a\").use { reader ->\n            reader.read()\n        }")
    }

    @Test
    fun enumsInterfacesAndInheritanceKeepTheirShape() {
        val kotlin = convert(
            """
            package app;
            public class Sample extends Base implements Runnable {
                public Sample() { super("s"); }
                @Override public void run() {}
                public enum Level {
                    LOW(1), HIGH(2);
                    private final int weight;
                    Level(int weight) { this.weight = weight; }
                    public int weight() { return weight; }
                }
                public interface Listener { void onEvent(String name); }
            }
            class Base {
                protected final String id;
                Base(String id) { this.id = id; }
                protected void hook() {}
            }
            """,
        )
        assertContains(kotlin, "class Sample : Base(\"s\"), Runnable {")
        assertContains(kotlin, "    override fun run() {\n    }")
        assertContains(kotlin, "    enum class Level private constructor(private val weight: Int) {\n        LOW(1),\n        HIGH(2);\n")
        assertContains(kotlin, "    interface Listener {\n        fun onEvent(name: String)\n    }")
        assertContains(kotlin, "internal open class Base internal constructor(protected val id: String) {\n    protected open fun hook() {\n    }\n}")
    }

    private fun assertContains(kotlin: String, expected: String) =
        assertTrue(expected in kotlin, "expected to find:\n$expected\nin:\n$kotlin")
}
