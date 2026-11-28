package dev.ide.build.jvm.run

import dev.ide.build.ControlledExit
import dev.ide.build.engine.GuardCategory
import dev.ide.build.engine.Guards
import dev.ide.jvm.NativeBridge
import dev.ide.jvm.ReflectiveBridge
import dev.ide.jvm.VmUnsupportedException
import java.lang.reflect.AccessibleObject
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile

/**
 * The [NativeBridge] a console run interprets against. It forwards to a [ReflectiveBridge] (the real platform +
 * standard library) but mediates the boundary two ways, so the run-sandbox lives here instead of in bytecode
 * instrumentation:
 *
 *  - **Exit**: `System.exit` / `Runtime.exit` / `Runtime.halt` / Kotlin's `exitProcess` throw [ControlledExit]
 *    instead of terminating the IDE process; the program interpreter catches it to end the *run* with that code.
 *    Compose for Desktop's `application { }` exits from inside the bridged library, out of reach of that
 *    interception, so its `exitProcessOnExit` is clamped off instead (see [clampedComposeExit]).
 *  - **Sandbox** — network / file / reflection / process calls consult the permission [Guards] broker before
 *    proceeding, throwing `SecurityException` on denial (ends the run). A curated set, not a hardened sandbox.
 *  - **Windows**: a top-level window the program constructs is recorded in [windows], so a GUI run ends when
 *    the last one closes rather than when `main` returns, and `EXIT_ON_CLOSE` is clamped (see
 *    [clampedCloseOperation]) so closing that window cannot take the IDE with it.
 *  - **Version skew** (diagnostics only): a member missing from a bridged class the PROJECT also ships is
 *    explained rather than reported as a bare "no such method" (see [explained]).
 *
 * Standard I/O is NOT handled here: the interpreter redirects the process-global `System.out`/`err`/`in` to
 * the run console for the duration of the run, so both interpreted code and bridged standard-library I/O
 * (e.g. Kotlin's `readln`, which reads the real `System.in`) observe it.
 */
