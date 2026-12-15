package dev.ide.core.backend

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * A Preview Match round renders with the lesson preview's libraries, and those have to be the very versions this
 * app is built with: the preview then calls the app's own Compose, the fast path, instead of interpreting a
 * downloaded one whose internals have drifted. Both players' devices also score against the same renderer only
 * while that holds. This fails when the app's Compose is bumped without the pins ([LearnBackend.COMPOSE_COORDS]).
 */
class MatchComposeVersionTest {
    private fun catalog(): Map<String, String> {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "gradle/libs.versions.toml").isFile) dir = dir.parentFile
        val file = File(assertNotNull(dir, "the version catalog was not found above ${File("").absolutePath}"), "gradle/libs.versions.toml")
        return Regex("""^(\w+)\s*=\s*"([^"]+)"""", RegexOption.MULTILINE).findAll(file.readText())
            .associate { it.groupValues[1] to it.groupValues[2] }
    }

    @Test
    fun theRoundsComposeLibrariesAreTheOnesTheAppIsBuiltWith() {
        val versions = catalog()
        val compose = assertNotNull(versions["androidxCompose"])
        val material3 = assertNotNull(versions["androidxComposeMaterial3"])
        for (coord in LearnBackend.COMPOSE_COORDS) {
            val (group, artifact, version) = coord.split(':')
            val bundled = if (artifact == "material3") material3 else compose
            assertEquals(bundled, version, "$group:$artifact is pinned to $version but the app bundles $bundled")
        }
    }
}
