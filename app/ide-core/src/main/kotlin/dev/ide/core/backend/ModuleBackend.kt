package dev.ide.core.backend

import dev.ide.core.BackendContext
import dev.ide.model.ContentRole
import dev.ide.model.bridge.ModuleConfigBridge
import dev.ide.ui.backend.ModuleService
import dev.ide.ui.backend.UiAppIdentity
import dev.ide.ui.backend.UiAppRenamePreview
import dev.ide.ui.backend.UiAppRenameRequest
import dev.ide.ui.backend.UiAppRenameResult
import dev.ide.ui.backend.UiBuildFeatures
import dev.ide.ui.backend.UiCompilerPlugins
import dev.ide.ui.backend.UiConfigResult
import dev.ide.ui.backend.UiModuleConfig
import dev.ide.ui.backend.UiModuleConfigEdit
import dev.ide.ui.backend.UiModuleRef
import dev.ide.ui.backend.UiModuleTypeOption
import dev.ide.ui.backend.UiMissingProguardFile
import dev.ide.ui.backend.UiPackagingOptions
import dev.ide.ui.backend.UiPackagingRules
import dev.ide.ui.backend.UiSourceRootRole
import dev.ide.ui.backend.UiSourceSetScope
import dev.ide.ui.backend.UiToolchainWarning
import java.nio.file.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** [ModuleService] over the engine: source sets/roots, language level + facet config, add/remove modules,
 *  proguard files. Mutations that change the tree bump the file-system epoch. */
internal class ModuleBackend(private val ctx: BackendContext) : ModuleService {

    override fun moduleSourceSets(moduleName: String): List<String> =
        ctx.services.modules().firstOrNull { it.name == moduleName }
            ?.let { ctx.services.moduleService.sourceSetNamesOf(it) } ?: emptyList()

    override fun addSourceRoot(
        moduleName: String, sourceSetName: String, dirName: String, role: UiSourceRootRole
    ): String? {
        val roles = when (role) {
            UiSourceRootRole.Source -> setOf(ContentRole.SOURCE)
            UiSourceRootRole.Resource -> setOf(ContentRole.RESOURCE)
            UiSourceRootRole.AndroidRes -> setOf(ContentRole.ANDROID_RES)
            UiSourceRootRole.Assets -> setOf(ContentRole.ASSETS)
            UiSourceRootRole.Aidl -> setOf(ContentRole.AIDL)
            UiSourceRootRole.JniLibs -> setOf(ContentRole.JNI_LIBS)
        }
        val created =
            ctx.services.moduleService.addSourceRoot(moduleName, sourceSetName, dirName.trim().trim('/'), roles)
                ?: return null
        ctx.bumpFileSystemEpoch()
        return created.toString()
    }

    override fun removeSourceRoot(
        moduleName: String, sourceSetName: String, rootPath: String
    ): Boolean {
        // The model stores roots relative to the module dir; translate the absolute tree path back.
        val module = ctx.services.modules().firstOrNull { it.name == moduleName } ?: return false
        val moduleDir = ctx.services.moduleRoot(module) ?: return false
        val rel = runCatching {
            moduleDir.toAbsolutePath().normalize()
                .relativize(Paths.get(rootPath).toAbsolutePath().normalize()).toString()
        }.getOrNull() ?: rootPath
        val ok = ctx.services.moduleService.removeSourceRoot(moduleName, sourceSetName, rel)
        if (ok) ctx.bumpFileSystemEpoch()
        return ok
    }

    override fun addSourceSet(moduleName: String, name: String): Boolean {
        val ok = ctx.services.moduleService.addSourceSet(moduleName, name.trim())
        if (ok) ctx.bumpFileSystemEpoch()
        return ok
    }

    override fun setSourceSetScope(moduleName: String, sourceSetName: String, scope: UiSourceSetScope): Boolean {
        val ok = ctx.services.moduleService.setSourceSetScope(moduleName, sourceSetName, ModuleConfigBridge.scopeOf(scope))
        if (ok) ctx.bumpFileSystemEpoch()
        return ok
    }

    // ---- module management ----

    override fun availableModuleTypes(): List<UiModuleTypeOption> =
        ctx.services.moduleService.availableModuleTypes()

    override suspend fun createModule(
        name: String,
        typeId: String,
        languageLevel: String?,
        facetValues: Map<String, Map<String, Any?>>,
        parentDir: String,
    ): UiConfigResult = withContext(Dispatchers.IO) {
        ctx.services.moduleService.createModule(name, typeId, languageLevel, facetValues, parentDir)
            .also { if (it.success) ctx.bumpFileSystemEpoch() }
    }

    override suspend fun addModuleFeature(moduleName: String, featureId: String): UiConfigResult =
        withContext(Dispatchers.IO) { ctx.services.moduleService.addModuleFeature(moduleName, featureId) }
            .also { if (it.success) ctx.bumpFileSystemEpoch() }

    override fun removeModule(name: String): Boolean =
        ctx.services.moduleService.removeModule(name).also { if (it) ctx.bumpFileSystemEpoch() }

    // ---- module configuration ----

    override fun configurableModules(): List<UiModuleRef> = ctx.services.moduleService.configurableModules()

    override suspend fun getModuleConfig(moduleName: String): UiModuleConfig? =
        withContext(Dispatchers.IO) { ctx.services.moduleService.getModuleConfig(moduleName) }

