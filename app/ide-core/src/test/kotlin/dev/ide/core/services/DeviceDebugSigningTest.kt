package dev.ide.core.services

import dev.ide.android.support.AndroidAppModuleType
import dev.ide.android.support.AndroidFacet
import dev.ide.android.support.AndroidFacetCodec
import dev.ide.android.support.AndroidSupport
import dev.ide.android.support.tools.DebugKeystore
import dev.ide.android.support.tools.KeystoreCreateSpec
import dev.ide.android.support.tools.KeystoreCrypto
import dev.ide.core.AndroidDeviceTools
import dev.ide.model.BuildSystemId
import dev.ide.model.FacetCodecRegistry
import dev.ide.model.Module
import dev.ide.model.ModuleTypeRegistry
import dev.ide.model.impl.ProjectModel
import dev.ide.model.impl.open
import dev.ide.testkit.testEnv
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeviceDebugSigningTest {
    @Test
    fun anAppNotInstalledGetsTheUsersOwnKeyMadeOnce() {
        testEnv("debug-signing-new") { env ->
            val shared = sharedKeystore(env.dir)
            val user = env.dir.resolve("private/signing/debug.keystore")
            val tools = tools(env.dir, shared, user) { null }
            val module = appModule(env.dir, env.platform, "com.example.fresh")

            val first = assertNotNull(DeviceDebugSigning.choose(tools, module, "debug"))
            assertEquals(user, first.keystore)
            assertTrue(Files.isRegularFile(user))
            val fp = DeviceDebugSigning.fingerprint(user)
            assertNotNull(fp)
            assertNotEquals(DeviceDebugSigning.fingerprint(shared), fp)

            // A second build reuses the key rather than making another.
            DeviceDebugSigning.choose(tools, module, "debug")
            assertEquals(fp, DeviceDebugSigning.fingerprint(user))
        }
    }

    @Test
    fun anAppInstalledWithTheSharedKeyKeepsIt() {
        testEnv("debug-signing-legacy") { env ->
            val shared = sharedKeystore(env.dir)
            val sharedFp = assertNotNull(DeviceDebugSigning.fingerprint(shared))
            val user = env.dir.resolve("private/signing/debug.keystore")
            val tools = tools(env.dir, shared, user) { pkg -> if (pkg == "com.example.old") sharedFp else null }
            val module = appModule(env.dir, env.platform, "com.example.old")

            assertNull(DeviceDebugSigning.choose(tools, module, "debug"), "the shared key must keep signing it")
            assertTrue(!Files.exists(user), "no user key is made while nothing needs it")
        }
    }

    @Test
    fun anAppInstalledWithAnotherKeyGetsTheUsersKey() {
        testEnv("debug-signing-other") { env ->
            val shared = sharedKeystore(env.dir)
            val user = env.dir.resolve("private/signing/debug.keystore")
            val tools = tools(env.dir, shared, user) { "00".repeat(32) }
            val module = appModule(env.dir, env.platform, "com.example.mine")
            assertEquals(user, DeviceDebugSigning.choose(tools, module, "debug")?.keystore)
        }
    }

    @Test
    fun withoutAUserKeystoreTheSharedKeySigns() {
        testEnv("debug-signing-off") { env ->
            val shared = sharedKeystore(env.dir)
            val tools = tools(env.dir, shared, null) { null }
            assertNull(DeviceDebugSigning.choose(tools, appModule(env.dir, env.platform, "com.example.x"), "debug"))
        }
    }

    private fun sharedKeystore(dir: Path): Path {
        val ks = dir.resolve("shared/debug.keystore")
        val made = KeystoreCrypto.create(ks, KeystoreCreateSpec(DebugKeystore.STORE_PASS, DebugKeystore.KEY_ALIAS, "Android Debug"))
        assertTrue(made.success, made.message)
        return ks
    }

    private fun tools(dir: Path, shared: Path, user: Path?, signer: (String) -> String?) = AndroidDeviceTools(
        androidJar = dir.resolve("android.jar"),
        nativeLibDir = dir,
        debugKeystore = shared,
        userDebugKeystore = user,
        installedSignerSha256 = signer,
    )

    private fun appModule(dir: Path, platform: dev.ide.platform.impl.PlatformCore, appId: String): Module {
        val store = ProjectModel.open(dir.resolve("proj"), platform, FacetCodecRegistry().register(AndroidFacetCodec))
        ModuleTypeRegistry(platform.extensions).register(AndroidAppModuleType, AndroidSupport.PLUGIN)
        val appType = ModuleTypeRegistry(platform.extensions).resolve("android-app")
        store.workspace.beginModification().apply { addProject("demo", BuildSystemId.NATIVE, store.vfs.root()); commit() }
        store.workspace.projects.single().beginModification().apply {
            addModule("app", appType).apply {
                putFacet(AndroidFacet(namespace = appId, compileSdk = 34, minSdk = 24, targetSdk = 34, isApplication = true))
            }
            commit()
        }
        return store.workspace.projects.single().modules.single()
    }
}
