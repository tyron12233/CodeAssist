plugins {
    alias(libs.plugins.kotlin.jvm)
}

// ide-core — the host-agnostic backend that wires the whole framework together (platform-core +
// project-model-impl + lang-jdt + index-impl + analysis-impl + build-engine) and adapts it to the UI's
// `IdeBackend` port. Extracted from :ide-desktop so BOTH launchers share it: :ide-desktop adds only its
// Compose-window `main()`, and :ide-android adds its Activity + on-device bootstrap (android.jar SDK).
// Pure JVM/Kotlin so the Android app can dex it directly (see android-jdt-port notes).
dependencies {
    api(project(":ide-ui")) // IdeBackend + the Ui* DTOs IdeServices/IdeServicesBackend speak

    implementation(project(":platform-core"))
    // The JSON reader the notification store and the challenge backend parse with. Its own module (rather
    // than platform-core) because the store transport shares it and now has to compile for iOS too.
    implementation(project(":platform-json"))
    implementation(project(":project-model-api"))
    implementation(project(":project-model-impl"))
    // The built-in Kotlin templates and the shared scaffolding helpers, in the framework because the iOS
    // host creates projects from exactly the same ones.
    implementation(project(":project-templates"))
    implementation(project(":language-api"))
    implementation(project(":lang-jdt"))
    implementation(project(":lang-java")) // IntelliJ-PSI Java backend (native resolution/inference); JDT is still the .java default
    implementation(project(":lang-xml")) // XML language backend (Android layouts/values/manifest)
    implementation(project(":lsp-client")) // plugins' Language Server Protocol servers, as the IDE's own language features
    implementation(project(":lang-kotlin")) // editor-only Kotlin language backend (PSI parse + own completion)
    implementation(project(":lang-ksp")) // KSP2 source generation: KspSourceGenerator + bundled thin runner/processors (Room)
    // The plugin-facing interpreter (docs/plugin-interpreter.md): `api` on interp-api because the published
    // CODE_INTERPRETER key is registered from here and a launcher may resolve it; interp-impl supplies the
    // sessions and the concrete LoweredProgram this module's lowering produces.
    api(project(":interp-api"))
    implementation(project(":interp-impl"))
    implementation(project(":decompiler")) // navigate-into-library: attached source, else Vineflower/@Metadata decompile
    implementation(project(":index-api"))
    implementation(project(":index-impl"))
    implementation(project(":analysis-api"))
    implementation(project(":analysis-impl"))
    implementation(project(":block-api"))
    implementation(project(":block-impl")) // projectional (block) editor — DOM→BlockTree + surgical edits
    implementation(project(":plugin-api")) // UI action SPI (IdeAction/ActionGroup + places)
    implementation(project(":plugin-impl")) // ActionManager: resolves the action EPs for the UI surfaces
    implementation(project(":build-api"))
    implementation(project(":jdwp-client")) // the debugger's side of a debug run (see core/debug)
    implementation(project(":build-engine"))
    implementation(project(":jvm-build")) // JavaBuildSystem: composes lang-jdt/lang-kotlin compile tasks over build-engine
    implementation(project(":android-support")) // android-app/-lib module types + AndroidFacet codec
    api(project(":layout-preview-api")) // owned XML-layout preview contracts; `api` because IdeServicesBackend implements LayoutPreviewBackend (public supertype, must be on consumers' classpath)
    implementation(project(":layout-preview-impl")) // the preview engine (inflater + resolver + chrome)
    api(project(":android-layout-api")) // the plugin-facing layout services this module implements (HostLayoutServices); api so launchers can name OwnedLayoutRasterizer's world
    implementation(project(":deps-api"))
    implementation(project(":deps-impl")) // Maven dependency resolver (download/transitive/conflict)
    implementation(project(":agent-impl")) // the AI coding agent engine (providers, loop, tools)
    implementation(project(":agent-mcp")) // the agent's MCP server (stdio standalone + in-app HTTP, see AgentBackend)
    implementation(project(":agent-ui")) // the agent's Compose UI plugin (AgentUiPlugin) — paired with AgentPlugin in BuiltInPlugins
    implementation(project(":vcs-impl")) // the Git engine (JGit working copy + the GitHub client + the account store)
    implementation(project(":vcs-ui")) // the version-control Compose UI plugin (VcsUiPlugin) — paired with VcsPlugin in BuiltInPlugins
    implementation(project(":layout-editor")) // the Android layout editor: a built-in written against the plugin SPI only (both facets)
    // Opt-in usage analytics. `api` because AnalyticsService appears in IdeServicesBackend's (public)
    // constructor signature, so a host wiring it (ide-android) needs the type on its compile classpath.
    api(project(":analytics-api"))
    // The remote Projects Store. `api` on store-api for the same reason as analytics-api: the catalog
    // source type appears in the service key the launcher registers against, so a host wiring it needs
    // the type on its compile classpath. The Supabase impl stays `implementation` — nothing outside
    // ide-core constructs it except the launcher, which depends on store-impl itself.
    api(project(":store-api"))
    implementation(project(":store-impl"))
    // The transport-to-UI translation and the install path, shared with the iOS host (:ide-ios), which
    // orchestrates the same pieces its own way.
    implementation(project(":store-bridge"))
    // The project model mapped onto the UI's module/dependency contracts, shared with the iOS host the same
    // way: reading a module, writing an edit and creating one are model operations, not build ones.
    implementation(project(":model-bridge"))
    implementation(project(":vfs-api"))

    implementation(libs.kotlinx.coroutines.core)
    // Editor customizations (symbol bar / macros) persist + import/export as JSON via the tree API (no
    // @Serializable / compiler plugin needed).
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlinx.coroutines.test)
    // The Supabase store client, for the engine→UI feed mapping test.
    testImplementation(project(":store-impl"))
    // Opt-in regression suites (`regressionTest`): shared benchmark/baseline harness.
    testImplementation(project(":bench-support"))
    // Bouncy Castle: the keystore-registry test creates a real keystore (KeystoreCrypto.create needs BC at runtime).
    testImplementation(libs.bouncycastle.pkix)
}

