package dev.ide.core.gradle

import dev.ide.core.gradle.GradleScript
import dev.ide.core.gradle.GradleVersionCatalog
import dev.ide.core.sync.ExternalProjectMarker
import dev.ide.model.BuildSystemId
import dev.ide.model.Coordinate
import dev.ide.model.DependencyScope
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.readText

/**
 * The reader behind the Gradle [dev.ide.model.sync.ProjectImporter]: a tolerant, structure-aware reader of
 * the Gradle scripts (see [GradleScript]), not a Gradle evaluator. It extracts what the project model needs:
 * modules, plugin/module type, the `android {}` SDK/namespace/build-types/flavors, and `dependencies {}`
 * (inline coordinates, `project(...)`, `platform(...)` BOMs, and version-catalog accessors like
 * `libs.androidx.core.ktx`, with `$var`/`gradle.properties` interpolation). Enough to browse, edit, and
 * re-sync the code.
 *
 * Deliberately partial: build-script logic (conditionals, custom tasks, computed values) is ignored and some
 * versions may be unresolved, so an imported project may show unresolved symbols and may not build without
 * adjustment. Anything the reader couldn't extract is collected into a [SyncReport] and surfaced in the UI.
 *
 * [dev.ide.core.gradle.GradleProjectImporter] maps the [ProjectSpec] this produces onto the neutral
 * [dev.ide.model.sync.ExternalProjectModel]; nothing here touches the live model.
 */
object GradleImport {

    private val SETTINGS_FILES = listOf("settings.gradle", "settings.gradle.kts")

    private const val COMPOSE_MP_PLUGIN = "org.jetbrains.compose"
    private const val KOTLIN_GROUP = "org.jetbrains.kotlin:"
    private const val KOTLIN_PLUGIN_NAMESPACE = "org.jetbrains.kotlin"
    private const val KOTLIN_GRADLE_PLUGIN = "org.jetbrains.kotlin:kotlin-gradle-plugin"
    private const val KOTLIN_TEST = "org.jetbrains.kotlin:kotlin-test"
    private val KOTLIN_TEST_FRAMEWORKS = listOf("junit", "junit5", "testng").map { "$KOTLIN_TEST-$it" }
    /** What `compose.material3` resolves to under every Compose Multiplatform plugin from 1.9.0 on. */
    private const val MATERIAL3_PINNED_VERSION = "1.9.0"
    private const val KMP_ANDROID_LIBRARY_PLUGIN = "com.android.kotlin.multiplatform.library"
    private val ANDROID_PLUGINS = listOf("com.android.application", "com.android.library", KMP_ANDROID_LIBRARY_PLUGIN)
    private const val DEFAULT_MANIFEST = "src/main/AndroidManifest.xml"
    private const val KMP_MANIFEST = "src/androidMain/AndroidManifest.xml"
    private const val COMPOSE_RESOURCES_DIR = "composeResources"
    private const val GROUP_ASSIGNMENT = """(?m)^\s*group\s*=\s*['"]([^'"]+)['"]"""
    /** `compose.material3`, the Compose Multiplatform plugin's dependency accessors (not `libs.….compose.x`). */
    private val COMPOSE_ACCESSOR = Regex("""(?<![\w.])compose\.([\w.]+)""")
    /** `projects.feature.home`, Gradle's type-safe project accessors. */
    private val PROJECTS_ACCESSOR = Regex("""(?<![\w.])projects\.([\w.]+)""")
    private val BUILD_FILES = listOf("build.gradle", "build.gradle.kts")
    private val CATALOG_FILES = listOf("gradle/libs.versions.toml", "libs.versions.toml")

    /** Restated when [revertToGradle] puts the build files back and the project re-enters compatibility mode. */
    private const val RESTORED_SUMMARY =
        "Restored the Gradle build files. The project is read from them again, statically rather than by " +
            "running Gradle."

    /** True when [root] looks like a Gradle project (has a settings or build script). */
    fun isGradleProject(root: Path): Boolean =
        Files.isDirectory(root) && (SETTINGS_FILES + BUILD_FILES).any { Files.exists(root.resolve(it)) }

    /** The root-level Gradle files that identify the project: its settings script, build script, and catalog. */
    fun buildFiles(root: Path): List<Path> =
        (SETTINGS_FILES + BUILD_FILES + CATALOG_FILES).map { root.resolve(it) }.filter { Files.exists(it) }

    // --- model ---

    enum class Kind { ANDROID_APP, ANDROID_LIB, JAVA }

    data class Dep(val coordinate: String, val scope: DependencyScope, val variant: String? = null)
    data class ModuleDep(val name: String, val scope: DependencyScope, val variant: String? = null)
    data class PlatformDep(val coordinate: String, val scope: DependencyScope, val variant: String? = null)
    data class BuildTypeSpec(
        val name: String,
        val minifyEnabled: Boolean,
        val shrinkResources: Boolean,
        val debuggable: Boolean? = null,
        val applicationIdSuffix: String? = null,
        val versionNameSuffix: String? = null,
        val proguardFiles: List<String> = emptyList(),
        val manifestPlaceholders: Map<String, String> = emptyMap(),
        val buildConfigFields: List<BuildConfigFieldSpec> = emptyList(),
    )
    data class FlavorSpec(
        val name: String,
        val dimension: String?,
        val manifestPlaceholders: Map<String, String> = emptyMap(),
        val buildConfigFields: List<BuildConfigFieldSpec> = emptyList(),
    )

    /** `buildConfigField(type, name, value)`, [value] being the Java expression AGP writes verbatim. */
    data class BuildConfigFieldSpec(val type: String, val name: String, val value: String)

    /** A custom Maven repository declared in `settings.gradle`/`build.gradle` (name + URL). */
    data class RepoSpec(val name: String, val url: String)

    data class ModuleSpec(
        val name: String,
        val dirRel: String,
        val kind: Kind,
        val namespace: String?,
        val compileSdk: Int?,
        val minSdk: Int?,
        val targetSdk: Int?,
        val versionCode: Int?,
        val versionName: String?,
        /** `defaultConfig.manifestPlaceholders`: the `${key}` values the manifest merge substitutes, which a
         *  dependency's manifest may require (see `AndroidFacet.manifestPlaceholders`). */
        val manifestPlaceholders: Map<String, String>,
        val isKotlin: Boolean,
        val isCompose: Boolean,
        val viewBinding: Boolean,
        val parcelize: Boolean,
        val serialization: Boolean,
        val kspProcessors: Set<String>,
        val mavenDeps: List<Dep>,
        val moduleDeps: List<ModuleDep>,
        val platformDeps: List<PlatformDep>,
        val flavorDimensions: List<String>,
        val buildTypes: List<BuildTypeSpec>,
        val productFlavors: List<FlavorSpec>,
        /** `androidResources { noCompress … }` (or the older `aaptOptions`): suffixes packaged uncompressed. */
        val noCompress: Set<String> = emptySet(),
        /** The Kotlin Multiplatform view of the module, null for an ordinary one. */
        val kmp: KmpModule? = null,
        /** The manifest relative to the module dir when it is not `src/main/AndroidManifest.xml`. */
        val manifest: String? = null,
        /** Compose Multiplatform resources, when the module has `composeResources` dirs to generate `Res` from. */
        val composeResources: ComposeResourcesSpec? = null,
        /** Kotlin opt-in markers the script applies module-wide (see [parseOptIns]). */
        val optIns: List<String> = emptyList(),
        /** The script's explicit API mode, `"strict"` or `"warning"`, or null (see [parseExplicitApi]). */
        val explicitApi: String? = null,
        /** `defaultConfig`'s `buildConfigField`s. */
        val buildConfigFields: List<BuildConfigFieldSpec> = emptyList(),
        /** Whether AGP would generate `BuildConfig` for the module (its `buildFeatures`, its fields, the AGP default). */
        val buildConfig: Boolean? = null,
        /** The `com.github.gmazzo.buildconfig` plugin's `buildConfig { }`, when the module applies it. */
        val kotlinBuildConfig: KotlinBuildConfigSpec? = null,
        /** `defaultConfig.applicationId`, when the script sets one. */
        val applicationId: String? = null,
        /** `android.nonTransitiveRClass` from `gradle.properties`; null when unset (AGP 8's default: on). */
        val nonTransitiveRClass: Boolean? = null,
        /** `compileOptions { isCoreLibraryDesugaringEnabled = true }` (Groovy: `coreLibraryDesugaringEnabled true`).
         *  The runtime itself arrives as an ordinary `coreLibraryDesugaring(...)` dependency. */
        val coreLibraryDesugaring: Boolean = false,
    )

    /** gmazzo's Kotlin `BuildConfig` object: where it goes and its constants (Kotlin type, name, Kotlin expression). */
    data class KotlinBuildConfigSpec(
        val packageName: String,
        val className: String,
        val internalVisibility: Boolean,
        val fields: List<BuildConfigFieldSpec>,
    )

    /** The target a KMP module was imported for, the source sets collapsed into its one compilation, and
     *  the platforms it could have been imported as instead. */
    data class KmpModule(
        val platform: GradleKmp.Platform,
        val sourceSets: List<GradleKmp.SourceSet>,
        val available: Set<GradleKmp.Platform> = setOf(platform),
    )

    /** The `Res` class the Compose Gradle plugin would generate: its package, visibility, and source dirs. */
    data class ComposeResourcesSpec(val packageName: String, val publicResClass: Boolean, val dirs: List<String>)

    /** Project-wide facts a module's parse needs from outside its own script. */
    private data class ProjectContext(
        val rootName: String,
        /** The Compose Multiplatform plugin version, which versions the `compose.*` dependency accessors. */
        val composeVersion: String?,
        /** The Kotlin Gradle plugin version, which versions a versionless `org.jetbrains.kotlin` dependency. */
        val kotlinVersion: String?,
        /** `allprojects { group = … }` / `subprojects { group = … }` in the root script. */
        val sharedGroup: String?,
        /** Which target a KMP module declaring both Android and JVM is imported for. */
        val kmpPreference: GradleKmp.Platform,
        /** Whether AGP generates `BuildConfig` for a module that does not say: before AGP 8 it did, from 8 on it
         *  does only under `android.defaults.buildfeatures.buildconfig=true`. */
        val buildConfigByDefault: Boolean = false,
    )

    /** Human-readable notes on what the tolerant reader could and couldn't extract (surfaced in the UI). */
    data class SyncReport(val notes: List<String>)

    data class ProjectSpec(
        val name: String,
        val modules: List<ModuleSpec>,
        val report: SyncReport,
        val customRepos: List<RepoSpec> = emptyList(),
    )

    /**
     * A precompiled `.gradle.kts` script plugin discovered under `buildSrc`/`build-logic` ([text] is the
     * comment-stripped body), or a sentinel for a plugin id backed by an imperative `Plugin<Project>` Kotlin
     * class ([imperative] = true, [text] empty) whose configuration the tolerant reader can't evaluate.
     */
    internal data class ConventionScript(val text: String, val imperative: Boolean)

