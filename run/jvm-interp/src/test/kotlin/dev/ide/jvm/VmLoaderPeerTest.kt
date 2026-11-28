package dev.ide.jvm

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A program's own class loader, called by platform code. Reported with a program that emitted dex at runtime and
 * built an `InMemoryDexClassLoader` over its own loader: ART failed with `returned class
 * dev.ide.jvm.reflect.…Helper_R11 instead of …Helper`, naming a class nothing in the program had written.
 */
class VmLoaderPeerTest {

    private val vm = Vm()

    private fun loader() = vm.invokeStatic(
        "dev/ide/jvm/fixtures/LoaderPeers", "makeLoader", "()Ljava/lang/ClassLoader;",
    ) as ClassLoader

    @Test fun anInterpretedClassIsNotHandedToPlatformCodeAsItsStandIn() {
        val e = assertFailsWith<ClassNotFoundException> { loader().loadClass("dev.ide.jvm.fixtures.LoaderPeers\$Helper") }
        val message = e.message.orEmpty()
        assertTrue("dev.ide.jvm.fixtures.LoaderPeers\$Helper" in message, "names the program's class: $message")
        assertTrue("dev.ide.jvm.reflect" !in message, "does not name the stand-in: $message")
        assertTrue("bundle" in message, "says what to do: $message")
    }
}
