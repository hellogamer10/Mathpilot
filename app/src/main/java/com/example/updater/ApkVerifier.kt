package com.example.updater

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

data class InspectedApkInfo(
    val packageName: String,
    val versionCode: Long,
    val versionName: String,
    val signingCertSha256Set: Set<String>
)

interface ApkArchiveInspector {
    fun inspectApk(apkFile: File): InspectedApkInfo?
    fun getInstalledSigningCertSha256Set(): Set<String>
}

sealed interface ApkVerificationResult {
    data class Valid(val sha256: String, val info: InspectedApkInfo) : ApkVerificationResult
    data class Invalid(val errorCode: String, val reason: String) : ApkVerificationResult
}

/**
 * Verifies downloaded update APKs before Android PackageInstaller is ever invoked:
 * 1. File exists and is a valid ZIP/APK containing AndroidManifest.xml.
 * 2. SHA-256 matches the published manifest (constant-time digest comparison).
 * 3. Package name matches the currently installed application ID.
 * 4. versionCode strictly exceeds the installed versionCode and matches the manifest.
 * 5. Signing certificate SHA-256 matches the currently installed app signature.
 */
object ApkVerifier {

    fun computeSha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().toHexString()
    }

    fun constantTimeHexEquals(expectedHex: String, actualHex: String): Boolean {
        val a = expectedHex.trim().lowercase().toByteArray(Charsets.UTF_8)
        val b = actualHex.trim().lowercase().toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(a, b)
    }

    fun isValidZipApk(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 64L) return false
        return runCatching {
            ZipFile(file).use { zip ->
                zip.getEntry("AndroidManifest.xml") != null
            }
        }.getOrDefault(false)
    }

    fun verifyDownloadedApk(
        apkFile: File,
        manifest: UpdateManifest,
        installedVersionCode: Long,
        expectedPackageName: String,
        inspector: ApkArchiveInspector,
        requireZipHeader: Boolean = true
    ): ApkVerificationResult {
        if (!apkFile.exists() || apkFile.length() == 0L) {
            return ApkVerificationResult.Invalid("MISSING_FILE", "Downloaded APK file is missing or empty.")
        }

        if (!SourceChangeFilter.isValidSha256Hex(manifest.sha256)) {
            return ApkVerificationResult.Invalid("INVALID_MANIFEST_SHA", "Update manifest SHA-256 checksum is invalid.")
        }

        val actualSha256 = runCatching { computeSha256Hex(apkFile) }.getOrNull()
            ?: return ApkVerificationResult.Invalid("HASH_ERROR", "Could not compute SHA-256 of downloaded APK.")

        if (!constantTimeHexEquals(manifest.sha256, actualSha256)) {
            return ApkVerificationResult.Invalid(
                "CHECKSUM_MISMATCH",
                "Downloaded APK SHA-256 checksum did not match the verified build manifest."
            )
        }

        if (requireZipHeader && !isValidZipApk(apkFile)) {
            return ApkVerificationResult.Invalid(
                "CORRUPTED_APK",
                "Downloaded file is not a valid Android APK archive."
            )
        }

        val apkInfo = inspector.inspectApk(apkFile)
            ?: return ApkVerificationResult.Invalid(
                "UNREADABLE_APK",
                "Android could not parse package metadata from the downloaded APK."
            )

        if (apkInfo.packageName != expectedPackageName) {
            return ApkVerificationResult.Invalid(
                "PACKAGE_MISMATCH",
                "APK package (${apkInfo.packageName}) does not match installed app ($expectedPackageName)."
            )
        }

        if (apkInfo.versionCode <= installedVersionCode) {
            return ApkVerificationResult.Invalid(
                "VERSION_NOT_NEWER",
                "APK versionCode (${apkInfo.versionCode}) is not newer than installed ($installedVersionCode)."
            )
        }

        if (manifest.versionCode > 0 && apkInfo.versionCode != manifest.versionCode.toLong()) {
            return ApkVerificationResult.Invalid(
                "VERSION_MISMATCH",
                "APK versionCode (${apkInfo.versionCode}) does not match manifest (${manifest.versionCode})."
            )
        }

        val installedCerts = inspector.getInstalledSigningCertSha256Set()
        if (installedCerts.isEmpty() || apkInfo.signingCertSha256Set.isEmpty()) {
            return ApkVerificationResult.Invalid(
                "MISSING_SIGNATURE",
                "Could not verify signing certificate for the update APK."
            )
        }
        val certMatches = apkInfo.signingCertSha256Set.any { it in installedCerts }
        if (!certMatches) {
            return ApkVerificationResult.Invalid(
                "SIGNATURE_MISMATCH",
                "APK signing certificate does not match the installed QuizPilot app."
            )
        }

        return ApkVerificationResult.Valid(sha256 = actualSha256, info = apkInfo)
    }

    private fun ByteArray.toHexString(): String =
        joinToString("") { "%02x".format(it) }
}

class AndroidApkArchiveInspector(private val context: Context) : ApkArchiveInspector {

    @Suppress("DEPRECATION")
    override fun inspectApk(apkFile: File): InspectedApkInfo? {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val pkgInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return null
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkgInfo.longVersionCode
        } else {
            pkgInfo.versionCode.toLong()
        }
        val certs = extractCertSha256Set(pkgInfo)
        return InspectedApkInfo(
            packageName = pkgInfo.packageName ?: return null,
            versionCode = versionCode,
            versionName = pkgInfo.versionName ?: "",
            signingCertSha256Set = certs
        )
    }

    @Suppress("DEPRECATION")
    override fun getInstalledSigningCertSha256Set(): Set<String> {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val pkgInfo = runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull() ?: return emptySet()
        return extractCertSha256Set(pkgInfo)
    }

    @Suppress("DEPRECATION")
    private fun extractCertSha256Set(pkgInfo: PackageInfo): Set<String> {
        val sigBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = pkgInfo.signingInfo ?: return emptySet()
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners.map { it.toByteArray() }
            } else {
                signingInfo.signingCertificateHistory.map { it.toByteArray() }
            }
        } else {
            pkgInfo.signatures?.map { it.toByteArray() }.orEmpty()
        }
        val md = MessageDigest.getInstance("SHA-256")
        return sigBytes.map { bytes ->
            md.reset()
            md.digest(bytes).joinToString("") { "%02x".format(it) }
        }.toSet()
    }
}