    /**
     * The `buildSrc`/`build-logic` convention plugins + shared `const val` version/coordinate constants a
     * modern multi-module Gradle build hides its dependencies and Android config in. Built once per
     * [parse]; a module applying a convention plugin id inherits that script's `android`/`dependencies`/
     * `plugins` blocks, and `implementation(Deps.x)`-style references resolve through [constants].
     */
    internal data class ConventionIndex(
        val conventions: Map<String, ConventionScript>,
        val constants: Map<String, String>,
    ) {
        val isEmpty: Boolean get() = conventions.isEmpty() && constants.isEmpty()

        companion object {
            val EMPTY = ConventionIndex(emptyMap(), emptyMap())
        }
    }

    /**
     * The KMP target the project at [root] is imported for, or null when there is nothing to choose: no
     * module declares both an Android and a JVM target. Reads the scripts, so call it off the main thread.
     */
    fun kmpTargetChoice(root: Path): GradleKmp.Platform? {
        val spec = parse(root) ?: return null
        val choosable = spec.modules.any { m ->
            m.kmp?.available?.containsAll(listOf(GradleKmp.Platform.ANDROID, GradleKmp.Platform.JVM)) == true
        }
        return if (choosable) GradleKmp.preferredPlatform(root) else null
    }

    /** Parse the Gradle project at [root], or null if it doesn't look importable. */
    /**
     * Read the project at [root]. A Kotlin Multiplatform module declaring both an Android and a JVM target is read
     * for [kmpPreference] when given, else for the project's preference ([GradleKmp.preferredPlatform]); the
     * importer reads it both ways to record every target (see `KmpShapes`).
     */
    fun parse(root: Path, kmpPreference: GradleKmp.Platform? = null): ProjectSpec? {
        if (!isGradleProject(root)) return null
        val notes = ArrayList<String>()
        val settings = SETTINGS_FILES.firstNotNullOfOrNull { readStripped(root.resolve(it)) }
        val name = parseRootName(settings) ?: root.fileName?.toString() ?: "project"

        val catalog = CATALOG_FILES.firstNotNullOfOrNull { readOrNull(root.resolve(it)) }
            ?.let { runCatching { GradleVersionCatalog.parse(it) }.getOrNull() } ?: GradleVersionCatalog.EMPTY
        val rootBuild = BUILD_FILES.firstNotNullOfOrNull { readStripped(root.resolve(it)) } ?: ""
        val rootVars = resolveVars(readProperties(root) + collectVars(rootBuild))
        val conventions = buildConventionIndex(root)

        val paths = parseIncludes(settings).ifEmpty { discoverModuleDirs(root) }
        val moduleNames = moduleNames(paths, root)
        val context = ProjectContext(
            rootName = name,
            composeVersion = catalog.plugins.values.firstOrNull { it.id == COMPOSE_MP_PLUGIN }?.version
                ?.takeIf { it.isNotBlank() }
                ?: listOfNotNull(rootBuild, settings).firstNotNullOfOrNull { composePluginVersion(it) },
            kotlinVersion = projectKotlinVersion(root, catalog, rootBuild, settings, rootVars),
            sharedGroup = listOf("allprojects", "subprojects").firstNotNullOfOrNull { block ->
                GradleScript.blockBody(rootBuild, block)?.let { firstGroup(it, GROUP_ASSIGNMENT) }
            },
            kmpPreference = kmpPreference ?: GradleKmp.preferredPlatform(root),
            buildConfigByDefault = rootVars["android.defaults.buildfeatures.buildconfig"]?.trim() == "true" ||
                agpMajorVersion(catalog, rootBuild, settings)?.let { it < 8 } == true,
        )
        val modules = paths.mapNotNull { parseModule(root, it, catalog, rootVars, conventions, moduleNames, context, notes) }
        if (modules.isEmpty()) return null
        if (!catalog.isEmpty) notes.add("Read a version catalog (gradle/libs.versions.toml).")
        if (conventions.conventions.isNotEmpty())
            notes.add("Read ${conventions.conventions.size} convention plugin(s) from buildSrc/build-logic.")
        val repos = parseRepositories(settings, rootBuild, notes)
        return ProjectSpec(name, modules.distinctBy { it.name }, SyncReport(notes), repos)
    }

    /**
     * The IDE module name for each Gradle path: its last segment (`:feature:home` → `home`), unless another
     * included path ends in the same segment. Then every one of them is named by its whole path
     * (`:core:common` → `core-common`, `:feature:common` → `feature-common`). Naming both `common` made the
     * import keep only the first and point every `project(":…:common")` dependency at it.
     */
    private fun moduleNames(paths: List<String>, root: Path): Map<String, String> {
        val rootName = root.fileName?.toString() ?: "app"
        fun leaf(path: String) = path.trimEnd(':').substringAfterLast(':').ifEmpty { rootName }
        val leafCounts = paths.groupingBy { leaf(it) }.eachCount()
        return paths.associate { path ->
            val leaf = leaf(path)
            normalizeGradlePath(path) to
                if ((leafCounts[leaf] ?: 0) > 1) path.trim(':').replace(':', '-').ifEmpty { leaf } else leaf
        }
    }

    private fun normalizeGradlePath(path: String): String = ":" + path.trim(':')

    private fun parseRootName(settings: String?): String? =
        settings?.let { firstGroup(it, """rootProject\.name\s*=\s*['"]([^'"]+)['"]""") }

