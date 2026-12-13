package dev.ide.core.plugins

import dev.ide.ui.ext.asUiPlugin
import dev.ide.agent.ui.AgentUiPlugin
import dev.ide.analysis.ACTION_PROVIDER_EP
import dev.ide.analysis.ANALYZER_EP
import dev.ide.analysis.MODULE_ANALYSIS
import dev.ide.analysis.QUICK_FIX_PROVIDER_EP
import dev.ide.analysis.REANALYSIS
import dev.ide.android.support.ANDROID_RESOURCE_REPOSITORY
import dev.ide.android.support.AndroidAidlProvider
import dev.ide.android.support.AndroidBuildConfigProvider
import dev.ide.android.support.AndroidRClassProvider
import dev.ide.android.support.AndroidSupport
import dev.ide.android.support.AndroidViewBindingProvider
import dev.ide.android.support.ResourceRepositorySource
import dev.ide.android.support.index.AndroidResourceIndex
import dev.ide.android.support.index.AndroidResourceRefIndex
import dev.ide.android.support.metadata.AndroidSdkMetadata
import dev.ide.block.BLOCK_MAPPING_EP
import dev.ide.block.impl.JavaBlockMapping
import dev.ide.block.impl.KotlinBlockMapping
import dev.ide.build.BUILD_CONTROL
import dev.ide.build.KOTLIN_COMPILER_PLUGIN_EP
import dev.ide.build.BUILD_PLUGIN_EP
import dev.ide.build.SOURCE_GENERATOR_EP
import dev.ide.core.ACTION_MANAGER
import dev.ide.core.keymap.EditorKeymapPlugin
import dev.ide.core.EDITOR_DECORATIONS
import dev.ide.core.ANDROID_RESOURCE_SERVICE
import dev.ide.core.ActiveEngineXmlResourceHost
import dev.ide.core.ApplicationEnvironment
import dev.ide.core.BLOCK_SERVICE
import dev.ide.core.BUILD_SERVICE
import dev.ide.core.COMPOSE_PREVIEW_SERVICE
import dev.ide.core.DEPENDENCY_SERVICE
import dev.ide.core.ENGINE_CONTEXT
import dev.ide.core.ICON_MANAGER_SERVICE
import dev.ide.core.INTERPRETER_LOWERING
import dev.ide.core.KOTLIN_EDITOR_SERVICE
import dev.ide.core.KOTLIN_PLUGIN_LOADER
import dev.ide.core.LANGUAGE_FEATURE_SERVICE
import dev.ide.core.MODULE_ANALYZERS
import dev.ide.core.MODULE_SERVICE
import dev.ide.core.PROJECT_SYNC_SERVICE
import dev.ide.core.REFACTOR_SERVICE
import dev.ide.core.APP_RENAME_SERVICE
import dev.ide.core.SEARCH_SERVICE
import dev.ide.core.SIGNING_SERVICE
import dev.ide.core.actions.BuiltInActions
import dev.ide.core.actions.EditorTextActions
import dev.ide.core.actions.ExtractFileAction
import dev.ide.core.analysis.AidlAnalyzer
import dev.ide.core.analysis.ModuleAnalyzers
import dev.ide.core.analysis.PackageMismatchAnalyzer
import dev.ide.core.analysis.PluginManifestAnalyzer
import dev.ide.core.android.AndroidXmlActionProvider
import dev.ide.core.android.AndroidXmlChecker
import dev.ide.core.android.AndroidXmlTagChecker
import dev.ide.core.completion.BufferWordsContributor
import dev.ide.core.completion.CompletionStats
import dev.ide.core.completion.MemberUsageIndex
import dev.ide.core.completion.PluginManifestCompletion
import dev.ide.core.completion.PostfixContributor
import dev.ide.core.completion.UserLiveTemplateContributor
import dev.ide.core.gradle.GradleBuildFileWriter
import dev.ide.core.gradle.GradleModelImporter
import dev.ide.core.gradle.GradleProjectImporter
import dev.ide.core.services.AndroidResourceService
import dev.ide.core.services.BlockService
import dev.ide.core.services.BuildService
import dev.ide.core.services.ComposePreviewService
import dev.ide.core.services.DependencyService
import dev.ide.core.services.IconManagerService
import dev.ide.core.services.KotlinEditorService
import dev.ide.core.services.LanguageFeatureService
import dev.ide.core.services.ModuleService
import dev.ide.core.services.RefactorService
import dev.ide.core.services.AppRenameService
import dev.ide.core.services.SearchService
import dev.ide.core.services.SigningService
import dev.ide.core.sync.ProjectSyncService
import dev.ide.core.templates.CalculatorSampleTemplate
import dev.ide.core.templates.CodeAssistPluginTemplate
import dev.ide.core.templates.JavaConsoleAppTemplate
import dev.ide.core.templates.JavaLibraryTemplate
import dev.ide.templates.JavaLibModuleType
import dev.ide.templates.BUILT_IN_KOTLIN_TEMPLATES
import dev.ide.core.templates.NotesSampleTemplate
import dev.ide.core.templates.SwingAppTemplate
import dev.ide.core.templates.KmpComposeAppTemplate
import dev.ide.core.templates.KmpLibraryTemplate
import dev.ide.core.templates.SwingCanvasTemplate
import dev.ide.core.templates.WeatherSampleTemplate
import dev.ide.index.INDEX_EP
import dev.ide.index.INDEX_QUERIES
import dev.ide.index.SYMBOL_SEARCH
import dev.ide.ksp.DefaultKspProcessorLoader
import dev.ide.ksp.KspProcessorCatalog
import dev.ide.ksp.KspProcessorLoader
import dev.ide.ksp.KspSourceGenerator
import dev.ide.lang.FILE_TYPE_EP
import dev.ide.lang.FileTypeMapping
import dev.ide.lang.LANGUAGE_BACKEND_EP
import dev.ide.lang.LanguageId
import dev.ide.lang.completion.COMPLETION_CONTRIBUTOR_EP
import dev.ide.lang.completion.COMPLETION_WEIGHER_EP
import dev.ide.lang.completion.CompletionContribution
import dev.ide.lang.completion.ProjectUsageWeigher
import dev.ide.lang.completion.StatsWeigher
import dev.ide.lang.java.JavaLanguageBackend
import dev.ide.lang.java.index.JavaClassLocatorIndex
import dev.ide.lang.java.index.JavaClassNamesIndex
import dev.ide.lang.java.index.JavaMainIndex
import dev.ide.lang.java.index.JavaMembersByOwnerIndex
import dev.ide.lang.java.index.JavaMembersIndex
import dev.ide.lang.java.index.JavaStaticMembersIndex
import dev.ide.lang.java.index.JavaPackageTypesIndex
import dev.ide.lang.java.index.JavaPackagesIndex
import dev.ide.lang.java.index.JavaSourceAnnotationIndex
import dev.ide.lang.java.index.JavaSourceDocIndex
import dev.ide.lang.java.index.JavaSourceSubtypeIndex
import dev.ide.lang.java.index.JavaSourceSymbolsIndex
import dev.ide.lang.jdt.analysis.JdtAnalysisSupport
import dev.ide.lang.kotlin.KotlinLanguageBackend
import dev.ide.lang.kotlin.analysis.KotlinAnalysisSupport
import dev.ide.build.jvm.compose.ComposeResourcesFacetCodec
import dev.ide.build.jvm.compose.ComposeResourcesPlugin
import dev.ide.lang.kotlin.build.KotlinFacetCodec
import dev.ide.lang.kotlin.build.KotlinFileIconProvider
import dev.ide.lang.kotlin.compile.ComposeCompilerPlugin
import dev.ide.lang.kotlin.compile.ParcelizeCompilerPlugin
import dev.ide.lang.kotlin.compile.SerializationCompilerPlugin
import dev.ide.lang.kotlin.completion.KotlinPostfixTemplates
import dev.ide.lang.kotlin.index.BinaryAnnotationIndex
import dev.ide.lang.kotlin.index.BinarySubtypeIndex
import dev.ide.lang.kotlin.index.KotlinBuiltinCallableIndex
import dev.ide.lang.kotlin.index.KotlinBuiltinsIndex
import dev.ide.lang.kotlin.index.KotlinCallableIndex
import dev.ide.lang.kotlin.index.KotlinClassNamesIndex
import dev.ide.lang.kotlin.index.KotlinMainIndex
import dev.ide.lang.kotlin.index.KotlinMembersIndex
import dev.ide.lang.kotlin.index.KotlinPackageDeclIndex
import dev.ide.lang.kotlin.index.KotlinPackageTypesIndex
import dev.ide.lang.kotlin.index.KotlinPackagesIndex
import dev.ide.lang.kotlin.index.KotlinSourceAnnotationIndex
import dev.ide.lang.kotlin.index.KotlinSourceCallableIndex
import dev.ide.lang.kotlin.index.KotlinSourceDocIndex
import dev.ide.lang.kotlin.index.KotlinSourceSubtypeIndex
import dev.ide.lang.kotlin.index.KotlinSourceSymbolsIndex
import dev.ide.lang.kotlin.index.KotlinTypeShapeIndex
import dev.ide.lang.kotlin.synthetic.KotlinSyntheticClassProvider
import dev.ide.lang.postfix.POSTFIX_TEMPLATE_EP
import dev.ide.lang.synthetic.SYNTHETIC_CLASS_EP
import dev.ide.lang.xml.XmlLanguageBackend
import dev.ide.lang.xml.lint.XmlAnalysisSupport
import dev.ide.model.FACET_CODEC_EP
import dev.ide.model.FacetCodecRegistry
import dev.ide.model.FileIconRegistry
import dev.ide.model.ANDROID_MODULES
import dev.ide.model.MODULE_DEPENDENCIES
import dev.ide.model.MODULE_RESOURCES
import dev.ide.model.MODULE_SOURCES
import dev.ide.model.ModuleTypeRegistry
import dev.ide.model.ProjectTemplateRegistry
import dev.ide.model.impl.DefaultFileIconProvider
import dev.ide.model.module
import dev.ide.model.sync.BUILD_FILE_WRITER_EP
import dev.ide.model.sync.PROJECT_IMPORTER_EP
import dev.ide.platform.ServiceScopeLevel
import dev.ide.core.services.KotlinProgramLowering
import dev.ide.interp.api.CODE_INTERPRETER
import dev.ide.interp.api.LowerResult
import dev.ide.interp.impl.CodeInterpreterImpl
import dev.ide.interp.impl.RESTRICT_ALL
import dev.ide.plugin.Plugin
import dev.ide.plugin.PluginManifest
import dev.ide.plugin.PluginRegistration
import dev.ide.plugin.impl.ActionManager
import dev.ide.plugin.impl.EditorDecorationCollector
import dev.ide.ui.ext.UiPlugin
import dev.ide.vcs.ui.VcsUiPlugin
import java.nio.file.Files
import java.nio.file.Paths

