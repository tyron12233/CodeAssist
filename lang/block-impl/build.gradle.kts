plugins {
    alias(libs.plugins.kotlin.jvm)
}

// block-impl — the projection engine behind block-api. It turns a
// ParsedFile into a BlockTree by generic "gap carving" (interleave the literal source between child
// ranges as chrome with each child projected into a slot), with a per-language BlockMapping deciding
// which kinds decompose vs collapse to an editable text slot, and an opaque fallback for the rest. A
// BlockEdit is compiled to a minimal DocumentEdit so untouched code survives byte-for-byte.
//
// Backend-neutral: it consumes only the language-api DOM, so it works for any backend. The Java mapping
// (statements + key expressions) and the Kotlin mapping are here; tests exercise them against the real JDT
// DOM (lang-jdt) and the Kotlin DOM (lang-kotlin).
dependencies {
    api(project(":block-api"))

    // Tests project + edit ACTUAL parsed Java via the JDT syntax tree: the tree the Java mapping is written
    // against, and the one the host parses a Java buffer into for projection (ide-core BlockService).
    testImplementation(project(":lang-jdt"))
    // ...and actual parsed Kotlin through the Kotlin neutral DOM.
    testImplementation(project(":lang-kotlin"))
    testImplementation(libs.kotlinx.coroutines.core)
}