internal class RunBridge(
    private val loader: ClassLoader,
    private val windows: ProgramWindows = ProgramWindows(),
    /** The run's own classpath. Read ONLY to explain a failure (see [explained]); nothing is ever loaded from
     *  it here, which is the whole point of interpreting the program instead. */
    private val classpath: List<Path> = emptyList(),
) : NativeBridge {
    // A console run propagates lambda failures (no proxyExceptionSink) — unlike a preview, which degrades them.
    private val delegate = ReflectiveBridge(loader)

    override fun defaultMethodHost(host: (iface: Class<*>, target: Any) -> Any?) = delegate.defaultMethodHost(host)

    override fun invokeStatic(owner: String, name: String, descriptor: String, args: List<Any?>): Any? {
        if (owner == "java/lang/System" && name == "exit" && descriptor == "(I)V") throw ControlledExit(args[0] as Int)
        // `kotlin.system.exitProcess` is bridged like the rest of `kotlin/`, so its `System.exit` would run as
        // host code where nothing above sees it.
        if (owner == "kotlin/system/ProcessKt" && name == "exitProcess" && descriptor == "(I)Ljava/lang/Void;") {
            throw ControlledExit(args[0] as Int)
        }
        enforceStatic(owner, name, args)
        val callArgs = clampedComposeExit(owner, name, descriptor, args) ?: args
        return explained(owner) { delegate.invokeStatic(owner, name, descriptor, callArgs) }
    }

    override fun invokeVirtual(receiver: Any, name: String, descriptor: String, args: List<Any?>): Any? {
        if (receiver is Runtime && (name == "exit" || name == "halt") && descriptor == "(I)V") throw ControlledExit(args[0] as Int)
        enforceVirtual(receiver, name)
        val callArgs = clampedCloseOperation(receiver.javaClass, name, descriptor, args) ?: args
        return explained(receiver.javaClass.name.replace('.', '/')) {
            delegate.invokeVirtual(receiver, name, descriptor, callArgs)
        }
    }

    override fun getStatic(owner: String, name: String, descriptor: String): Any? =
        explained(owner) { delegate.getStatic(owner, name, descriptor) }

    override fun putStatic(owner: String, name: String, descriptor: String, value: Any?) =
        delegate.putStatic(owner, name, descriptor, value)

    override fun getField(receiver: Any, name: String, descriptor: String): Any? =
        delegate.getField(receiver, name, descriptor)

    override fun putField(receiver: Any, name: String, descriptor: String, value: Any?) =
        delegate.putField(receiver, name, descriptor, value)

    override fun construct(owner: String, descriptor: String, args: List<Any?>): Any? {
        enforceConstruct(owner, args)
        return explained(owner) { delegate.construct(owner, descriptor, args) }.also { windows.record(it) }
    }

    override fun realElement(value: Any?, elementDescriptor: String): Any? =
        delegate.realElement(value, elementDescriptor)

    // ---- version skew (diagnostics) ----------------------------------------------------------------

    /**
     * Run [call], and when the member it needs is missing from a class the PROJECT also ships, say why.
     *
     * `kotlin/`, `kotlinx/`, `org/jetbrains/` and the platform namespaces are BRIDGED (`InterpretPolicy
     * .DEFAULT`): a console run executes them as the real classes the IDE itself runs on, NOT the versions on
     * the project's classpath. So a project depending on a newer library than the IDE ships compiles happily
     * against its own jar and then dies on the first call the IDE's copy has no name for. Reported:
     * `runBlocking { }` compiled against kotlinx-coroutines 1.11.0 emits `BuildersKt.runBlockingK$default`
     * (1.11.0 put the Kotlin-facing builder behind a `@JvmName`), which the 1.10.2 the IDE shipped never had.
     * The bare "no static method" pointed at nothing; naming both artifacts turns it into one obvious fix.
     */
    private fun <T> explained(owner: String, call: () -> T): T =
        try {
            call()
        } catch (e: VmUnsupportedException) {
            val project = projectArtifact(owner) ?: throw e
            val host = hostVersion(owner)
            // The same version on both sides is not skew: the member is simply absent everywhere, and blaming
            // the library version would send the user off to change something that is already right.
            if (host != null && host == project.version) throw e
            throw VmUnsupportedException(
                "${e.message}. ${project.description} is on the project's classpath, but a console run executes " +
                    "${owner.replace('/', '.')} with the copy CodeAssist ships${host?.let { " ($it)" }.orEmpty()}, " +
                    "not the project's, so a member added after that version is not there. " +
                    "Pin a version whose API it has.",
            )
        }

    /** A library the project ships: how to name it, and its version when its manifest states one. */
    private class Supplier(val description: String, val version: String?)

    /** The classpath jar that provides [owner], described by its manifest ("kotlinx-coroutines-core 1.11.0")
     *  or else its file name. Null when the project ships no such class: the failure is then about a platform
     *  class and there is no second copy to blame. */
    private fun projectArtifact(owner: String): Supplier? {
        val entry = "$owner.class"
        for (path in classpath) {
            if (!Files.isRegularFile(path)) continue // a directory is the project's own output, never a library
            val supplier = runCatching {
                JarFile(path.toFile()).use { jar ->
                    if (jar.getEntry(entry) == null) return@use null
                    val attrs = jar.manifest?.mainAttributes
                    val title = attrs?.getValue("Implementation-Title")
                    val version = attrs?.getValue("Implementation-Version")
                    Supplier(
                        description = if (title != null && version != null) "$title $version" else path.fileName.toString(),
                        version = version,
                    )
                }
            }.getOrNull()
            if (supplier != null) return supplier
        }
        return null
    }

    /** The version the IDE's own copy of [owner] declares, or null: on device its classes are dexed and carry
     *  no manifest, so there is nothing to read. */
    private fun hostVersion(owner: String): String? =
        runCatching { Class.forName(owner.replace('/', '.'), false, loader) }.getOrNull()
            ?.`package`?.implementationVersion

    // ---- sandbox (mirrors the curated set the old SandboxGuard bytecode rewrite covered) ----

    private fun enforceStatic(owner: String, name: String, args: List<Any?>) {
        when {
            owner == "java/lang/Class" && name == "forName" ->
                Guards.enforce(GuardCategory.REFLECTION, args.firstOrNull()?.toString() ?: "Class.forName")
            owner == "java/net/InetAddress" && (name == "getByName" || name == "getAllByName") ->
                Guards.enforce(GuardCategory.NETWORK, "dns:${args.firstOrNull()}")
            owner == "java/nio/file/Files" -> filesCategory(name)?.let { Guards.enforce(it, "Files.$name(${args.firstOrNull()})") }
        }
    }

    private fun enforceVirtual(receiver: Any, name: String) {
        when {
            receiver is URL && (name == "openConnection" || name == "openStream") -> Guards.enforce(GuardCategory.NETWORK, receiver.toString())
            receiver is Socket && name == "connect" -> Guards.enforce(GuardCategory.NETWORK, receiver.toString())
            receiver is InetAddress && name == "getByName" -> Guards.enforce(GuardCategory.NETWORK, receiver.toString())
            receiver is Method && name == "invoke" -> Guards.enforce(GuardCategory.REFLECTION, receiver.toString())
            receiver is Constructor<*> && name == "newInstance" -> Guards.enforce(GuardCategory.REFLECTION, receiver.toString())
            receiver is AccessibleObject && name == "setAccessible" -> Guards.enforce(GuardCategory.REFLECTION, receiver.toString())
            receiver is Runtime && name == "exec" -> Guards.enforce(GuardCategory.EXEC, "Runtime.exec")
            receiver is ProcessBuilder && name == "start" -> Guards.enforce(GuardCategory.EXEC, receiver.command().joinToString(" "))
        }
    }

    private fun enforceConstruct(owner: String, args: List<Any?>) {
        val detail = args.firstOrNull()?.toString() ?: owner
        when (owner) {
            "java/io/FileInputStream", "java/io/FileReader" -> Guards.enforce(GuardCategory.FILE_READ, detail)
            "java/io/FileOutputStream", "java/io/FileWriter" -> Guards.enforce(GuardCategory.FILE_WRITE, detail)
            "java/io/RandomAccessFile" -> {
                val write = (args.getOrNull(1) as? String) != "r"
                Guards.enforce(if (write) GuardCategory.FILE_WRITE else GuardCategory.FILE_READ, detail)
            }
            "java/net/Socket" -> Guards.enforce(GuardCategory.NETWORK, detail)
            // A dex loader runs what it loads on ART directly, past the interpreter and so past every check here.
            "dalvik/system/DexClassLoader", "dalvik/system/InMemoryDexClassLoader",
            "dalvik/system/PathClassLoader", "dalvik/system/BaseDexClassLoader" ->
                Guards.enforce(GuardCategory.DYNAMIC_CODE, owner.substringAfterLast('/'))
        }
    }

    /** The guard category for a `java.nio.file.Files.<name>` call, or null when it is not a mediated operation. */
    private fun filesCategory(name: String): GuardCategory? = when {
        name.startsWith("read") || name == "lines" || name == "newInputStream" || name == "newBufferedReader" -> GuardCategory.FILE_READ
        name.startsWith("write") || name.startsWith("delete") || name == "newOutputStream" || name == "newBufferedWriter" -> GuardCategory.FILE_WRITE
        else -> null
    }
}