/**
 * The IDE's own built-in plugins and the ordered set the [ApplicationEnvironment] loads.
 *
 * This is the whole host-wiring, expressed AS plugins: the imperative `registerStaticPlugins`/
 * `registerEngineServices`/`registerActiveEnginePlugins` block that used to live in the [IdeServices]
 * companion is now a set of built-in [Plugin]s driven by the [dev.ide.plugin.impl.PluginManager]. Each maps
 * 1:1 to the [dev.ide.platform.PluginId] it contributed under before, so the resolved registry is identical.
 *
 * What used to be implicit registration *sequencing* is now declared load-order:
 *  - `jdt-language` (the `.java` file type + ecj compiler) has no dependency and loads first; the language
 *    backends `dependsOn` it. `java-psi-language` loads next, so `JavaLanguageBackend` is index 0 on
 *    [LANGUAGE_BACKEND_EP] — the resolution fallback `backendFor` relies on. Both are essential.
 *
 * Contributions that must reach the currently-open project (the acceptance-stats weigher, the XML resource
 * host, the app-compat action, the command actions) take [ApplicationEnvironment] and read `env.activeEngine`
 * lazily at callback time, never during `register`. Prefer a scoped service where the contribution is handed
 * a [dev.ide.model.Workspace] or [dev.ide.model.Module] to resolve through, as the synthetic `R` does: that
 * reads the model actually being asked about instead of whichever project is open.
 */
/**
 * One built-in feature's UNIFIED registration: its engine [Plugin] (the identity — manifest/id/enabled state
 * live here) paired with an OPTIONAL Compose [UiPlugin] facet. The two facets can't be one object (platform-core
 * vs Compose worlds; a `@Composable` body can't live in the engine module), so a feature co-declares them here
 * in one entry. [ApplicationEnvironment] loads the engine facet into the plugin manager and exposes the UI facet
 * of ENABLED plugins to the shell — so disabling the plugin drops BOTH halves through the one decision.
 */
class BuiltInPlugin(val engine: Plugin, val ui: UiPlugin? = null)

