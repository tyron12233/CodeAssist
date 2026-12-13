package dev.ide.lang.jdt

import dev.ide.testkit.InMemoryVirtualFile

/** Drive a `suspend` [block] to completion synchronously — package-level so callers need no import. */
fun <T> runSync(block: suspend () -> T): T = dev.ide.testkit.runSync(block)

/** A [dev.ide.vfs.VirtualFile] identified by a path with optional in-memory content. */
typealias StubFile = InMemoryVirtualFile
