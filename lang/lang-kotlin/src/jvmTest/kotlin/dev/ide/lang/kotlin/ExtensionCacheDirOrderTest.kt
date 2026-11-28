package dev.ide.lang.kotlin

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The host configures a new analyzer one property at a time, and sets the Java navigation locators BEFORE
 * [KotlinSourceAnalyzer.extensionCacheDir]. The locator setters used to reach into the editor features, which
 * created the symbol service on the spot, and the service reads the cache dir once at creation: from then on the
 * jar scan ran with no cache dir, so no `.kxt` was ever written and every launch decoded every Kotlin jar again
 * (the Learn Compose preview's first lowering paid it each time). Setting a locator must not create the service.
 */
class ExtensionCacheDirOrderTest {

    @Test
    fun theJarScanPersistsWhenALocatorIsSetBeforeTheCacheDir() {
        val cacheDir = Files.createTempDirectory("ext-cache-order")
        val srcDir = tempProject(mapOf("app/Use.kt" to "package app\n"))
        val analyzer = KotlinSourceAnalyzer(fakeContext(srcDir)).apply {
            // The host's order (IdeServices.buildAnalyzer): locators first, cache dir after.
            javaSourceLocator = { _, _ -> null }
            javaMemberLocator = { _, _, _ -> null }
            extensionCacheDir = cacheDir
            liveOverlayProvider = { emptyMap() }
        }
        // No index is wired, so this top-level lookup runs the classpath scan (the Learn Compose scratch's path).
        analyzer.composeRuntimeAttached()

        val written = Files.list(cacheDir).use { files -> files.filter { it.toString().endsWith(".kxt") }.count() }
        assertTrue(written > 0, "the stdlib scan should be persisted under the cache dir set after the locators")
    }
}
