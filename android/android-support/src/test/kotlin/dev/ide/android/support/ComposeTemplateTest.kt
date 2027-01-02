package dev.ide.android.support

import dev.ide.android.support.templates.JetpackComposeAppTemplate
import dev.ide.model.FacetCodecRegistry
import dev.ide.model.LanguageLevel
import dev.ide.model.ModuleType
import dev.ide.model.ModuleTypeRegistry
import dev.ide.model.Workspace
import dev.ide.model.impl.ProjectModel
import dev.ide.model.impl.ProjectModelStore
import dev.ide.model.template.ProjectScaffold
import dev.ide.model.template.TemplateArgs
import dev.ide.testkit.testEnv
import dev.ide.vfs.VirtualFile
import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import dev.ide.model.impl.rootPath
import dev.ide.model.impl.open

class ComposeTemplateTest {

    @Test
    fun generatesProguardRulesFileAtTheModuleRoot() {
        withScaffold { scaffold, root ->
            JetpackComposeAppTemplate.generate(scaffold, args())
            // The default `release` build type references `proguard-rules.pro`; like the other Android
            // templates, the Compose template writes it so the entry resolves and the file is visible in the
            // tree (the curated Project view lists every module-root file).
            val rules = root.resolve("app/proguard-rules.pro")
            assertTrue(Files.isRegularFile(rules), "proguard-rules.pro is generated at the module root")
            assertEquals(
                "proguard-rules.pro",
                AndroidFacet.DEFAULT_BUILD_TYPES.first { it.name == "release" }.proguardFiles
                    .first { !DefaultProguardFiles.isDefault(it) },
                "the file matches the release build type's module-relative proguardFiles entry",
            )
        }
    }

    /** targetSdk 35+ is edge to edge: the starter screen must keep its content out from under the system bars. */
    @Test
    fun theStarterScreenPadsForTheSystemBars() {
        withScaffold { scaffold, root ->
            JetpackComposeAppTemplate.generate(scaffold, args())
            val main = Files.readString(root.resolve("app/src/main/kotlin/com/example/app/MainActivity.kt"))
            assertTrue("Modifier.safeDrawingPadding()" in main, main)
            assertTrue("enableEdgeToEdge()" in main && "import androidx.activity.enableEdgeToEdge" in main, "readable bar icons")
            assertTrue("import androidx.compose.foundation.layout.safeDrawingPadding" in main)
            assertTrue("import androidx.compose.ui.Modifier" in main)
        }
    }

    /**
     * New Compose apps start at minSdk 26. Below it D8 desugars every library and keys the dex cache on the whole
     * library set, so a fresh project re-dexed all ~70 Compose libraries (83 s of a 97 s first build on a 2 GB
     * device) instead of reusing another project's.
     */
    @Test
    fun newComposeAppsDefaultToTheDesugarFreeMinSdk() {
        val picker = JetpackComposeAppTemplate.parameters().first { it.key == "minSdk" } as dev.ide.model.template.TemplateParameter.Choice
        assertEquals("26", picker.options[picker.defaultIndex].value)
        assertTrue(picker.options.all { it.value.toInt() >= AndroidFeatureDependencies.COMPOSE_MIN_SDK }, "still offers 23-25")
        assertTrue(picker.options.any { it.value == "23" }, "23 stays selectable")
    }

    /**
     * A target the user picked past the platform the IDE ships with (one they installed, or chose to download)
     * is also what the module compiles against: targeting a level it was not built against is the one
     * combination that is always wrong.
     */
    @Test
    fun aTargetNewerThanTheBundledPlatformIsAlsoTheCompileSdk() {
        val newer = AndroidApiLevels.LATEST + 1
        withScaffold { scaffold, _ ->
            JetpackComposeAppTemplate.generate(scaffold, args(mapOf("targetSdk" to newer.toString())))
            val facet = scaffold.workspace.projects.first().modules.first { it.name == "app" }.facets.get(AndroidFacet.KEY)!!
            assertEquals(newer, facet.targetSdk)
            assertEquals(newer, facet.compileSdk)
        }
        withScaffold { scaffold, _ ->
            JetpackComposeAppTemplate.generate(scaffold, args(mapOf("targetSdk" to "34")))
            val facet = scaffold.workspace.projects.first().modules.first { it.name == "app" }.facets.get(AndroidFacet.KEY)!!
            assertEquals(34, facet.targetSdk)
            assertEquals(AndroidApiLevels.LATEST, facet.compileSdk, "an older target still compiles against the newest platform")
        }
    }

    // --- support ---

    private fun args(extra: Map<String, String> = emptyMap()) = TemplateArgs(
        mapOf(TemplateArgs.NAME to "ComposeApp", TemplateArgs.PACKAGE to "com.example.app") + extra,
    )

    private fun withScaffold(body: (ProjectScaffold, root: java.nio.file.Path) -> Unit) = testEnv("compose-template") { env ->
        val dir = env.dir
        val platform = env.platform
        val store: ProjectModelStore = ProjectModel.open(dir, platform, FacetCodecRegistry().register(AndroidFacetCodec))
        ModuleTypeRegistry(platform.extensions).register(AndroidAppModuleType, AndroidSupport.PLUGIN)
        val scaffold = object : ProjectScaffold {
            override val workspace: Workspace get() = store.workspace
            override val rootDir: VirtualFile get() = store.vfs.root()
            override val languageLevel: LanguageLevel = LanguageLevel.JAVA_17
            override fun moduleType(id: String): ModuleType = ModuleTypeRegistry(platform.extensions).resolve(id)
            override fun writeText(relPath: String, content: String) {
                val file = store.rootPath.resolve(relPath)
                Files.createDirectories(file.parent)
                file.writeText(content.trimIndent() + "\n")
            }
            override fun writeBytes(relPath: String, bytes: ByteArray) {
                val file = store.rootPath.resolve(relPath)
                Files.createDirectories(file.parent)
                Files.write(file, bytes)
            }
        }
        body(scaffold, store.rootPath)
    }
}