/**
 * Rewritten arguments for `setDefaultCloseOperation(EXIT_ON_CLOSE)` on a window, or null to pass the call
 * through untouched.
 *
 * `EXIT_ON_CLOSE` is the first line of nearly every Swing program, and it is the one exit path the bridge's
 * `System.exit` interception cannot see: Swing calls `System.exit` from inside `java.desktop`, on the
 * event-dispatch thread, so no interpreted instruction is involved and [ControlledExit] is never thrown.
 * Closing the program's window would take the whole IDE with it (verified: the host process died silently with
 * code 0). Clamping to `DISPOSE_ON_CLOSE` gives the behavior a run wants anyway, since disposing the last
 * window is what ends the run.
 *
 * The constants are inlined rather than read from `javax.swing.WindowConstants` because this module is dexed
 * for the device, where the class does not exist; the receiver test walks class names for the same reason.
 */
internal fun clampedCloseOperation(
    receiverClass: Class<*>,
    name: String,
    descriptor: String,
    args: List<Any?>,
): List<Any?>? {
    if (name != "setDefaultCloseOperation" || descriptor != "(I)V") return null
    if (args.singleOrNull() != EXIT_ON_CLOSE) return null
    if (!isAwtWindow(receiverClass)) return null
    return listOf(DISPOSE_ON_CLOSE)
}