object BuiltInPlugins {
    fun assemble(env: ApplicationEnvironment, codecs: FacetCodecRegistry): List<BuiltInPlugin> = listOf(
        BuiltInPlugin(PlatformPlugin()),
        // The keymap installs the resolver the editor's key handler asks, so it loads early: the editor's
        // built-in defaults answer until it does, but a user's rebinding does not.
        BuiltInPlugin(EditorKeymapPlugin(preference = env.preferences)),
        BuiltInPlugin(JdtLanguagePlugin()),
        BuiltInPlugin(JavaPsiLanguagePlugin()),
        BuiltInPlugin(XmlLanguagePlugin()),
        BuiltInPlugin(KotlinLanguagePlugin()),
        BuiltInPlugin(JavaSupportPlugin()),
        BuiltInPlugin(KotlinSupportPlugin()),
        BuiltInPlugin(KspSupportPlugin(env)),
        BuiltInPlugin(GradleSupportPlugin()),
        BuiltInPlugin(BlocksPlugin()),
        BuiltInPlugin(AndroidSupportPlugin(codecs)),
        BuiltInPlugin(SamplesPlugin()),
        BuiltInPlugin(PluginDevPlugin(env)),
        BuiltInPlugin(CompletionBuiltinsPlugin(env)),
        BuiltInPlugin(IndexingPlugin()),
        BuiltInPlugin(JdtAnalysisPlugin()),
        BuiltInPlugin(JavaPsiAnalysisPlugin()),
        BuiltInPlugin(KotlinAnalysisPlugin()),
        BuiltInPlugin(PackageMismatchPlugin()),
        BuiltInPlugin(ManifestPermissionPlugin(env)),
        BuiltInPlugin(MissingLibraryPlugin(env)),
        BuiltInPlugin(XmlAnalysisPlugin(env)),
        BuiltInPlugin(AndroidXmlPlugin(env)),
        BuiltInPlugin(IdeCoreServicesPlugin(env)),
        BuiltInPlugin(InterpreterPlugin(env)),
        BuiltInPlugin(IdeCoreActionsPlugin(env)),
        BuiltInPlugin(EditorTextActionsPlugin()),
        // The AI agent: engine facet (settings page + AgentBackend wiring) + its Compose chat UI, one entry.
        BuiltInPlugin(AgentPlugin(), ui = AgentUiPlugin),
        // Version control: engine facet (settings page + VcsBackend wiring) + its Compose Git UI.
        BuiltInPlugin(VcsPlugin(), ui = VcsUiPlugin),
        // The Android layout editor: written as an INSTALLED plugin would be (engine + UI facet, the plugin SPI
        // only), so its UI facet is the published `dev.ide.plugin.ui.UiPlugin`, adapted exactly as an installed
        // plugin's is and resolving the host's layout services through the same lookup.
        BuiltInPlugin(
            dev.ide.android.layouteditor.LayoutEditorPlugin(),
            ui = dev.ide.android.layouteditor.LayoutEditorUiPlugin.asUiPlugin(
                dev.ide.android.layouteditor.LayoutEditorPlugin.ID,
                env.uiServices,
            ),
        ),
    )
}

/** The platform baseline: the default file-icon classifier. */
private class PlatformPlugin : Plugin {
    override val manifest = PluginManifest(
        id = "platform", name = "Platform", essential = true,
        description = "Core file-icon classifier and base file-type mappings.",
    )

    override fun register(reg: PluginRegistration) {
        reg.contributeVia { ext, pid ->
            FileIconRegistry(ext).register(
                DefaultFileIconProvider,
                pid
            )
        }
        // Markdown has no language backend; the mapping keeps a .md file from being analysed as Java.
        reg.register(
            FILE_TYPE_EP,
            FileTypeMapping(listOf(".md", ".markdown"), LanguageId("markdown"))
        )
    }
}

/**
 * The `.java` file-type owner. JDT is no longer the `.java` EDITOR backend (that is [JavaPsiLanguagePlugin]);
 * ecj lives on as the build compiler ([dev.ide.lang.jdt.build] / `:jvm-build`) and as the `.java` compile-level
 * [dev.ide.analysis.DiagnosticProvider] + quick-fixes ([JdtAnalysisPlugin]). This plugin just registers the
 * `.java → java` file-type association (kept here as the historical/essential owner). It stays first so it
 * loads before the language backends that `dependsOn` it.
 */
private class JdtLanguagePlugin : Plugin {
    override val manifest = PluginManifest(
        id = "jdt-language", name = "Java (file type + compiler)", essential = true,
        description = "Owns the .java file type; ecj remains the Java build compiler and compile-level diagnostic provider.",
    )

    override fun register(reg: PluginRegistration) {
        reg.register(FILE_TYPE_EP, FileTypeMapping(listOf(".java"), LanguageId("java")))
    }
}

/**
 * The IntelliJ-PSI Java backend (`:lang-java`) — THE `.java` editor backend: IntelliJ's Java parser + native
 * resolution/inference for completion, navigation, folding/highlight/signature/inlay, rename, and
 * unresolved-symbol diagnostics. It is the only backend claiming `LanguageId("java")`, so `backendFor("java")`
 * resolves to it and the module's `ANALYZER_JAVA` builds a `JavaSourceAnalyzer`. `dependsOn` jdt-language so
 * the `.java` file type + the ecj diagnostic/quick-fix providers are registered first. `essential` because it
 * is the sole Java editor backend and the first registrant on [LANGUAGE_BACKEND_EP] — the resolution fallback
 * `backendFor` relies on — so it must not be disablable.
 *
 * Formatting is covered at the host level (`LanguageFeatureService` reuses JDT's `CodeFormatter` for `.java`).
 * Not-yet-covered vs the old JDT editor (see docs): compile-level diagnostics beyond unresolved references
 * (type mismatch, missing return, …) — those still come from the ecj `CompilerDiagnosticProvider` only when it
 * can reconcile via a JDT analyzer, so they are currently absent under this backend.
 */
private class JavaPsiLanguagePlugin : Plugin {
    override val manifest = PluginManifest(
        id = "java-psi-language",
        name = "Java Language (IntelliJ PSI)",
        essential = true,
        description = "Java editing via IntelliJ's Java PSI parser and native resolution/inference (the .java editor backend).",
        dependsOn = listOf("jdt-language"),
    )

    override fun register(reg: PluginRegistration) {
        reg.register(LANGUAGE_BACKEND_EP, JavaLanguageBackend())
    }
}

/** XML language backend (Android layouts/values/manifest). */
private class XmlLanguagePlugin : Plugin {
    override val manifest = PluginManifest(
        id = "xml-language",
        name = "XML Language",
        description = "XML editing for Android layouts, values, manifest, and drawables (tolerant parser + completion).",
        dependsOn = listOf("jdt-language"),
    )

    override fun register(reg: PluginRegistration) {
        reg.register(LANGUAGE_BACKEND_EP, XmlLanguageBackend())
        reg.register(FILE_TYPE_EP, FileTypeMapping(listOf(".xml"), XmlLanguageBackend.LANGUAGE_ID))
    }
}

/** Kotlin language backend (editor-only). */
private class KotlinLanguagePlugin : Plugin {
    override val manifest = PluginManifest(
        id = "kotlin-language",
        name = "Kotlin Language",
        description = "Kotlin editing: parsing, code completion, and navigation (editor-only).",
        dependsOn = listOf("jdt-language"),
    )

    override fun register(reg: PluginRegistration) {
        reg.register(LANGUAGE_BACKEND_EP, KotlinLanguageBackend())
        reg.register(
            FILE_TYPE_EP,
            FileTypeMapping(listOf(".kt", ".kts"), KotlinLanguageBackend.LANGUAGE_ID)
        )
    }
}

/** Java support: the java-library module type and the Java Create-Project templates. */
private class JavaSupportPlugin : Plugin {
    override val manifest = PluginManifest(
        id = "java-support", name = "Java Support",
        description = "Java-library module type and Java Create-Project templates.",
    )
    override fun register(reg: PluginRegistration) {
        reg.contributeVia { ext, pid ->
            ModuleTypeRegistry(ext).register(JavaLibModuleType, pid)
            val templates = ProjectTemplateRegistry(ext)
            templates.register(JavaConsoleAppTemplate, pid)
            templates.register(JavaLibraryTemplate, pid)
            templates.register(SwingAppTemplate, pid)
            templates.register(SwingCanvasTemplate, pid)
        }
    }
}

