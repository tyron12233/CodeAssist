package dev.ide.android.support

import dev.ide.android.support.tasks.ManifestSourceMap
import dev.ide.android.support.tools.ToolResult
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/** aapt2's errors in the linked (merged) manifest name the user's manifest, at the line they are about. */
class ManifestSourceMapTest {

    @Test
    fun aMissingResourceInTheManifestNamesTheSourceLine() {
        val dir = Files.createTempDirectory("manifest-map")
        val source = dir.resolve("src/main/AndroidManifest.xml").also { Files.createDirectories(it.parent) }
        Files.writeString(source, """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                <application
                    android:icon="@android:drawable/sym_def_app_icon"
                    android:label="@string/nope"/>
            </manifest>
        """.trimIndent())
        val merged = dir.resolve("build/merged-manifest/AndroidManifest.xml").also { Files.createDirectories(it.parent) }
        Files.writeString(merged, """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.app">
                <application android:icon="@android:drawable/sym_def_app_icon" android:label="@string/nope"/>
            </manifest>
        """.trimIndent())
        val result = ToolResult(false, listOf("$merged:3: error: resource string/nope (aka com.example.app:string/nope) not found.", "error: failed processing manifest."))

        val out = ManifestSourceMap.remapped(result, merged, listOf(source)).log

        assertEquals("$source:4: error: resource string/nope (aka com.example.app:string/nope) not found.", out[0])
        assertEquals("error: failed processing manifest.", out[1])
    }
}
