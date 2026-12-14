package dev.ide.ui.backend

/** Module configuration + management: source sets/roots, language level, facets, add/remove modules. */
interface ModuleService {
    /** Source-set names declared on [moduleName]. */
    fun moduleSourceSets(moduleName: String): List<String> = emptyList()

    /** Add a typed source root named [dirName] to [sourceSetName] of [moduleName]. */
    fun addSourceRoot(moduleName: String, sourceSetName: String, dirName: String, role: UiSourceRootRole): String? = null

    /** Unmark the content root at [rootPath] from [sourceSetName] of [moduleName] (model-only). */
    fun removeSourceRoot(moduleName: String, sourceSetName: String, rootPath: String): Boolean = false

    /** Create an empty source set [name] on [moduleName]. */
    fun addSourceSet(moduleName: String, name: String): Boolean = false

    /** Make [sourceSetName] of [moduleName] hold main code or tests. True when the model changed. */
    fun setSourceSetScope(moduleName: String, sourceSetName: String, scope: UiSourceSetScope): Boolean = false

    /** Modules whose configuration can be edited. */
    fun configurableModules(): List<UiModuleRef> = emptyList()

    /** The editable configuration of [moduleName] (type, language level, source sets, facet panels). */
    suspend fun getModuleConfig(moduleName: String): UiModuleConfig? = null

    /** Persist [edit] to [moduleName] (language level + facet values) through a model transaction. */
    suspend fun updateModuleConfig(moduleName: String, edit: UiModuleConfigEdit): UiConfigResult =
        UiConfigResult(false, "Module configuration not supported by this backend")

    /**
     * The `BuildConfig` class the build would generate for [buildType] and [flavors] from [android], an
     * `[android]` table as it is being edited (the same map [UiModuleConfigEdit.facetValues] saves), so the
     * settings can show the result of an edit before it is saved. Null when the backend cannot say.
     */
    suspend fun previewBuildConfig(android: Map<String, Any?>, buildType: String, flavors: List<String>): String? = null

    /** The Android `buildFeatures` toggles for [moduleName], or null when it is not an Android module. */
    suspend fun getBuildFeatures(moduleName: String): UiBuildFeatures? = null

    /** What the rename-package-and-app-name refactor starts from for [moduleName], or null where this backend
     *  can't run it. */
    suspend fun appIdentity(moduleName: String): UiAppIdentity? = null

    /** The files [request] would change, without changing anything. */
    suspend fun previewAppRename(request: UiAppRenameRequest): UiAppRenamePreview =
        UiAppRenamePreview(error = "Renaming is not supported by this backend")

    /** Rename the package and/or app name across the workspace as [request] says (see [previewAppRename]). */
    suspend fun applyAppRename(request: UiAppRenameRequest): UiAppRenameResult =
        UiAppRenameResult(false, "Renaming is not supported by this backend")

    /**
     * Turn an Android build feature ([feature] = `viewBinding`/`compose`) on or off for [moduleName].
     * Enabling a feature also adds the dependencies it needs (the ViewBinding/Compose runtime), like AGP.
     */
    suspend fun setBuildFeature(moduleName: String, feature: String, enabled: Boolean): UiConfigResult =
        UiConfigResult(false, "Build features not supported by this backend")

    /**
     * Whether the module owning the source file [path] has Kotlin set up: kotlin-stdlib on its classpath. True
     * when [path] is in no module, or the backend can't tell, so a host never prompts for what it can't do.
     */
    suspend fun isKotlinConfigured(path: String): Boolean = true

    /** Set Kotlin up for the module owning the source file [path]: add kotlin-stdlib to its dependencies. */
    suspend fun configureKotlin(path: String): UiConfigResult =
        UiConfigResult(false, "Configuring Kotlin is not supported by this backend")

    /** The Kotlin compiler plugins available to [moduleName] (Compose, Serialization, Parcelize) with their
     *  enable-state, or null when it is not an Android module. */
    suspend fun getCompilerPlugins(moduleName: String): UiCompilerPlugins? = null