/**
 * Gradle compatibility: the [GradleProjectImporter] that reads a Gradle project's scripts into the project
 * model ([PROJECT_IMPORTER_EP]) and the [GradleBuildFileWriter] that writes dependency declarations back into
 * `build.gradle(.kts)` ([BUILD_FILE_WRITER_EP]), plus the Kotlin Multiplatform Create-Project templates, which
 * write Gradle projects for that importer. Disabling it leaves Gradle folders unrecognized: they open
 * as empty native workspaces instead of imported projects.
 */
private class GradleSupportPlugin : Plugin {
    override val manifest = PluginManifest(
        id = "gradle-support", name = "Gradle Support",
        description = "Opens Gradle projects by reading their build scripts statically (and JetBrains Amper projects from their YAML), writes dependency declarations back to Gradle scripts, and adds the Kotlin Multiplatform project templates.",
    )

    override fun register(reg: PluginRegistration) {
        reg.register(PROJECT_IMPORTER_EP, GradleProjectImporter())
        // JetBrains Amper (`project.yaml` + `module.yaml`), read the same way: the files stay the source of truth.
        reg.register(PROJECT_IMPORTER_EP, dev.ide.core.amper.AmperProjectImporter())
        // A build that exported its own configured model (`.platform/gradle-model.json`) is imported from
        // that instead of from its script text, which is the only way a build whose structure is computed
        // rather than declared can be read at all. It detects with a higher confidence, so it wins wherever
        // both apply.
        reg.register(PROJECT_IMPORTER_EP, GradleModelImporter())
        reg.register(BUILD_FILE_WRITER_EP, GradleBuildFileWriter())
        // The Kotlin Multiplatform templates write a Gradle project for the importer above to read in (a
        // multi-target build has no other shape), so they come and go with it.
        reg.contributeVia { ext, pid ->
            val templates = ProjectTemplateRegistry(ext)
            templates.register(KmpComposeAppTemplate, pid)
            templates.register(KmpLibraryTemplate, pid)
        }
    }
}

/**
 * The projectional (block) editor: contributes the Java and Kotlin block decompositions ([JavaBlockMapping],
 * [KotlinBlockMapping]) onto [BLOCK_MAPPING_EP], the one thing that makes the Code/Blocks toggle do anything.
 * Non-essential: disabling it drops every block mapping, so the engine's [dev.ide.core.services.BlockService] reports no mappings and
 * the UI hides the Blocks view-mode segment (the whole feature turns off through this one decision). The
 * generic projection plumbing (the WORKSPACE-scoped `BlockService`) stays in [IdeCoreServicesPlugin]; with no
 * mapping registered it is simply inert.
 */
private class BlocksPlugin : Plugin {
    override val manifest = PluginManifest(
        id = "blocks", name = "Block Editor",
        description = "The projectional block editor — a Scratch-style visual view of the same code, toggled per file.",
    )
    override fun register(reg: PluginRegistration) {
        reg.register(BLOCK_MAPPING_EP, JavaBlockMapping)
        reg.register(BLOCK_MAPPING_EP, KotlinBlockMapping)
    }
}

/** Kotlin support: the Kotlin-interop synthetic classes, Kotlin Create-Project templates, and the built-in
 *  Compose Kotlin-compiler plugin (the build's compileKotlin tasks read it off the EP). */
private class KotlinSupportPlugin : Plugin {
    override val manifest = PluginManifest(
        id = "kotlin-support",
        name = "Kotlin Support",
        description = "Kotlin-interop synthetic classes (for java), Kotlin Create-Project templates, and the built-in Compose Kotlin-compiler plugin."
    )
    override fun register(reg: PluginRegistration) {
        reg.register(SYNTHETIC_CLASS_EP, KotlinSyntheticClassProvider())
        // `[kotlin]` in module.toml: today just `multiplatform`, which decides whether a module's
        // `expect`/`actual` declarations compile at all (see KotlinFacet).
        reg.register(FACET_CODEC_EP, KotlinFacetCodec)
        // The multiplatform module mark in the project tree.
        reg.contributeVia { ext, pid -> FileIconRegistry(ext).register(KotlinFileIconProvider, pid) }
        // Compose Multiplatform resources: `[composeResources]` plus the build plugin that generates the
        // `Res` class and stages the resource tree, which the Compose Gradle plugin would otherwise be the
        // only producer of.
        reg.register(FACET_CODEC_EP, ComposeResourcesFacetCodec)
        reg.register(BUILD_PLUGIN_EP, ComposeResourcesPlugin())
        // gmazzo's `buildConfig { }`: the Kotlin BuildConfig object a KMP/JVM module's code reads.
        reg.register(FACET_CODEC_EP, dev.ide.build.jvm.buildconfig.KotlinBuildConfigFacetCodec)
        reg.register(BUILD_PLUGIN_EP, dev.ide.build.jvm.buildconfig.KotlinBuildConfigPlugin())
        reg.register(KOTLIN_COMPILER_PLUGIN_EP, ComposeCompilerPlugin)
        reg.register(KOTLIN_COMPILER_PLUGIN_EP, SerializationCompilerPlugin)
        reg.register(KOTLIN_COMPILER_PLUGIN_EP, ParcelizeCompilerPlugin)
        // Editor support for a compiler plugin's generated members (kotlinx.serialization's `Foo.serializer()`,
        // Parcelize's `Foo.CREATOR`): the parse-only symbol model can't see them, so a provider contributes them
        // to completion/resolution.
        reg.register(
            dev.ide.lang.kotlin.symbols.KOTLIN_SYNTHETIC_MEMBER_EP,
            dev.ide.lang.kotlin.symbols.SerializationSyntheticMembers,
        )
        reg.register(
            dev.ide.lang.kotlin.symbols.KOTLIN_SYNTHETIC_MEMBER_EP,
            dev.ide.lang.kotlin.symbols.ParcelizeSyntheticMembers,
        )
        reg.contributeVia { ext, pid ->
            val templates = ProjectTemplateRegistry(ext)
            BUILT_IN_KOTLIN_TEMPLATES.forEach { templates.register(it, pid) }
        }
    }
}

/**
 * KSP2 source generation: contributes [KspSourceGenerator] on [SOURCE_GENERATOR_EP], so the build's
 * `generateSources` tasks run the IDE's **bundled** KSP2 processors (Room, …) on the IDE's OWN compiler/AA
 * (the ~776 KB thin runner + the bundled processor jars — nothing 78 MB or downloaded, so it stays within
 * Play's dynamic-code-loading policy). Activation is marker + declared-dependency: a processor runs when its
 * runtime is a **directly-declared** dependency of the module (added via the Dependencies screen or the KSP
 * toggle) and its marker is on the compile classpath. Matching AGP's explicit `ksp(...)` opt-in, a runtime
 * that only arrives transitively (e.g. a Compose app that pulls `room-runtime` through another library but
 * never declares Room) does NOT activate the processor. The generated `.kt`/`.java` land in the module's
 * `ContentRole.GENERATED` root and compile + index like hand-written code.
 *
 * The processor classloader is the injected [KOTLIN_PLUGIN_LOADER] (a plain `URLClassLoader` on desktop, a
 * `DexClassLoader` over bundled dex on ART) — its parent is the app classloader, which carries our compiler/AA
 * + `symbol-processing-api`, so the thin runner + processors resolve those parent-first. `jdkHome` is a real
 * JDK on desktop and null on ART (where android.jar on the module's compile classpath supplies `java.*`).
 */
