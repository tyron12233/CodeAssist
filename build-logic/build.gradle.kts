// `build-logic` — Gradle plugins that depend on AGP. Applied to Android modules via the plugins DSL, so
// they load in the same plugin classloader as AGP (and land on AGP's instrumentation worker classpath),
// which buildSrc cannot do. Currently: `dev.ide.kotlinc-art`, the Kotlin-compiler-on-ART ASM
// instrumentation.
plugins {
    `kotlin-dsl`
}

/** The AARs a pass is checked against. An AAR cannot go on the JVM test classpath, so their paths are passed instead. */
val composeAars: Configuration by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named("aar"))
        attribute(Attribute.of("org.jetbrains.kotlin.platform.type", String::class.java), "androidJvm")
    }
}

dependencies {
    // AGP's variant + instrumentation API (AsmClassVisitorFactory, AndroidComponentsExtension), and ASM
    // (which the rewrite passes use). Both compileOnly: AGP ships them on the instrumentation runtime — AGP
    // bundles org.ow2.asm itself — so bundling our own copies would clash. Keep the versions aligned with
    // `agp` / `asm` in gradle/libs.versions.toml.
    compileOnly("com.android.tools.build:gradle-api:9.2.1")
    // AGP's own APK signer, on its classpath at build time: re-signs the APK after the toolchain dex is added.
    compileOnly("com.android.tools.build:apksig:9.2.1")
    // AGP's archive editor, also on its classpath: adds the toolchain dex to the APK the way AGP packages dex.
    compileOnly("com.android:zipflinger:9.2.1")
    compileOnly("org.ow2.asm:asm:9.7")
    compileOnly("org.ow2.asm:asm-commons:9.7")
    compileOnly("org.ow2.asm:asm-tree:9.7") // ClassNode/MethodNode — body-replacement passes

    // Unit-test the ASM passes in isolation (no device/APK): feed synthetic bytecode through a pass and read
    // the result back. ASM is compileOnly for main (AGP provides it on the instrumentation worker), so the
    // tests bring their own copy.
    testImplementation("org.ow2.asm:asm:9.7")
    testImplementation("org.ow2.asm:asm-commons:9.7") // ClassRemapper — used by ClassValueArtPass
    // The Git engine EclipseStreamArtPass rewrites. The pass is checked against the real jar, so an upgrade
    // that moves or adds an API-33 stream call site fails the build instead of the device. Keep the version
    // aligned with `jgit` in gradle/libs.versions.toml.
    testImplementation("org.eclipse.jgit:org.eclipse.jgit:6.10.1.202505221210-r")
    // R8, checked the same way. Keep the version aligned with `r8` in gradle/libs.versions.toml.
    testImplementation("com.android.tools:r8:9.5.29")
    // Compose foundation, which ComposeSelectionCrossedPass rewrites, and the types its method uses. The
    // test runs the real method. Keep the version aligned with the foundation :ide-android resolves.
    composeAars("androidx.compose.foundation:foundation-android:1.11.2")
    composeAars("androidx.compose.ui:ui-text-android:1.11.2")
    testRuntimeOnly("androidx.collection:collection-jvm:1.5.0")
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation(kotlin("test"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    val aars: FileCollection = composeAars
    inputs.files(aars).withPropertyName("composeAars").withNormalizer(ClasspathNormalizer::class)
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-DcomposeAars=${aars.asPath}") })
}

// The `dev.ide.kotlinc-art` plugin id → :ide-android applies it with one line.
gradlePlugin {
    plugins {
        create("kotlincArt") {
            id = "dev.ide.kotlinc-art"
            implementationClass = "dev.ide.build.kotlinc.KotlincArtPlugin"
        }
    }
}
