package dev.ide.core

import dev.ide.android.support.AndroidFacet
import dev.ide.android.support.AndroidFacetCodec
import dev.ide.core.gradle.GradleProjectExport
import dev.ide.model.BuildSystemId
import dev.ide.model.ContentRole
import dev.ide.model.DependencyScope
import dev.ide.model.Facet
import dev.ide.model.FacetCodec
import dev.ide.model.FacetCodecRegistry
import dev.ide.model.FacetKey
import dev.ide.model.FacetTemplate
import dev.ide.model.LanguageLevel
import dev.ide.model.ModuleType
import dev.ide.model.ModuleTypeRegistry
import dev.ide.model.SourceSetTemplate
import dev.ide.model.impl.ProjectModel
import dev.ide.model.impl.open
import dev.ide.platform.PluginId
import dev.ide.platform.impl.PlatformCore
import dev.ide.testkit.testEnv
import dev.ide.testkit.writeSource
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Gradle export of a module the NDK plugin builds: an Android Studio "Native C++" project, with a CMake
 * script made from the module's `[ndk]` table and the Android plugin pointed at it.
 */
class NativeGradleExportTest {

    private class TestType(override val id: String) : ModuleType {
        override val displayName = id
        override fun defaultSourceSets(): List<SourceSetTemplate> = emptyList()
        override fun defaultFacets(): List<FacetTemplate> = emptyList()
        override fun supportedBuildSystems(): Set<BuildSystemId> = setOf(BuildSystemId.NATIVE)
    }

    /** The NDK plugin's table as the plugin writes it, without the plugin: the exporter reads it raw. */
    private data class Ndk(val values: Map<String, Any?>) : Facet {
        override val key get() = KEY

        companion object {
            val KEY = FacetKey<Ndk>("ndk")
        }
    }

    private object NdkCodec : FacetCodec<Ndk> {
        override val key = Ndk.KEY
        override val tomlTable = "ndk"
        override fun encode(facet: Ndk): Map<String, Any?> = facet.values
        override fun decode(values: Map<String, Any?>): Ndk = Ndk(values)
    }

    private fun writeProject(
        dir: Path,
        platform: PlatformCore,
        moduleType: String,
        ndk: Map<String, Any?>,
        android: AndroidFacet?,
    ) {
        val types = ModuleTypeRegistry(platform.extensions)
        types.register(TestType(moduleType), PluginId("test"))
        val store = ProjectModel.open(dir, platform, FacetCodecRegistry().register(AndroidFacetCodec).register(NdkCodec))
        store.workspace.beginModification().apply {
            addProject("Native", BuildSystemId.NATIVE, store.vfs.root()); commit()
        }
        store.workspace.projects.single().beginModification().apply {
            addModule("app", types.resolve(moduleType)).apply {
                languageLevel = LanguageLevel.JAVA_17
                val roots = buildMap {
                    if (android != null) {
                        put("src/main/java", setOf(ContentRole.SOURCE))
                        put("src/main/res", setOf(ContentRole.ANDROID_RES))
                    }
                    put("src/main/cpp", setOf(ContentRole.SOURCE))
                }
                addSourceSet(SourceSetTemplate("main", DependencyScope.IMPLEMENTATION, roots))
                android?.let { putFacet(it) }
                putFacet(Ndk(ndk))
            }
            commit()
        }
        store.save()
    }

    private val jniApp = AndroidFacet(namespace = "com.example.hello", compileSdk = 35, minSdk = 26, targetSdk = 35)

    private fun ndk(vararg extra: Pair<String, Any?>): Map<String, Any?> = mapOf(
        "sourceDirs" to listOf("src/main/cpp"),
        "libraryName" to "hello",
        "abis" to listOf("arm64-v8a"),
        "minSdk" to 26L,
        "cppStandard" to "c++17",
        "cStandard" to "c17",
        "stl" to "c++_static",
        "optimization" to "-O2",
        "compilerFlags" to emptyList<String>(),
        "linkLibraries" to listOf("log"),
        "nativeActivity" to false,
    ) + extra