/** KSP runs' own diagnostics, mirrored into the app log. */
private val kspLog = dev.ide.platform.log.Log.logger("ksp")

private class KspSupportPlugin(private val env: ApplicationEnvironment) : Plugin {
    override val manifest = PluginManifest(
        id = "ksp-support", name = "KSP Source Generation",
        description = "Runs bundled KSP2 processors (Room, …) at build time on the IDE's own compiler; generated sources compile + index like hand-written code.",
    )

    override fun register(reg: PluginRegistration) {
        val catalog = KspProcessorCatalog.bundled()
        // Reuse the injected Kotlin-plugin loader; read lazily (it may be registered after assemble()), falling
        // back to the desktop URLClassLoader when no host loader is wired.
        val loader = KspProcessorLoader { cp ->
            env.container.getServiceOrNull(KOTLIN_PLUGIN_LOADER)?.load(cp) ?: DefaultKspProcessorLoader.load(cp)
        }
        // A real modular JDK (desktop) exposes lib/jrt-fs.jar; ART's java.home does not — there KSP resolves
        // java.* from android.jar on the module's compile classpath instead, so jdkHome stays null.
        val jdkHome = System.getProperty("java.home")?.let { Paths.get(it) }
            ?.takeIf { Files.exists(it.resolve("lib/jrt-fs.jar")) }
        reg.register(
            SOURCE_GENERATOR_EP,
            KspSourceGenerator(
                processors = { req -> catalog.classpathFor(req.classpath, req.declaredDependencies) },
                // The IDE runs the processor version it BUNDLES, so a project pinning an older runtime gets
                // generated sources its own runtime can't compile. Report that up front instead of letting the
                // module fail on the symbols it produces. A mismatch the user accepted (the editor banner's
                // "build anyway") arrives on the request and becomes a per-build warning instead.
                preflight = { req ->
                    catalog.preflight(req.classpath, req.declaredDependencies, req.acceptedWarnings)
                },
                // The processor options a library's own Gradle plugin would contribute (Hilt's
                // `disableAndroidSuperclassValidation`), which no project build file spells out.
                processorOptions = { req -> catalog.optionsFor(req.classpath, req.declaredDependencies) },
                loader = loader,
                jdkHome = jdkHome,
                // Also into the app log (logcat, the in-app log viewer, crash reports): a processor crash's cause
                // chain only went to the build console, where its frames are folded away as detail.
                log = { kspLog.info(it) },
            ),
        )
    }
}

/**
 * The android-support plugin: module types + the AndroidFacet codec + tree icons + templates + Compose sample
 * games (via the [AndroidSupport] facades, which attribute to `PluginId("android-support")`), the static
 * synthetic classes (BuildConfig, ViewBinding), and the light synthetic `R`, which reads the engine's shared
 * resource repositories through the workspace-scoped [ANDROID_RESOURCE_REPOSITORY] this plugin publishes.
 */
private class AndroidSupportPlugin(
    private val codecs: FacetCodecRegistry,
) : Plugin {
    override val manifest = PluginManifest(
        id = "android-support", name = "Android Support",
        description = "Android module types, the AndroidFacet + its module.toml codec, variants, resource icons, templates, and synthetic R / BuildConfig / ViewBinding / AIDL classes.",
    )
    override fun register(reg: PluginRegistration) {
        reg.contributeVia { ext, _ ->
            AndroidSupport.register(ModuleTypeRegistry(ext), codecs)
            AndroidSupport.registerIcons(FileIconRegistry(ext))
            AndroidSupport.registerTemplates(ProjectTemplateRegistry(ext))
            AndroidSupport.registerComposeSamples(ProjectTemplateRegistry(ext))
        }

        reg.register(SYNTHETIC_CLASS_EP, AndroidBuildConfigProvider())
        reg.register(SYNTHETIC_CLASS_EP, AndroidViewBindingProvider())
        // The engine's cached, buffer-aware resource repositories, published on the workspace being asked
        // about. The synthetic `R` resolves it through the [Workspace] it is handed, so it always reads the
        // cache of the project it is generating for rather than whichever project happens to be open.
        reg.service(ANDROID_RESOURCE_REPOSITORY, ServiceScopeLevel.WORKSPACE) {
            val ctx = getService(ENGINE_CONTEXT)
            ResourceRepositorySource { module, _ -> ctx.resourceRepo(module) }
        }
        reg.register(SYNTHETIC_CLASS_EP, AndroidRClassProvider())
        reg.register(SYNTHETIC_CLASS_EP, AndroidAidlProvider())
        // Editor diagnostics for `.aidl`, through the same parser and generator the build runs, so an
        // invalid interface is flagged as it is typed rather than at the next build.
        reg.contributeVia { ext, pid -> ext.register(ANALYZER_EP, AidlAnalyzer(), pid) }
        // ProGuard/R8 keep-rule files: routed off Java so JDT never flags them as broken Java.
        reg.register(FILE_TYPE_EP, FileTypeMapping(listOf(".pro"), LanguageId("proguard")))
        // AIDL: its own language id (no backend yet, so it edits as plain text with AIDL syntax colors),
        // which keeps JDT from analysing an interface definition as broken Java.
        reg.register(FILE_TYPE_EP, FileTypeMapping(listOf(".aidl"), LanguageId("aidl")))
    }
}

/** The bundled sample projects (Calculator, Notes, Weather) in the Create-Project gallery. */
private class SamplesPlugin : Plugin {
    override val manifest = PluginManifest(
        id = "samples", name = "Sample Projects",
        description = "Bundled sample projects (Calculator, Notes, Weather) in the Create-Project gallery.",
    )
    override fun register(reg: PluginRegistration) {
        reg.contributeVia { ext, pid ->
            val templates = ProjectTemplateRegistry(ext)
            templates.register(CalculatorSampleTemplate, pid)
            templates.register(NotesSampleTemplate, pid)
            templates.register(WeatherSampleTemplate, pid)
        }
    }
}

/**
 * Authoring plugins for this IDE: the Create-Project template that scaffolds one as its own app.
 *
 * Depends on `android-support` because a plugin project is an Android app module, so the `android-app`
 * module type has to be registered before the template can resolve it.
 */
private class PluginDevPlugin(private val env: ApplicationEnvironment) : Plugin {
    override val manifest = PluginManifest(
        id = "plugin-development", name = "Plugin Development",
        description = "Author CodeAssist plugins: the Create-Project template for a plugin packaged as its " +
            "own app, and editor checks for its packaged manifest.",
        dependsOn = listOf("android-support"),
    )
    override fun register(reg: PluginRegistration) {
        reg.contributeVia { ext, pid ->
            ProjectTemplateRegistry(ext).register(CodeAssistPluginTemplate { env.hostVersion }, pid)
            // Runs the checks the loader makes, while the manifest is being edited rather than on whoever
            // installs the built plugin.
            ext.register(ANALYZER_EP, PluginManifestAnalyzer { env.hostVersion }, pid)
            // Completion in the same file. The project is resolved lazily through the active engine: this
            // registration is app-global, while the index it reads belongs to whichever project is open.
            ext.register(
                COMPLETION_CONTRIBUTOR_EP,
                CompletionContribution(
                    PluginManifestCompletion(
                        knownPluginIds = { env.pluginCatalog.all.map { m -> m.id }.sorted() },
                        index = { env.activeEngine?.indexService },
                    ),
                    languages = setOf(LanguageId("text")),
                ),
                pid,
            )
        }
    }
}

