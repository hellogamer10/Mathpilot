package com.example

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.data.HistoryRepository
import com.example.math.MathEngine
import com.example.math.MathSolveResult
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import android.graphics.Rect
import com.example.math.MathCandidateExtractor
import com.example.math.ProblemSource
import com.example.scanner.AnswerOptionFinder
import com.example.scanner.FrameOcrProcessor
import com.example.scanner.OcrBoxedText
import com.example.scanner.ScannerSessionRepository
import com.example.scanner.ScannerStatus

import com.example.knowledge.NetworkConnectivityMonitor
import org.junit.After
import org.junit.Before

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36]) // Keep pinned to 36; Robolectric 4.16.1 does not support API 37
class ExampleRobolectricTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<MainActivity>()

    @Before
    fun setUpNetworkOverride() {
        NetworkConnectivityMonitor.testOverrideConnected = true
    }

    @After
    fun tearDownNetworkOverride() {
        NetworkConnectivityMonitor.testOverrideConnected = null
    }

    @Test
    fun `app name and manifest permissions and FGS configuration are valid`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("QuizPilot", context.getString(R.string.app_name))

        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS or PackageManager.GET_SERVICES
        )
        val perms = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertTrue(perms.contains(Manifest.permission.FOREGROUND_SERVICE))
        assertTrue(perms.contains(Manifest.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION))
        assertTrue(perms.contains(Manifest.permission.SYSTEM_ALERT_WINDOW))
        assertTrue(perms.contains(Manifest.permission.POST_NOTIFICATIONS))

        val fgsService = pkgInfo.services?.firstOrNull {
            it.name.endsWith("ScreenCaptureService")
        }
        assertNotNull(fgsService)
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            fgsService!!.foregroundServiceType
        )

        val a11yService = pkgInfo.services?.firstOrNull {
            it.name.endsWith("MathPilotAccessibilityService")
        }
        assertNotNull(a11yService)
        assertEquals(Manifest.permission.BIND_ACCESSIBILITY_SERVICE, a11yService!!.permission)
    }

    @Test
    fun `history repository persists searches and deletes cleanly`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = HistoryRepository(context)
        repo.clearAll()

        val sol = MathEngine.solve("2x + 3 = 7") as MathSolveResult.Success
        val id = repo.saveSolution(sol)
        val all = repo.observeHistory(flowOf("")).first()
        assertEquals(1, all.size)
        assertEquals("x = 2", all.first().answer)

        val filtered = repo.observeHistory(flowOf("2x")).first()
        assertEquals(1, filtered.size)

        repo.deleteEntry(id)
        val afterDelete = repo.observeHistory(flowOf("")).first()
        assertTrue(afterDelete.isEmpty())
    }

    @Test
    fun `answer option finder locates button coordinates excluding question and overlay`() {
        val questionRect = Rect(120, 300, 560, 380)
        val solution = MathEngine.solve("2 + 0 = ?", source = ProblemSource.SCREEN_SCAN) as MathSolveResult.Success

        val tokens = listOf(
            OcrBoxedText("2", Rect(130, 310, 170, 370), isStandaloneElement = true), // inside question!
            OcrBoxedText("5", Rect(100, 620, 220, 700), isStandaloneElement = true),
            OcrBoxedText("B) 2", Rect(380, 620, 540, 700), isStandaloneElement = false),
            OcrBoxedText("9", Rect(100, 760, 220, 840), isStandaloneElement = true),
            OcrBoxedText("2", Rect(380, 30, 440, 80), isStandaloneElement = true) // inside overlay rect
        )

        val overlayScreenRect = Rect(500, 20, 700, 140)
        val match = AnswerOptionFinder.findBestAnswerOption(
            solution = solution,
            questionBox = questionRect,
            tokens = tokens,
            bitmapWidth = 720,
            bitmapHeight = 1280,
            screenWidth = 1080,
            screenHeight = 1920,
            overlayScreenRect = overlayScreenRect
        )

        assertNotNull(match)
        assertEquals("B) 2", match!!.matchedText)
        // centerX = 460 -> 460 * 1.5 = 690, centerY = 660 -> 660 * 1.5 = 990
        assertEquals(690f, match.screenX, 0.5f)
        assertEquals(990f, match.screenY, 0.5f)
    }

    @Test
    fun `row merging and session reset for calculate from start work cleanly`() {
        val fragmentedTiles = listOf(
            "14" to Rect(100, 400, 160, 460),
            "+" to Rect(180, 405, 210, 455),
            "27" to Rect(230, 400, 290, 460),
            "=" to Rect(310, 410, 340, 450),
            "?" to Rect(360, 400, 390, 460)
        )
        val merged = FrameOcrProcessor.mergeSameRowLines(fragmentedTiles)
        val candidate = MathCandidateExtractor.extractBestCandidate(
            lines = merged + fragmentedTiles,
            source = ProblemSource.SCREEN_SCAN,
            frameWidth = 720,
            frameHeight = 1280
        )
        assertNotNull(candidate)
        assertEquals("41", candidate!!.solution.answer)

        // Verify tiny multiplication symbol ("×" 12px tall) merges cleanly with tall numbers (60px tall)
        val mulTiles = listOf(
            "5" to Rect(120, 380, 170, 440),
            "×" to Rect(195, 412, 215, 424),
            "12" to Rect(240, 380, 320, 440)
        )
        val mulMerged = FrameOcrProcessor.mergeSameRowLines(mulTiles)
        val mulCandidate = MathCandidateExtractor.extractBestCandidate(
            lines = mulMerged + mulTiles,
            source = ProblemSource.SCREEN_SCAN,
            frameWidth = 720,
            frameHeight = 1280
        )
        assertNotNull(mulCandidate)
        assertEquals("60", mulCandidate!!.solution.answer)

        // Verify bracketed / space-prefixed option matches like "A 60" or "[7145]"
        val target60 = AnswerOptionFinder.buildTargetSpec(mulCandidate.solution)!!
        assertTrue(AnswerOptionFinder.matchesTarget("A 60", target60))
        assertTrue(AnswerOptionFinder.matchesTarget("[60]", target60))

        val repo = ScannerSessionRepository()
        repo.publishSolution(candidate.solution, listOf("14 + 27"))
        assertEquals(ScannerStatus.RESULT_FOUND, repo.snapshot.value.status)

        repo.resetForNextCalculation("41")
        assertEquals(ScannerStatus.SCANNING, repo.snapshot.value.status)
        assertEquals("41", repo.snapshot.value.lastSelectedAnswer)
        assertTrue(repo.snapshot.value.detectedHighlights.isEmpty())
        assertEquals(null, repo.snapshot.value.latestResult)

        // Verify stacked vertical OCR fraction reconstruction
        val stacked = listOf(
            "3" to Rect(200, 300, 240, 340),
            "—" to Rect(190, 346, 250, 354),
            "4" to Rect(200, 360, 240, 400)
        )
        val stackedRes = FrameOcrProcessor.extractStackedFractions(stacked)
        assertTrue(stackedRes.any { it.first == "((3)/(4))" })
    }

    @Test
    fun `navigation across four tabs and manual equation solve works end to end`() {
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("home_scan_screen_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("home_enter_problem_button").assertIsDisplayed()

        // Navigate to Scanner and solve a linear equation
        composeTestRule.onNodeWithTag("home_enter_problem_button").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("scanner_list").performScrollToIndex(1)
        composeTestRule.onNodeWithTag("scanner_manual_input").performTextInput("3(x - 2) = 9")
        composeTestRule.onNodeWithTag("scanner_solve_button").performClick()

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onNodeWithTag("scanner_list").performScrollToIndex(2)
            composeTestRule.onAllNodesWithTag("result_answer_text").fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithTag("result_answer_text").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithText("x = 5").performScrollTo().assertIsDisplayed()

        // Navigate to History and verify saved
        composeTestRule.onNodeWithTag("nav_history").performClick()
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithTag("history_search_input").fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("= x = 5").assertIsDisplayed()

        // Navigate to Settings
        composeTestRule.onNodeWithTag("nav_settings").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("settings_list").performScrollToIndex(2)
        composeTestRule.onNodeWithTag("settings_interval_5s").assertIsDisplayed()

        composeTestRule.onNodeWithTag("settings_list").performScrollToIndex(4)
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("settings_auto_select_switch").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("settings_calc_from_start_switch").performScrollTo().assertIsDisplayed()

        composeTestRule.onNodeWithTag("settings_list").performScrollToIndex(5)
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("settings_offline_only_switch").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("settings_trig_degrees_switch").performScrollTo().assertIsDisplayed()
    }
}
