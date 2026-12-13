plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
}

// Eclipse JDT as the Java COMPILER and formatter, not the editor backend (that is :lang-java). What lives
// here: the ecj batch/incremental compile and the `compileJava` build task over it, the JDT code formatter,
// a syntax-only tolerant parse (the tree the Java block mapping and the "generate member" intentions read),
// the Java analyzers and intentions that walk the neutral DOM, and the ART compatibility shims the
// build-logic bytecode passes point the bundled toolchain at (`compat/`, referenced there by name).
dependencies {
    api(project(":language-api"))
    implementation(project(":index-api")) // the add-import quick fix asks the class-name index for candidates
    implementation(project(":analysis-api")) // owns the Java analyzers + code-action providers
    // Owns the `compileJava` build task (JdtCompileTask): the build graph drives ecj directly through it,
    // so build-engine carries no JavaCompile port. Brings build-api transitively.
    implementation(project(":build-engine"))
    implementation(libs.jdt.core)

    // The "generate member" tests run over the tree the editor really hands a provider: :lang-java's, parsed
    // from a file on disk (LocalFileSystem, from :project-model-impl).
    testImplementation(project(":project-model-impl"))
    testImplementation(project(":lang-java"))
}
