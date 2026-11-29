package dev.ide.adbcompanion

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import java.io.File
import java.security.MessageDigest

/**
 * What CodeAssist binds. An install over adb needs no prompt, so this would let any app on the phone install
 * anything if it served every caller: each call first checks that it comes from CodeAssist itself, by package
 * AND signing certificate ([CallerCheck]), and refuses otherwise.
 */
class AdbCompanionService : Service() {
    override fun onBind(intent: Intent): IBinder = binder

    private val binder = object : IAdbCompanion.Stub() {
        override fun contractVersion(): Int {
            CallerCheck.enforce(this@AdbCompanionService)
            return AdbCompanionContract.VERSION
        }

        override fun status(): Bundle {
            CallerCheck.enforce(this@AdbCompanionService)
            val context = this@AdbCompanionService
            return Bundle().apply {
                putBoolean(AdbCompanionContract.STATUS_SUPPORTED, WirelessAdb.isSupported)
                putBoolean(AdbCompanionContract.STATUS_PAIRED, WirelessAdb.isPaired(context))
                putString(AdbCompanionContract.STATUS_PAIRING, Pairing.phase)
                putBoolean(AdbCompanionContract.STATUS_NOTIFICATIONS, Pairing.notificationsEnabled(context))
            }
        }

        override fun startPairing(): Int {
            CallerCheck.enforce(this@AdbCompanionService)
            return Pairing.start(applicationContext)
        }

        override fun forget() {
            CallerCheck.enforce(this@AdbCompanionService)
            Pairing.forget(applicationContext)
        }

        override fun install(apk: ParcelFileDescriptor, fileName: String?, callback: IInstallCallback) {
            CallerCheck.enforce(this@AdbCompanionService)
            val context = applicationContext
            Thread {
                // adb's install wants the size up front (`-S`), so the stream is copied to a file first.
                val name = (fileName ?: "app.apk").substringAfterLast('/').ifBlank { "app.apk" }
                val copy = File(context.cacheDir, "install-${System.nanoTime()}.apk")
                try {
                    ParcelFileDescriptor.AutoCloseInputStream(apk).use { input ->
                        copy.outputStream().use { input.copyTo(it) }
                    }
                    val outcome = WirelessAdb.install(context, copy.toPath(), name) { line ->
                        runCatching { callback.log(line) }
                    }
                    val (code, message) = when (outcome) {
                        WirelessAdb.Outcome.Installed -> AdbCompanionContract.OUTCOME_INSTALLED to ""
                        is WirelessAdb.Outcome.Rejected -> AdbCompanionContract.OUTCOME_REJECTED to outcome.message
                        is WirelessAdb.Outcome.Unavailable -> AdbCompanionContract.OUTCOME_UNAVAILABLE to outcome.reason
                    }
                    runCatching { callback.done(code, message) }
                } catch (e: Exception) {
                    runCatching {
                        callback.done(AdbCompanionContract.OUTCOME_UNAVAILABLE, "the APK could not be read (${e.message})")
                    }
                } finally {
                    copy.delete()
                }
            }.apply { name = "adb-install"; start() }
        }
    }
}

/**
 * Whether the app calling into the current Binder transaction is CodeAssist: package `com.tyron.code`, signed
 * with one of [BuildConfig.CALLER_SIGNERS] (SHA-256 prefixes, lowercase hex).
 */
internal object CallerCheck {
    private const val CODEASSIST = "com.tyron.code"

    fun enforce(context: Context) {
        val uid = Binder.getCallingUid()
        if (!isCodeAssist(context, uid)) throw SecurityException("Only CodeAssist may use this service (uid $uid)")
    }

    private fun isCodeAssist(context: Context, uid: Int): Boolean {
        val pm = context.packageManager
        val packages = pm.getPackagesForUid(uid)?.toList().orEmpty()
        if (CODEASSIST !in packages) return false
        val allowed = BuildConfig.CALLER_SIGNERS.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        return signers(pm).any { digest -> allowed.any { digest.startsWith(it) } }
    }

    /** SHA-256 of each certificate CodeAssist's APK is signed with now (not its rotation history). */
    @Suppress("DEPRECATION")
    private fun signers(pm: PackageManager): List<String> = runCatching {
        val certs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(CODEASSIST, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
                ?: return emptyList()
            info.apkContentsSigners
        } else {
            pm.getPackageInfo(CODEASSIST, PackageManager.GET_SIGNATURES).signatures ?: return emptyList()
        }
        certs.map { sig -> MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) } }
    }.getOrDefault(emptyList())
}
