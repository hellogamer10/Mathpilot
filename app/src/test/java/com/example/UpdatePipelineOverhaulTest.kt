package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.HistoryRepository
import com.example.knowledge.AiProviderId
import com.example.knowledge.HttpClientGateway
import com.example.knowledge.HttpResponseData
import com.example.knowledge.HttpTransport
import com.example.knowledge.NetworkConnectivityMonitor
import com.example.math.MathSolveResult
import com.example.security.SecureKeyStore
import com.example.updater.ApkArchiveInspector
import com.example.updater.ApkStreamTransport
import com.example.updater.ApkVerificationResult
import com.example.updater.ApkVerifier
import com.example.updater.AppUpdateManager
import com.example.updater.DownloadStreamResponse
import com.example.updater.InspectedApkInfo
import com.example.updater.PostUpdateHealthChecks
import com.example.updater.PostUpdateVerificationStatus
import com.example.updater.PostUpdateVerifier
import com.example.updater.SafeExtractResult
import com.example.updater.SafeZipExtractor
import com.example.updater.UpdateBuildStatus
import com.example.updater.UpdateConfig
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

/**
 * 17 regression tests covering the exact observed QuizPilot updater bug:
 * - Installed version: v1.0 (1)
 * - Installed commit: c24484e9998e
 * - Latest source commit: 61d30b6f7077
 * - Changed files: 19
 * And complete ZIP-based single-APK artifact download, verification, extraction,
 * diagnostics, data preservation, post-update verification, and cleanup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UpdatePipelineOverhaulTest {

    private lateinit var context: Context
    private lateinit var store: UpdateStateStore

    private val installedShort = "c24484e9998e"
    private val installedFull = "c24484e9998ef1ffeca1e35df5e517036ce49ba9"
    private val latestShort = "61d30b6f7077"
    private val latestFull = "61d30b6f7077aa11bb22cc33dd44ee55ff667788"
    private val trustedZipUrl = "https://github.com/hellogamer10/QuizPilot/releases/download/build-v2-61d30b6/QuizPilot-v1.1-61d30b6.zip"
    private val validCert = "aa11bb22cc33dd44ee55ff6600112233445566778899aabbccddeeff00112233"

    private val nineteenChangedFiles = (1..19).map { idx ->
        "app/src/main/java/com/example/updater/ChangedFile$idx.kt"
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(UpdateStateStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, UpdateDownloader.UPDATES_DIR_NAME).deleteRecursively()
        store = UpdateStateStore(context)
        HttpClientGateway.resetRequestCounter()
        NetworkConnectivityMonitor.testOverrideConnected = true
    }

    @After
    fun tearDown() {
        HttpClientGateway.testOverrideTransport = null
        UpdateDownloader.testOverrideTransport = null
        NetworkConnectivityMonitor.testOverrideConnected = null
    }

    private fun fakeInspector(
        pkg: String = context.packageName,
        versionCode: Long = 2L,
        versionName: String = "1.1",
        apkCerts: Set<String> = setOf(validCert),
        installedCerts: Set<String> = setOf(validCert)
    ) = object : ApkArchiveInspector {
        override fun inspectApk(apkFile: File): InspectedApkInfo =
            InspectedApkInfo(pkg, versionCode, versionName, apkCerts)

        override fun getInstalledSigningCertSha256Set(): Set<String> = installedCerts
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun createValidApkBytes(payloadSize: Int = 256): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(ByteArray(payloadSize) { 0x41 })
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

    private fun createManager(
        installedVersionCode: Int = 1,
        installedVersionName: String = "1.0",
        installedCommit: String = installedShort,
        inspector: ApkArchiveInspector = fakeInspector()
    ) = AppUpdateManager(
        context = context,
        store = store,
        inspector = inspector,
        installedVersionCode = installedVersionCode,
        installedVersionName = installedVersionName,
        installedSourceCommit = installedCommit
    )

    private fun compareJson(files: List<String>): String {
        val json = files.joinToString(",") { """{"filename":"$it"}""" }
        return """{"files":[$json]}"""
    }

    private fun mockGitHub(
        manifestJson: String,
        latestCommitSha: String = latestFull,
        compareFiles: List<String> = nineteenChangedFiles,
        actionsRunsJson: String = """{"workflow_runs":[]}""",
        compareStatusCode: Int = 200
    ) {
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                return when {
                    url.contains("update-manifest.json") -> HttpResponseData(200, manifestJson)
                    url.contains("/actions/runs") -> HttpResponseData(200, actionsRunsJson)
                    url.contains("/compare/") -> HttpResponseData(compareStatusCode, compareJson(compareFiles))
                    url.contains("/commits?") -> HttpResponseData(200, """[{"sha":"$latestCommitSha"}]""")
                    url.contains("/commits/") -> HttpResponseData(200, compareJson(compareFiles))
                    else -> HttpResponseData(404, "{}")
                }
            }

            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData =
                HttpResponseData(404, "{}")
        }
    }

    private fun staleV1ManifestJson(): String = """
        {
          "status": "ready",
          "commit": "$installedFull",
          "versionCode": 1,
          "versionName": "1.0",
          "apkUrl": "https://github.com/hellogamer10/QuizPilot/releases/download/build-v1-c24484e/QuizPilot-v1.0-c24484e.apk",
          "sha256": "${"a".repeat(64)}",
          "buildTimestamp": "2026-12-19T10:43:34Z",
          "changedFilesSummary": "1 source file(s) changed: .github/workflows/android-apk.yml"
        }
    """.trimIndent()

    private fun readyZipManifest(
        zipBytes: ByteArray,
        apkBytes: ByteArray,
        apkFilename: String = "QuizPilot-v1.1-61d30b6.apk",
        cert: String = validCert,
        versionCode: Int = 2,
        commit: String = latestFull
    ): UpdateManifest = UpdateManifest(
        status = "ready",
        commit = commit,
        versionCode = versionCode,
        versionName = "1.1",
        buildTimestamp = "2026-12-19T12:00:00Z",
        changedFilesSummary = "19 source files changed",
        description = "Verified ZIP release",
        artifactFormat = "zip",
        apkFilename = apkFilename,
        artifactUrl = trustedZipUrl,
        zipSha256 = sha256(zipBytes),
        apkSha256 = sha256(apkBytes),
        signingCertificate = cert,
        changedFileCount = 19
    )

    // 1. Source changes detected, no build yet (reproduces exact reported bug!)
    @Test
    fun `01 - source changes detected with 19 files and no build yet never says Up to date`() = runBlocking {
        mockGitHub(manifestJson = staleV1ManifestJson(), latestCommitSha = latestFull, compareFiles = nineteenChangedFiles)
        val mgr = createManager(installedCommit = installedShort)
        val state = mgr.checkForUpdates(manual = true, offlineOnlyMode = false)

        assertEquals(UpdateBuildStatus.SOURCE_CHANGES_DETECTED, state.buildStatus)
        assertTrue(state.statusDetail.contains("Source changes detected — waiting for build.", ignoreCase = true))
        assertEquals(latestFull, state.latestSourceCommit)
        assertEquals(installedFull, state.latestBuiltCommit)
        assertEquals(19, state.changedFileCount)
        assertFalse(state.showUpdateDialog)
        assertNull(state.availableManifest)
        assertTrue(state.promptDecisionReason.contains(latestShort))
    }

    // 2. Build running
    @Test
    fun `02 - GitHub Actions running build shows BUILDING status`() = runBlocking {
        val runsJson = """
            {"workflow_runs":[{"status":"in_progress","conclusion":null,"head_sha":"$latestFull","run_number":42,"display_title":"Build & Publish","html_url":"https://github.com/hellogamer10/QuizPilot/actions/runs/42"}]}
        """.trimIndent()
        mockGitHub(manifestJson = staleV1ManifestJson(), actionsRunsJson = runsJson)
        val state = createManager().checkForUpdates(manual = true, offlineOnlyMode = false)

        assertEquals(UpdateBuildStatus.BUILDING, state.buildStatus)
        assertTrue(state.githubBuildStatus.contains("in_progress"))
        assertFalse(state.showUpdateDialog)
    }

    // 3. Build failed
    @Test
    fun `03 - GitHub Actions failed build shows BUILD_FAILED with error info`() = runBlocking {
        val runsJson = """
            {"workflow_runs":[{"status":"completed","conclusion":"failure","head_sha":"$latestFull","run_number":43,"display_title":"Build & Publish","html_url":"https://github.com/hellogamer10/QuizPilot/actions/runs/43"}]}
        """.trimIndent()
        mockGitHub(manifestJson = staleV1ManifestJson(), actionsRunsJson = runsJson)
        val state = createManager().checkForUpdates(manual = true, offlineOnlyMode = false)

        assertEquals(UpdateBuildStatus.BUILD_FAILED, state.buildStatus)
        assertTrue(state.buildErrorDetail.contains("failure"))
        assertFalse(state.showUpdateDialog)
    }

    // 4. Build completed successfully
    @Test
    fun `04 - completed verified ZIP build marks UPDATE_AVAILABLE and BUILD_READY diagnostics`() = runBlocking {
        val manifestJson = """
            {
              "status": "ready",
              "commit": "$latestFull",
              "versionCode": 2,
              "versionName": "1.1",
              "artifactFormat": "zip",
              "apkFilename": "QuizPilot-v1.1-61d30b6.apk",
              "artifactUrl": "$trustedZipUrl",
              "zipSha256": "${"b".repeat(64)}",
              "apkSha256": "${"c".repeat(64)}",
              "signingCertificate": "$validCert",
              "buildTimestamp": "2026-12-19T12:00:00Z",
              "changedFileCount": 19,
              "changedFilesSummary": "19 source files changed",
              "description": "Verified ZIP build for 61d30b6f7077"
            }
        """.trimIndent()
        val runsJson = """
            {"workflow_runs":[{"status":"completed","conclusion":"success","head_sha":"$latestFull","run_number":44,"display_title":"Build & Publish"}]}
        """.trimIndent()
        mockGitHub(manifestJson = manifestJson, actionsRunsJson = runsJson)
        val state = createManager().checkForUpdates(manual = true, offlineOnlyMode = false)

        assertEquals(UpdateBuildStatus.UPDATE_AVAILABLE, state.buildStatus)
        assertEquals("Success", state.githubBuildStatus)
        assertEquals("ZIP (single APK)", state.artifactFormat)
        assertEquals(2, state.availableVersionCode)
        assertTrue(state.apkAvailable)
        assertTrue(state.showUpdateDialog)
        assertNotNull(state.availableManifest)
    }

    // 5. ZIP artifact containing exactly one APK
    @Test
    fun `05 - ZIP artifact containing exactly one APK extracts cleanly`() {
        val apkBytes = createValidApkBytes()
        val zipFile = File(UpdateDownloader.updatesDir(context.filesDir), "single.zip").apply {
            writeBytes(createZipBytes(mapOf("nested/QuizPilot-v1.1.apk" to apkBytes)))
        }
        val res = SafeZipExtractor.extractSingleApk(zipFile, UpdateDownloader.extractedDir(context.filesDir))
        assertTrue(res is SafeExtractResult.Success)
        val success = res as SafeExtractResult.Success
        assertEquals("QuizPilot-v1.1.apk", success.entryName)
        assertTrue(success.apkFile.exists())
        assertEquals(apkBytes.size.toLong(), success.sizeBytes)
    }

    // 6. ZIP checksum verification
    @Test
    fun `06 - ZIP checksum mismatch rejects archive before extraction`() {
        val zipBytes = createZipBytes(mapOf("QuizPilot-v1.1.apk" to createValidApkBytes()))
        val zipFile = File(UpdateDownloader.updatesDir(context.filesDir), "chk.zip").apply { writeBytes(zipBytes) }
        assertNull(ApkVerifier.verifyZipChecksum(zipFile, sha256(zipBytes)))
        val fail = ApkVerifier.verifyZipChecksum(zipFile, "0".repeat(64))
        assertNotNull(fail)
        assertEquals("ZIP_CHECKSUM_MISMATCH", fail!!.errorCode)
    }

    // 7. Safe APK extraction (Zip Slip protection)
    @Test
    fun `07 - safe extraction rejects Zip Slip path traversal entries`() {
        val evilZipBytes = createZipBytes(mapOf("../evil/QuizPilot.apk" to createValidApkBytes()))
        val zipFile = File(UpdateDownloader.updatesDir(context.filesDir), "evil.zip").apply { writeBytes(evilZipBytes) }
        val res = SafeZipExtractor.extractSingleApk(zipFile, UpdateDownloader.extractedDir(context.filesDir))
        assertTrue(res is SafeExtractResult.Failure)
        assertEquals("UNSAFE_ZIP_ENTRY", (res as SafeExtractResult.Failure).errorCode)
    }

    // 8. Missing APK inside ZIP
    @Test
    fun `08 - ZIP with zero APKs is rejected`() {
        val zipBytes = createZipBytes(mapOf("README.txt" to "hello".toByteArray()))
        val zipFile = File(UpdateDownloader.updatesDir(context.filesDir), "empty.zip").apply { writeBytes(zipBytes) }
        val res = SafeZipExtractor.extractSingleApk(zipFile, UpdateDownloader.extractedDir(context.filesDir))
        assertTrue(res is SafeExtractResult.Failure)
        assertEquals("NO_APK_IN_ZIP", (res as SafeExtractResult.Failure).errorCode)
    }

    // 9. Multiple APKs inside ZIP
    @Test
    fun `09 - ZIP with multiple APKs is rejected`() {
        val apkBytes = createValidApkBytes()
        val zipBytes = createZipBytes(mapOf("app-one.apk" to apkBytes, "app-two.apk" to apkBytes))
        val zipFile = File(UpdateDownloader.updatesDir(context.filesDir), "multi.zip").apply { writeBytes(zipBytes) }
        val res = SafeZipExtractor.extractSingleApk(zipFile, UpdateDownloader.extractedDir(context.filesDir))
        assertTrue(res is SafeExtractResult.Failure)
        assertEquals("MULTIPLE_APKS_IN_ZIP", (res as SafeExtractResult.Failure).errorCode)
    }

    // 10. Corrupted ZIP
    @Test
    fun `10 - corrupted ZIP archive is rejected`() {
        val zipFile = File(UpdateDownloader.updatesDir(context.filesDir), "bad.zip").apply {
            writeBytes(ByteArray(128) { 0x55 })
        }
        val res = SafeZipExtractor.extractSingleApk(zipFile, UpdateDownloader.extractedDir(context.filesDir))
        assertTrue(res is SafeExtractResult.Failure)
        assertEquals("CORRUPTED_ZIP", (res as SafeExtractResult.Failure).errorCode)
    }

    // 11. Corrupted extracted APK
    @Test
    fun `11 - ZIP containing corrupted APK without AndroidManifest is rejected`() {
        val zipBytes = createZipBytes(mapOf("QuizPilot-v1.1.apk" to ByteArray(256) { 0x33 }))
        val zipFile = File(UpdateDownloader.updatesDir(context.filesDir), "corrupt_inner.zip").apply { writeBytes(zipBytes) }
        val res = SafeZipExtractor.extractSingleApk(zipFile, UpdateDownloader.extractedDir(context.filesDir))
        assertTrue(res is SafeExtractResult.Failure)
        assertEquals("CORRUPTED_APK", (res as SafeExtractResult.Failure).errorCode)
    }

    // 12. APK signing mismatch
    @Test
    fun `12 - signing certificate mismatch against manifest or installed app rejects update`() = runBlocking {
        val apkBytes = createValidApkBytes()
        val zipBytes = createZipBytes(mapOf("QuizPilot-v1.1-61d30b6.apk" to apkBytes))
        val manifest = readyZipManifest(zipBytes, apkBytes, cert = "deadbeef".repeat(8))
        UpdateDownloader.testOverrideTransport = object : ApkStreamTransport {
            override fun openStream(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): DownloadStreamResponse =
                DownloadStreamResponse(200, zipBytes.size.toLong(), ByteArrayInputStream(zipBytes))
        }
        val mgr = createManager(inspector = fakeInspector(versionCode = 2L))
        val result = mgr.downloadAndVerifyUpdate(manifest)
        assertTrue(result is UpdateDownloadState.Failed)
        assertTrue(mgr.uiState.value.signingVerificationStatus.contains("FAILED"))
        assertFalse(File(UpdateDownloader.updatesDir(context.filesDir), UpdateDownloader.PENDING_ZIP_NAME).exists())
    }

    // 13. Successful update notification (dialog fields + non-interrupting behavior)
    @Test
    fun `13 - update dialog defers while solving and appears with verified metadata afterward`() = runBlocking {
        val apkBytes = createValidApkBytes()
        val zipBytes = createZipBytes(mapOf("QuizPilot-v1.1-61d30b6.apk" to apkBytes))
        val manifestJson = """
            {
              "status": "ready",
              "commit": "$latestFull",
              "versionCode": 2,
              "versionName": "1.1",
              "artifactFormat": "zip",
              "apkFilename": "QuizPilot-v1.1-61d30b6.apk",
              "artifactUrl": "$trustedZipUrl",
              "zipSha256": "${sha256(zipBytes)}",
              "apkSha256": "${sha256(apkBytes)}",
              "signingCertificate": "$validCert",
              "buildTimestamp": "2026-12-19T12:00:00Z",
              "changedFileCount": 19,
              "changedFilesSummary": "19 source files changed"
            }
        """.trimIndent()
        mockGitHub(manifestJson = manifestJson)
        val mgr = createManager()
        val duringSolve = mgr.checkForUpdates(manual = true, offlineOnlyMode = false, isActivelySolving = true)
        assertEquals(UpdateBuildStatus.UPDATE_AVAILABLE, duringSolve.buildStatus)
        assertFalse(duringSolve.showUpdateDialog)
        assertEquals(19, duringSolve.changedFileCount)

        mgr.onActiveSolvingStateChanged(isSolving = false)
        assertTrue(mgr.uiState.value.showUpdateDialog)
    }

    // 14. Successful download, ZIP extraction, verification, and refusal to install ZIP directly
    @Test
    fun `14 - full ZIP download and extraction prepares APK and refuses launching ZIP directly`() = runBlocking {
        val apkBytes = createValidApkBytes()
        val zipBytes = createZipBytes(mapOf("QuizPilot-v1.1-61d30b6.apk" to apkBytes))
        val manifest = readyZipManifest(zipBytes, apkBytes)
        UpdateDownloader.testOverrideTransport = object : ApkStreamTransport {
            override fun openStream(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): DownloadStreamResponse =
                DownloadStreamResponse(200, zipBytes.size.toLong(), ByteArrayInputStream(zipBytes))
        }
        val mgr = createManager(inspector = fakeInspector(versionCode = 2L))
        val result = mgr.downloadAndVerifyUpdate(manifest)
        val apkPath = when (result) {
            is UpdateDownloadState.ReadyToInstall -> result.apkPath
            is UpdateDownloadState.PermissionRequired -> result.apkPath
            else -> ""
        }
        assertTrue("Expected extracted APK path, got $result", apkPath.endsWith(".apk"))
        assertTrue(File(apkPath).exists())
        assertEquals(UpdateBuildStatus.INSTALL_READY, mgr.uiState.value.buildStatus)
        assertEquals("Verified (ZIP + APK SHA-256)", mgr.uiState.value.checksumVerificationStatus)
        assertEquals(2, store.pendingTargetVersionCode)
        assertEquals(latestFull, store.pendingTargetCommit)

        // Never allow passing the ZIP file itself to Android PackageInstaller
        assertFalse(mgr.launchSystemInstaller(File(UpdateDownloader.updatesDir(context.filesDir), UpdateDownloader.PENDING_ZIP_NAME).absolutePath))
    }

    // 15. Application data preservation
    @Test
    fun `15 - update pipeline preserves database history, API keys, and settings`() = runBlocking {
        val historyRepo = HistoryRepository(context)
        historyRepo.saveSolution(
            MathSolveResult.Success(
                rawInput = "5*5",
                interpretedExpression = "5*5",
                answer = "25",
                steps = listOf("5*5=25")
            )
        )
        val keyStore = SecureKeyStore(context)
        keyStore.saveKey(AiProviderId.GEMINI, "AIzaSyKeepSafeKey987654321")

        val outcome = PostUpdateVerifier.verifyAndCleanupIfHealthy(
            filesDir = context.filesDir,
            store = store.apply {
                pendingTargetVersionCode = 2
                pendingTargetCommit = latestShort
            },
            installedVersionCode = 2,
            installedSourceCommit = latestFull,
            healthChecks = PostUpdateHealthChecks(
                databaseAccessible = historyRepo.isDatabaseAccessible(),
                apiSettingsAccessible = keyStore.hasKey(AiProviderId.GEMINI),
                coreUiAndOverlayInitialized = true
            )
        )
        assertEquals(PostUpdateVerificationStatus.PASSED, outcome.status)
        assertTrue(historyRepo.isDatabaseAccessible())
        assertTrue(keyStore.hasKey(AiProviderId.GEMINI))
    }

    // 16. Post-update verification failure preserves diagnostics and temp files
    @Test
    fun `16 - failed post-update verification preserves ZIP, extracted APK, and diagnostics`() {
        val updatesDir = UpdateDownloader.updatesDir(context.filesDir)
        val zipFile = File(updatesDir, UpdateDownloader.PENDING_ZIP_NAME).apply { writeText("zip-data") }
        val extractedApk = File(UpdateDownloader.extractedDir(context.filesDir), "QuizPilot-v1.1.apk").apply { writeText("apk-data") }
        store.pendingTargetVersionCode = 2
        store.pendingTargetCommit = latestFull

        val outcome = PostUpdateVerifier.verifyAndCleanupIfHealthy(
            filesDir = context.filesDir,
            store = store,
            installedVersionCode = 2,
            installedSourceCommit = latestShort,
            healthChecks = PostUpdateHealthChecks(
                databaseAccessible = false,
                apiSettingsAccessible = true,
                coreUiAndOverlayInitialized = true
            )
        )
        assertEquals(PostUpdateVerificationStatus.FAILED, outcome.status)
        assertFalse(outcome.ranCleanup)
        assertTrue(zipFile.exists())
        assertTrue(extractedApk.exists())
        assertTrue(UpdateDownloader.diagnosticsDir(context.filesDir).listFiles().orEmpty().isNotEmpty())
    }

    // 17. Temporary ZIP and extracted APK cleanup after verified update
    @Test
    fun `17 - successful post-update verification deletes ZIP, extracted APK, partials, and expired diagnostics`() {
        val updatesDir = UpdateDownloader.updatesDir(context.filesDir)
        val zipFile = File(updatesDir, UpdateDownloader.PENDING_ZIP_NAME).apply { writeText("zip-data") }
        val partZip = File(updatesDir, UpdateDownloader.PARTIAL_ZIP_NAME).apply { writeText("part-zip") }
        val extractDir = UpdateDownloader.extractedDir(context.filesDir)
        val extractedApk = File(extractDir, "QuizPilot-v1.1.apk").apply { writeText("apk-data") }
        val now = System.currentTimeMillis()
        val oldDiag = File(UpdateDownloader.diagnosticsDir(context.filesDir), "expired.txt").apply {
            writeText("old")
            setLastModified(now - UpdateConfig.DIAGNOSTIC_RETENTION_MS - 60_000L)
        }
        val freshDiag = File(UpdateDownloader.diagnosticsDir(context.filesDir), "fresh.txt").apply {
            writeText("new")
            setLastModified(now - 5_000L)
        }

        store.pendingTargetVersionCode = 2
        store.pendingTargetCommit = latestShort

        val outcome = PostUpdateVerifier.verifyAndCleanupIfHealthy(
            filesDir = context.filesDir,
            store = store,
            installedVersionCode = 2,
            installedSourceCommit = latestFull,
            healthChecks = PostUpdateHealthChecks(true, true, true),
            nowMillis = now
        )
        assertEquals(PostUpdateVerificationStatus.PASSED, outcome.status)
        assertTrue(outcome.ranCleanup)
        assertFalse(zipFile.exists())
        assertFalse(partZip.exists())
        assertFalse(extractedApk.exists())
        assertFalse(extractDir.exists())
        assertFalse(oldDiag.exists())
        assertTrue(freshDiag.exists())
    }
}
