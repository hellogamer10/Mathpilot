package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.HistoryRepository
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
import com.example.updater.SourceChangeFilter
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
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppUpdateSystemTest {

    private lateinit var context: Context
    private lateinit var store: UpdateStateStore

    private val trustedApkUrl = "https://github.com/hellogamer10/QuizPilot/releases/download/build-v2-abcdef1/QuizPilot-v1.1-abcdef1.apk"
    private val validCert = "aa11bb22cc33dd44ee55ff6600112233445566778899aabbccddeeff00112233"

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

    private fun createMinimalApkBytes(): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(ByteArray(128) { 0x42 })
            zip.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun createManager(
        installedVersionCode: Int = 1,
        installedVersionName: String = "1.0",
        installedCommit: String = "1111111111111111111111111111111111111111",
        inspector: ApkArchiveInspector = fakeInspector()
    ) = AppUpdateManager(
        context = context,
        store = store,
        inspector = inspector,
        installedVersionCode = installedVersionCode,
        installedVersionName = installedVersionName,
        installedSourceCommit = installedCommit
    )

    private fun mockGitHubTransport(
        manifestJson: String,
        commitsJson: String,
        commitFilesBySha: Map<String, List<String>>
    ) {
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                return when {
                    url.contains("update-manifest.json") -> HttpResponseData(200, manifestJson)
                    url.contains("/commits?") -> HttpResponseData(200, commitsJson)
                    url.contains("/commits/") -> {
                        val sha = url.substringAfter("/commits/")
                        val files = commitFilesBySha[sha].orEmpty()
                        val filesJson = files.joinToString(",") { """{"filename":"$it"}""" }
                        HttpResponseData(200, """{"files":[$filesJson]}""")
                    }
                    else -> HttpResponseData(404, "{}")
                }
            }

            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData =
                HttpResponseData(404, "{}")
        }
    }

    @Test
    fun `1 and 7 - source change filter detects relevant files and ignores docs and unrelated assets`() {
        assertTrue(SourceChangeFilter.isRelevantPath("app/src/main/java/com/example/MainActivity.kt"))
        assertTrue(SourceChangeFilter.isRelevantPath("app/src/main/res/values/strings.xml"))
        assertTrue(SourceChangeFilter.isRelevantPath("app/src/main/res/drawable/ic_logo.png"))
        assertTrue(SourceChangeFilter.isRelevantPath("app/src/main/AndroidManifest.xml"))
        assertTrue(SourceChangeFilter.isRelevantPath("app/build.gradle.kts"))
        assertTrue(SourceChangeFilter.isRelevantPath("gradle/libs.versions.toml"))

        assertFalse(SourceChangeFilter.isRelevantPath("README.md"))
        assertFalse(SourceChangeFilter.isRelevantPath("docs/guide.md"))
        assertFalse(SourceChangeFilter.isRelevantPath("screenshots/banner.png"))
        assertFalse(SourceChangeFilter.isRelevantPath(".github/workflows/android-apk.yml"))
        assertFalse(SourceChangeFilter.isRelevantPath("update-manifest.json"))
        assertFalse(SourceChangeFilter.isRelevantPath("app/build/outputs/apk/debug/app-debug.apk"))
        assertFalse(SourceChangeFilter.isRelevantPath("notes/temp.tmp"))
        assertFalse(SourceChangeFilter.isRelevantPath("app/src/test/java/com/example/FooTest.kt"))

        assertTrue(SourceChangeFilter.isTrustedHttpsUrl(trustedApkUrl))
        assertFalse(SourceChangeFilter.isTrustedHttpsUrl("http://github.com/hellogamer10/QuizPilot/a.apk"))
        assertFalse(SourceChangeFilter.isTrustedHttpsUrl("https://evil.example.com/a.apk"))
    }

    @Test
    fun `1 and 2 - single source change and rapid multiple commits do not prompt until matching manifest is ready`() = runBlocking {
        val oldCommit = "1111111111111111111111111111111111111111"
        val midCommit = "2222222222222222222222222222222222222222"
        val tipCommit = "3333333333333333333333333333333333333333"
        val fakeSha = "a".repeat(64)

        mockGitHubTransport(
            manifestJson = """{"status":"ready","commit":"$oldCommit","versionCode":1,"versionName":"1.0","apkUrl":"$trustedApkUrl","sha256":"$fakeSha","buildTimestamp":"2026-12-19T10:00:00Z"}""",
            commitsJson = """[{"sha":"$tipCommit"},{"sha":"$midCommit"}]""",
            commitFilesBySha = mapOf(
                tipCommit to listOf("app/src/main/java/com/example/ui/HomeScreen.kt"),
                midCommit to listOf("app/src/main/java/com/example/math/MathEngine.kt")
            )
        )

        val mgr = createManager(installedVersionCode = 1, installedCommit = oldCommit)
        val state = mgr.checkForUpdates(manual = true, offlineOnlyMode = false)
        assertEquals(UpdateBuildStatus.BUILD_IN_PROGRESS, state.buildStatus)
        assertFalse(state.showUpdateDialog)
        assertNull(state.availableManifest)
        assertEquals(tipCommit, state.latestRelevantCommit)
        assertTrue(state.changedFilesSummary.contains("HomeScreen.kt"))
    }

    @Test
    fun `3 and 4 - unfinished building and failed builds never show update prompt`() = runBlocking {
        val mgr = createManager()
        val sha = "b".repeat(64)

        mockGitHubTransport(
            manifestJson = """{"status":"building","commit":"abcdef1234567890","versionCode":2,"versionName":"1.1","apkUrl":"$trustedApkUrl","sha256":"$sha","buildTimestamp":"2026-12-19T10:05:00Z"}""",
            commitsJson = "[]",
            commitFilesBySha = emptyMap()
        )
        val buildingState = mgr.checkForUpdates(manual = true, offlineOnlyMode = false)
        assertEquals(UpdateBuildStatus.BUILD_IN_PROGRESS, buildingState.buildStatus)
        assertFalse(buildingState.showUpdateDialog)

        mockGitHubTransport(
            manifestJson = """{"status":"failed","commit":"abcdef1234567890","versionCode":2,"versionName":"1.1","apkUrl":"$trustedApkUrl","sha256":"$sha","buildTimestamp":"2026-12-19T10:06:00Z"}""",
            commitsJson = "[]",
            commitFilesBySha = emptyMap()
        )
        val failedState = mgr.checkForUpdates(manual = true, offlineOnlyMode = false)
        assertEquals(UpdateBuildStatus.BUILD_FAILED, failedState.buildStatus)
        assertFalse(failedState.showUpdateDialog)
    }

    @Test
    fun `5 - successful ready build offers update and defers dialog while actively solving`() = runBlocking {
        val newCommit = "abcdef1234567890abcdef1234567890abcdef12"
        val sha = "c".repeat(64)
        mockGitHubTransport(
            manifestJson = """{"status":"ready","commit":"$newCommit","versionCode":2,"versionName":"1.1","apkUrl":"$trustedApkUrl","sha256":"$sha","buildTimestamp":"2026-12-19T10:15:00Z","changedFilesSummary":"1 source file changed: MainActivity.kt","description":"Verified build"}""",
            commitsJson = """[{"sha":"$newCommit"}]""",
            commitFilesBySha = mapOf(newCommit to listOf("app/src/main/java/com/example/MainActivity.kt"))
        )

        val mgr = createManager(installedVersionCode = 1, installedCommit = "1111111111111111111111111111111111111111")
        // Active solving -> dialog deferred
        val duringSolve = mgr.checkForUpdates(manual = true, offlineOnlyMode = false, isActivelySolving = true)
        assertEquals(UpdateBuildStatus.UPDATE_AVAILABLE, duringSolve.buildStatus)
        assertFalse(duringSolve.showUpdateDialog)
        assertNotNull(duringSolve.availableManifest)

        // Solving finishes -> dialog appears automatically
        mgr.onActiveSolvingStateChanged(isSolving = false)
        assertTrue(mgr.uiState.value.showUpdateDialog)
    }

    @Test
    fun `6 and 7 - unchanged repository and documentation-only change remain UP_TO_DATE`() = runBlocking {
        val sameCommit = "1111111111111111111111111111111111111111"
        val docCommit = "9999999999999999999999999999999999999999"
        val sha = "d".repeat(64)
        mockGitHubTransport(
            manifestJson = """{"status":"ready","commit":"$sameCommit","versionCode":1,"versionName":"1.0","apkUrl":"$trustedApkUrl","sha256":"$sha","buildTimestamp":"2026-12-19T10:00:00Z"}""",
            commitsJson = """[{"sha":"$docCommit"}]""",
            commitFilesBySha = mapOf(docCommit to listOf("README.md", "docs/notes.md"))
        )

        val mgr = createManager(installedVersionCode = 1, installedCommit = sameCommit)
        val state = mgr.checkForUpdates(manual = true, offlineOnlyMode = false)
        assertEquals(UpdateBuildStatus.UP_TO_DATE, state.buildStatus)
        assertFalse(state.showUpdateDialog)
        assertTrue(state.statusDetail.contains("Documentation-only", ignoreCase = true))
    }

    @Test
    fun `8 9 10 - corrupted APK, mismatched checksum, and mismatched signing cert are rejected`() {
        val dir = UpdateDownloader.updatesDir(context.filesDir)

        // 8. Corrupted (non-ZIP) APK even if SHA-256 matches
        val garbage = ByteArray(256) { 0x7F }
        val garbageFile = File(dir, "corrupt.apk").apply { writeBytes(garbage) }
        val corruptManifest = UpdateManifest("ready", "abc1234", 2, "1.1", trustedApkUrl, sha256(garbage), "2026-12-19T10:00:00Z")
        val corruptRes = ApkVerifier.verifyDownloadedApk(garbageFile, corruptManifest, 1, context.packageName, fakeInspector())
        assertTrue(corruptRes is ApkVerificationResult.Invalid)
        assertEquals("CORRUPTED_APK", (corruptRes as ApkVerificationResult.Invalid).errorCode)

        // 9. Mismatched SHA-256 checksum
        val validApk = createMinimalApkBytes()
        val validFile = File(dir, "good.apk").apply { writeBytes(validApk) }
        val badShaManifest = corruptManifest.copy(sha256 = "0".repeat(64))
        val badShaRes = ApkVerifier.verifyDownloadedApk(validFile, badShaManifest, 1, context.packageName, fakeInspector())
        assertTrue(badShaRes is ApkVerificationResult.Invalid)
        assertEquals("CHECKSUM_MISMATCH", (badShaRes as ApkVerificationResult.Invalid).errorCode)

        // 10. Mismatched signing certificate
        val goodManifest = corruptManifest.copy(sha256 = sha256(validApk))
        val badCertInspector = fakeInspector(apkCerts = setOf("deadbeef".repeat(8)))
        val badCertRes = ApkVerifier.verifyDownloadedApk(validFile, goodManifest, 1, context.packageName, badCertInspector)
        assertTrue(badCertRes is ApkVerificationResult.Invalid)
        assertEquals("SIGNATURE_MISMATCH", (badCertRes as ApkVerificationResult.Invalid).errorCode)
    }

    @Test
    fun `11 - interrupted download cleans partial file and reports interrupted failure`() = runBlocking {
        val manifest = UpdateManifest("ready", "abcdef1", 2, "1.1", trustedApkUrl, "a".repeat(64), "2026-12-19T10:00:00Z")
        UpdateDownloader.testOverrideTransport = object : ApkStreamTransport {
            override fun openStream(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): DownloadStreamResponse {
                val failingStream = object : InputStream() {
                    private var count = 0
                    override fun read(): Int {
                        if (count++ >= 10) throw IOException("Connection reset by peer")
                        return 0x50
                    }
                }
                return DownloadStreamResponse(200, 1000L, failingStream)
            }
        }

        val mgr = createManager()
        val dlState = mgr.downloadAndVerifyUpdate(manifest)
        assertTrue(dlState is UpdateDownloadState.Failed)
        assertTrue((dlState as UpdateDownloadState.Failed).isInterrupted)
        val dir = UpdateDownloader.updatesDir(context.filesDir)
        assertFalse(File(dir, UpdateDownloader.PARTIAL_APK_NAME).exists())
        assertFalse(File(dir, UpdateDownloader.PENDING_APK_NAME).exists())
    }

    @Test
    fun `12 - successful download and verification prepares installer target cleanly`() = runBlocking {
        val apkBytes = createMinimalApkBytes()
        val manifest = UpdateManifest(
            status = "ready",
            commit = "abcdef1234567890abcdef1234567890abcdef12",
            versionCode = 2,
            versionName = "1.1",
            apkUrl = trustedApkUrl,
            sha256 = sha256(apkBytes),
            buildTimestamp = "2026-12-19T10:20:00Z"
        )
        UpdateDownloader.testOverrideTransport = object : ApkStreamTransport {
            override fun openStream(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): DownloadStreamResponse =
                DownloadStreamResponse(200, apkBytes.size.toLong(), ByteArrayInputStream(apkBytes))
        }

        val mgr = createManager(installedVersionCode = 1, inspector = fakeInspector(versionCode = 2L, versionName = "1.1"))
        val res = mgr.downloadAndVerifyUpdate(manifest)
        assertTrue(
            res is UpdateDownloadState.ReadyToInstall || res is UpdateDownloadState.PermissionRequired
        )
        assertEquals(2, store.pendingTargetVersionCode)
        assertEquals(manifest.commit, store.pendingTargetCommit)
    }

    @Test
    fun `13 - failed startup verification preserves diagnostic files and skips cleanup`() {
        val dir = UpdateDownloader.updatesDir(context.filesDir)
        val tempApk = File(dir, UpdateDownloader.PENDING_APK_NAME).apply { writeText("temp-apk") }
        store.pendingTargetVersionCode = 2
        store.pendingTargetCommit = "abcdef1"

        val outcome = PostUpdateVerifier.verifyAndCleanupIfHealthy(
            filesDir = context.filesDir,
            store = store,
            installedVersionCode = 2,
            installedSourceCommit = "abcdef1",
            healthChecks = PostUpdateHealthChecks(
                databaseAccessible = false,
                apiSettingsAccessible = true,
                coreUiAndOverlayInitialized = true
            )
        )

        assertEquals(PostUpdateVerificationStatus.FAILED, outcome.status)
        assertFalse(outcome.ranCleanup)
        assertTrue(tempApk.exists())
        val diagFiles = UpdateDownloader.diagnosticsDir(context.filesDir).listFiles().orEmpty()
        assertTrue(diagFiles.isNotEmpty())
    }

    @Test
    fun `14 and 15 - post-update pass cleans temp updater files only and preserves DB, keys, and fresh data`() = runBlocking {
        // Seed real user data in DB and SecureKeyStore
        val historyRepo = HistoryRepository(context)
        historyRepo.saveSolution(
            MathSolveResult.Success(
                rawInput = "2+2",
                interpretedExpression = "2+2",
                answer = "4",
                steps = listOf("2+2=4")
            )
        )
        val keyStore = SecureKeyStore(context)
        keyStore.saveKey(com.example.knowledge.AiProviderId.GEMINI, "AIzaSyPreserveMe1234567890")

        // Seed updater temp files + expired diagnostic + fresh diagnostic
        val dir = UpdateDownloader.updatesDir(context.filesDir)
        val tempApk = File(dir, UpdateDownloader.PENDING_APK_NAME).apply { writeText("apk") }
        val partFile = File(dir, UpdateDownloader.PARTIAL_APK_NAME).apply { writeText("part") }
        val tmpFile = File(dir, "stale.tmp").apply { writeText("tmp") }
        val diagDir = UpdateDownloader.diagnosticsDir(context.filesDir)
        val now = System.currentTimeMillis()
        val oldDiag = File(diagDir, "old.txt").apply {
            writeText("expired")
            setLastModified(now - UpdateConfig.DIAGNOSTIC_RETENTION_MS - 10_000L)
        }
        val freshDiag = File(diagDir, "fresh.txt").apply {
            writeText("recent")
            setLastModified(now - 60_000L)
        }

        store.pendingTargetVersionCode = 2
        store.pendingTargetCommit = "abcdef1"

        val outcome = PostUpdateVerifier.verifyAndCleanupIfHealthy(
            filesDir = context.filesDir,
            store = store,
            installedVersionCode = 2,
            installedSourceCommit = "abcdef1",
            healthChecks = PostUpdateHealthChecks(
                databaseAccessible = historyRepo.isDatabaseAccessible(),
                apiSettingsAccessible = keyStore.hasKey(com.example.knowledge.AiProviderId.GEMINI),
                coreUiAndOverlayInitialized = true
            ),
            nowMillis = now
        )

        assertEquals(PostUpdateVerificationStatus.PASSED, outcome.status)
        assertTrue(outcome.ranCleanup)
        // Updater temporary files & expired diagnostics cleaned
        assertFalse(tempApk.exists())
        assertFalse(partFile.exists())
        assertFalse(tmpFile.exists())
        assertFalse(oldDiag.exists())
        assertTrue(freshDiag.exists())
        // User DB & API keys untouched
        assertTrue(historyRepo.isDatabaseAccessible())
        assertTrue(keyStore.hasKey(com.example.knowledge.AiProviderId.GEMINI))
    }

    @Test
    fun `offline mode performs zero network requests during update check`() = runBlocking {
        HttpClientGateway.resetRequestCounter()
        val mgr = createManager()
        val state = mgr.checkForUpdates(manual = true, offlineOnlyMode = true)
        assertEquals(UpdateBuildStatus.OFFLINE_SKIPPED, state.buildStatus)
        assertEquals(0, HttpClientGateway.networkRequestCounter.get())
    }
}