/** Cross-cutting completion: buffer-words + postfix contributors, Kotlin postfix templates, and the
 *  acceptance-frequency stats weigher (which counts through the active engine's per-project stats). */
private class CompletionBuiltinsPlugin(private val env: ApplicationEnvironment) : Plugin {
    override val manifest = PluginManifest(
        id = "completion-builtins", name = "Completion Built-ins",
        description = "Cross-language completion: buffer words, postfix templates, and acceptance-frequency ranking.",
    )

    override fun register(reg: PluginRegistration) {
        reg.register(
            COMPLETION_CONTRIBUTOR_EP,
            CompletionContribution(BufferWordsContributor, order = BufferWordsContributor.ORDER),
        )
        reg.contributeVia { ext, pid ->
            ext.register(
                COMPLETION_CONTRIBUTOR_EP,
                CompletionContribution(PostfixContributor(ext), order = PostfixContributor.ORDER),
                pid,
            )
            // User-defined live-template macros → completion, resolved through the open project's engine (its
            // effective set = built-ins ◂ global ◂ project). Language-agnostic registration; each macro's own
            // language scope is enforced inside the contributor.
            ext.register(
                COMPLETION_CONTRIBUTOR_EP,
                CompletionContribution(
                    UserLiveTemplateContributor { lang -> env.activeEngine?.userMacros(lang) ?: emptyList() },
                    order = UserLiveTemplateContributor.ORDER,
                ),
                pid,
            )
            KotlinPostfixTemplates.all().forEach { ext.register(POSTFIX_TEMPLATE_EP, it, pid) }
        }
        reg.register(
            COMPLETION_WEIGHER_EP,
            StatsWeigher { item ->
                env.activeEngine?.completionStats?.countFor(CompletionStats.keyOf(item.label)) ?: 0
            },
        )
        reg.register(
            COMPLETION_WEIGHER_EP,
            ProjectUsageWeigher { item -> env.activeEngine?.memberUsageCount(item.label) ?: 0 },
        )
    }
}

/**
 * All built-in symbol/member/resource index extensions, in registration order. Also what the prebuilt index
 * segments shipped in the APK are generated with ([dev.ide.core.PrebuiltIndexSegments]), so a segment built at
 * build time and one built on device come from the same extensions.
 */
internal val BUILT_IN_INDEX_EXTENSIONS: List<dev.ide.index.IndexExtension<*, *>> = listOf(
    JavaClassNamesIndex,
    JavaPackagesIndex,
    JavaPackageTypesIndex,
    JavaClassLocatorIndex,
    JavaSourceSymbolsIndex,
    JavaMembersIndex,
    JavaMembersByOwnerIndex,
    JavaStaticMembersIndex,
    KotlinClassNamesIndex,
    KotlinPackagesIndex,
    KotlinPackageTypesIndex,
    KotlinSourceSymbolsIndex,
    KotlinMembersIndex,
    KotlinTypeShapeIndex,
    KotlinBuiltinsIndex,
    KotlinCallableIndex,
    KotlinBuiltinCallableIndex,
    KotlinSourceCallableIndex,
    KotlinPackageDeclIndex,
    JavaSourceDocIndex,
    KotlinSourceDocIndex,
    JavaMainIndex,
    KotlinMainIndex,
    AndroidResourceIndex,
    AndroidResourceRefIndex,
    BinarySubtypeIndex,
    BinaryAnnotationIndex,
    KotlinSourceSubtypeIndex,
    KotlinSourceAnnotationIndex,
    JavaSourceSubtypeIndex,
    JavaSourceAnnotationIndex,
    MemberUsageIndex,
)

/** Registers [BUILT_IN_INDEX_EXTENSIONS]. */
private class IndexingPlugin : Plugin {
    override val manifest = PluginManifest(
        id = "indexing", name = "Indexing",
        description = "Symbol, member, and Android-resource indexes powering completion, go-to, and search.",
    )
    override fun register(reg: PluginRegistration) {
        BUILT_IN_INDEX_EXTENSIONS.forEach { reg.register(INDEX_EP, it) }
    }
}

/** The Java (JDT) editor analysis surface (analyzers, compiler diagnostics, quick-fixes, intentions). */
private class JdtAnalysisPlugin : Plugin {
    override val manifest = PluginManifest(
        id = "jdt-analysis",
        name = "Java Analysis",
        description = "Java diagnostics, compiler errors, quick-fixes, and editor intentions (Eclipse JDT).",
        dependsOn = listOf("jdt-language"),
    )

    override fun register(reg: PluginRegistration) {
        reg.contributeVia { ext, pid -> JdtAnalysisSupport.register(ext, pid) }
    }
}

/**
 * The IntelliJ-PSI Java backend's native quick-fixes, keyed on its own diagnostic codes (type mismatch →
 * change variable type; unhandled exception → add to `throws` / surround with try-catch). `dependsOn`
 * java-psi-language (the backend that emits those codes). The JDT "Add import" fix (keyed on the neutral
 * `UNRESOLVED_REFERENCE`) still fires for this backend via jdt-analysis; this adds the ecj-free rest.
 */
private class JavaPsiAnalysisPlugin : Plugin {
    override val manifest = PluginManifest(
        id = "java-psi-analysis",
        name = "Java Analysis (IntelliJ PSI)",
        description = "Native Java quick-fixes for the IntelliJ-PSI backend (type mismatch, unhandled exception).",
        dependsOn = listOf("java-psi-language"),
    )

    override fun register(reg: PluginRegistration) {
        reg.contributeVia { ext, pid -> dev.ide.lang.java.analysis.JavaPsiAnalysisSupport.register(ext, pid) }
    }
}

/** The Kotlin editor analysis surface (diagnostics + import/implement-members code actions). */
private class KotlinAnalysisPlugin : Plugin {
    override val manifest =
        PluginManifest(
            id = "kotlin-analysis",
            name = "Kotlin Analysis",
            description = "Kotlin diagnostics plus import and implement-members code actions.",
            dependsOn = listOf("kotlin-language"),
        )

    override fun register(reg: PluginRegistration) {
        reg.contributeVia { ext, pid -> KotlinAnalysisSupport.register(ext, pid) }
    }
}

/**
 * The cross-language "package does not match file location" inspection (Java + Kotlin). Host-level because it
 * needs the file's module source roots (not just the language tree) to derive the expected package, and its
 * fix reuses both languages' package-text rewriters. `dependsOn` both language backends so the file types are
 * registered before it runs.
 */
private class PackageMismatchPlugin : Plugin {
    override val manifest = PluginManifest(
        id = "package-mismatch",
        name = "Package Mismatch Inspection",
        description = "Flags a Java/Kotlin file whose package does not match its directory, with a fix to correct it.",
        dependsOn = listOf("jdt-language", "kotlin-language"),
    )

