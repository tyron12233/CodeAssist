plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
}

// adb-client: an adb host client written for the device itself. It pairs with Android's Wireless debugging
// (TLS 1.3 + SPAKE2, byte-compatible with AOSP adb), connects to the device's own adbd, and streams an APK into
// `cmd package install`. An install that goes through adb is the one Android's developer verification exempts.
// Pure JVM: no android.jar, so the protocol is tested on the desktop against a real emulator's adbd.
dependencies {
    implementation(libs.bouncycastle.pkix) // self-signed X.509 for the TLS client certificate
    implementation(libs.bouncycastle.tls)  // TLS 1.3 + the keying-material exporter pairing needs
}
