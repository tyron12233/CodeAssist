package dev.ide.lang.kotlin.compile

import dev.ide.build.KotlinCompilerPlugin
import dev.ide.model.Module
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

/**
 * Supplies the Jetpack Compose kotlinc compiler plugin (`compose-compiler-plugin-for-ide`, the unshaded
 * build matching :kotlin-compiler-deps) and
 * decides when a module needs it.
 *
 * Compose code can't merely be compiled like ordinary Kotlin: the Compose compiler plugin rewrites every
 * `@Composable` function (threading a synthetic `Composer` + `$changed`/`$default` ints, wrapping bodies in
 * restart groups, …). Without it the emitted bytecode is unusable at runtime. So when a module depends on
 * the Compose runtime we feed kotlinc this plugin via [KotlinJvmCompiler]'s generic `compilerPlugins` seam.
 *
 * Bundled exactly like [BundledKotlinStdlib]: the jar is a lang-kotlin classpath resource
 * (`/kotlin-compose-compiler-plugin.jar`, copied in by the build at the `kotlin` version) extracted to a
 * real file on demand. kotlinc needs a jar on disk to read the plugin's `META-INF/services` descriptor.
 *
 * On ART there's a second requirement the build handles separately: the plugin's `ComposePluginRegistrar`
 * class must be *dexed into the app* (`:ide-android` adds it as an `implementation` dep), because kotlinc
 * resolves the registrar through parent delegation to the app classloader — a jar's `.class` bytes can't be
 * defined at runtime on ART. The jar here only serves the service descriptor and the desktop class-load.
 */
object ComposeCompilerPlugin : KotlinCompilerPlugin {
    /** The plugin's kotlinc CLI id (the prefix of every `-P plugin:<id>:<k>=<v>` option). */
    const val PLUGIN_ID: String = "androidx.compose.compiler.plugins.kotlin"

    override val pluginId: String get() = PLUGIN_ID
    override val displayName: String get() = "Jetpack Compose"
    override val description: String get() = "Compiles @Composable functions (the Compose compiler plugin)."

    /** Applies when [classpath] carries the Compose runtime; the module then needs the plugin. Ignores [module]. */
    override fun appliesTo(module: Module, classpath: List<Path>): Boolean = isComposeModule(classpath)

    /** The bundled plugin jar, or empty when it is not on the classpath (a stripped-down test setup). */
    override fun classpath(module: Module): List<Path> = listOfNotNull(jar())

    /** The class that marks a Compose dependency on a compile classpath — its presence means "apply the plugin". */
    private const val COMPOSABLE_CLASS_ENTRY = "androidx/compose/runtime/Composable.class"

    private val bundled = BundledJar("/kotlin-compose-compiler-plugin.jar", "kotlin-compose-compiler-plugin.jar", "compose-plugin")

    /** True when the plugin jar is bundled on the classpath (false only in a stripped-down test classpath). */
    fun isBundled(): Boolean = bundled.isBundled()

    /** The bundled jar as a file in the process-wide temp cache. Null when the resource is absent. */
    fun jar(): Path? = bundled.cached()

    /**
     * True when [classpath] carries the Compose runtime (i.e. `androidx.compose.runtime.Composable`), so the
     * module's Kotlin should be compiled with the Compose plugin. Scans jar entries (and class dirs) cheaply;
     * stops at the first hit.
     */
    fun isComposeModule(classpath: List<Path>): Boolean = classpath.any { entry ->
        when {
            !Files.exists(entry) -> false
            Files.isDirectory(entry) -> Files.exists(entry.resolve(COMPOSABLE_CLASS_ENTRY))
            entry.toString().endsWith(".jar") -> runCatching {
                ZipFile(entry.toFile()).use { it.getEntry(COMPOSABLE_CLASS_ENTRY) != null }
            }.getOrDefault(false)
            else -> false
        }
    }
}