    override fun register(reg: PluginRegistration) {
        reg.contributeVia { ext, pid -> ext.register(ANALYZER_EP, PackageMismatchAnalyzer(), pid) }
    }
}

/**
 * The missing-permission check's manifest fix (Java + Kotlin): add the `<uses-permission>` a call needs to the
 * module's `AndroidManifest.xml`, which the active engine locates.
 */
private class ManifestPermissionPlugin(private val env: ApplicationEnvironment) : Plugin {
    override val manifest = PluginManifest(
        id = "manifest-permission-fix",
        name = "Missing Permission Fix",
        description = "Adds the permission an Android API call needs to the module's AndroidManifest.xml.",
    )

    override fun register(reg: PluginRegistration) {
        reg.register(
            QUICK_FIX_PROVIDER_EP,
            dev.ide.core.analysis.ManifestPermissionFixProvider { module -> env.activeEngine?.manifestFileOf(module) },
        )
    }
}

/**
 * "Add library …" on an unresolved import, unknown class name or XML view tag (Java, Kotlin, XML): adds the
 * library that provides it to the module. See [dev.ide.core.analysis.MissingLibraryFixProvider].
 */
private class MissingLibraryPlugin(private val env: ApplicationEnvironment) : Plugin {
    override val manifest = PluginManifest(
        id = "missing-library-fix",
        name = "Missing Library Fix",
        description = "Offers to add the library an unresolved import, class or layout tag comes from.",
    )

    override fun register(reg: PluginRegistration) {
        reg.register(
            QUICK_FIX_PROVIDER_EP,
            dev.ide.core.analysis.MissingLibraryFixProvider(
                missing = { env.activeEngine?.dependencies?.missingLibraries },
                diagnosticsOf = { file -> env.activeEngine?.publishedDiagnostics(file).orEmpty() },
            ),
        )
        // A resource read through a library's R that does not declare it: point at the R that does.
        reg.register(
            QUICK_FIX_PROVIDER_EP,
            dev.ide.core.analysis.LibraryRReferenceFixProvider(
                rClasses = { module -> env.activeEngine?.rClassesFor(module).orEmpty() },
                ownNamespace = { module -> module.facets.get(dev.ide.android.support.AndroidFacet.KEY)?.namespace?.takeIf { it.isNotBlank() } },
            ),
        )
    }
}

/**
 * The XML editor diagnostics, wired to the active engine's per-project resource host + Android attribute
 * schema + element catalog (all three resolve `env.activeEngine` lazily). Attributed to
 * `PluginId("xml-analysis")` by the facade.
 */
private class XmlAnalysisPlugin(private val env: ApplicationEnvironment) : Plugin {
    override val manifest =
        PluginManifest(
            id = "xml-analysis",
            name = "XML Analysis",
            description = "XML/Android resource diagnostics and quick-fixes (unresolved references and elements, hardcoded strings, missing attributes).",
            dependsOn = listOf("xml-language"),
        )

    override fun register(reg: PluginRegistration) {
        reg.contributeVia { ext, _ ->
            val metadata = { env.activeEngine?.sdkLayoutMetadata() ?: AndroidSdkMetadata.bundled() }
            XmlAnalysisSupport.register(
                ext,
                ActiveEngineXmlResourceHost(env),
                AndroidXmlChecker(layout = metadata),
                AndroidXmlTagChecker(
                    layout = metadata,
                    // Null (no active engine / cold index) keeps the unknown-element check silent.
                    projectViews = { path -> env.activeEngine?.layoutViewCatalog(Paths.get(path)) },
                    classExists = { path, fqn ->
                        env.activeEngine?.layoutClassExists(Paths.get(path), fqn) ?: true
                    },
                ),
            )
        }
    }
}

/** The Android app-compat XML intention (delegates the "uses appcompat?" check to the active engine). */
private class AndroidXmlPlugin(private val env: ApplicationEnvironment) : Plugin {
    override val manifest = PluginManifest(
        id = "android-xml", name = "Android XML",
        description = "Android XML intentions, such as the AppCompat migration action.",
    )
    override fun register(reg: PluginRegistration) {
        reg.register(
            ACTION_PROVIDER_EP,
            AndroidXmlActionProvider { target ->
                env.activeEngine?.moduleUsesAppCompat(target) ?: false
            },
        )
    }
}

/**
 * The engine's scoped services: the MODULE-scoped per-language analyzers and the WORKSPACE-scoped concern
 * services. Each factory resolves the per-project engine via [ENGINE_CONTEXT] (published on every engine's own
 * workspace container in `registerScopedServices`), so this single app-global registration serves every
 * opened project.
 */
private class IdeCoreServicesPlugin(private val env: ApplicationEnvironment) : Plugin {
    override val manifest = PluginManifest(
        id = "ide-core-services", name = "IDE Core Services", essential = true,
        description = "The engine's scoped services (analyzers, build, module, search, dependencies, signing).",
    )