/**
 * Rewritten arguments for a Compose for Desktop application entry point (`application { }`,
 * `singleWindowApplication { }` and its `WithAppScope` form, each also as its `$default` bridge) with
 * `exitProcessOnExit` forced off, or null to pass the call through untouched.
 *
 * Those functions end with `if (exitProcessOnExit) exitProcess(0)` once the last window closes. They are
 * bridged (`androidx/` runs as the IDE's own Compose), so that exit happens in host code that no interpreted
 * instruction reaches, and closing the program's window quit the whole IDE. With it off the function just
 * returns, `main` finishes, and the run ends there, which is what a run wants anyway.
 *
 * Every variant takes `exitProcessOnExit` as the boolean just before its trailing content lambda; a `$default`
 * bridge then appends the default mask and a marker, and the parameter's mask bit is cleared too, or the
 * default (`true`) would be applied over the `false`.
 */
internal fun clampedComposeExit(owner: String, name: String, descriptor: String, args: List<Any?>): List<Any?>? {
    if (owner != COMPOSE_APPLICATION_FACADE && owner != COMPOSE_WINDOW_FACADE) return null
    val withDefaults = name.endsWith("\$default")
    if (name.removeSuffix("\$default") !in COMPOSE_APPLICATION_ENTRIES) return null
    val tail = if (withDefaults) "ZLkotlin/jvm/functions/Function3;ILjava/lang/Object;)V" else "ZLkotlin/jvm/functions/Function3;)V"
    if (!descriptor.endsWith(tail)) return null
    val realParams = if (withDefaults) args.size - 2 else args.size
    val exitAt = realParams - 2
    // The interpreter hands a `boolean` over as the JVM stack holds it, an Int 0/1 ([ReflectiveBridge] converts
    // it for the call), so `false` is written back in whichever form arrived. Only checking for a Boolean
    // made the clamp a silent no-op on every real run.
    val off: Any = when (args.getOrNull(exitAt)) {
        is Boolean -> false
        is Int -> 0
        else -> return null
    }
    return args.toMutableList().apply {
        this[exitAt] = off
        if (withDefaults) this[realParams] = (this[realParams] as Int) and (1 shl exitAt).inv()
    }
}

/** `application` lives in `Application.desktop.kt`, `singleWindowApplication` in `Window.desktop.kt`. */
private const val COMPOSE_APPLICATION_FACADE = "androidx/compose/ui/window/Application_desktopKt"
private const val COMPOSE_WINDOW_FACADE = "androidx/compose/ui/window/Window_desktopKt"
private val COMPOSE_APPLICATION_ENTRIES = setOf("application", "singleWindowApplication", "singleWindowApplicationWithAppScope")

/** `javax.swing.WindowConstants.EXIT_ON_CLOSE`. */
private const val EXIT_ON_CLOSE = 3

/** `javax.swing.WindowConstants.DISPOSE_ON_CLOSE`. */
private const val DISPOSE_ON_CLOSE = 2
