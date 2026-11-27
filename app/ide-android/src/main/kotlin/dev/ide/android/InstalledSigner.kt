package dev.ide.android

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

/** The certificate an installed app is signed with, as the build compares it (see `DeviceDebugSigning`). */
internal object InstalledSigner {
    /**
     * SHA-256 (hex) of [packageName]'s signing certificate, or null when it is not installed or this app cannot
     * see it. The apps CodeAssist installed, and any with a launcher icon, are visible to it.
     */
    fun sha256(context: Context, packageName: String): String? = runCatching {
        val pm = context.packageManager
        val cert = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            info.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory }
                ?.lastOrNull()
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures?.firstOrNull()
        } ?: return null
        MessageDigest.getInstance("SHA-256").digest(cert.toByteArray()).joinToString("") { "%02x".format(it) }
    }.getOrNull()
}
