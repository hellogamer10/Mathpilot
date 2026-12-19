package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.knowledge.HttpClientGateway
import com.example.knowledge.HttpResponseData
import com.example.knowledge.HttpTransport
import com.example.knowledge.NetworkConnectivityMonitor
import com.example.updater.AndroidApkArchiveInspector
import com.example.updater.ApkArchiveInspector
import com.example.updater.ApkSigningBlockDiagnostics
import com.example.updater.ApkStreamTransport
import com.example.updater.ApkVerificationResult
import com.example.updater.ApkVerifier
import com.example.updater.AppUpdateManager
import com.example.updater.DownloadStreamResponse
import com.example.updater.InspectedApkInfo
import com.example.updater.SafeExtractResult
import com.example.updater.SafeZipExtractor
import com.example.updater.UpdateDownloadState
import com.example.updater.UpdateDownloader
import com.example.updater.UpdateManifest
import com.example.updater.UpdateStateStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ApkSigningVerificationTest {

    private lateinit var context: Context
    private lateinit var store: UpdateStateStore

    // Actual SHA-256 fingerprints verified via apksigner in this environment:
    private val localInstalledCert = "e4813809beff1007f622508066b2ec1e675ea4b7faabac770c8a4aa6e146a83e"
    private val remoteGithubRun21Cert = "8887a0e1113d5f7c0a0a0a79255b680157820cc44711d5c07db36bd2f522b63a"
    private val rotatedNewCert = "1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef"
    private val trustedZipUrl = "https://github.com/hellogamer10/QuizPilot/releases/download/build-v3-c184ce8/QuizPilot-v1.2-c184ce8.zip"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(UpdateStateStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, UpdateDownloader.UPDATES_DIR_NAME).deleteRecursively()
        store = UpdateStateStore(context)
        NetworkConnectivityMonitor.testOverrideConnected = true
    }

    @After
    fun tearDown() {
        HttpClientGateway.testOverrideTransport = null
        UpdateDownloader.testOverrideTransport = null
        NetworkConnectivityMonitor.testOverrideConnected = null
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun createMinimalApkBytes(): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(ByteArray(256) { 0x41 })
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write(ByteArray(128) { 0x10 })
            zip.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun createZipBytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            entries.forEach { (name, data) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun manifestFor(
        apkBytes: ByteArray,
        versionCode: Int = 3,
        versionName: String = "1.2",
        signingCert: String = localInstalledCert,
        zipBytes: ByteArray? = null
    ) = UpdateManifest(
        status = "ready",
        commit = "c184ce8892480d8c50afe9bad5a96e39da9d8ad6",
        versionCode = versionCode,
        versionName = versionName,
        buildTimestamp = "2026-12-19T13:46:30Z",
        artifactFormat = if (zipBytes != null) "zip" else "apk",
        apkFilename = "QuizPilot-v$versionName-c184ce8.apk",
        artifactUrl = trustedZipUrl,
        zipSha256 = zipBytes?.let(::sha256).orEmpty(),
        apkSha256 = sha256(apkBytes),
        signingCertificate = signingCert
    )

    private fun fakeInspector(
        pkg: String = context.packageName,
        versionCode: Long = 3L,
        versionName: String = "1.2",
        apkCerts: Set<String> = setOf(localInstalledCert),
        apkHistory: Set<String> = apkCerts,
        installedCerts: Set<String> = setOf(localInstalledCert),
        installedHistory: Set<String> = installedCerts,
        schemes: String = "v2"
    ) = object : ApkArchiveInspector {
        override fun inspectApk(apkFile: File): InspectedApkInfo =
            InspectedApkInfo(pkg, versionCode, versionName, apkCerts, apkHistory, schemes)

        override fun getInstalledSigningCertSha256Set(): Set<String> = installedCerts
        override fun getInstalledSigningHistorySha256Set(): Set<String> = installedHistory
    }

    @Test
    fun `diagnostic APK signing block inspector reads real v2-signed app-debug apk`() {
        val candidates = listOf(
            File("build/outputs/apk/debug/app-debug.apk"),
            File("app/build/outputs/apk/debug/app-debug.apk")
        )
        val realApk = candidates.firstOrNull { it.exists() }
        assertNotNull("Expected built app-debug.apk to exist for verification", realApk)

        val report = ApkSigningBlockDiagnostics.inspect(realApk!!)
        assertTrue("Expected v2 signature scheme to be detected, got ${report.schemesDetected}", "v2" in report.schemesDetected)
        assertTrue(
            "Expected real local debug cert $localInstalledCert in ${report.v2OrV3CertSha256Set}",
            localInstalledCert in report.v2OrV3CertSha256Set
        )

        // Ensure AndroidApkArchiveInspector never crashes on a real v2-only APK
        val info = AndroidApkArchiveInspector(context).inspectApk(realApk)
        if (info != null) {
            assertEquals("com.aistudio.mathpilot.x9k4mq", info.packageName)
            assertTrue(info.signatureSchemes.contains("v2"))
        }
    }

    @Test
    fun `matching certificate with colon uppercase and whitespace formatting passes`() {
        val apkBytes = createMinimalApkBytes()
        val apkFile = File(UpdateDownloader.updatesDir(context.filesDir), "match.apk").apply { writeBytes(apkBytes) }
        val colonUpperCert = localInstalledCert.chunked(2).joinToString(":") { it.uppercase() }
        val manifest = manifestFor(apkBytes, signingCert = "  $colonUpperCert  ")

        val res = ApkVerifier.verifyDownloadedApk(
            apkFile = apkFile,
            manifest = manifest,
            installedVersionCode = 2L,
            expectedPackageName = context.packageName,
            inspector = fakeInspector(apkCerts = setOf(colonUpperCert), installedCerts = setOf(localInstalledCert))
        )
        assertTrue("Expected Valid result, got $res", res is ApkVerificationResult.Valid)
        val diag = (res as ApkVerificationResult.Valid).diagnostics
        assertEquals(localInstalledCert, diag.installedCertSha256)
        assertEquals(localInstalledCert, diag.updateCertSha256)
        assertEquals(localInstalledCert, diag.expectedCertSha256)
        assertEquals(true, diag.packageIdsMatch)
        assertEquals(true, diag.certificateMatches)
        assertEquals("", diag.failureReason)
    }

    @Test
    fun `real local cert vs remote GitHub run 21 cert is strictly rejected even if manifest matches update`() {
        val apkBytes = createMinimalApkBytes()
        val apkFile = File(UpdateDownloader.updatesDir(context.filesDir), "remote_mismatch.apk").apply { writeBytes(apkBytes) }
        // Even if the manifest declares remoteGithubRun21Cert, trust MUST be anchored to installed app!
        val manifest = manifestFor(apkBytes, signingCert = remoteGithubRun21Cert)

        val res = ApkVerifier.verifyDownloadedApk(
            apkFile = apkFile,
            manifest = manifest,
            installedVersionCode = 2L,
            expectedPackageName = context.packageName,
            inspector = fakeInspector(
                apkCerts = setOf(remoteGithubRun21Cert),
                installedCerts = setOf(localInstalledCert)
            )
        )
        assertTrue("Expected Invalid result, got $res", res is ApkVerificationResult.Invalid)
        val invalid = res as ApkVerificationResult.Invalid
        assertEquals("SIGNATURE_MISMATCH", invalid.errorCode)
        assertEquals(localInstalledCert, invalid.diagnostics.installedCertSha256)
        assertEquals(remoteGithubRun21Cert, invalid.diagnostics.updateCertSha256)
        assertEquals(remoteGithubRun21Cert, invalid.diagnostics.expectedCertSha256)
        assertEquals(true, invalid.diagnostics.packageIdsMatch)
        assertEquals(false, invalid.diagnostics.certificateMatches)
        assertTrue(invalid.diagnostics.failureReason.contains("e4813809"))
        assertTrue(invalid.diagnostics.failureReason.contains("8887a0e1"))
    }

    @Test
    fun `manifest pin mismatch rejects even when update matches installed app`() {
        val apkBytes = createMinimalApkBytes()
        val apkFile = File(UpdateDownloader.updatesDir(context.filesDir), "pin_mismatch.apk").apply { writeBytes(apkBytes) }
        val manifest = manifestFor(apkBytes, signingCert = remoteGithubRun21Cert)

        val res = ApkVerifier.verifyDownloadedApk(
            apkFile = apkFile,
            manifest = manifest,
            installedVersionCode = 2L,
            expectedPackageName = context.packageName,
            inspector = fakeInspector(
                apkCerts = setOf(localInstalledCert),
                installedCerts = setOf(localInstalledCert)
            )
        )
        assertTrue(res is ApkVerificationResult.Invalid)
        val invalid = res as ApkVerificationResult.Invalid
        assertEquals("MANIFEST_CERT_MISMATCH", invalid.errorCode)
        assertEquals(false, invalid.diagnostics.certificateMatches)
    }

    @Test
    fun `legitimate signing certificate rotation via Android signing history succeeds`() {
        val apkBytes = createMinimalApkBytes()
        val apkFile = File(UpdateDownloader.updatesDir(context.filesDir), "rotated.apk").apply { writeBytes(apkBytes) }
        val manifest = manifestFor(apkBytes, signingCert = rotatedNewCert)

        // Update APK is signed by rotatedNewCert with Android-verified history containing localInstalledCert
        val res = ApkVerifier.verifyDownloadedApk(
            apkFile = apkFile,
            manifest = manifest,
            installedVersionCode = 2L,
            expectedPackageName = context.packageName,
            inspector = fakeInspector(
                apkCerts = setOf(rotatedNewCert),
                apkHistory = setOf(localInstalledCert, rotatedNewCert),
                installedCerts = setOf(localInstalledCert),
                schemes = "v3"
            )
        )
        assertTrue("Expected Valid rotation result, got $res", res is ApkVerificationResult.Valid)
        val diag = (res as ApkVerificationResult.Valid).diagnostics
        assertEquals(true, diag.certificateMatches)
        assertEquals("v3", diag.signatureSchemesDetected)
    }

    @Test
    fun `unreadable update signature vs unreadable installed signature produce distinct error codes`() {
        val apkBytes = createMinimalApkBytes()
        val apkFile = File(UpdateDownloader.updatesDir(context.filesDir), "nosig.apk").apply { writeBytes(apkBytes) }
        val manifest = manifestFor(apkBytes)

        val updateMissing = ApkVerifier.verifyDownloadedApk(
            apkFile = apkFile,
            manifest = manifest,
            installedVersionCode = 2L,
            expectedPackageName = context.packageName,
            inspector = fakeInspector(apkCerts = emptySet(), installedCerts = setOf(localInstalledCert))
        )
        assertTrue(updateMissing is ApkVerificationResult.Invalid)
        assertEquals("UPDATE_SIGNATURE_UNREADABLE", (updateMissing as ApkVerificationResult.Invalid).errorCode)
        assertNull(updateMissing.diagnostics.certificateMatches)

        val installedMissing = ApkVerifier.verifyDownloadedApk(
            apkFile = apkFile,
            manifest = manifest,
            installedVersionCode = 2L,
            expectedPackageName = context.packageName,
            inspector = fakeInspector(apkCerts = setOf(localInstalledCert), installedCerts = emptySet())
        )
        assertTrue(installedMissing is ApkVerificationResult.Invalid)
        assertEquals("INSTALLED_SIGNATURE_UNREADABLE", (installedMissing as ApkVerificationResult.Invalid).errorCode)
    }

    @Test
    fun `invalid APK and ZIP entry count rules are enforced`() {
        val dir = UpdateDownloader.updatesDir(context.filesDir)
        val badApk = File(dir, "corrupt.apk").apply { writeBytes(ByteArray(128) { 0x11 }) }
        val badRes = ApkVerifier.verifyDownloadedApk(
            apkFile = badApk,
            manifest = manifestFor(badApk.readBytes()),
            installedVersionCode = 2L,
            expectedPackageName = context.packageName,
            inspector = fakeInspector()
        )
        assertTrue(badRes is ApkVerificationResult.Invalid)
        assertEquals("CORRUPTED_APK", (badRes as ApkVerificationResult.Invalid).errorCode)

        val zeroApkZip = File(dir, "zero.zip").apply {
            writeBytes(createZipBytes(mapOf("notes.txt" to "hello".toByteArray())))
        }
        assertEquals("NO_APK_IN_ZIP", (SafeZipExtractor.extractSingleApk(zeroApkZip, UpdateDownloader.extractedDir(context.filesDir)) as SafeExtractResult.Failure).errorCode)

        val validApk = createMinimalApkBytes()
        val twoApkZip = File(dir, "two.zip").apply {
            writeBytes(createZipBytes(mapOf("a.apk" to validApk, "b.apk" to validApk)))
        }
        assertEquals("MULTIPLE_APKS_IN_ZIP", (SafeZipExtractor.extractSingleApk(twoApkZip, UpdateDownloader.extractedDir(context.filesDir)) as SafeExtractResult.Failure).errorCode)

        val oneApkZip = File(dir, "one.zip").apply {
            writeBytes(createZipBytes(mapOf("QuizPilot-v1.2-c184ce8.apk" to validApk)))
        }
        assertTrue(SafeZipExtractor.extractSingleApk(oneApkZip, UpdateDownloader.extractedDir(context.filesDir)) is SafeExtractResult.Success)
    }

    @Test
    fun `AppUpdateManager reports pre-check warning and full signing diagnostics on mismatch`() = runBlocking {
        val apkBytes = createMinimalApkBytes()
        val zipBytes = createZipBytes(mapOf("QuizPilot-v1.2-c184ce8.apk" to apkBytes))
        val manifestJson = """
            {
              "status": "ready",
              "commit": "c184ce8892480d8c50afe9bad5a96e39da9d8ad6",
              "versionCode": 3,
              "versionName": "1.2",
              "artifactFormat": "zip",
              "apkFilename": "QuizPilot-v1.2-c184ce8.apk",
              "artifactUrl": "$trustedZipUrl",
              "zipSha256": "${sha256(zipBytes)}",
              "apkSha256": "${sha256(apkBytes)}",
              "signingCertificate": "$remoteGithubRun21Cert",
              "buildTimestamp": "2026-12-19T13:46:30Z",
              "changedFileCount": 15
            }
        """.trimIndent()
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData = when {
                url.contains("update-manifest.json") -> HttpResponseData(200, manifestJson)
                url.contains("/actions/runs") -> HttpResponseData(200, """{"workflow_runs":[]}""")
                url.contains("/commits?") -> HttpResponseData(200, """[{"sha":"c184ce8892480d8c50afe9bad5a96e39da9d8ad6"}]""")
                else -> HttpResponseData(200, """{"files":[]}""")
            }

            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData =
                HttpResponseData(404, "{}")
        }
        UpdateDownloader.testOverrideTransport = object : ApkStreamTransport {
            override fun openStream(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): DownloadStreamResponse =
                DownloadStreamResponse(200, zipBytes.size.toLong(), ByteArrayInputStream(zipBytes))
        }

        val mgr = AppUpdateManager(
            context = context,
            store = store,
            inspector = fakeInspector(
                apkCerts = setOf(remoteGithubRun21Cert),
                installedCerts = setOf(localInstalledCert)
            ),
            installedVersionCode = 2,
            installedVersionName = "1.1",
            installedSourceCommit = "111111111111"
        )

        val checkState = mgr.checkForUpdates(manual = true, offlineOnlyMode = false)
        assertEquals(localInstalledCert, checkState.installedCertSha256)
        assertEquals(remoteGithubRun21Cert, checkState.expectedCertSha256)
        assertEquals(false, checkState.certificateMatches)
        assertTrue(checkState.signingVerificationStatus.contains("WARNING"))
        assertTrue(checkState.verificationFailureReason.contains("8887a0e1"))

        val dlResult = mgr.downloadAndVerifyUpdate(checkState.availableManifest!!)
        assertTrue(dlResult is UpdateDownloadState.Failed)
        val after = mgr.uiState.value
        assertEquals(true, after.apkExtracted)
        assertEquals(true, after.packageIdsMatch)
        assertEquals(false, after.certificateMatches)
        assertEquals(localInstalledCert, after.installedCertSha256)
        assertEquals(remoteGithubRun21Cert, after.updateCertSha256)
        assertEquals(remoteGithubRun21Cert, after.expectedCertSha256)
        assertTrue(after.signingVerificationStatus.contains("FAILED (SIGNATURE_MISMATCH)"))
    }
}
