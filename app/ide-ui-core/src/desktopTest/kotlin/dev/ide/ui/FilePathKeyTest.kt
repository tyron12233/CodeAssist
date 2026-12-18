package dev.ide.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** Two spellings of one file give one key, so a build error's path finds the tab already open for it. */
class FilePathKeyTest {

    @Test
    fun sharedStorageNamesFoldIntoOne() {
        val real = "/storage/emulated/0/Projects/App/app/src/main/AndroidManifest.xml"
        for (alias in listOf("/sdcard", "/mnt/sdcard", "/storage/self/primary")) {
            assertEquals(real, filePathKey("$alias/Projects/App/app/src/main/AndroidManifest.xml"), alias)
        }
        assertEquals(real, filePathKey(real))
    }

    @Test
    fun dotsAndDoubledSlashesResolve() {
        assertEquals("/p/app/src/main/res/layout/a.xml", filePathKey("/p/app/build/../src/main//res/./layout/a.xml"))
        assertEquals("/p/x", filePathKey("/p/x/"))
        assertEquals("C:/p/x.kt", filePathKey("C:\\p\\x.kt"))
    }

    @Test
    fun differentFilesStayDifferent() {
        assertNotEquals(
            filePathKey("/storage/emulated/0/p/app/src/main/AndroidManifest.xml"),
            filePathKey("/storage/emulated/0/p/app/build/intermediates/android/debug/merged-manifest/AndroidManifest.xml"),
        )
        assertNotEquals(filePathKey("/sdcardx/a"), filePathKey("/storage/emulated/0x/a"))
    }
}