    @Test
    fun aJniAppExportsAsANativeCppProject() {
        testEnv("gradle-export-ndk-jni") { env ->
            writeProject(env.dir, env.platform, "android-app", ndk(), jniApp)
            env.dir.writeSource("app/src/main/AndroidManifest.xml", "<manifest/>")
            env.dir.writeSource("app/src/main/java/com/example/hello/MainActivity.kt", "package com.example.hello\n\nclass MainActivity")
            env.dir.writeSource("app/src/main/cpp/hello.cpp", "#include <jni.h>\n")
            val rendered = GradleProjectExport.render(env.dir)
            val app = assertNotNull(rendered.files["app/build.gradle.kts"])

            assertContains(app, "externalNativeBuild {")
            assertContains(app, """path = file("src/main/cpp/CMakeLists.txt")""")
            assertContains(app, """version = "${GradleProjectExport.CMAKE_VERSION}"""")
            assertContains(app, """abiFilters += listOf("arm64-v8a")""")
            assertFalse("ANDROID_STL" in app, "c++_static is AGP's default:\n$app")
            assertFalse("src/main/cpp\")" in app.substringAfter("sourceSets", ""), "C++ is not a Java source root:\n$app")

            val cmake = assertNotNull(rendered.files["app/src/main/cpp/CMakeLists.txt"])
            assertContains(cmake, "cmake_minimum_required(VERSION ${GradleProjectExport.CMAKE_VERSION})")
            assertContains(cmake, "\"\${CMAKE_CURRENT_SOURCE_DIR}/*.cpp\"")
            assertContains(cmake, "add_library(hello SHARED \${SOURCES})")
            assertContains(cmake, "\$<\$<COMPILE_LANGUAGE:CXX>:-std=c++17>")
            assertContains(cmake, "\$<\$<COMPILE_LANGUAGE:C>:-std=c17>")
            assertContains(cmake, "target_link_libraries(hello log)")
            assertFalse("native_app_glue" in cmake)
            assertTrue(rendered.notes.any { "x86_64" in it }, rendered.notes.joinToString("\n"))
        }
    }

    @Test
    fun aNativeActivityLinksTheGlueAndKeepsItsEntryPoint() {
        testEnv("gradle-export-ndk-activity") { env ->
            writeProject(
                env.dir, env.platform, "android-app",
                ndk("nativeActivity" to true, "stl" to "c++_shared", "abis" to listOf("arm64-v8a", "x86_64"), "compilerFlags" to listOf("-DGAME=1")),
                jniApp,
            )
            env.dir.writeSource("app/src/main/AndroidManifest.xml", "<manifest/>")
            env.dir.writeSource("app/src/main/cpp/hello.cpp", "#include <android_native_app_glue.h>\n")
            val rendered = GradleProjectExport.render(env.dir)
            val app = assertNotNull(rendered.files["app/build.gradle.kts"])
            val cmake = assertNotNull(rendered.files["app/src/main/cpp/CMakeLists.txt"])

            assertContains(app, """arguments += listOf("-DANDROID_STL=c++_shared")""")
            assertContains(app, """abiFilters += listOf("arm64-v8a", "x86_64")""")
            assertContains(cmake, "add_library(native_app_glue STATIC \${ANDROID_NDK}/sources/android/native_app_glue/android_native_app_glue.c)")
            assertContains(cmake, "target_include_directories(hello PRIVATE \${ANDROID_NDK}/sources/android/native_app_glue)")
            assertContains(cmake, "-u ANativeActivity_onCreate")
            assertContains(cmake, "target_link_libraries(hello native_app_glue android log)")
            assertContains(cmake, "\"-DGAME=1\"")
            assertFalse(rendered.notes.any { "x86_64" in it }, "it already builds for the emulator")
        }
    }

    @Test
    fun aProjectsOwnCmakeScriptIsUsedAsItIs() {
        testEnv("gradle-export-ndk-own") { env ->
            writeProject(env.dir, env.platform, "android-app", ndk(), jniApp)
            env.dir.writeSource("app/src/main/AndroidManifest.xml", "<manifest/>")
            env.dir.writeSource("app/src/main/cpp/CMakeLists.txt", "# mine\n")
            env.dir.writeSource("app/src/main/cpp/hello.cpp", "\n")
            val rendered = GradleProjectExport.render(env.dir)

            assertNull(rendered.files["app/src/main/cpp/CMakeLists.txt"], "never overwritten")
            assertContains(assertNotNull(rendered.files["app/build.gradle.kts"]), """path = file("src/main/cpp/CMakeLists.txt")""")
            assertTrue(rendered.notes.any { "already had" in it })
        }
    }

    @Test
    fun foldersFlagsAndPrebuiltLibrariesReachTheScript() {
        testEnv("gradle-export-ndk-links") { env ->
            writeProject(
                env.dir, env.platform, "android-app",
                ndk(
                    "includeDirs" to listOf("libs/include", "src/main/cpp/inc"),
                    "linkerFlags" to listOf("-Wl,-z,defs", "-Wl,--version-script=exports.map"),
                    "prebuiltLibraries" to listOf("libs/{abi}/libpng.so", "libs/{abi}/libarc.a"),
                ),
                jniApp,
            )
            env.dir.writeSource("app/src/main/AndroidManifest.xml", "<manifest/>")
            env.dir.writeSource("app/src/main/cpp/hello.cpp", "\n")
            env.dir.writeSource("app/exports.map", "{ local: *; };")
            val cmake = assertNotNull(GradleProjectExport.render(env.dir).files["app/src/main/cpp/CMakeLists.txt"])

            assertContains(cmake, "\"\${CMAKE_CURRENT_SOURCE_DIR}/../../../libs/include\"")
            assertContains(cmake, "\"\${CMAKE_CURRENT_SOURCE_DIR}/inc\"")
            assertContains(cmake, "\"-Wl,-z,defs\"")
            assertContains(cmake, "\"-Wl,--version-script=\${CMAKE_CURRENT_SOURCE_DIR}/../../../exports.map\"")
            assertContains(cmake, "add_library(png_prebuilt SHARED IMPORTED)")
            assertContains(cmake, "\"\${CMAKE_CURRENT_SOURCE_DIR}/../../../libs/\${ANDROID_ABI}/libpng.so\"")
            assertContains(cmake, "add_library(arc_prebuilt STATIC IMPORTED)")
            assertContains(cmake, "target_link_libraries(hello png_prebuilt arc_prebuilt log)")
        }
    }

    @Test
    fun theScriptAModuleNamesIsTheOneGradleRuns() {
        testEnv("gradle-export-ndk-cmake") { env ->
            writeProject(
                env.dir, env.platform, "android-app",
                ndk("cmake" to "native", "cmakeArguments" to "-DWITH_AUDIO=OFF", "compilerFlags" to listOf("-DGAME=1")), jniApp,
            )
            env.dir.writeSource("app/src/main/AndroidManifest.xml", "<manifest/>")
            env.dir.writeSource("app/src/main/cpp/hello.cpp", "\n")
            env.dir.writeSource("app/native/CMakeLists.txt", "# mine\n")
            val rendered = GradleProjectExport.render(env.dir)
            val app = assertNotNull(rendered.files["app/build.gradle.kts"])

            assertContains(app, """path = file("native/CMakeLists.txt")""")
            assertContains(app, """arguments += listOf("-DWITH_AUDIO=OFF")""")
            assertContains(app, """cppFlags += listOf("-DGAME=1")""")
            assertNull(rendered.files["app/native/CMakeLists.txt"])
            assertNull(rendered.files["app/src/main/cpp/CMakeLists.txt"])
        }
    }

    @Test
    fun theZipLeavesOutLibrariesAnOlderPluginBuiltIntoTheSources() {
        testEnv("gradle-export-ndk-zip") { env ->
            writeProject(env.dir, env.platform, "android-app", ndk(), jniApp)
            env.dir.writeSource("app/src/main/AndroidManifest.xml", "<manifest/>")
            env.dir.writeSource("app/src/main/cpp/hello.cpp", "\n")
            env.dir.writeSource("app/src/main/jniLibs/arm64-v8a/libhello.so", "stale")
            env.dir.writeSource("app/src/main/jniLibs/arm64-v8a/libprebuilt.so", "the user's own")
            val out = env.dir.resolve("out.zip")
            val outcome = GradleProjectExport.exportZip(env.dir, out, "native")

            val entries = ZipFile(out.toFile()).use { zip -> zip.entries().toList().map { it.name } }
            assertFalse("native/app/src/main/jniLibs/arm64-v8a/libhello.so" in entries, entries.joinToString("\n"))
            assertTrue("native/app/src/main/jniLibs/arm64-v8a/libprebuilt.so" in entries, entries.joinToString("\n"))
            assertTrue("native/app/src/main/cpp/CMakeLists.txt" in entries)
            assertTrue("native/app/src/main/cpp/hello.cpp" in entries)
            assertTrue(outcome.notes.any { "libhello.so" in it })
            val readme = ZipFile(out.toFile()).use { zip -> zip.getInputStream(zip.getEntry("native/GRADLE-EXPORT.md")).readBytes().decodeToString() }
            assertContains(readme, "libhello.so")
        }
    }

    @Test
    fun aConsoleProgramExportsAsACmakeProjectOutsideGradle() {
        testEnv("gradle-export-ndk-console") { env ->
            writeProject(env.dir, env.platform, "java-lib", ndk("libraryName" to "app", "linkLibraries" to emptyList<String>()), android = null)
            env.dir.writeSource("app/src/main/cpp/main.cpp", "#include <iostream>\n\nint main() {\n    return 0;\n}\n")
            val rendered = GradleProjectExport.render(env.dir)

            assertNull(rendered.files["app/build.gradle.kts"], "an empty Java library helps nobody")
            assertFalse("include(\":app\")" in assertNotNull(rendered.files["settings.gradle.kts"]))
            assertNull(rendered.files["jitpack.yml"], "nothing to publish")
            val cmake = assertNotNull(rendered.files["app/src/main/cpp/CMakeLists.txt"])
            assertContains(cmake, "add_executable(app \${SOURCES})")
            assertFalse("target_link_libraries" in cmake)
            val readme = assertNotNull(rendered.files["GRADLE-EXPORT.md"])
            assertContains(readme, "-DCMAKE_TOOLCHAIN_FILE=\$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake")
            assertContains(readme, "-DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26")
        }
    }

    @Test
    fun aProjectWithoutCppIsUntouched() {
        testEnv("gradle-export-no-ndk") { env ->
            val types = ModuleTypeRegistry(env.platform.extensions)
            types.register(TestType("android-app"), PluginId("test"))
            val store = ProjectModel.open(env.dir, env.platform, FacetCodecRegistry().register(AndroidFacetCodec))
            store.workspace.beginModification().apply { addProject("Plain", BuildSystemId.NATIVE, store.vfs.root()); commit() }
            store.workspace.projects.single().beginModification().apply {
                addModule("app", types.resolve("android-app")).apply {
                    addSourceSet(SourceSetTemplate("main", DependencyScope.IMPLEMENTATION, mapOf("src/main/java" to setOf(ContentRole.SOURCE))))
                    putFacet(jniApp)
                }
                commit()
            }
            store.save()
            env.dir.writeSource("app/src/main/AndroidManifest.xml", "<manifest/>")
            val rendered = GradleProjectExport.render(env.dir)

            assertFalse("externalNativeBuild" in assertNotNull(rendered.files["app/build.gradle.kts"]))
            assertFalse(rendered.files.keys.any { it.endsWith("CMakeLists.txt") })
            assertFalse("C and C++" in assertNotNull(rendered.files["GRADLE-EXPORT.md"]))
            assertTrue(Files.isDirectory(env.dir))
        }
    }
}