    /** Gradle paths from `include ':app', ':feature:core'` (Groovy + Kotlin DSL). */
    private fun parseIncludes(settings: String?): List<String> {
        if (settings == null) return emptyList()
        val out = LinkedHashSet<String>()
        for (line in settings.lineSequence()) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("include")) continue
            for (m in Regex("""['"](:[^'"]+)['"]""").findAll(trimmed)) out.add(m.groupValues[1])
        }
        return out.toList()
    }

    /** Fallback when there's no `include`: child dirs that hold a build script, else `:app` / the root. */
    private fun discoverModuleDirs(root: Path): List<String> {
        val children = runCatching {
            Files.newDirectoryStream(root).use { stream ->
                stream.filter { Files.isDirectory(it) && BUILD_FILES.any { b -> Files.exists(it.resolve(b)) } }
                    .map { ":" + it.fileName.toString() }.sorted()
            }
        }.getOrDefault(emptyList())
        if (children.isNotEmpty()) return children
        if (Files.isDirectory(root.resolve("app"))) return listOf(":app")
        return if (Files.isDirectory(root.resolve("src"))) listOf(":") else emptyList()
    }

    private fun parseModule(
        root: Path,
        gradlePath: String,
        catalog: GradleVersionCatalog,
        rootVars: Map<String, String>,
        conventions: ConventionIndex,
        moduleNames: Map<String, String>,
        context: ProjectContext,
        notes: MutableList<String>,
    ): ModuleSpec? {
        val dirRel = gradlePath.trim(':').replace(':', '/')
        val dir = if (dirRel.isEmpty()) root else root.resolve(dirRel)
        if (!Files.isDirectory(dir)) return null
        val build = BUILD_FILES.firstNotNullOfOrNull { readStripped(dir.resolve(it)) } ?: ""
        val name = moduleNames[normalizeGradlePath(gradlePath)]
            ?: gradlePath.trimEnd(':').substringAfterLast(':').ifEmpty { root.fileName?.toString() ?: "app" }
        // Constants from buildSrc/build-logic (`object Deps { const val x = "…" }`) join the interpolation
        // map so `implementation(Deps.x)` and `"g:a:${Versions.y}"` resolve; module-local vars win.
        val vars = resolveVars(rootVars + conventions.constants + readProperties(dir) + collectVars(build))

        // Expand the module's own plugins into an EFFECTIVE set by following applied convention plugins, and
        // collect each convention's android/dependencies blocks (module's own FIRST, so it wins on merge).
        val plugins = LinkedHashSet(collectPluginIds(build, catalog))
        val androidTexts = ArrayList<String>()
        val depBodies = ArrayList<String>()
        val conventionTexts = ArrayList<String>()
        GradleScript.blockBody(build, "android")?.let { androidTexts.add(it) }
        run {
            val visited = HashSet<String>()
            val queue = ArrayDeque(plugins.toList())
            while (queue.isNotEmpty()) {
                val id = queue.removeFirst()
                if (!visited.add(id)) continue
                val conv = conventions.conventions[id] ?: continue
                if (conv.imperative) {
                    notes.add("$name: applies convention plugin `$id` implemented as a Kotlin class; its " +
                        "Android/dependency config could not be read. Configure manually or re-sync after conversion.")
                    continue
                }
                for (p in collectPluginIds(conv.text, catalog)) { plugins.add(p); queue.add(p) }
                GradleScript.blockBody(conv.text, "android")?.let { androidTexts.add(it) }
                GradleScript.blockBody(conv.text, "dependencies")?.let { depBodies.add(it) }
                conventionTexts.add(conv.text)
            }
        }

        noteUnrunCodeGenerators(name, plugins, listOf(build) + conventionTexts, catalog, notes)

        // Kotlin Multiplatform. Its script nests a `dependencies { }` inside each source set, so only the
        // TOP-LEVEL block is the module's own; the source sets' are read per set, once it is known which sets
        // the modeled target compiles. The `kotlin { }` block may live in a convention plugin instead.
        val androidPlugin = ANDROID_PLUGINS.any { it in plugins || it in build }
        val kmp = if (GradleKmp.PLUGIN_ID !in plugins) null else {
            val kotlinScript = (listOf(build) + conventionTexts)
                .firstOrNull { text -> GradleScript.childBlocks(text).any { it.name == "kotlin" } } ?: build
            GradleKmp.parse(kotlinScript, androidPlugin, context.kmpPreference)
        }
        val ownDeps = if (kmp != null) GradleScript.childBlocks(build).firstOrNull { it.name == "dependencies" }?.body
        else GradleScript.blockBody(build, "dependencies")
        ownDeps?.let { depBodies.add(0, it) }
        kmp?.androidConfig?.let { androidTexts.add(0, it) }

        // Field chain: try each android block (module first, conventions after), then the loose build script.
        val androidSearch = androidTexts + build
        fun androidInt(keyPattern: String): Int? = androidSearch.firstNotNullOfOrNull { androidInt(it, keyPattern, catalog) }
        fun androidStr(pattern: String): String? = androidSearch.firstNotNullOfOrNull { firstGroup(it, pattern) }
        val hasAndroidBlock = androidTexts.isNotEmpty()

        var kind = when {
            "com.android.application" in plugins || "com.android.application" in build -> Kind.ANDROID_APP
            "com.android.library" in plugins || "com.android.library" in build -> Kind.ANDROID_LIB
            KMP_ANDROID_LIBRARY_PLUGIN in plugins || KMP_ANDROID_LIBRARY_PLUGIN in build -> Kind.ANDROID_LIB
            else -> Kind.JAVA
        }
        if (kmp != null) {
            // The modeled target decides: a KMP module imported for its JVM (or common) code is a JVM module
            // whatever else the script applies, and one imported for Android needs the Android pipeline even
            // when its plugin was applied somewhere the reader cannot see.
            if (kmp.platform != GradleKmp.Platform.ANDROID) kind = Kind.JAVA
            else if (kind == Kind.JAVA) {
                kind = Kind.ANDROID_LIB
                notes.add("$name: declares an Android target but no Android Gradle plugin was found in the readable " +
                    "scripts; imported it as an Android library. SDK levels may be incomplete.")
            }
            notes.add(kmpNote(name, kmp))
        }
        // Kind fallback: a module whose Android plugin is applied via an unreadable (imperative) convention
        // plugin looks like plain Java. Infer an Android module from a manifest / res dir so it isn't lost.
        if (kind == Kind.JAVA && kmp == null) {
            val manifest = dir.resolve("src/main/AndroidManifest.xml")
            val hasManifest = Files.exists(manifest)
            if (hasManifest || Files.isDirectory(dir.resolve("src/main/res"))) {
                val mtext = readOrNull(manifest) ?: ""
                kind = if (mtext.contains("<application") && mtext.contains("android.intent.action.MAIN"))
                    Kind.ANDROID_APP else Kind.ANDROID_LIB
                notes.add("$name: no Android Gradle plugin was found in the readable scripts (likely applied via " +
                    "a convention plugin); inferred an ${if (kind == Kind.ANDROID_APP) "application" else "library"} " +
                    "module from its manifest/resources. SDK levels and some settings may be incomplete.")
            }
        }

        val isKotlin = plugins.any { "kotlin" in it } || "kotlin(\"" in build
        val composeBuildFeature = androidTexts.any {
            GradleScript.blockBody(it, "buildFeatures")?.let { bf -> Regex("""compose\s*=?\s*true""").containsMatchIn(bf) } ?: false
        }
        val isCompose = plugins.any { "compose" in it } || composeBuildFeature
        val viewBinding = androidTexts.any {
            GradleScript.blockBody(it, "buildFeatures")?.let { bf -> Regex("""viewBinding\s*=?\s*true""").containsMatchIn(bf) } ?: false
        }
        val coreLibraryDesugaring = androidTexts.any { CORE_LIBRARY_DESUGARING_RE.containsMatchIn(it) }
        val parcelize = plugins.any { "parcelize" in it }
        val serialization = plugins.any { "serialization" in it }
        val buildConfigFeature = androidTexts.firstNotNullOfOrNull {
            GradleScript.blockBody(it, "buildFeatures")?.let { bf -> firstGroup(bf, """buildConfig\s*=?\s*(true|false)""") }
        }?.toBooleanStrictOrNull()

        // The module's own blocks, then each modeled KMP source set's: a test set's declarations are test-scoped
        // whatever configuration they name. The first declaration of a coordinate wins, so main beats test.
        val kotlinVersion = context.kotlinVersion ?: kotlinPluginVersion(build, vars)
        val parsedDeps = (listOf(depBodies.joinToString("\n") to false) + kmp?.dependencyBodies.orEmpty())
            .map { (body, test) ->
                parseDependencies(body, catalog, vars, name, moduleNames, context.composeVersion, kotlinVersion, notes, testOnly = test)
            }
        val maven = withKotlinTestFramework(
            parsedDeps.flatMap { it.first }.distinctBy { it.coordinate to it.variant },
            listOf(build) + conventionTexts,
        )
        val moduleDeps = parsedDeps.flatMap { it.second }.distinctBy { it.name }
        val platforms = parsedDeps.flatMap { it.third }.distinctBy { it.coordinate to it.variant }
        val manifest = KMP_MANIFEST.takeIf { kmp?.platform == GradleKmp.Platform.ANDROID && Files.isRegularFile(dir.resolve(it)) }

        if (hasAndroidBlock) noteUnmodeledAndroid(name, androidTexts, notes)

        val defaultConfig = androidSearch.firstNotNullOfOrNull { GradleScript.blockBody(it, "defaultConfig") }
        val placeholders = defaultConfig?.let { parseManifestPlaceholders(it, vars) } ?: emptyMap()
        val buildTypeSpecs = mergeByName(androidTexts.map { parseBuildTypes(it, vars) }) { it.name }
        val flavorSpecs = mergeByName(androidTexts.map { parseProductFlavors(it, vars) }) { it.name }
        // A placeholder whose value isn't a plain string (a function call, a computed property) can't be read.
        // Say so, rather than let the build fail later on an unresolved `${…}` in a dependency's manifest.
        if (androidTexts.any { "manifestPlaceholders" in it } && placeholders.isEmpty() &&
            buildTypeSpecs.all { it.manifestPlaceholders.isEmpty() } &&
            flavorSpecs.all { it.manifestPlaceholders.isEmpty() }
        ) notes.add(
            "$name: manifestPlaceholders is declared but none of its values could be read. Set them in " +
                "Module Settings if a dependency's manifest needs them.",
        )

        val defaultBuildConfigFields = defaultConfig?.let { parseBuildConfigFields(it, vars) }.orEmpty()
        return ModuleSpec(
            name = name,
            dirRel = dirRel,
            kind = kind,
            namespace = androidStr("""namespace\s*=?\s*['"]([\w.]+)['"]""")
                ?: androidStr("""applicationId\s*=?\s*['"]([\w.]+)['"]""")
                ?: manifestPackage(dir.resolve(manifest ?: DEFAULT_MANIFEST)),
            compileSdk = androidInt("""compileSdk(?:Version)?"""),
            minSdk = androidInt("""minSdk(?:Version)?"""),
            targetSdk = androidInt("""targetSdk(?:Version)?"""),
            versionCode = defaultConfig?.let { firstGroup(it, """versionCode\s*=?\s*\(?\s*(\d+)""")?.toIntOrNull() },
            versionName = defaultConfig?.let { firstGroup(it, """versionName\s*=?\s*['"]([^'"]+)['"]""") },
            applicationId = defaultConfig?.let { firstGroup(it, """applicationId\s*=?\s*['"]([\w.]+)['"]""") },
            nonTransitiveRClass = vars["android.nonTransitiveRClass"]?.trim()?.toBooleanStrictOrNull(),
            coreLibraryDesugaring = coreLibraryDesugaring,
            manifestPlaceholders = placeholders,
            isKotlin = isKotlin,
            isCompose = isCompose,
            viewBinding = viewBinding,
            parcelize = parcelize,
            serialization = serialization,
            kspProcessors = detectKspProcessors(maven.map { it.coordinate }),
            mavenDeps = maven,
            moduleDeps = moduleDeps,
            platformDeps = platforms,
            flavorDimensions = androidTexts.flatMap { flavorDimensions(it) }.distinct(),
            buildTypes = buildTypeSpecs,
            productFlavors = flavorSpecs,
            noCompress = androidTexts.flatMapTo(LinkedHashSet()) { parseNoCompress(it, vars) },
            kmp = kmp?.let { KmpModule(it.platform, it.sourceSets, it.available) },
            manifest = manifest,
            composeResources = if (kmp == null || COMPOSE_MP_PLUGIN !in plugins) null
            else composeResources(build, dir, gradlePath, kmp, context),
            optIns = parseOptIns(build),
            explicitApi = parseExplicitApi(build),
            buildConfigFields = defaultBuildConfigFields,
            // As AGP decides it: the KMP Android-library plugin never generates one; otherwise the module's own
            // `buildFeatures.buildConfig`, else on when it declares fields, else the project's default.
            buildConfig = when {
                "com.android.kotlin.multiplatform.library" in plugins -> false
                buildConfigFeature != null -> buildConfigFeature
                defaultBuildConfigFields.isNotEmpty() || buildTypeSpecs.any { it.buildConfigFields.isNotEmpty() } ||
                    flavorSpecs.any { it.buildConfigFields.isNotEmpty() } -> true
                else -> context.buildConfigByDefault
            },
            kotlinBuildConfig = if (GMAZZO_BUILD_CONFIG !in plugins) null else parseKotlinBuildConfig(
                build, vars,
                fallbackPackage = androidStr("""namespace\s*=?\s*['"]([\w.]+)['"]""") ?: firstGroup(build, GROUP_ASSIGNMENT) ?: "",
                module = name, notes = notes,
            ),
        )
    }

    private const val GMAZZO_BUILD_CONFIG = "com.github.gmazzo.buildconfig"

    /**
     * The module's top-level `buildConfig { }` (the gmazzo plugin's, not AGP's `buildFeatures.buildConfig`):
     * `packageName(…)`, `className(…)`, `useKotlinOutput { internalVisibility = false }`, and each
     * `buildConfigField` in the plugin's forms: `("String", "NAME", "\"value\"")` with a Java type and a code
     * expression, `<String>("NAME", "value")` and `("NAME", "value" | true | 42 | 42L)` with a typed value. A field
     * whose value is computed (`provider { … }`) is skipped with a note. With no package given it lands in the
     * Android namespace, else the project group, as the plugin defaults it.
     */
    internal fun parseKotlinBuildConfig(
        build: String,
        vars: Map<String, String>,
        fallbackPackage: String,
        module: String,
        notes: MutableList<String>,
    ): KotlinBuildConfigSpec {
        val body = GradleScript.childBlocks(build).firstOrNull { it.name == "buildConfig" }?.body.orEmpty()
        fun setting(key: String) = firstGroup(body, """\b$key\s*(?:\(|=|\.set\()\s*["']([^"']+)["']""")
        val fields = ArrayList<BuildConfigFieldSpec>()
        for (st in GradleScript.statements(body).map { it.trim() }.filter { it.startsWith("buildConfigField") }) {
            val generic = firstGroup(st, """^buildConfigField\s*<\s*([\w.]+)\s*>""")
            val argsText = st.substringAfter('(', "").substringBeforeLast(')', "")
            val literals = stringLiterals(argsText).map { (text, interp) -> if (interp) interpolate(text, vars) else text }
            val field = when {
                generic == null && literals.size >= 3 -> BuildConfigFieldSpec(kotlinType(literals[0]), literals[1], literals[2])
                literals.isNotEmpty() -> {
                    val name = literals[0]
                    val rest = argsText.substringAfter(',', "").trim()
                    when {
                        rest.startsWith("\"") || rest.startsWith("'") ->
                            BuildConfigFieldSpec(generic ?: "String", name, kotlinString(literals.getOrNull(1) ?: ""))
                        rest == "true" || rest == "false" -> BuildConfigFieldSpec(generic ?: "Boolean", name, rest)
                        Regex("""-?\d+""").matches(rest) -> BuildConfigFieldSpec(generic ?: "Int", name, rest)
                        Regex("""-?\d+[Ll]""").matches(rest) -> BuildConfigFieldSpec(generic ?: "Long", name, rest)
                        Regex("""-?\d*\.\d+[Ff]?""").matches(rest) ->
                            BuildConfigFieldSpec(generic ?: if (rest.endsWith("f", true)) "Float" else "Double", name, rest)
                        else -> null
                    }
                }
                else -> null
            }
            if (field == null || !Regex("""[A-Za-z_]\w*""").matches(field.name)) {
                notes.add("$module: a buildConfigField whose value is computed (`${st.take(60)}`) was skipped; give it a literal value.")
            } else fields += field
        }
        val kotlinOutput = GradleScript.childBlocks(body).firstOrNull { it.name == "useKotlinOutput" }?.body.orEmpty()
        return KotlinBuildConfigSpec(
            packageName = setting("packageName") ?: fallbackPackage,
            className = setting("className") ?: "BuildConfig",
            internalVisibility = !Regex("""internalVisibility\s*=\s*false""").containsMatchIn(kotlinOutput),
            fields = fields,
        )
    }

    /** A Java type name as Kotlin writes it (`boolean` is `Boolean`); anything else passes through. */
    private fun kotlinType(java: String): String = when (java.removePrefix("java.lang.")) {
        "boolean" -> "Boolean"; "int" -> "Int"; "long" -> "Long"; "float" -> "Float"; "double" -> "Double"
        "char" -> "Char"; "byte" -> "Byte"; "short" -> "Short"; "String" -> "String"
        else -> java
    }

    private fun kotlinString(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$") + "\""

    /**
     * The `buildConfigField`s directly in [body] (a `defaultConfig`, build-type or flavor block), in both DSLs:
     * `buildConfigField("String", "API_URL", "\"https://…\"")` and Groovy's `buildConfigField "String", "X", '"y"'`.
     * Each argument is a string literal unescaped as its DSL would (a Kotlin `\"` is a quote, a Groovy single-quoted
     * string is taken as written), with `$var` / `${var}` interpolated from the script's values. A field whose
     * arguments are not three literals (a value computed by a function call) is skipped.
     */
    internal fun parseBuildConfigFields(body: String, vars: Map<String, String> = emptyMap()): List<BuildConfigFieldSpec> =
        GradleScript.statements(body).mapNotNull { st ->
            val t = st.trim()
            if (!t.startsWith("buildConfigField")) return@mapNotNull null
            val args = stringLiterals(t.removePrefix("buildConfigField"))
            if (args.size < 3) return@mapNotNull null
            val (type, name, value) = args.take(3).map { (text, interpolates) -> if (interpolates) interpolate(text, vars) else text }
            if (!Regex("""[A-Za-z_]\w*""").matches(name)) null else BuildConfigFieldSpec(type, name, value)
        }

    /** The string literals in [text], in order: each one's unescaped content and whether it interpolates. */
    private fun stringLiterals(text: String): List<Pair<String, Boolean>> {
        val out = ArrayList<Pair<String, Boolean>>()
        var i = 0
        while (i < text.length) {
            val q = text[i]
            if (q != '"' && q != '\'') { i++; continue }
            val sb = StringBuilder()
            i++
            while (i < text.length && text[i] != q) {
                if (text[i] == '\\' && i + 1 < text.length) {
                    val c = text[i + 1]
                    sb.append(when (c) { 'n' -> '\n'; 't' -> '\t'; else -> c })
                    i += 2
                } else sb.append(text[i++])
            }
            out += sb.toString() to (q == '"')
            i++
        }
        return out
    }

    /**
     * Module-wide Kotlin opt-ins: `languageSettings { optIn("x") }` (often under `sourceSets.all { }`),
     * `compilerOptions { optIn.add("x") }` / `optIn.addAll(…)`, and `-opt-in=x` / `-Xopt-in=x` compiler args.
     * Matched case-sensitively, so the `@OptIn(…)` annotation on a DSL call is not mistaken for one.
     */
    /**
     * The explicit API mode a module script turns on: `explicitApi()` or `explicitApi = ExplicitApiMode.Strict` is
     * strict, `explicitApiWarning()` or `ExplicitApiMode.Warning` warns, as does `-Xexplicit-api=strict|warning`
     * among the compiler arguments. Null when the script sets none (or turns it off).
     */
    internal fun parseExplicitApi(build: String): String? {
        val text = GradleScript.stripComments(build)
        Regex("""["']-Xexplicit-api=(strict|warning|disable)["']""").find(text)?.let { m ->
            return m.groupValues[1].takeIf { it != "disable" }
        }
        Regex("""\bExplicitApiMode\.(Strict|Warning|Disabled)\b""").find(text)?.let { m ->
            return when (m.groupValues[1]) { "Strict" -> "strict"; "Warning" -> "warning"; else -> null }
        }
        if (Regex("""\bexplicitApiWarning\s*\(\s*\)""").containsMatchIn(text)) return "warning"
        if (Regex("""\bexplicitApi\s*\(\s*\)""").containsMatchIn(text)) return "strict"
        return null
    }

    internal fun parseOptIns(build: String): List<String> {
        val text = GradleScript.stripComments(build)
        val out = LinkedHashSet<String>()
        for (m in Regex("""\boptIn(?:\.addAll|\.add)?\s*\(([^)]*)\)""").findAll(text)) {
            Regex("""["']([\w.]+)["']""").findAll(m.groupValues[1]).forEach { out += it.groupValues[1] }
        }
        Regex("""["']-X?opt-in=([\w.]+)["']""").findAll(text).forEach { out += it.groupValues[1] }
        return out.toList()
    }

    /**
     * [deps] plus the test framework the Kotlin Gradle plugin adds for `kotlin("test")`.
     *
     * `kotlin-test` on the JVM holds only the assertions: `kotlin.test.Test`, `BeforeTest` and the other
     * annotations are typealiases in a framework artifact (`kotlin-test-junit`, `-junit5`, `-testng`), which the
     * plugin requests through a Gradle capability matching the test task's framework. Gradle users never declare
     * it, so a project read from its scripts had `assertTrue` but an unresolved `@Test`. The framework follows
     * the scripts the same way the plugin's does: `useJUnitPlatform()` is JUnit 5, `useTestNG()` is TestNG, and
     * otherwise JUnit 4, the plugin's default for JVM and Android unit tests. An explicitly declared framework
     * artifact is left alone.
     */
    private fun withKotlinTestFramework(deps: List<Dep>, scripts: List<String>): List<Dep> {
        val base = deps.filter { it.coordinate == KOTLIN_TEST || it.coordinate.startsWith("$KOTLIN_TEST:") }
        if (base.isEmpty()) return deps
        if (deps.any { d -> KOTLIN_TEST_FRAMEWORKS.any { d.coordinate == it || d.coordinate.startsWith("$it:") } }) return deps
        val framework = when {
            scripts.any { "useJUnitPlatform" in it } -> "$KOTLIN_TEST-junit5"
            scripts.any { "useTestNG" in it } -> "$KOTLIN_TEST-testng"
            else -> "$KOTLIN_TEST-junit"
        }
        return deps + base.map { d ->
            val version = d.coordinate.removePrefix(KOTLIN_TEST).removePrefix(":")
            d.copy(coordinate = if (version.isEmpty()) framework else "$framework:$version")
        }
    }

    /** What a KMP module was imported as, and what was left out, for the sync notes. */
    private fun kmpNote(module: String, kmp: GradleKmp.Spec): String {
        val sets = kmp.sourceSets.filter { !it.test }.joinToString(" + ") { it.name }
        val what = when (kmp.platform) {
            GradleKmp.Platform.ANDROID -> "its Android target ($sets)"
            GradleKmp.Platform.JVM -> "its JVM target ($sets)"
            GradleKmp.Platform.COMMON_ONLY -> "only its common code ($sets): it declares no Android or JVM target"
        }
        val skipped = if (kmp.skippedTargets.isEmpty()) "" else
            " Not modeled: ${kmp.skippedTargets.joinToString()}."
        return "$module: Kotlin Multiplatform module, imported as $what.$skipped"
    }

    /**
     * The `Res` class the Compose Gradle plugin would generate for a KMP module: the `composeResources` dirs
     * of its modeled source sets, and the package from `compose.resources { packageOfResClass = … }` or the
     * plugin's default, `<group>.<project>.generated.resources`. Null when the module has no such dirs.
     */
    private fun composeResources(
        build: String,
        dir: Path,
        gradlePath: String,
        kmp: GradleKmp.Spec,
        context: ProjectContext,
    ): ComposeResourcesSpec? {
        val dirs = kmp.sourceSets.filter { !it.test }
            .map { "src/${it.name}/${COMPOSE_RESOURCES_DIR}" }
            .filter { Files.isDirectory(dir.resolve(it)) }
        if (dirs.isEmpty()) return null
        val explicit = firstGroup(build, """packageOfResClass\s*=\s*['"]([\w.]+)['"]""")
        return ComposeResourcesSpec(
            packageName = explicit ?: defaultResPackage(build, gradlePath, context),
            publicResClass = Regex("""publicResClass\s*=\s*true""").containsMatchIn(build),
            dirs = dirs,
        )
    }

    /**
     * The Compose plugin's default `Res` package. Its parts are Gradle's `project.group`, which a subproject
     * that sets none inherits as the root project's name plus its parent's path, and `project.name`, each
     * lower-cased with `-` made `_`.
     */
    private fun defaultResPackage(build: String, gradlePath: String, context: ProjectContext): String {
        val path = gradlePath.trim(':')
        val parent = path.substringBeforeLast(':', "")
        val group = firstGroup(build, GROUP_ASSIGNMENT) ?: context.sharedGroup
            ?: if (path.isEmpty()) "" else context.rootName + if (parent.isEmpty()) "" else "." + parent.replace(':', '.')
        val project = path.substringAfterLast(':').ifEmpty { context.rootName }
        fun ident(s: String) = s.lowercase().replace('-', '_').let { if (it.firstOrNull()?.isDigit() == true) "_$it" else it }
        return (listOf(ident(group), ident(project)).filter { it.isNotBlank() } + "generated.resources").joinToString(".")
    }

    /** Merge lists of named specs (module block first), keeping the first occurrence of each name. */
    private fun <T> mergeByName(lists: List<List<T>>, name: (T) -> String): List<T> {
        val out = LinkedHashMap<String, T>()
        for (list in lists) for (item in list) out.putIfAbsent(name(item), item)
        return out.values.toList()
    }

    // --- plugins ---

    /** Plugin ids from the `plugins { }` block (`id`, `kotlin(...)`, catalog `alias`) + legacy `apply plugin:`. */
    private fun collectPluginIds(build: String, catalog: GradleVersionCatalog): Set<String> {
        val ids = LinkedHashSet<String>()
        GradleScript.blockBody(build, "plugins")?.let { body ->
            for (st in GradleScript.statements(body)) {
                firstGroup(st, """\bid\b\s*\(?\s*['"]([\w.\-]+)['"]""")?.let { ids.add(it) }
                firstGroup(st, """\bkotlin\b\s*\(?\s*['"]([\w.\-]+)['"]""")?.let { ids.add("org.jetbrains.kotlin.$it") }
                firstGroup(st, """alias\s*\(\s*libs\.plugins\.([\w.]+)""")?.let { catalog.plugin(it)?.let { p -> ids.add(p.id) } }
            }
        }
        for (m in Regex("""apply\s+plugin\s*:\s*['"]([\w.\-]+)['"]""").findAll(build)) ids.add(m.groupValues[1])
        return ids
    }

    // --- dependencies ---

    private val SCOPE_KEYWORDS = mapOf(
        "api" to DependencyScope.API,
        "implementation" to DependencyScope.IMPLEMENTATION,
        "compile" to DependencyScope.IMPLEMENTATION, // ancient Gradle alias
        "compileOnly" to DependencyScope.COMPILE_ONLY,
        "provided" to DependencyScope.COMPILE_ONLY,
        "runtimeOnly" to DependencyScope.RUNTIME_ONLY,
        "testImplementation" to DependencyScope.TEST_IMPLEMENTATION,
        "androidTestImplementation" to DependencyScope.TEST_IMPLEMENTATION,
        // Annotation/symbol processors: keep them on the compile classpath so their generated symbols resolve.
        "annotationProcessor" to DependencyScope.COMPILE_ONLY,
        "kapt" to DependencyScope.COMPILE_ONLY,
        "ksp" to DependencyScope.COMPILE_ONLY,
        // Not a Gradle built-in: `natives` is the configuration a libGDX-style build creates by hand
        // (`configurations { natives }`) to carry the per-ABI classifier jars a native library publishes,
        // paired with a task that unpacks them into `jniLibs`. The model has that as a real scope, so the
        // declarations import instead of being dropped along with the custom configuration.
        "natives" to DependencyScope.NATIVES,
        // AGP's configuration for the desugaring runtime (`desugar_jdk_libs`), which L8 compiles into the APK. A
        // scope of its own, so the runtime never lands on the compile or dex classpath.
        "coreLibraryDesugaring" to DependencyScope.CORE_LIBRARY_DESUGARING,
    )

    /** `isCoreLibraryDesugaringEnabled = true` (Kotlin DSL), `coreLibraryDesugaringEnabled true` or `= true`
     *  (Groovy), inside `compileOptions { }` or dotted onto it. */
    private val CORE_LIBRARY_DESUGARING_RE = Regex("""\b(?:is)?[cC]oreLibraryDesugaringEnabled\s*(?:=\s*)?\(?\s*true\b""")

    /** A `group:name[:version[:classifier]]` coordinate. The classifier segment is what addresses a module's
     *  secondary artifacts (`gdx-platform:1.14.2:natives-arm64-v8a`), which for some modules is all they
     *  publish; without it such a declaration matched nothing and was skipped. */
    private val COORD_RE = Regex("""[\w.\-]+:[\w.\-]+(?::[\w.\-+]*(?::[\w.\-+]+)?)?""")

    private fun parseDependencies(
        depBody: String,
        catalog: GradleVersionCatalog,
        vars: Map<String, String>,
        module: String,
        moduleNames: Map<String, String>,
        composeVersion: String?,
        kotlinVersion: String?,
        notes: MutableList<String>,
        /** Every declaration is test-scoped: the block belongs to a KMP test source set (`commonTest`). */
        testOnly: Boolean = false,
    ): Triple<List<Dep>, List<ModuleDep>, List<PlatformDep>> {
        val maven = LinkedHashMap<String, Dep>()
        val modules = LinkedHashMap<String, ModuleDep>()
        val platforms = LinkedHashMap<String, PlatformDep>()

        fun addLib(declared: String, scope: DependencyScope, variant: String?, isPlatform: Boolean) {
            // The Kotlin Gradle plugin versions every `org.jetbrains.kotlin` module declared without one
            // (`kotlin("test")`, a catalog entry with no version) at its own version. Left versionless, nothing
            // here supplies one and the dependency could not be resolved.
            val coord = if (kotlinVersion != null && declared.startsWith(KOTLIN_GROUP) && declared.count { it == ':' } == 1)
                "$declared:$kotlinVersion" else declared
            if (isPlatform) platforms.putIfAbsent("$coord|$variant", PlatformDep(coord, scope, variant))
            else maven.putIfAbsent("$coord|$variant", Dep(coord, scope, variant))
        }

        // Resolve a dependency *reference* — a catalog accessor (`libs.x` / `libs.bundles.x`), a
        // `kotlin("x")` shorthand, or an inline `"g:a:v"` coordinate — into [addLib].
        fun addRef(text: String, scope: DependencyScope, variant: String?, isPlatform: Boolean) {
            when {
                "libs.bundles." in text -> {
                    val alias = firstGroup(text, """libs\.bundles\.([\w.]+)""") ?: return
                    val entries = catalog.bundle(alias)
                    if (entries.isEmpty()) notes.add("$module: unresolved catalog bundle `libs.bundles.$alias`.")
                    for (e in entries) addLib(e.coordinate, scope, variant, isPlatform)
                }
                Regex("""\blibs\.[\w.]+""").containsMatchIn(text) && "libs.plugins." !in text -> {
                    val alias = firstGroup(text, """\blibs\.([\w.]+)""") ?: return
                    val e = catalog.library(alias)
                    if (e == null) notes.add("$module: unresolved catalog reference `libs.$alias`.")
                    else addLib(e.coordinate, scope, variant, isPlatform)
                }
                Regex("""\bkotlin\s*\(\s*['"]""").containsMatchIn(text) -> {
                    GradleScript.firstQuoted(text.substringAfter("kotlin"))
                        ?.let { addLib("org.jetbrains.kotlin:kotlin-$it", scope, variant, isPlatform) }
                }
                COMPOSE_ACCESSOR.containsMatchIn(text) -> {
                    val path = COMPOSE_ACCESSOR.find(text)!!.groupValues[1]
                    val coordinate = composeVersion?.let { composeAccessorCoordinate(path, it) }
                    if (coordinate != null) addLib(coordinate, scope, variant, isPlatform)
                    else notes.add(
                        if (composeVersion == null) "$module: `compose.$path` needs the Compose Multiplatform " +
                            "plugin's version, which was not found in the readable scripts."
                        else "$module: unknown Compose Multiplatform accessor `compose.$path`."
                    )
                }
                else -> {
                    // A bare constant reference — `implementation(Deps.okhttp)` — resolved through the
                    // buildSrc/build-logic constants folded into [vars] (see [lookupVar]).
                    val bareRef = firstGroup(text, """^[A-Za-z]\w*\s*\(?\s*([A-Za-z_][\w.]*)\s*\)?\s*$""")
                    val resolved = bareRef?.let { lookupVar(vars, it) }
                    if (resolved != null && COORD_RE.matches(resolved)) addLib(resolved, scope, variant, isPlatform)
                    else coordinateFrom(text, vars, module, notes)?.let { addLib(it, scope, variant, isPlatform) }
                }
            }
        }

        val statements = GradleScript.statements(depBody)

        // A BOM bound to a local val — `val composeBom = platform(libs.androidx.compose.bom)` — then used as
        // `implementation(composeBom)`. Map the var to the platform's reference so those uses resolve as a BOM
        // (otherwise every versionless catalog library the BOM aligns would fail to resolve a version).
        val platformVals = HashMap<String, String>()
        for (st in statements) {
            firstTwo(st, """^(?:val|def)\s+(\w+)\s*=\s*(?:enforced)?[Pp]latform\s*\(\s*(.+?)\s*\)\s*$""")
                ?.let { (name, arg) -> platformVals[name] = arg.trim() }
        }

        for (st in statements) {
            val (declaredScope, variant) = scopeAndVariant(st) ?: continue
            val scope = if (testOnly) DependencyScope.TEST_IMPLEMENTATION else declaredScope
            val isPlatform = Regex("""\b(?:enforced)?[Pp]latform\s*\(""").containsMatchIn(st)
            // `implementation(composeBom)` where `composeBom = platform(...)` → resolve the BOM reference.
            val soleArg = firstGroup(st, """^[A-Za-z]\w*\s*\(?\s*([A-Za-z_]\w*)\s*\)?\s*$""")
            if (soleArg != null && soleArg in platformVals) {
                addRef(platformVals.getValue(soleArg), scope, variant, isPlatform = true)
                continue
            }
            if ("project(" in st) {
                firstGroup(st, """project\s*\(\s*(?:path\s*[:=]\s*)?['"](:[\w:\-]+)['"]""")?.let { path ->
                    val n = moduleNames[normalizeGradlePath(path)] ?: path.trimEnd(':').substringAfterLast(':')
                    if (n.isNotEmpty()) modules.putIfAbsent(n, ModuleDep(n, scope, variant))
                }
            } else if (PROJECTS_ACCESSOR.containsMatchIn(st)) {
                // Type-safe project accessors (`implementation(projects.shared)`), the KMP wizard's default.
                val accessor = PROJECTS_ACCESSOR.find(st)!!.groupValues[1]
                val n = moduleByAccessor(accessor, moduleNames)
                if (n == null) notes.add("$module: no included project matches `projects.$accessor`.")
                else modules.putIfAbsent(n, ModuleDep(n, scope, variant))
            } else {
                addRef(st, scope, variant, isPlatform)
            }
        }
        return Triple(maven.values.toList(), modules.values.toList(), platforms.values.toList())
    }

    /** The module a type-safe accessor names: each path segment camel-cased (`:core:data-api` is
     *  `core.dataApi`), compared ignoring case as Gradle's own generated accessors are unique that way. */
    private fun moduleByAccessor(accessor: String, moduleNames: Map<String, String>): String? =
        moduleNames.entries.firstOrNull { (path, _) ->
            path.trim(':').split(':').joinToString(".") { camelCase(it) }.equals(accessor, ignoreCase = true)
        }?.value

    private fun camelCase(segment: String): String =
        segment.split('-', '_').filter { it.isNotEmpty() }.mapIndexed { i, part ->
            if (i == 0) part else part.replaceFirstChar { it.uppercaseChar() }
        }.joinToString("")

    /**
     * The coordinate behind a Compose Multiplatform plugin accessor (`compose.material3`), versioned by the
     * plugin as the plugin itself does. Null for one this table does not know.
     *
     * Most artifacts carry the plugin's own version. Two do not, as read from the plugin jars on Maven
     * Central (`ComposeBuildConfig` and `ComposePlugin$Dependencies`, 1.6.11 through 1.13.0-alpha02):
     * Material 3 is pinned at 1.9.0 from plugin 1.9.0 on, and the extended icons at 1.7.3 from 1.8.0 on.
     */
    internal fun composeAccessorCoordinate(path: String, version: String): String? = when (path) {
        "runtime" -> "org.jetbrains.compose.runtime:runtime:$version"
        "runtimeSaveable" -> "org.jetbrains.compose.runtime:runtime-saveable:$version"
        "foundation" -> "org.jetbrains.compose.foundation:foundation:$version"
        "animation" -> "org.jetbrains.compose.animation:animation:$version"
        "animationGraphics" -> "org.jetbrains.compose.animation:animation-graphics:$version"
        "material" -> "org.jetbrains.compose.material:material:$version"
        "material3" -> "org.jetbrains.compose.material3:material3:${material3Version(version)}"
        "material3AdaptiveNavigationSuite" ->
            "org.jetbrains.compose.material3:material3-adaptive-navigation-suite:${material3Version(version)}"
        // Frozen at 1.7.3 when the icons stopped being released with Compose (plugin 1.8).
        "materialIconsExtended" -> "org.jetbrains.compose.material:material-icons-extended:" +
            if (versionAtLeast(version, 1, 8)) "1.7.3" else version
        "ui" -> "org.jetbrains.compose.ui:ui:$version"
        "uiUtil" -> "org.jetbrains.compose.ui:ui-util:$version"
        "uiTooling" -> "org.jetbrains.compose.ui:ui-tooling:$version"
        "preview" -> "org.jetbrains.compose.ui:ui-tooling-preview:$version"
        "components.resources" -> "org.jetbrains.compose.components:components-resources:$version"
        "components.uiToolingPreview" -> "org.jetbrains.compose.components:components-ui-tooling-preview:$version"
        "desktop.common" -> "org.jetbrains.compose.desktop:desktop:$version"
        "desktop.currentOs" -> "org.jetbrains.compose.desktop:desktop-jvm-${hostOsClassifier()}:$version"
        else -> null
    }

    /** Material 3's version under Compose Multiplatform plugin [version] (see [composeAccessorCoordinate]). */
    private fun material3Version(version: String): String =
        if (versionAtLeast(version, 1, 9)) MATERIAL3_PINNED_VERSION else version

    private fun versionAtLeast(version: String, major: Int, minor: Int): Boolean {
        val parts = version.split('.', '-').mapNotNull { it.toIntOrNull() }
        val (ma, mi) = (parts.getOrNull(0) ?: 0) to (parts.getOrNull(1) ?: 0)
        return ma > major || (ma == major && mi >= minor)
    }

    /** `compose.desktop.currentOs`: the Skiko platform of the machine doing the import. */
    private fun hostOsClassifier(): String {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        val arch = System.getProperty("os.arch").orEmpty().lowercase()
        val cpu = if (arch == "aarch64" || arch == "arm64") "arm64" else "x64"
        return when {
            "mac" in os || "darwin" in os -> "macos-$cpu"
            "win" in os -> "windows-$cpu"
            else -> "linux-$cpu"
        }
    }

    /** The scope for a dependency statement's leading configuration, plus the build-variant qualifier a
     *  `debugImplementation`/`freeApi`-style config carries (`null` for a plain, shared configuration). */
    private fun scopeAndVariant(st: String): Pair<DependencyScope, String?>? {
        // Two spellings of the same statement. A built-in configuration is called directly
        // (`implementation("…")`); one the script created itself has no generated accessor and is addressed
        // by name in the Kotlin DSL (`"natives"("…")`), which is also the form this project's own Gradle
        // export writes, so an exported project imports back with its native libraries intact.
        val kw = firstGroup(st, """^\s*["']([A-Za-z]\w*)["']\s*\(""")
            ?: firstGroup(st, """^\s*([A-Za-z]\w*)[\s(]""")
            ?: return null
        SCOPE_KEYWORDS[kw]?.let { return it to null }
        fun variantScope(suffix: String, base: DependencyScope): Pair<DependencyScope, String?>? {
            if (!kw.endsWith(suffix) || kw.length == suffix.length) return null
            val prefix = kw.removeSuffix(suffix)
            return if (prefix == "test" || prefix == "androidTest") DependencyScope.TEST_IMPLEMENTATION to null
            else base to prefix.replaceFirstChar { it.lowercase() }
        }
        variantScope("Implementation", DependencyScope.IMPLEMENTATION)?.let { return it }
        variantScope("Api", DependencyScope.API)?.let { return it }
        variantScope("CompileOnly", DependencyScope.COMPILE_ONLY)?.let { return it }
        variantScope("RuntimeOnly", DependencyScope.RUNTIME_ONLY)?.let { return it }
        return null
    }

    /** Extract the coordinate string from a dependency statement, interpolating `$var`/`${var}`; null if none. */
    private fun coordinateFrom(st: String, vars: Map<String, String>, module: String, notes: MutableList<String>): String? {
        val quoted = Regex("""['"]([^'"]*)['"]""").findAll(st).map { it.groupValues[1] }
            .firstOrNull { it.contains(':') } ?: return null
        val resolved = interpolate(quoted, vars)
        if (resolved.contains('$')) {
            notes.add("$module: couldn't resolve a version variable in `$resolved`.")
            return null
        }
        return if (COORD_RE.matches(resolved)) resolved else null
    }

    // --- android block ---

    /** An android SDK int like `compileSdk 34` / `compileSdk = 34`, or the catalog form
     *  `compileSdk = libs.versions.compileSdk.get().toInt()` resolved through the version [catalog]. */
    private fun androidInt(text: String, keyPattern: String, catalog: GradleVersionCatalog): Int? {
        firstGroup(text, """$keyPattern\s*=?\s*\(?\s*(\d+)""")?.toIntOrNull()?.let { return it }
        val accessor = firstGroup(text, """$keyPattern\s*=?\s*\(?\s*libs\.versions\.([\w.]+)""") ?: return null
        // Drop trailing method calls (`.get`, `.toInt`, …) a segment at a time until the accessor resolves.
        var a = accessor
        repeat(5) {
            catalog.version(a)?.toIntOrNull()?.let { return it }
            if ('.' !in a) return null
            a = a.substringBeforeLast('.')
        }
        return null
    }

    private fun flavorDimensions(android: String): List<String> =
        GradleScript.statements(android).filter { it.trimStart().startsWith("flavorDimensions") }
            .flatMap { Regex("""['"]([\w.\-]+)['"]""").findAll(it).map { m -> m.groupValues[1] } }
            .distinct()

    private val RESERVED_CONFIG_BLOCKS = setOf("all", "each", "configureEach", "forEach", "getByName", "named", "create", "register")

    private fun parseBuildTypes(android: String, vars: Map<String, String>): List<BuildTypeSpec> {
        val body = GradleScript.blockBody(android, "buildTypes") ?: return emptyList()
        return GradleScript.childBlocks(body).filter { it.name !in RESERVED_CONFIG_BLOCKS }.map { b ->
            val proguard = LinkedHashSet<String>()
            for (st in GradleScript.statements(b.body)) {
                if (!Regex("""proguardFiles?|setProguardFiles|getDefaultProguardFile""").containsMatchIn(st)) continue
                for (m in Regex("""['"]([^'"]+)['"]""").findAll(st)) proguard.add(m.groupValues[1])
            }
            BuildTypeSpec(
                name = b.name,
                minifyEnabled = Regex("""(?:is)?[Mm]inifyEnabled\s*=?\s*true""").containsMatchIn(b.body),
                shrinkResources = Regex("""(?:is)?[Ss]hrinkResources\s*=?\s*true""").containsMatchIn(b.body),
                debuggable = firstGroup(b.body, """(?:is)?[Dd]ebuggable\s*=?\s*(true|false)""")?.toBooleanStrictOrNull(),
                applicationIdSuffix = firstGroup(b.body, """applicationIdSuffix\s*=?\s*['"]([^'"]+)['"]"""),
                versionNameSuffix = firstGroup(b.body, """versionNameSuffix\s*=?\s*['"]([^'"]+)['"]"""),
                proguardFiles = proguard.toList(),
                manifestPlaceholders = parseManifestPlaceholders(b.body, vars),
                buildConfigFields = parseBuildConfigFields(b.body, vars),
            )
        }
    }

    private val UNMODELED_ANDROID = listOf("resValue", "abiFilters")

    /**
     * Gradle plugins that generate code at build time which CodeAssist does not run. The project still imports
     * and builds while nothing uses that code (a wizard's starter does not), and then fails with an unresolved
     * reference the moment the user adds a query or a table. Said up front instead.
     */
    private val UNRUN_CODEGEN_PLUGINS = mapOf(
        "com.apollographql.apollo" to "Apollo GraphQL (its query and schema classes)",
        "com.apollographql.apollo3" to "Apollo GraphQL (its query and schema classes)",
        "app.cash.sqldelight" to "SQLDelight (the database classes generated from .sq files)",
        "com.squareup.sqldelight" to "SQLDelight (the database classes generated from .sq files)",
        "dev.zacsweers.metro" to "Metro (its dependency-injection code)",
        "com.google.protobuf" to "Protobuf (its message classes)",
        "com.squareup.wire" to "Wire (its message classes)",
        "io.realm.kotlin" to "Realm (its model classes)",
        "de.jensklingenberg.ktorfit" to "Ktorfit (its API implementations)",
    )

    /** Groups of the KSP processors CodeAssist bundles and runs (see `KspProcessorCatalog`). */
    private val BUNDLED_KSP_GROUPS = setOf(
        "androidx.room", "androidx.room3", "com.squareup.moshi", "com.google.dagger", "com.github.bumptech.glide",
    )

    private fun noteUnrunCodeGenerators(
        module: String,
        plugins: Set<String>,
        scripts: List<String>,
        catalog: GradleVersionCatalog,
        notes: MutableList<String>,
    ) {
        for (what in plugins.mapNotNull { UNRUN_CODEGEN_PLUGINS[it] }.distinct()) {
            notes.add("$module: uses $what, which CodeAssist does not generate. Code that refers to it will not compile here.")
        }
        // KSP processors, in the two spellings scripts use: `kspAndroid(libs.x)` / `ksp("g:a:v")`, and the
        // multi-target `with(libs.x) { add("kspAndroid", this) }`.
        val processors = LinkedHashSet<String>()
        for (text in scripts.map(GradleScript::stripComments)) {
            Regex("""\bksp\w*\(\s*(libs\.[\w.]+|["'][^"']+["'])\s*\)""").findAll(text).forEach { processors += it.groupValues[1] }
            Regex("""with\(\s*(libs\.[\w.]+)\s*\)\s*\{[^}]*add\(\s*["']ksp""").findAll(text).forEach { processors += it.groupValues[1] }
        }
        for (ref in processors) {
            val coordinate = if (ref.startsWith("libs.")) catalog.library(ref.removePrefix("libs."))?.coordinate else ref.trim('"', '\'')
            val group = coordinate?.substringBefore(':') ?: continue
            if (group !in BUNDLED_KSP_GROUPS) notes.add(
                "$module: the KSP processor ${coordinate.substringBeforeLast(':')} is not bundled with CodeAssist, so the " +
                    "code it generates will not exist here. Room, Moshi, Hilt and Glide are."
            )
        }
    }

    /** Note the `android {}` features the model doesn't carry, so a converted project isn't silently missing them. */
    private fun noteUnmodeledAndroid(module: String, androidTexts: List<String>, notes: MutableList<String>) {
        val found = UNMODELED_ANDROID.filter { key -> androidTexts.any { it.contains(key) } }
        if (found.isNotEmpty()) notes.add(
            "$module: ${found.joinToString(", ")} isn't modeled and was skipped — set it manually if the build needs it.",
        )
    }

    /** Bundled KSP processors ([dev.ide.ksp.KspProcessorCatalog]) inferred from declared dependency coordinates.
     *  A hint only — real activation is probe-based at build time, so a miss is harmless and a wrong guess self-corrects. */
    private fun detectKspProcessors(coordinates: List<String>): Set<String> {
        val ids = LinkedHashSet<String>()
        for (c in coordinates) {
            val p = c.split(':')
            val group = p.getOrNull(0) ?: continue
            val artifact = p.getOrNull(1) ?: continue
            when {
                // Room 3 is its own artifact group with its own annotations, so it maps to its own processor.
                group == "androidx.room3" && artifact.startsWith("room3") -> ids.add("room3")
                group == "androidx.room" && artifact.startsWith("room") -> ids.add("room")
                group == "com.squareup.moshi" && artifact.startsWith("moshi") -> ids.add("moshi")
                group == "com.google.dagger" && (artifact.startsWith("hilt") || artifact.startsWith("dagger")) -> ids.add("hilt")
                group.contains("bumptech.glide") -> ids.add("glide")
            }
        }
        return ids
    }

    private fun parseProductFlavors(android: String, vars: Map<String, String>): List<FlavorSpec> {
        val body = GradleScript.blockBody(android, "productFlavors") ?: return emptyList()
        return GradleScript.childBlocks(body).filter { it.name !in RESERVED_CONFIG_BLOCKS }.map { b ->
            FlavorSpec(
                b.name,
                firstGroup(b.body, """dimension\s*=?\s*['"]([\w.\-]+)['"]"""),
                parseManifestPlaceholders(b.body, vars),
                parseBuildConfigFields(b.body, vars),
            )
        }
    }

    // `manifestPlaceholders["k"] = "v"` and `manifestPlaceholders.put("k", "v")`: the per-key forms, written
    // in both DSLs (and the only form modern KTS offers, since the property is read-only there).
    private val PLACEHOLDER_INDEXED =
        Regex("""manifestPlaceholders\s*\[\s*['"]([^'"]+)['"]\s*]\s*=\s*['"]([^'"]*)['"]""")
    private val PLACEHOLDER_PUT =
        Regex("""manifestPlaceholders\s*\.\s*put\s*\(\s*['"]([^'"]+)['"]\s*,\s*['"]([^'"]*)['"]""")

    /** One entry of a map literal in either DSL: Groovy's `k: "v"` / `'k': "v"`, or Kotlin's `"k" to "v"`. */
    private val PLACEHOLDER_ENTRY = Regex("""['"]?([\w.\-]+)['"]?\s*(?::|\bto\b)\s*['"]([^'"]*)['"]""")

    /**
     * The `manifestPlaceholders` declared in [body] (a `defaultConfig`, build-type, or flavor block), in each
     * form the two DSLs write them: a whole map assigned or added (`= [k: "v"]`, `+= mapOf("k" to "v")`) and the
     * per-key assignments above. Values interpolate `$var` like every other value the reader takes.
     *
     * A library dependency commonly REQUIRES one of these (the Myket billing client's manifest names
     * `${marketApplicationId}`/`${marketPermission}`), and an unresolved placeholder fails the aapt2 link, so
     * dropping the block (as the reader did before) turned a working Gradle project into an unbuildable one.
     */
    /**
     * The suffixes of every `noCompress` statement in `androidResources { }` and the older `aaptOptions { }`,
     * whatever form it takes: `noCompress += listOf("tflite")`, `noCompress.add("bin")`, `noCompress("a", "b")`,
     * Groovy's `noCompress 'a', 'b'` / `noCompress = ['a']`. Every string literal of the statement is a suffix.
     * A plain `=` replaces only the module's list in AGP, never its built-in defaults, so the union is right.
     */
    private fun parseNoCompress(android: String, vars: Map<String, String>): Set<String> {
        val out = LinkedHashSet<String>()
        for (block in listOf("androidResources", "aaptOptions")) {
            for (body in GradleScript.allBlockBodies(android, block)) {
                for (st in GradleScript.statements(body)) {
                    if (!NO_COMPRESS_STATEMENT.containsMatchIn(st)) continue
                    for (m in STRING_LITERAL.findAll(st)) out.add(interpolate(m.groupValues[2], vars))
                }
            }
        }
        return out
    }

    private val NO_COMPRESS_STATEMENT = Regex("""^noCompress\b""")
    private val STRING_LITERAL = Regex("""(['"])([^'"]*)\1""")

    private fun parseManifestPlaceholders(body: String, vars: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (st in GradleScript.statements(body)) {
            if ("manifestPlaceholders" !in st) continue
            var perKey = false
            for (m in PLACEHOLDER_INDEXED.findAll(st) + PLACEHOLDER_PUT.findAll(st)) {
                out[m.groupValues[1]] = interpolate(m.groupValues[2], vars)
                perKey = true
            }
            if (perKey) continue
            // Only what follows the `=` / `+=`, so `manifestPlaceholders` itself can't be read as an entry key.
            val literal = st.substringAfter('=', "")
            for (m in PLACEHOLDER_ENTRY.findAll(literal)) out[m.groupValues[1]] = interpolate(m.groupValues[2], vars)
        }
        return out
    }

    // --- variables ---

    /** Gather `ext {}` / `ext.x` / `def`/`val` string assignments from a build script (best-effort). */
    private fun collectVars(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        fun scanBlock(body: String) { for (st in GradleScript.statements(body)) assignment(st)?.let { out[it.first] = it.second } }
        GradleScript.blockBody(text, "ext")?.let(::scanBlock)
        GradleScript.blockBody(text, "buildscript")?.let { GradleScript.blockBody(it, "ext")?.let(::scanBlock) }
        for (st in GradleScript.statements(text)) {
            firstTwo(st, """^ext\.([\w.]+)\s*=\s*(.+)$""")?.let { out[it.first] = unquote(it.second) }
            firstTwo(st, """^(?:def|val)\s+(\w+)\s*=\s*(.+)$""")?.let { out[it.first] = unquote(it.second) }
        }
        return out
    }

    private fun assignment(st: String): Pair<String, String>? {
        val m = Regex("""^([A-Za-z_][\w.]*)\s*=\s*(.+)$""").find(st) ?: return null
        val value = m.groupValues[2].trim()
        if (value.startsWith("{") || value.startsWith("[")) return null
        return m.groupValues[1] to unquote(value)
    }

    /** Resolve one level of `$var` references between the collected variables so nested `def`s work. */
    private fun resolveVars(vars: Map<String, String>): Map<String, String> =
        vars.mapValues { interpolate(it.value, vars) }

    private fun interpolate(s: String, vars: Map<String, String>): String {
        // NB: the closing brace is escaped (`\}`). The JVM regex engine tolerates a bare `}`, but ART's ICU
        // engine rejects it as a syntax error — so an unescaped `}` here throws PatternSyntaxException on device.
        // A dotted reference (`${Versions.room}`) resolves through [lookupVar], so a buildSrc/build-logic
        // constant is found by its qualified name or any unambiguous suffix of it.
        var r = Regex("""\$\{([^}]+)\}""").replace(s) { m ->
            lookupVar(vars, m.groupValues[1].trim()) ?: m.value
        }
        r = Regex("""\$([A-Za-z_][\w.]*)""").replace(r) { m ->
            lookupVar(vars, m.groupValues[1]) ?: m.value
        }
        return r
    }

    /**
     * A dotted reference looked up whole, then with leading qualifiers dropped one at a time
     * (`Deps.Markwon.core`, `Markwon.core`, `core`). Constants are published under every UNAMBIGUOUS suffix of
     * their qualified name ([publishConstants]), so a shorter key only answers when no other constant shares it:
     * `Markwon.core` never falls back to an unrelated `AndroidX.core` or `Versions.core`.
     */
    private fun lookupVar(vars: Map<String, String>, ref: String): String? {
        var k = ref
        while (true) {
            vars[k]?.let { return it }
            val dot = k.indexOf('.')
            if (dot < 0) return null
            k = k.substring(dot + 1)
        }
    }

    private fun unquote(v: String): String = v.trim().trim('"', '\'')

    private fun readProperties(dir: Path): Map<String, String> {
        val text = readOrNull(dir.resolve("gradle.properties")) ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (line in text.lineSequence()) {
            val l = line.trim()
            if (l.isEmpty() || l.startsWith("#") || l.startsWith("!")) continue
            val i = l.indexOf('=')
            if (i > 0) out[l.substring(0, i).trim()] = l.substring(i + 1).trim()
        }
        return out
    }

    // --- convention plugins (buildSrc / build-logic) ---

    private val CONST_RE = Regex("""(?:const\s+)?val\s+(\w+)\s*(?::\s*[\w<>?., ]+)?\s*=\s*"([^"\\]*)"""")

    /** Scan buildSrc/build-logic for precompiled `.gradle.kts` script plugins, imperative plugin ids
     *  (`gradlePlugin { … id = "…" }`), and shared `const val` string constants. Tolerant; never throws. */
    private fun buildConventionIndex(root: Path): ConventionIndex {
        val roots = listOf(root.resolve("buildSrc"), root.resolve("build-logic")).filter { Files.isDirectory(it) }
        if (roots.isEmpty()) return ConventionIndex.EMPTY
        val conventions = LinkedHashMap<String, ConventionScript>()
        val qualifiedConstants = LinkedHashMap<String, String>()
        val imperativeIds = LinkedHashSet<String>()
        for (base in roots) runCatching {
            Files.walk(base).use { stream ->
                stream.filter { Files.isRegularFile(it) }.forEach { file ->
                    val fn = file.fileName.toString()
                    val path = file.toString().replace('\\', '/')
                    when {
                        fn.endsWith(".gradle.kts") && "/src/main/" in path -> {
                            val text = readStripped(file) ?: return@forEach
                            val id = fn.removeSuffix(".gradle.kts")
                            conventions.putIfAbsent(id, ConventionScript(text, imperative = false))
                            firstGroup(text, """^\s*package\s+([\w.]+)""")?.let {
                                conventions.putIfAbsent("$it.$id", ConventionScript(text, imperative = false))
                            }
                        }
                        fn.endsWith(".kt") || fn == "build.gradle.kts" || fn == "build.gradle" -> {
                            val text = readStripped(file) ?: return@forEach
                            collectConstants(text, qualifiedConstants)
                            GradleScript.blockBody(text, "gradlePlugin")?.let { gp ->
                                for (m in Regex("""\bid\s*=\s*['"]([\w.\-]+)['"]""").findAll(gp)) imperativeIds.add(m.groupValues[1])
                            }
                        }
                    }
                }
            }
        }
        // A registered plugin id with no precompiled script → an imperative Plugin<Project> class we can't read.
        for (id in imperativeIds) conventions.putIfAbsent(id, ConventionScript("", imperative = true))
        val constants = publishConstants(qualifiedConstants)
        return if (conventions.isEmpty() && constants.isEmpty()) ConventionIndex.EMPTY
        else ConventionIndex(conventions, constants)
    }

    private val OWNER_RE = Regex("""\b(?:companion\s+object(?:\s+(\w+))?|(?:object|class|interface)\s+(\w+))[^{};\n]*\{""")

    /**
     * Record each `val NAME = "…"` in [text] under its qualified name: the enclosing named `object`/`class`/
     * `interface` declarations joined by dots (`Libs.Markwon.core`; an unnamed `companion object` adds no
     * segment). Keying by the bare name instead let `AndroidX.core`, `Markwon.core` and `Versions.core` share
     * one slot, so every `*.core` reference got whichever was scanned first.
     */
    private fun collectConstants(text: String, out: MutableMap<String, String>) {
        val owners = OWNER_RE.findAll(text).associate { m ->
            (m.range.last) to (m.groupValues[1].ifEmpty { m.groupValues[2] })
        }
        val consts = CONST_RE.findAll(text).associateBy { it.range.first }
        val stack = ArrayList<Pair<String, Int>>() // (owner name or "", brace depth inside its body)
        var depth = 0
        for (i in text.indices) {
            when (text[i]) {
                '{' -> { depth++; owners[i]?.let { stack.add(it to depth) } }
                '}' -> { if (stack.lastOrNull()?.second == depth) stack.removeAt(stack.lastIndex); depth-- }
            }
            val c = consts[i] ?: continue
            val path = stack.map { it.first }.filter { it.isNotEmpty() } + c.groupValues[1]
            out.putIfAbsent(path.joinToString("."), c.groupValues[2])
        }
    }

    /**
     * The constants under every dotted suffix of their qualified names (`Libs.Markwon.core` →
     * `Libs.Markwon.core`, `Markwon.core`, `core`), so a reference resolves however much of the path an import
     * lets it omit. A suffix two constants share with DIFFERENT values is left out: it names neither of them,
     * and answering with one would silently put the wrong library on the classpath.
     */
    private fun publishConstants(qualified: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val ambiguous = HashSet<String>()
        for ((name, value) in qualified) {
            var key = name
            while (true) {
                if (key !in ambiguous) {
                    val prev = out.putIfAbsent(key, value)
                    if (prev != null && prev != value) { out.remove(key); ambiguous.add(key) }
                }
                val dot = key.indexOf('.')
                if (dot < 0) break
                key = key.substring(dot + 1)
            }
        }
        return out
    }

    // --- repositories ---

    /** Custom Maven repositories from `settings.gradle` (dependencyResolutionManagement / pluginManagement /
     *  top-level) and the root build's `allprojects`. Skips the built-in google()/mavenCentral() defaults. */
    private fun parseRepositories(settings: String?, rootBuild: String, notes: MutableList<String>): List<RepoSpec> {
        val bodies = ArrayList<String>()
        fun repos(container: String?) { container?.let { GradleScript.blockBody(it, "repositories")?.let(bodies::add) } }
        settings?.let {
            repos(GradleScript.blockBody(it, "dependencyResolutionManagement"))
            repos(GradleScript.blockBody(it, "pluginManagement"))
            GradleScript.blockBody(it, "repositories")?.let(bodies::add)
        }
        repos(GradleScript.blockBody(rootBuild, "allprojects"))
        GradleScript.blockBody(rootBuild, "repositories")?.let(bodies::add)

        val out = LinkedHashMap<String, RepoSpec>()
        val computedNote = "Skipped a custom Maven repository with a computed URL; add it under Dependencies → Repositories."
        fun add(name: String, url: String) {
            val clean = name.replace('\t', ' ').replace('\n', ' ').trim().ifEmpty { hostName(url) }
            out.putIfAbsent(url.trimEnd('/'), RepoSpec(clean, url))
        }
        for (body in bodies) {
            for (b in GradleScript.childBlocks(body)) {
                // `maven { url = uri("…") }` (name "maven") or `maven("…") { … }` (name = the URL literal).
                if (b.name.startsWith("http")) { add(hostName(b.name), b.name); continue }
                if (b.name != "maven") continue
                val url = firstGroup(b.body, """\b(?:url|uri|setUrl)\b[^'"]*['"](https?://[^'"]+)['"]""")
                    ?: firstGroup(b.body, """['"](https?://[^'"]+)['"]""")
                if (url == null) { notes.add(computedNote); continue }
                add(firstGroup(b.body, """name\s*=?\s*['"]([^'"]+)['"]""") ?: hostName(url), url)
            }
            for (st in GradleScript.statements(body)) {
                if (st.contains("{")) continue
                if (firstGroup(st, """^([A-Za-z]\w*)\s*\(""") != "maven") continue
                val url = firstGroup(st, """['"](https?://[^'"]+)['"]""")
                if (url == null) notes.add(computedNote) else add(hostName(url), url)
            }
        }
        return out.values.toList()
    }

    private fun hostName(url: String): String =
        url.substringAfter("://").substringBefore('/').removePrefix("www.").ifEmpty { url }

    // --- helpers ---

    private fun manifestPackage(manifest: Path): String? =
        readOrNull(manifest)?.let { firstGroup(it, """package\s*=\s*"([\w.]+)"""") }

    /**
     * The Kotlin Gradle plugin version the whole build applies: a catalog plugin from the plugin's
     * `org.jetbrains.kotlin` namespace, a `kotlin("x") version "v"` / `id("org.jetbrains.kotlin.x") version "v"`
     * in the root or settings script, or a `kotlin-gradle-plugin` classpath dependency in the root `buildscript`
     * or the build-logic/buildSrc build that applies it through convention plugins. Null when none is readable;
     * a module that applies the plugin with a version of its own is read in [parseModule].
     */
    private fun projectKotlinVersion(
        root: Path,
        catalog: GradleVersionCatalog,
        rootBuild: String,
        settings: String?,
        vars: Map<String, String>,
    ): String? {
        catalog.plugins.values.firstOrNull { it.id.startsWith("$KOTLIN_PLUGIN_NAMESPACE.") && it.version.isNotBlank() }
            ?.let { return it.version }
        catalog.libraries.values.firstOrNull { "${it.group}:${it.name}" == KOTLIN_GRADLE_PLUGIN && it.version.isNotBlank() }
            ?.let { return it.version }
        listOfNotNull(rootBuild, settings).firstNotNullOfOrNull { kotlinPluginVersion(it, vars) }?.let { return it }
        return listOf("buildSrc", "build-logic").firstNotNullOfOrNull { dir ->
            BUILD_FILES.firstNotNullOfOrNull { readStripped(root.resolve(dir).resolve(it)) }?.let { kotlinPluginVersion(it, vars) }
        }
    }

    /** The Kotlin Gradle plugin version one script applies or puts on its build classpath, or null. */
    private fun kotlinPluginVersion(script: String, vars: Map<String, String>): String? {
        val version = firstGroup(script, """\bkotlin\s*\(\s*['"][\w.\-]+['"]\s*\)\s*version\s*\(?\s*['"]([^'"]+)['"]""")
            ?: firstGroup(script, """id\s*\(?\s*['"]${Regex.escape(KOTLIN_PLUGIN_NAMESPACE)}\.[\w.\-]+['"]\s*\)?\s*version\s*\(?\s*['"]([^'"]+)['"]""")
            ?: firstGroup(script, """['"]${Regex.escape(KOTLIN_GRADLE_PLUGIN)}:([^'":]+)['"]""")
            ?: return null
        return interpolate(version, vars).takeIf { it.isNotBlank() && '$' !in it }
    }

    /** The Android Gradle plugin's major version, from the catalog, the plugins block or the build classpath. */
    private fun agpMajorVersion(catalog: GradleVersionCatalog, rootBuild: String, settings: String?): Int? {
        val version = catalog.plugins.values.firstOrNull { it.id.startsWith("com.android.") && it.version.isNotBlank() }?.version
            ?: catalog.libraries.values.firstOrNull { "${it.group}:${it.name}" == "com.android.tools.build:gradle" }?.version
            ?: listOfNotNull(rootBuild, settings).firstNotNullOfOrNull { script ->
                firstGroup(script, """id\s*\(?\s*['"]com\.android\.[\w.]+['"]\s*\)?\s*version\s*\(?\s*['"]([^'"]+)['"]""")
                    ?: firstGroup(script, """['"]com\.android\.tools\.build:gradle:([^'"]+)['"]""")
            }
        return version?.substringBefore('.')?.toIntOrNull()
    }

    private fun composePluginVersion(script: String): String? =
        firstGroup(script, """id\s*\(?\s*['"]$COMPOSE_MP_PLUGIN['"]\s*\)?\s*version\s*\(?\s*['"]([^'"]+)['"]""")

    private fun firstGroup(text: String, pattern: String): String? =
        Regex(pattern).find(text)?.groupValues?.get(1)

    private fun firstTwo(text: String, pattern: String): Pair<String, String>? =
        Regex(pattern).find(text)?.let { it.groupValues[1] to it.groupValues[2] }

    private fun readOrNull(path: Path): String? =
        if (Files.isRegularFile(path)) runCatching { path.readText() }.getOrNull() else null

    private fun readStripped(path: Path): String? = readOrNull(path)?.let { GradleScript.stripComments(it) }

    // --- convert to a native CodeAssist project ---

    private const val BACKUP_DIR = "gradle-backup"

    /** Gradle build files moved into the backup on convert (matched by name, at any depth). */
    private val GRADLE_FILE_NAMES = setOf(
        "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts",
        "gradle.properties", "gradlew", "gradlew.bat", "local.properties",
    )

    /** Root-level Gradle directories moved wholesale on convert (root depth only, so a nested module dir
     *  that happens to be named `gradle` isn't swept up). */
    private val GRADLE_ROOT_DIRS = setOf("gradle", "buildSrc", "build-logic")

    /** The outcome of a [convertToNative]/[revertToGradle]: whether it ran, a one-line message, reversibility. */
    data class ConvertOutcome(val ok: Boolean, val message: String, val canRevert: Boolean = false)

    private fun backupDir(root: Path): Path = root.resolve(".platform").resolve(BACKUP_DIR)

    /**
     * Convert a compatibility-mode project to a native one: MOVE (never delete) every Gradle build file into
     * `.platform/gradle-backup/` preserving structure, then drop the compat marker. The native model
     * (`workspace.json` / `module.toml` / `repositories.txt`) is the source of truth and is untouched, so no
     * engine swap or re-index is needed. The backup persists on disk → the move is reversible via
     * [revertToGradle]. On any I/O failure the partial move is rolled back and the marker is kept, so the
     * project is never left half-native.
     */
    fun convertToNative(root: Path): ConvertOutcome {
        if (!ExternalProjectMarker.exists(root)) return ConvertOutcome(false, "This project isn't a Gradle import.")
        val backup = backupDir(root)
        if (Files.exists(backup)) return ConvertOutcome(false, "This project was already converted.")

        val artifacts = collectGradleArtifacts(root)
        val moved = ArrayList<Pair<Path, Path>>()
        try {
            for (from in artifacts) {
                val to = backup.resolve(root.relativize(from))
                Files.createDirectories(to.parent)
                Files.move(from, to)
                moved.add(from to to)
            }
        } catch (e: Exception) {
            // Roll back so a failure never leaves a half-native project; the marker stays → still valid compat.
            for ((from, to) in moved.asReversed()) runCatching {
                Files.createDirectories(from.parent); Files.move(to, from)
            }
            runCatching { deleteTreeQuietly(backup) }
            return ConvertOutcome(false, "Conversion failed and was rolled back: ${e.message ?: e.javaClass.simpleName}")
        }
        ExternalProjectMarker.clear(root)
        return ConvertOutcome(true, "Converted to a CodeAssist project.", canRevert = moved.isNotEmpty())
    }

    /** Restore a converted project: move the backed-up Gradle files back and re-enter compatibility mode. */
    fun revertToGradle(root: Path): ConvertOutcome {
        val backup = backupDir(root)
        if (!Files.isDirectory(backup)) return ConvertOutcome(false, "There's nothing to revert.")
        try {
            Files.walk(backup).use { stream ->
                stream.filter { Files.isRegularFile(it) }.sorted().forEach { f ->
                    val dest = root.resolve(backup.relativize(f))
                    Files.createDirectories(dest.parent)
                    Files.move(f, dest, StandardCopyOption.REPLACE_EXISTING)
                }
            }
            deleteTreeQuietly(backup)
        } catch (e: Exception) {
            return ConvertOutcome(false, "Revert failed: ${e.message ?: e.javaClass.simpleName}")
        }
        ExternalProjectMarker.write(root, BuildSystemId.GRADLE_COMPAT.value, RESTORED_SUMMARY, parse(root)?.report?.notes ?: emptyList())
        return ConvertOutcome(true, "Restored the Gradle build files.")
    }

    /** The Gradle build files/dirs to move on convert: the root-level Gradle dirs wholesale, plus every
     *  build file (by name) at any depth outside `.platform` and outside those wholesale dirs. */
    private fun collectGradleArtifacts(root: Path): List<Path> {
        val out = LinkedHashSet<Path>()
        for (d in GRADLE_ROOT_DIRS) root.resolve(d).takeIf { Files.isDirectory(it) }?.let(out::add)
        runCatching {
            Files.walk(root).use { stream ->
                stream.filter { Files.isRegularFile(it) }.forEach { f ->
                    val top = root.relativize(f).getName(0).toString()
                    if (top == ".platform" || top in GRADLE_ROOT_DIRS) return@forEach
                    if (f.fileName.toString() in GRADLE_FILE_NAMES) out.add(f)
                }
            }
        }
        return out.toList()
    }

    private fun deleteTreeQuietly(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }
}
