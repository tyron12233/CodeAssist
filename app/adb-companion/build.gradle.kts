import java.security.KeyStore
import java.security.MessageDigest
import java.util.Properties

// CodeAssist Wireless Install: the companion app that installs CodeAssist's Runs over this phone's own Wireless
// debugging. It is its own app ON PURPOSE. An install over adb streams the APK into the package manager through a
// socket with no install prompt; Google Play's Device and Network Abuse review refused CodeAssist 3.51.0
// (versionCode 141) with that code inside it. So the Play build of CodeAssist holds none of it: this app pairs,
// keeps the adb key and installs, CodeAssist only hands it an APK its own build made, over the AIDL contract in
// `contract/` (compiled into both apps from that one directory). Distributed on GitHub Releases only; the Play
// build of CodeAssist never links to it.
//
// Never a dependency of :ide-android. Nothing here may be pulled into the Play build.
plugins {
    alias(libs.plugins.android.application)
}

/** The SHA-256 (lowercase hex) of the certificate in [store]'s [alias], or null when it cannot be read. */
fun certDigest(store: File, password: String?, alias: String?): String? = runCatching {
    val ks = KeyStore.getInstance(KeyStore.getDefaultType())
    store.inputStream().use { ks.load(it, password?.toCharArray()) }
    val cert = ks.getCertificate(alias ?: ks.aliases().nextElement())
    MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }
}.getOrNull()

val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingValue(key: String, prop: String, env: String): String? =
    keystoreProps.getProperty(key) ?: (findProperty(prop) as String?) ?: System.getenv(env)

val releaseStore = signingValue("storeFile", "RELEASE_STORE_FILE", "RELEASE_STORE_FILE")?.let { rootProject.file(it) }
    ?.takeIf { it.exists() }

android {
    namespace = "dev.ide.adbcompanion"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.tyron.code.adb"
        // CodeAssist's own floor, so it can always be installed beside it; Wireless debugging itself needs 30
        // and the app says so below that.
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Who may call the service: CodeAssist (com.tyron.code) signed with one of these certificates, matched
        // as SHA-256 prefixes the way ANALYTICS_SIGNERS and the attest function match them. The upload key is
        // the certificate of the APKs on GitHub Releases (full digest); the Play app-signing key is the one
        // Play re-signs with (its 16-hex prefix: the full digest is in Play Console > App integrity).
        val releaseSigners = listOf(
            "a81bf1e053d77f4db3187e459d5000783844aa320795a1c84eeaf9c9dd4b0667", // upload key, CN=tyron scott
            "1361a1abfbb2428b", // Google Play app signing key
        )
        buildConfigField("String", "CALLER_SIGNERS", "\"${releaseSigners.joinToString(",")}\"")
    }

    signingConfigs {
        if (releaseStore != null) {
            create("release") {
                storeFile = releaseStore
                storePassword = signingValue("storePassword", "RELEASE_STORE_PASSWORD", "RELEASE_STORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "RELEASE_KEY_ALIAS", "RELEASE_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "RELEASE_KEY_PASSWORD", "RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("debug") {
            // A debug CodeAssist is signed with this machine's debug key; let it in too, but only in a debug
            // companion, which the release on GitHub never is.
            val debugKey = File(System.getProperty("user.home"), ".android/debug.keystore")
            val debugDigest = certDigest(debugKey, "android", "androiddebugkey")
            val signers = listOfNotNull(
                "a81bf1e053d77f4db3187e459d5000783844aa320795a1c84eeaf9c9dd4b0667",
                "1361a1abfbb2428b",
                debugDigest,
            )
            buildConfigField("String", "CALLER_SIGNERS", "\"${signers.joinToString(",")}\"")
        }
        getByName("release") {
            // Small app, and Bouncy Castle reaches its TLS suites by name: not worth keep rules.
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures {
        buildConfig = true
        aidl = true
    }

    sourceSets.getByName("main").aidl.srcDir(file("contract/aidl"))
    sourceSets.getByName("main").kotlin.srcDir(file("contract/kotlin"))

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/versions/**",
            // Bouncy Castle's post-quantum tables: the adb TLS handshake touches no post-quantum scheme.
            "org/bouncycastle/pqc/**",
        )
    }
}

dependencies {
    implementation(project(":adb-client"))

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