    override suspend fun updateModuleConfig(
        moduleName: String, edit: UiModuleConfigEdit
    ): UiConfigResult = withContext(Dispatchers.IO) {
        ctx.services.moduleService.updateModuleConfig(moduleName, edit)
            .also { if (it.success) ctx.bumpFileSystemEpoch() }
    }

    override suspend fun previewBuildConfig(android: Map<String, Any?>, buildType: String, flavors: List<String>): String? =
        withContext(Dispatchers.Default) {
            // Pure: it decodes the table it is handed and renders, touching neither the model nor the disk.
            runCatching {
                dev.ide.android.support.BuildConfigs.preview(dev.ide.android.support.AndroidFacetCodec.decode(android), buildType, flavors)
            }.getOrNull()
        }

    override suspend fun getBuildFeatures(moduleName: String): UiBuildFeatures? =
        withContext(Dispatchers.IO) { ctx.services.moduleService.getBuildFeatures(moduleName) }

    override suspend fun appIdentity(moduleName: String): UiAppIdentity? =
        withContext(Dispatchers.IO) { ctx.servicesOrNull?.appRename?.identity(moduleName) }

    // On the engine lane, like the file rename: both read and rewrite the editor's unsaved buffers.
    override suspend fun previewAppRename(request: UiAppRenameRequest): UiAppRenamePreview =
        withContext(ctx.engineDispatcher) {
            ctx.servicesOrNull?.appRename?.preview(request) ?: UiAppRenamePreview(error = "No project is open.")
        }

    override suspend fun applyAppRename(request: UiAppRenameRequest): UiAppRenameResult =
        withContext(ctx.engineDispatcher) {
            val result = ctx.servicesOrNull?.appRename?.apply(request) ?: UiAppRenameResult(false, "No project is open.")
            ctx.bumpFileSystemEpoch() // even a partial rename changed files on disk
            result
        }

    override suspend fun setBuildFeature(moduleName: String, feature: String, enabled: Boolean): UiConfigResult =
        withContext(Dispatchers.IO) {
            ctx.services.moduleService.setBuildFeature(moduleName, feature, enabled)
                .also { if (it.success) ctx.bumpFileSystemEpoch() }
        }

    override suspend fun isKotlinConfigured(path: String): Boolean = withContext(Dispatchers.IO) {
        val module = ctx.services.moduleForFile(Paths.get(path)) ?: return@withContext true
        ctx.services.kotlinConfigured(module)
    }

    override suspend fun configureKotlin(path: String): UiConfigResult = withContext(Dispatchers.IO) {
        val module = ctx.services.moduleForFile(Paths.get(path))
            ?: return@withContext UiConfigResult(false, "The file is not in a module")
        if (ctx.services.configureKotlin(module)) {
            ctx.bumpFileSystemEpoch() // the module's dependencies changed: dependents re-read the model
            UiConfigResult(true, "Kotlin configured for ${module.name}")
        }
        else UiConfigResult(false, "No Kotlin standard library is available to add")
    }

    override suspend fun getCompilerPlugins(moduleName: String): UiCompilerPlugins? =
        withContext(Dispatchers.IO) { ctx.services.moduleService.getCompilerPlugins(moduleName) }

    override suspend fun setCompilerPlugin(moduleName: String, pluginId: String, enabled: Boolean): UiConfigResult =
        withContext(Dispatchers.IO) {
            ctx.services.moduleService.setCompilerPlugin(moduleName, pluginId, enabled)
                .also { if (it.success) ctx.bumpFileSystemEpoch() }
        }

    override suspend fun toolchainWarnings(): List<UiToolchainWarning> =
        withContext(Dispatchers.IO) { ctx.services.moduleService.toolchainWarnings() }

    override suspend fun fixToolchainWarning(moduleName: String, warningId: String): UiConfigResult =
        withContext(Dispatchers.IO) {
            // The fix rewrites a declared dependency (and the build files that own it), so the tree is stale.
            ctx.services.moduleService.fixToolchainWarning(moduleName, warningId)
                .also { if (it.success) ctx.bumpFileSystemEpoch() }
        }

    override suspend fun acceptToolchainWarning(moduleName: String, warningId: String): UiConfigResult =
        withContext(Dispatchers.IO) {
            ctx.services.moduleService.acceptToolchainWarning(moduleName, warningId)
                .also { if (it.success) ctx.bumpFileSystemEpoch() }
        }

    override suspend fun getPackagingOptions(moduleName: String): UiPackagingOptions? =
        withContext(Dispatchers.IO) { ctx.services.moduleService.getPackagingOptions(moduleName) }

    override suspend fun updatePackagingOptions(
        moduleName: String, resources: UiPackagingRules, jniLibs: UiPackagingRules, noCompress: List<String>,
    ): UiConfigResult = withContext(Dispatchers.IO) {
        ctx.services.moduleService.updatePackagingOptions(moduleName, resources, jniLibs, noCompress)
            .also { if (it.success) ctx.bumpFileSystemEpoch() }
    }

    override suspend fun missingProguardFiles(moduleName: String): List<UiMissingProguardFile> =
        withContext(Dispatchers.IO) { ctx.services.moduleService.missingProguardFiles(moduleName) }

    override suspend fun createProguardFile(moduleName: String, entry: String): String? =
        withContext(Dispatchers.IO) {
            ctx.services.moduleService.createProguardFile(moduleName, entry)?.toString()
                ?.also { ctx.bumpFileSystemEpoch() }
        }
}
