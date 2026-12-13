package dev.ide.lang.jdt.synthetic

import dev.ide.lang.synthetic.SyntheticClass
import dev.ide.lang.synthetic.SyntheticField
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A structured [SyntheticClass] (an Android-`R`-shaped tree) must emit compilable Java source.
 */
class SyntheticJavaSourceTest {

    private val r = SyntheticClass(
        fqName = "com.example.R",
        nestedClasses = listOf(
            SyntheticClass("com.example.R.layout", fields = listOf(SyntheticField("activity_main"), SyntheticField("row"))),
            SyntheticClass("com.example.R.id", fields = listOf(SyntheticField("title"), SyntheticField("subtitle"))),
            SyntheticClass("com.example.R.string", fields = listOf(SyntheticField("app_name"))),
        ),
    )

    @Test
    fun emitsCompilableSourceWithInitializedConstants() {
        val src = SyntheticJavaSource.emit(r)
        assertTrue("package com.example;" in src, src)
        assertTrue("class R" in src && "class layout" in src, src)
        // finals MUST be initialized or the unit wouldn't compile (and so wouldn't resolve).
        assertTrue("public static final int activity_main = 0;" in src, src)
    }
}