    override fun register(reg: PluginRegistration) {
        // ONE module-scoped service for every language: it builds an analyzer per language on first use
        // through the backend registered for it, so adding a language is a LANGUAGE_BACKEND_EP registration
        // and nothing here changes.
        reg.service(MODULE_ANALYZERS, ServiceScopeLevel.MODULE) {
            val ctx = getService(ENGINE_CONTEXT)
            val module = module()
            ModuleAnalyzers { language -> ctx.buildAnalyzer(module, language) }
        }
        reg.service(SIGNING_SERVICE, ServiceScopeLevel.WORKSPACE) {
            SigningService(
                getService(
                    ENGINE_CONTEXT
                )
            )
        }
        reg.service(SEARCH_SERVICE, ServiceScopeLevel.WORKSPACE) {
            SearchService(getService(ENGINE_CONTEXT)) { query, limit, cancel ->
                env.languageServers.workspaceSymbols(query, limit, cancel).map {
                    SearchService.FoundSymbol(it.name, it.kind, it.container, it.path.toString(), it.offset)
                }
            }
        }
        reg.service(BLOCK_SERVICE, ServiceScopeLevel.WORKSPACE) {
            BlockService(
                getService(
                    ENGINE_CONTEXT
                )
            )
        }
        reg.service(ACTION_MANAGER, ServiceScopeLevel.WORKSPACE) {
            ActionManager(getService(ENGINE_CONTEXT).platform.extensions)
        }
        reg.service(EDITOR_DECORATIONS, ServiceScopeLevel.WORKSPACE) {
            EditorDecorationCollector(getService(ENGINE_CONTEXT).platform.extensions)
        }
        reg.service(DEPENDENCY_SERVICE, ServiceScopeLevel.WORKSPACE) {
            DependencyService(
                getService(
                    ENGINE_CONTEXT
                )
            )
        }
        reg.service(MODULE_SERVICE, ServiceScopeLevel.WORKSPACE) {
            ModuleService(
                getService(
                    ENGINE_CONTEXT
                )
            )
        }
        reg.service(BUILD_SERVICE, ServiceScopeLevel.WORKSPACE) {
            BuildService(
                getService(
                    ENGINE_CONTEXT
                )
            )
        }
        // The same instances again, under the keys the PUBLISHED api modules declare, so an installed
        // plugin can NAME them: it compiles against build-api / index-api / project-model-api /
        // analysis-api, never against `:ide-core`. The published keys are typed to narrowed interfaces
        // (BuildControl, SymbolSearch, ModuleSources, ModuleAnalysis, ModuleResources), so only the promoted
        // members are frozen as plugin API and the rest of each service stays internal and free to change.
        // Each alias resolves the internal key, so a scope holds ONE instance however it is asked for.
        //
        // MODULE_RESOURCES sits beside its service rather than up here because the ordering matters for
        // nothing else: the alias resolves ANDROID_RESOURCE_SERVICE lazily, like every other one.
        reg.service(BUILD_CONTROL, ServiceScopeLevel.WORKSPACE) { getService(BUILD_SERVICE) }
        reg.service(SYMBOL_SEARCH, ServiceScopeLevel.WORKSPACE) { getService(SEARCH_SERVICE) }
        // Not an alias: a query-only view over the engine's index, so a plugin can read the index it contributed
        // (or any other) outside an analyzer, and cannot rebuild or invalidate it.
        reg.service(INDEX_QUERIES, ServiceScopeLevel.WORKSPACE) {
            dev.ide.core.services.IndexQueriesService(getService(ENGINE_CONTEXT).indexService)
        }
        reg.service(MODULE_SOURCES, ServiceScopeLevel.WORKSPACE) { getService(MODULE_SERVICE) }
        reg.service(MODULE_ANALYSIS, ServiceScopeLevel.MODULE) { getService(MODULE_ANALYZERS) }
        reg.service(PROJECT_SYNC_SERVICE, ServiceScopeLevel.WORKSPACE) {
            ProjectSyncService(getService(ENGINE_CONTEXT))
        }
        reg.service(LANGUAGE_FEATURE_SERVICE, ServiceScopeLevel.WORKSPACE) {
            LanguageFeatureService(getService(ENGINE_CONTEXT))
        }
        reg.service(ANDROID_RESOURCE_SERVICE, ServiceScopeLevel.WORKSPACE) {
            AndroidResourceService(getService(ENGINE_CONTEXT))
        }
        reg.service(MODULE_RESOURCES, ServiceScopeLevel.WORKSPACE) { getService(ANDROID_RESOURCE_SERVICE) }
        // Published only, no internal key: nothing in the engine needs this view, it reads the facets directly.
        reg.service(MODULE_DEPENDENCIES, ServiceScopeLevel.WORKSPACE) {
            dev.ide.core.services.ModuleDependenciesService(getService(DEPENDENCY_SERVICE))
        }
        reg.service(ANDROID_MODULES, ServiceScopeLevel.WORKSPACE) {
            dev.ide.core.services.AndroidModulesService(getService(ENGINE_CONTEXT))
        }
        // Published only, like the two above: the engine's own callers ask the engine directly.
        reg.service(REANALYSIS, ServiceScopeLevel.WORKSPACE) {
            dev.ide.core.services.ReanalysisService(getService(ENGINE_CONTEXT))
        }
        reg.service(dev.ide.build.RUN_SETTINGS, ServiceScopeLevel.WORKSPACE) {
            dev.ide.core.services.RunSettingsService(getService(ENGINE_CONTEXT))
        }
        reg.service(REFACTOR_SERVICE, ServiceScopeLevel.WORKSPACE) {
            RefactorService(getService(ENGINE_CONTEXT), getService(KOTLIN_EDITOR_SERVICE))
        }
        reg.service(APP_RENAME_SERVICE, ServiceScopeLevel.WORKSPACE) {
            AppRenameService(getService(ENGINE_CONTEXT))
        }
        reg.service(KOTLIN_EDITOR_SERVICE, ServiceScopeLevel.WORKSPACE) {
            KotlinEditorService(getService(ENGINE_CONTEXT))
        }
        reg.service(COMPOSE_PREVIEW_SERVICE, ServiceScopeLevel.WORKSPACE) {
            ComposePreviewService(getService(ENGINE_CONTEXT))
        }
        reg.service(ICON_MANAGER_SERVICE, ServiceScopeLevel.WORKSPACE) {
            IconManagerService(getService(ENGINE_CONTEXT))
        }
        reg.service(INTERPRETER_LOWERING, ServiceScopeLevel.WORKSPACE) {
            KotlinProgramLowering(getService(ENGINE_CONTEXT))
        }
    }
}

/**
 * The plugin-facing interpreter: `CODE_INTERPRETER`, through which an installed plugin runs the user's project
 * code: its own preview of a framework the IDE knows nothing about, or a framework's entry point (see
 * docs/plugin-interpreter.md).
 *
 * APPLICATION-scoped, unlike the engine services around it, because a plugin resolves services through
 * `PluginRegistration.appServices` and holds no project. It therefore follows whichever project is open, via
 * [ApplicationEnvironment.activeEngine], and answers `LowerResult.NotReady` when there is none, the same
 * shape as "still indexing", which is the honest answer for a caller that should retry rather than report.
 *
 * Non-essential on purpose: a plugin that needs it declares `dependsOn = ["interpreter"]`, so a user who
 * turns this off turns off what depends on it instead of leaving it half-working.
 */
private class InterpreterPlugin(private val env: ApplicationEnvironment) : Plugin {
    override val manifest = PluginManifest(
        id = "interpreter", name = "Interpreter",
        description = "Lets a plugin run the open project's code interpreted, for a preview or a run of its own.",
    )

    override fun register(reg: PluginRegistration) {
        reg.service(CODE_INTERPRETER, ServiceScopeLevel.APPLICATION) {
            CodeInterpreterImpl(
                lowering = { request ->
                    env.activeEngine?.interpreterLowering?.lower(request)
                        ?: LowerResult.NotReady("no project is open")
                },
                // A plugin that names no categories gets the ones the USER configured for previews, not a free
                // hand; with no project open there is nothing to read, so restrict everything.
                projectSandbox = { env.activeEngine?.composePreviewSandbox() ?: RESTRICT_ALL },
                appServices = container,
            )
        }
    }
}

/** The built-in command-palette actions (Run / Stop build, Re-index) that act on the active engine. */
private class IdeCoreActionsPlugin(private val env: ApplicationEnvironment) : Plugin {
    override val manifest = PluginManifest(
        id = "ide-core-actions", name = "IDE Core Actions",
        description = "Built-in command-palette actions: Run, Stop build, and Re-index.",
    )
    override fun register(reg: PluginRegistration) {
        reg.contributeVia { ext, _ -> BuiltInActions.register(ext, env) }
    }
}

/** The line-level editor actions (comment toggling, moving and sorting lines) plus move-to-a-new-file. */
private class EditorTextActionsPlugin : Plugin {
    override val manifest = PluginManifest(
        id = "editor-text-actions", name = "Editor Line Actions",
        description = "Editor actions on lines (comment, move, sort) and moving a declaration to its own file.",
    )
    override fun register(reg: PluginRegistration) {
        reg.contributeVia { ext, _ -> EditorTextActions.register(ext) }
        reg.contributeVia { ext, _ -> ExtractFileAction.register(ext) }
    }
}
