plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
}

// jdwp-client — a client for the Java Debug Wire Protocol. Android has no JDI, so the IDE speaks JDWP itself to
// the program it debugs: a forked dalvikvm running libjdwp as an agent on device, or any JVM started with
// `-agentlib:jdwp` on desktop. No dependencies; the tests drive a real JVM over a socket.
dependencies {
}

// The debug targets in src/test/java are compiled with full debug info (lines and local variables), as the
// IDE's own Java compile is (`-g`).
tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
    options.compilerArgs.add("-g")
}