    /**
     * Turn a Kotlin compiler plugin ([pluginId] = the plugin's `pluginId`) on or off for [moduleName]. Enabling
     * persists the enable-state and adds the plugin's runtime dependency, which is what activates it at build
     * time (the plugin auto-applies once its runtime is on the classpath) and in the editor.
     */
    suspend fun setCompilerPlugin(moduleName: String, pluginId: String, enabled: Boolean): UiConfigResult =
        UiConfigResult(false, "Compiler plugins not supported by this backend")

    /** The Android packaging options (Java-resource + native-lib merge rules) for [moduleName], or null when
     *  it is not an Android module. */
    suspend fun getPackagingOptions(moduleName: String): UiPackagingOptions? = null

    /** Persist the Android packaging merge rules and the [noCompress] suffixes for [moduleName] (empty lists
     *  clear the block). */
    suspend fun updatePackagingOptions(
        moduleName: String, resources: UiPackagingRules, jniLibs: UiPackagingRules, noCompress: List<String>,
    ): UiConfigResult = UiConfigResult(false, "Packaging options not supported by this backend")

    /**
     * Toolchain problems that will break the build, across EVERY module of the open project (a bundled KSP
     * processor whose generated code needs a newer runtime than the module declares). Drives the editor banner.
     *
     * Project-wide, not per file: the problem belongs to a module's configuration, so it is knowable the moment
     * the project opens and should not wait for someone to open a file from the offending module (typically a
     * `di/` module nobody edits). Empty for a healthy project, so the banner costs nothing when there is nothing
     * to say. The probe short-circuits on modules that declare none of the bundled processors.
     */
    suspend fun toolchainWarnings(): List<UiToolchainWarning> = emptyList()

    /** Apply [warningId]'s fix on [moduleName]: set the declared runtime to the version the IDE bundles. */
    suspend fun fixToolchainWarning(moduleName: String, warningId: String): UiConfigResult =
        UiConfigResult(false, "Toolchain warnings not supported by this backend")

    /**
     * Record that the user accepts [warningId] on [moduleName]: source generation stops refusing to run and the
     * problem is reported once per build instead. Persisted on the module, and NOT a fix (the compile is still
     * expected to fail on the generated code).
     */
    suspend fun acceptToolchainWarning(moduleName: String, warningId: String): UiConfigResult =
        UiConfigResult(false, "Toolchain warnings not supported by this backend")

    /** For an Android module, the referenced-but-missing module-relative keep-rule files. */
    suspend fun missingProguardFiles(moduleName: String): List<UiMissingProguardFile> = emptyList()

    /** Create the referenced-but-missing keep-rule file [entry] for [moduleName]. */
    suspend fun createProguardFile(moduleName: String, entry: String): String? = null

    /** The module types a new module can be created as. */
    fun availableModuleTypes(): List<UiModuleTypeOption> = emptyList()

    /**
     * Create a new module [name] of [typeId] with [languageLevel] and [facetValues], in the directory
     * [parentDir]`/`[name] under the project root ([name] alone when [parentDir] is blank).
     */
    suspend fun createModule(
        name: String,
        typeId: String,
        languageLevel: String?,
        facetValues: Map<String, Map<String, Any?>>,
        parentDir: String = "",
    ): UiConfigResult =
        UiConfigResult(false, "Module management not supported by this backend")

    /** Remove the module [name] from the project model (its files are left on disk). */
    fun removeModule(name: String): Boolean = false

    /**
     * Turn on one of the [UiModuleConfig.addableFeatures] for [moduleName] (Compose resources, a Kotlin
     * `BuildConfig`, Kotlin Multiplatform): the facet with sensible defaults, its source roots, and the
     * dependencies it needs.
     */
    suspend fun addModuleFeature(moduleName: String, featureId: String): UiConfigResult =
        UiConfigResult(false, "Adding features is not supported by this backend")
}