// Several tests boot a real IdeServices and build the full library index (android.jar, the JDK, the Android
// SDK sources) in the single shared worker JVM. The index store's NIO buffers are only released when the
// referencing ByteBuffers are collected, so with Gradle's default 512m worker both ceilings run within a few
// MB of full (the heap peaks around 498m, and MaxDirectMemorySize defaults to the max heap). An index build
// then intermittently fails with "Cannot reserve N bytes of direct buffer memory", skips the artifact, and a
// test that needs it waits out its index timeout and fails on the missing symbols. Give the worker real room.
// Scoped to the unit `test` task so regressionTest keeps its own settings.
tasks.named<Test>("test") {
    maxHeapSize = "1536m"
    // Opt-in: LearnSolutionsTest compiles and runs every exercise's solution (slow, and coroutine lessons
    // download a dependency). The catalog publish flow turns it on: -Plearn.validateSolutions=true.
    providers.gradleProperty("learn.validateSolutions").orNull?.let { systemProperty("learn.validateSolutions", it) }
    // Opt-in: RefactorBenchmarkTest times Find Usages / Rename on a generated project (-Prefactor.bench=true).
    providers.gradleProperty("refactor.bench").orNull?.let { systemProperty("refactor.bench", it) }
    // Opt-in live test against a backend with the Learn migrations (LearnCatalogLiveTest).
    listOf("LEARN_LIVE_URL", "LEARN_LIVE_KEY").forEach { name -> System.getenv(name)?.let { environment(name, it) } }
}

// Writes the bundled lesson catalog as the JSON the server serves (see supabase/scripts/publish-learn-catalog.mjs).
//   ./gradlew :ide-core:exportLearnCatalog [-Plearn.out=path]
tasks.register<JavaExec>("exportLearnCatalog") {
    group = "learn"
    description = "Export the bundled Learn catalog to JSON for publishing."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("dev.ide.core.backend.LearnCatalogExport")
    val out = providers.gradleProperty("learn.out").orElse(layout.buildDirectory.file("learn/catalog.json").map { it.asFile.path })
    args(out.get())
}

// The compile-time java.awt/javax.swing API jar, generated by :awt-toolkit from the owned toolkit itself.
// It ships as an ordinary resource so ONE artifact serves both platforms: the desktop reads it off the
// classpath, and on Android it rides in the APK's java resources, reachable the same way (the bundled sample
// projects already travel like this). SwingApiStubs extracts it on first use and the platform SDK appends it,
// so `import javax.swing.*` resolves even when the module compiles against android.jar.
val swingApiStubs: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}
dependencies { swingApiStubs(project(mapOf("path" to ":awt-toolkit", "configuration" to "swingApiStubs"))) }

tasks.named<ProcessResources>("processResources") {
    from(swingApiStubs) { into("swing") }
}

