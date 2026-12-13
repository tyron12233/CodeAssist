package dev.ide.ui.backend

/**
 * Signing-keystore management: the global registry (create/import/validate/delete) plus per-module
 * assignment of a keystore to a build type. Keystores + their passwords live in the app-home registry, never
 * in a project; a build type stores only the keystore's id.
 */
interface SigningService {
    /** Every registered keystore, with a best-effort certificate summary. */
    suspend fun keystores(): List<UiKeystore> = emptyList()

    /** Generate a new keystore (keypair + self-signed cert) and register it. */
    suspend fun createKeystore(spec: UiKeystoreSpec): UiKeystoreResult = UiKeystoreResult(false, "Not supported by this backend")

    /** Import the keystore at [filePath] after verifying [storePass]; register it under [name]. */
    suspend fun importKeystore(filePath: String, name: String, storePass: String, keyAlias: String, keyPass: String): UiKeystoreResult =
        UiKeystoreResult(false, "Not supported by this backend")

    /** Remove keystore [id] from the registry (and delete its file). */
    fun deleteKeystore(id: String): Boolean = false

    /** The names of modules that produce a signed APK (android-app) — the modules whose signing is meaningful. */
    fun signableModules(): List<String> = emptyList()

    /** Per-build-type signing assignments for [moduleName] + the assignable keystores. Null ⇒ not Android. */
    suspend fun signingAssignments(moduleName: String): UiSigningAssignments? = null

    /** Assign [keystoreId] (null ⇒ the default debug keystore) to sign [moduleName]'s [buildType]. */
    suspend fun assignSigning(moduleName: String, buildType: String, keystoreId: String?): UiConfigResult =
        UiConfigResult(false, "Not supported by this backend")
}
