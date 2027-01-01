package dev.ide.core

import dev.ide.testkit.withTempDir
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * File & package operations the file-tree context menu drives (issue #995): delete / rename / move / copy,
 * for both files and directories. Renaming a Java source file whose public type matches its name also renames
 * the type and every reference (reusing the symbol-rename machinery); moving/copying a Java or Kotlin source
 * rewrites its `package` line to match the destination directory and repoints importers.
 *
 * Test bodies are block-bodied (not `= withTempDir { … }`): an expression body would take the return type of
 * its last statement, and a non-Unit return makes JUnit silently skip the method.
 */
class IdeFileOperationsTest {

    @Test
    fun deletesAFileAndReportsMissingTargets() {
        withTempDir("fileops-del") { dir ->
        IdeServices.bootstrapJavaDemo(dir).use { ide ->
            val core = ide.modules().first { it.name == "core" }
            val scratch = ide.sourceRoots(core).first().resolve("com/example/core/Scratch.java")
            Files.writeString(scratch, "package com.example.core; class Scratch {}")
            assertTrue(ide.deletePath(scratch), "delete should succeed")
            assertFalse(Files.exists(scratch), "file removed from disk")
            assertFalse(ide.deletePath(dir.resolve("does/not/exist.java")), "deleting a missing path reports failure")
        }
        dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun renamesAJavaClassAndItsReferencesAcrossFiles() {
        withTempDir("fileops-rename") { dir ->
        IdeServices.bootstrapJavaDemo(dir).use { ide ->
            val core = ide.modules().first { it.name == "core" }
            val greeter = ide.sourceRoots(core).first().resolve("com/example/core/Greeter.java")
            val util = ide.modules().first { it.name == "util" }
            val formatter = ide.sourceRoots(util).first().resolve("com/example/util/Formatter.java")

            val outcome = runBlocking { ide.renameFile(greeter, "Salutation.java") }
            assertTrue(outcome.success, "rename failed: ${outcome.message}")

            val renamed = greeter.resolveSibling("Salutation.java")
            assertFalse(Files.exists(greeter), "old file is gone")
            assertTrue(Files.exists(renamed), "new file exists")
            assertEquals(renamed.toString(), outcome.newPath, "newPath points at the renamed file")
            assertTrue(Files.readString(renamed).contains("class Salutation"), "the type is renamed in its own file")

            val fmt = Files.readString(formatter)
            assertTrue("Salutation" in fmt, "cross-file reference updated in Formatter:\n$fmt")
            assertFalse("Greeter" in fmt, "the old name is gone from Formatter:\n$fmt")
        }
        dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun renamesANonSourceFileInPlace() {
        withTempDir("fileops-rename2") { dir ->
        IdeServices.bootstrapJavaDemo(dir).use { ide ->
            val core = ide.modules().first { it.name == "core" }
            val notes = ide.sourceRoots(core).first().resolveSibling("notes.txt")
            Files.createDirectories(notes.parent); Files.writeString(notes, "hi")
            val outcome = runBlocking { ide.renameFile(notes, "readme.txt") }
            assertTrue(outcome.success, outcome.message)
            assertFalse(Files.exists(notes), "old name gone")
            assertTrue(Files.exists(notes.resolveSibling("readme.txt")), "renamed in place")
        }
        dir.toFile().deleteRecursively()
        }
    }

    /** The names [dir] lists, as the file system spells them. */
    private fun names(dir: java.nio.file.Path): List<String> =
        Files.list(dir).use { s -> s.map { it.fileName.toString() }.sorted().toList() }

    /**
     * A rename that changes only the letter case. Where the file system ignores case (Android's shared storage,
     * Windows, macOS) the new name already "exists", being the file itself: the rename was refused as taken,
     * and `Files.move` would have done nothing with it anyway. The directory listing is what is checked, since
     * `Files.exists` answers true for either spelling there.
     */
    @Test
    fun renamesAFileAndADirectoryWhenOnlyTheLetterCaseChanges() {
        withTempDir("fileops-case") { dir ->
        IdeServices.bootstrapJavaDemo(dir).use { ide ->
            val core = ide.modules().first { it.name == "core" }
            val home = ide.sourceRoots(core).first().resolveSibling("docs")
            Files.createDirectories(home.resolve("Notes"))
            val example = home.resolve("Example.txt")
            Files.writeString(example, "hi")

            val file = runBlocking { ide.renameFile(example, "example.txt") }
            assertTrue(file.success, file.message)
            assertEquals(listOf("Notes", "example.txt"), names(home))
            assertEquals("hi", Files.readString(home.resolve("example.txt")))

            val folder = runBlocking { ide.renameFile(home.resolve("Notes"), "notes") }
            assertTrue(folder.success, folder.message)
            assertEquals(listOf("example.txt", "notes"), names(home))

            val same = runBlocking { ide.renameFile(home.resolve("example.txt"), "example.txt") }
            assertFalse(same.success, "the very same name is still refused")
        }
        dir.toFile().deleteRecursively()
        }
    }

    /** A Java type renamed only in letter case takes its file with it. */
    @Test
    fun renamingAJavaClassOnlyInLetterCaseRenamesItsFileToo() {
        withTempDir("fileops-case-java") { dir ->
        IdeServices.bootstrapJavaDemo(dir).use { ide ->
            val core = ide.modules().first { it.name == "core" }
            val greeter = ide.sourceRoots(core).first().resolve("com/example/core/Greeter.java")

            val outcome = runBlocking { ide.renameFile(greeter, "GREETER.java") }
            assertTrue(outcome.success, "rename failed: ${outcome.message}")
            val listed = names(greeter.parent)
            assertTrue("GREETER.java" in listed, "the file carries the new case: $listed")
            assertFalse("Greeter.java" in listed, "and not the old one: $listed")
            assertTrue(Files.readString(greeter.resolveSibling("GREETER.java")).contains("class GREETER"), "the type is renamed")
        }
        dir.toFile().deleteRecursively()
        }
    }

    /** Where the file system tells case apart, a name in another case can be a file of its own, and renaming
     *  onto it is the conflict it always was. Skipped where two such names cannot exist. */
    @Test
    fun aDifferentFileWhoseNameDiffersOnlyInCaseIsStillAConflict() {
        withTempDir("fileops-case-conflict") { dir ->
        IdeServices.bootstrapJavaDemo(dir).use { ide ->
            val core = ide.modules().first { it.name == "core" }
            val home = ide.sourceRoots(core).first().resolveSibling("docs")
            Files.createDirectories(home)
            Files.writeString(home.resolve("Example.txt"), "upper")
            org.junit.jupiter.api.Assumptions.assumeFalse(
                Files.exists(home.resolve("example.txt")), "this file system ignores case; skipping",
            )
            Files.writeString(home.resolve("example.txt"), "lower")

            val outcome = runBlocking { ide.renameFile(home.resolve("Example.txt"), "example.txt") }
            assertFalse(outcome.success, "must not replace the other file")
            assertEquals("upper", Files.readString(home.resolve("Example.txt")))
            assertEquals("lower", Files.readString(home.resolve("example.txt")))
        }
        dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun movesAndCopiesFilesWithConflictGuards() {
        withTempDir("fileops-move") { dir ->
        IdeServices.bootstrapJavaDemo(dir).use { ide ->
            val core = ide.modules().first { it.name == "core" }
            val pkg = ide.sourceRoots(core).first().resolve("com/example/core")
            val sub = pkg.resolve("sub"); Files.createDirectories(sub)

            val src = pkg.resolve("Scratch.java")
            Files.writeString(src, "package com.example.core; class Scratch {}")
            val copied = ide.copyPath(src, sub)
            assertNotNull(copied, "copy returns the new path")
            assertTrue(Files.exists(sub.resolve("Scratch.java")), "copy created the destination")
            assertTrue(Files.exists(src), "copy keeps the original")
            assertNull(ide.copyPath(src, sub), "copy onto an existing file is refused")

            val src2 = pkg.resolve("Scratch2.java")
            Files.writeString(src2, "package com.example.core; class Scratch2 {}")
            val moved = ide.movePath(src2, sub)
            assertNotNull(moved, "move returns the new path")
            assertFalse(Files.exists(src2), "move removes the source")
            assertTrue(Files.exists(sub.resolve("Scratch2.java")), "move created the destination")
            assertNull(ide.movePath(sub, sub.resolve("deeper")), "moving a directory into itself is refused")
        }
        dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun movingAJavaFileRewritesItsPackageAndUpdatesImports() {
        withTempDir("fileops-pkgmove") { dir ->
        IdeServices.bootstrapJavaDemo(dir).use { ide ->
            val core = ide.modules().first { it.name == "core" }
            val root = ide.sourceRoots(core).first()
            val from = root.resolve("com/example/core")
            val to = root.resolve("com/example/core/sub"); Files.createDirectories(to)

            val moved = from.resolve("Widget.java")
            Files.writeString(moved, "package com.example.core;\n\npublic class Widget {}\n")
            // A user in a different package that imports the moved type by its old FQN.
            val userPkg = root.resolve("com/example/app"); Files.createDirectories(userPkg)
            val user = userPkg.resolve("User.java")
            Files.writeString(user, "package com.example.app;\n\nimport com.example.core.Widget;\n\npublic class User { Widget w; }\n")

            val newPath = ide.movePath(moved, to)
            assertNotNull(newPath, "move succeeds")
            val movedText = Files.readString(to.resolve("Widget.java"))
            assertTrue("package com.example.core.sub;" in movedText, "moved file's package line is rewritten: $movedText")
            assertFalse("package com.example.core;" in movedText, "old package declaration is gone")

            val userText = Files.readString(user)
            assertTrue("import com.example.core.sub.Widget;" in userText, "the importing file is updated: $userText")
            assertFalse("import com.example.core.Widget;" in userText, "the old import is gone")
        }
        dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun movingAKotlinFileRewritesItsPackageAndUpdatesImports() {
        withTempDir("fileops-ktmove") { dir ->
        IdeServices.bootstrapJavaDemo(dir).use { ide ->
            val core = ide.modules().first { it.name == "core" }
            val root = ide.sourceRoots(core).first()
            val from = root.resolve("com/example/core")
            val to = root.resolve("com/example/core/sub"); Files.createDirectories(to)

            // A moved file with both a top-level class AND a top-level function (both importable across files).
            val moved = from.resolve("Widget.kt")
            Files.writeString(moved, "package com.example.core\n\nclass Widget\n\nfun buildWidget() = Widget()\n")
            // A Kotlin user importing the moved type + function; WidgetHelper must survive (boundary safety).
            val userPkg = root.resolve("com/example/app"); Files.createDirectories(userPkg)
            val user = userPkg.resolve("User.kt")
            Files.writeString(
                user,
                "package com.example.app\n\nimport com.example.core.Widget\n" +
                    "import com.example.core.buildWidget\nimport com.example.core.WidgetHelper\n\n" +
                    "class User { val w: Widget = buildWidget() }\n"
            )
            // A Java user importing the moved Kotlin class (cross-language import rewrite).
            val javaUser = userPkg.resolve("JavaUser.java")
            Files.writeString(javaUser, "package com.example.app;\n\nimport com.example.core.Widget;\n\npublic class JavaUser { Widget w; }\n")

            val newPath = ide.movePath(moved, to)
            assertNotNull(newPath, "move succeeds")

            val movedText = Files.readString(to.resolve("Widget.kt"))
            val pkgLine = movedText.lineSequence().first { it.trimStart().startsWith("package ") }.trim()
            assertEquals("package com.example.core.sub", pkgLine, "moved file's package line is rewritten (no semicolon): $movedText")

            val userText = Files.readString(user)
            assertTrue("import com.example.core.sub.Widget" in userText, "the type import is repointed: $userText")
            assertTrue("import com.example.core.sub.buildWidget" in userText, "the function import is repointed: $userText")
            assertFalse(userText.lineSequence().any { it.trim() == "import com.example.core.Widget" }, "the old type import is gone: $userText")
            assertTrue("import com.example.core.WidgetHelper" in userText, "an unrelated import with a shared prefix is untouched: $userText")

            val javaText = Files.readString(javaUser)
            assertTrue("import com.example.core.sub.Widget;" in javaText, "a Java importer of the Kotlin type is updated: $javaText")
            assertFalse("import com.example.core.Widget;" in javaText, "the old Java import is gone: $javaText")
        }
        dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun copyingAKotlinFileRewritesTheCopysPackageOnly() {
        withTempDir("fileops-ktcopy") { dir ->
        IdeServices.bootstrapJavaDemo(dir).use { ide ->
            val core = ide.modules().first { it.name == "core" }
            val root = ide.sourceRoots(core).first()
            val from = root.resolve("com/example/core")
            val to = root.resolve("com/example/core/sub"); Files.createDirectories(to)

            val src = from.resolve("Gadget.kt")
            Files.writeString(src, "package com.example.core\n\nclass Gadget\n")

            assertNotNull(ide.copyPath(src, to), "copy succeeds")
            val copyLine = Files.readString(to.resolve("Gadget.kt")).lineSequence().first { it.trimStart().startsWith("package ") }.trim()
            assertEquals("package com.example.core.sub", copyLine, "the copy's package is rewritten")
            val origLine = Files.readString(src).lineSequence().first { it.trimStart().startsWith("package ") }.trim()
            assertEquals("package com.example.core", origLine, "the original keeps its package")
        }
        dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun movingAKotlinFileFromTheDefaultPackageInsertsAPackageLineBelowFileAnnotations() {
        withTempDir("fileops-ktdefault") { dir ->
        IdeServices.bootstrapJavaDemo(dir).use { ide ->
            val core = ide.modules().first { it.name == "core" }
            val root = ide.sourceRoots(core).first()
            // A file at the source root itself → default package, carrying a file annotation that must stay first.
            val src = root.resolve("Loose.kt")
            Files.writeString(src, "@file:JvmName(\"Loose\")\n\nimport kotlin.math.PI\n\nval tau = 2 * PI\n")
            val to = root.resolve("com/example/core/sub"); Files.createDirectories(to)

            assertNotNull(ide.movePath(src, to), "move succeeds")
            val text = Files.readString(to.resolve("Loose.kt"))
            val annotationAt = text.indexOf("@file:JvmName")
            val packageAt = text.indexOf("package com.example.core.sub")
            assertTrue(annotationAt in 0 until packageAt, "the @file annotation stays ahead of the inserted package line:\n$text")
            assertTrue(packageAt < text.indexOf("import kotlin.math.PI"), "the package line precedes the imports:\n$text")
        }
        dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun copyingAJavaFileRewritesTheCopysPackageOnly() {
        withTempDir("fileops-pkgcopy") { dir ->
        IdeServices.bootstrapJavaDemo(dir).use { ide ->
            val core = ide.modules().first { it.name == "core" }
            val root = ide.sourceRoots(core).first()
            val from = root.resolve("com/example/core")
            val to = root.resolve("com/example/core/sub"); Files.createDirectories(to)

            val src = from.resolve("Gadget.java")
            Files.writeString(src, "package com.example.core;\n\npublic class Gadget {}\n")

            assertNotNull(ide.copyPath(src, to), "copy succeeds")
            assertTrue("package com.example.core.sub;" in Files.readString(to.resolve("Gadget.java")), "the copy's package is rewritten")
            assertTrue("package com.example.core;" in Files.readString(src), "the original keeps its package")
        }
        dir.toFile().deleteRecursively()
        }
    }

    // A real 1x1 PNG (its length/CRC fields carry NUL bytes, so the binary sniff catches it like any PNG).
    private val PNG_1X1 = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAAC0lEQVR4nGNgYGAAAAAEAAH2FzhVAAAAAElFTkSuQmCC"
    )

    @Test
    fun buildFlushNeverOverwritesAnOpenedBinaryAsset() {
        // Regression: opening a PNG seeds the editor overlay with FileBackend.readFile's placeholder text;
        // the build-time flushOpenDocuments() then used to write that placeholder over the real bytes.
        withTempDir("fileops-binflush") { dir ->
        IdeServices.bootstrapJavaDemo(dir).use { ide ->
            val png = ide.workspaceRoot.resolve("logo.png")
            Files.write(png, PNG_1X1)

            // Simulate the editor open path: the overlay holds placeholder text, not the file's bytes.
            ide.updateDocument(png, "logo.png — binary file (${PNG_1X1.size} B).\n\nNot shown in the text editor.")
            ide.flushOpenDocuments() // runs before every build/run
            assertContentEquals(PNG_1X1, Files.readAllBytes(png), "the PNG bytes must survive a build flush")

            // A direct editor save of placeholder text must likewise refuse to clobber the asset.
            ide.save(png, "still a placeholder")
            assertContentEquals(PNG_1X1, Files.readAllBytes(png), "save must not overwrite a binary file")

            // A genuine text file still flushes normally (the guard must not over-reach).
            val src = ide.workspaceRoot.resolve("Notes.txt")
            Files.writeString(src, "old")
            ide.updateDocument(src, "new content")
            ide.flushOpenDocuments()
            assertEquals("new content", Files.readString(src), "a text overlay still flushes to disk")
        }
        }
    }

    @Test
    fun renamesAndDeletesADirectory() {
        withTempDir("fileops-dir") { dir ->
        IdeServices.bootstrapJavaDemo(dir).use { ide ->
            val core = ide.modules().first { it.name == "core" }
            val pkg = ide.sourceRoots(core).first().resolve("com/example/core")
            val renamed = pkg.resolveSibling("renamed")

            assertTrue(runBlocking { ide.renameFile(pkg, "renamed") }.success, "directory rename succeeds")
            assertTrue(Files.exists(renamed) && !Files.exists(pkg), "directory moved in place")

            assertTrue(ide.deletePath(renamed), "recursive directory delete succeeds")
            assertFalse(Files.exists(renamed), "directory removed")
        }
        dir.toFile().deleteRecursively()
        }
    }
}
