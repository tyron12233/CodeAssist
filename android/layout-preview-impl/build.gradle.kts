plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
}

// layout-preview-impl — the owned layout-preview engine behind layout-preview-api. Pure kotlin/jvm (never
// links android.jar): the resource value resolver (over android-support's merged ResourceRepository + SDK
// attr metadata), the tolerant XML → RenderNode inflater (over lang-xml), the built-in renderers and the
// PreviewEngine. It runs no project code: a project's own view is drawn by a host's real-view runtime.
dependencies {
    api(project(":layout-preview-api"))
    implementation(project(":android-support"))     // ResourceRepository, AndroidSdkMetadata, AndroidColor
    implementation(project(":lang-xml"))             // tolerant XmlTreeParser → neutral XML DOM
    implementation(project(":project-model-api"))    // Module / Workspace for resource discovery

    testImplementation(libs.kotlinx.coroutines.test)
}
