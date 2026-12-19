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
 * Verifies downloaded update ZIP archives and extracted APKs before Android PackageInstaller
 * is ever invoked:
 * 1. For ZIP artifacts: verifies `zipSha256` against the manifest (constant-time comparison).
 * 2. Extracted APK exists and is a valid ZIP/APK containing `AndroidManifest.xml`.
 * 3. Extracted APK SHA-256 matches `apkSha256` (or legacy `sha256`).
 * 4. Package name matches the currently installed application ID.
 * 5. `versionCode` strictly exceeds the installed `versionCode` and matches the manifest.
 * 6. Signing certificate SHA-256 matches the installed app AND manifest `signingCertificate` (when declared).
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
        val a = normalizeHex(expectedHex).toByteArray(Charsets.UTF_8)
        val b = normalizeHex(actualHex).toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(a, b)
    }

    fun normalizeHex(raw: String): String =
        raw.trim().lowercase().replace(":", "").replace(" ", "")

    fun isValidZipApk(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 64L) return false
        return runCatching {
            ZipFile(file).use { zip ->
                zip.getEntry("AndroidManifest.xml") != null
            }
        }.getOrDefault(false)
    }

    fun verifyZipChecksum(zipFile: File, expectedZipSha256: String): ApkVerificationResult.Invalid? {
        if (!zipFile.exists() || zipFile.length() == 0L) {
            return ApkVerificationResult.Invalid("MISSING_ZIP", "Downloaded ZIP archive is missing or empty.")
        }
        if (!SourceChangeFilter.isValidSha256Hex(expectedZipSha256)) {
            return ApkVerificationResult.Invalid("INVALID_ZIP_SHA", "Update manifest ZIP SHA-256 checksum is invalid.")
        }
        val actualZipSha256 = runCatching { computeSha256Hex(zipFile) }.getOrNull()
            ?: return ApkVerificationResult.Invalid("HASH_ERROR", "Could not compute SHA-256 of downloaded ZIP archive.")
        if (!constantTimeHexEquals(expectedZipSha256, actualZipSha256)) {
            return ApkVerificationResult.Invalid(
                "ZIP_CHECKSUM_MISMATCH",
                "Downloaded ZIP SHA-256 checksum did not match the verified build manifest."
            )
        }
        return null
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

        val expectedApkSha = manifest.resolvedApkSha256
        if (!SourceChangeFilter.isValidSha256Hex(expectedApkSha)) {
            return ApkVerificationResult.Invalid("INVALID_MANIFEST_SHA", "Update manifest APK SHA-256 checksum is invalid.")
        }

        val actualSha256 = runCatching { computeSha256Hex(apkFile) }.getOrNull()
            ?: return ApkVerificationResult.Invalid("HASH_ERROR", "Could not compute SHA-256 of downloaded APK.")

        if (!constantTimeHexEquals(expectedApkSha, actualSha256)) {
            return ApkVerificationResult.Invalid(
                "CHECKSUM_MISMATCH",
                "APK SHA-256 checksum did not match the verified build manifest."
            )
        }

        if (requireZipHeader && !isValidZipApk(apkFile)) {
            return ApkVerificationResult.Invalid(
                "CORRUPTED_APK",
                "File is not a valid Android APK archive."
            )
        }

        val apkInfo = inspector.inspectApk(apkFile)
            ?: return ApkVerificationResult.Invalid(
                "UNREADABLE_APK",
                "Android could not parse package metadata from the APK."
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

        val installedCerts = inspector.getInstalledSigningCertSha256Set().map(::normalizeHex).toSet()
        val apkCerts = apkInfo.signingCertSha256Set.map(::normalizeHex).toSet()
        if (installedCerts.isEmpty() || apkCerts.isEmpty()) {
            return ApkVerificationResult.Invalid(
                "MISSING_SIGNATURE",
                "Could not verify signing certificate for the update APK."
            )
        }
        val certMatchesInstalled = apkCerts.any { it in installedCerts }
        if (!certMatchesInstalled) {
            return ApkVerificationResult.Invalid(
                "SIGNATURE_MISMATCH",
                "APK signing certificate does not match the installed QuizPilot app."
            )
        }

        val manifestCert = normalizeHex(manifest.signingCertificate)
        if (manifestCert.isNotBlank()) {
            if (!SourceChangeFilter.isValidSha256Hex(manifestCert)) {
                return ApkVerificationResult.Invalid(
                    "INVALID_MANIFEST_CERT",
                    "Update manifest signingCertificate fingerprint is invalid."
                )
            }
            if (apkCerts.none { constantTimeHexEquals(manifestCert, it) }) {
                return ApkVerificationResult.Invalid(
                    "SIGNATURE_MISMATCH",
                    "APK signing certificate does not match the manifest signingCertificate fingerprint."
                )
            }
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
