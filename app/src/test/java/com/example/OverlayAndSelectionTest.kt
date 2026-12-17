package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.data.SettingsRepository
import com.example.math.MathEngine
import com.example.math.MathSolveResult
import com.example.math.ProblemSource
import com.example.math.SubjectCategory
import com.example.scanner.AnswerOptionFinder
import com.example.scanner.FloatingOverlayController
import com.example.scanner.FrameOcrProcessor
import com.example.scanner.MainQuestionDetector
import com.example.scanner.MainQuestionSelection
import com.example.scanner.OcrBoxedText
import com.example.scanner.ScannerStatus
import com.example.scanner.ScannerUiSnapshot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import android.os.Looper

import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import com.example.knowledge.NetworkConnectivityMonitor
import org.junit.After
import org.junit.Before
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OverlayAndSelectionTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<MainActivity>()

    @Before
    fun setUpConnectivity() {
        NetworkConnectivityMonitor.testOverrideConnected = true
    }

    @After
    fun tearDownConnectivity() {
        NetworkConnectivityMonitor.testOverrideConnected = null
    }

    @Test
    fun `floating overlay click registration across normal tremor updateState and pill taps exceeds 90 percent`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var scanClicks = 0
        var pauseClicks = 0
        var modeToggles = 0
        var closeClicks = 0

        val controller = FloatingOverlayController(
            context = context,
            onScanNow = { scanClicks++ },
            onTogglePause = { pauseClicks++ },
            onToggleOnlineOffline = { modeToggles++ },
            onCloseOverlay = { closeClicks++ }
        )
        val (root, _) = controller.buildOverlayViewTree()
        val hostParent = composeTestRule.activity.findViewById<ViewGroup>(android.R.id.content)
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        )
        composeTestRule.runOnUiThread {
            hostParent.addView(root, lp)
            root.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.AT_MOST)
            )
            root.layout(0, 0, root.measuredWidth.coerceAtLeast(600), root.measuredHeight.coerceAtLeast(220))
        }
        shadowOf(Looper.getMainLooper()).idle()

        try {
            val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.coerceAtLeast(8)
            var attempts = 0
            var registered = 0

            fun dispatchTapOnView(target: View, jitterPx: Float = 0f, updateDuringTouch: Boolean = false) {
                val rect = Rect()
                target.getDrawingRect(rect)
                root.offsetDescendantRectToMyCoords(target, rect)
                val cx = rect.exactCenterX()
                val cy = rect.exactCenterY()
                val t0 = SystemClock.uptimeMillis()

                val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, cx, cy, 0)
                root.dispatchTouchEvent(down)
                down.recycle()

                if (updateDuringTouch) {
                    controller.updateState(
                        ScannerUiSnapshot(
                            status = ScannerStatus.SOLVING,
                            offlineOnlyMode = false,
                            isInternetConnected = true
                        )
                    )
                }

                if (jitterPx > 0f) {
                    val move = MotionEvent.obtain(t0, t0 + 25, MotionEvent.ACTION_MOVE, cx + jitterPx, cy + jitterPx * 0.5f, 0)
                    root.dispatchTouchEvent(move)
                    move.recycle()
                }

                val up = MotionEvent.obtain(t0, t0 + 50, MotionEvent.ACTION_UP, cx + jitterPx, cy, 0)
                root.dispatchTouchEvent(up)
                up.recycle()
                shadowOf(Looper.getMainLooper()).idle()
            }

            val scanBtn = controller.scanButtonView!!
            val pauseBtn = controller.pauseButtonView!!
            val modeBtn = controller.modeToggleButton!!
            val closeBtn = controller.closeButtonView!!

            // Advance SystemClock.uptimeMillis past debounce window (280ms) cleanly between user taps
            for (i in 1..5) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(350))
                shadowOf(Looper.getMainLooper()).idle()
                val prev = scanClicks
                attempts++
                dispatchTapOnView(scanBtn, jitterPx = (touchSlop * 1.1f), updateDuringTouch = (i % 2 == 0))
                if (scanClicks == prev + 1) registered++
            }

            for (i in 1..5) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(350))
                shadowOf(Looper.getMainLooper()).idle()
                val prev = pauseClicks
                attempts++
                dispatchTapOnView(pauseBtn, jitterPx = 2f)
                if (pauseClicks == prev + 1) registered++
            }

            for (i in 1..5) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(350))
                shadowOf(Looper.getMainLooper()).idle()
                val prev = modeToggles
                attempts++
                dispatchTapOnView(modeBtn, jitterPx = (touchSlop * 1.2f), updateDuringTouch = true)
                if (modeToggles == prev + 1) registered++
            }

            for (i in 1..5) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(350))
                shadowOf(Looper.getMainLooper()).idle()
                val prev = closeClicks
                attempts++
                dispatchTapOnView(closeBtn)
                if (closeClicks == prev + 1) registered++
            }

            // Verify compact answer pill dismiss tap registration with real result visible
            val mathSol = MathEngine.solve("5 * 12") as MathSolveResult.Success
            controller.updateState(
                ScannerUiSnapshot(
                    status = ScannerStatus.RESULT_FOUND,
                    latestResult = mathSol,
                    offlineOnlyMode = false,
                    isInternetConnected = true
                )
            )
            composeTestRule.runOnUiThread {
                root.measure(
                    View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.AT_MOST)
                )
                root.layout(0, 0, root.measuredWidth.coerceAtLeast(600), root.measuredHeight.coerceAtLeast(240))
            }
            ShadowSystemClock.advanceBy(Duration.ofMillis(350))
            shadowOf(Looper.getMainLooper()).idle()
            attempts++
            dispatchTapOnView(controller.pillDismissButton!!, jitterPx = 3f)
            if ((controller.pillDismissButton?.parent as? View)?.visibility == View.GONE) registered++

            val successRatePct = (registered * 100.0) / attempts
            assertTrue("Expected overlay click registration >= 90%, got $successRatePct% ($registered/$attempts)", successRatePct >= 90.0)
            assertEquals(5, modeToggles)

            // Verify synchronized overlay badge transitions
            controller.updateState(ScannerUiSnapshot(status = ScannerStatus.READY, offlineOnlyMode = true, isInternetConnected = false))
            assertEquals("Offline", modeBtn.text.toString())

            controller.updateState(ScannerUiSnapshot(status = ScannerStatus.READY, offlineOnlyMode = false, isInternetConnected = false))
            assertEquals("No Net", modeBtn.text.toString())

            controller.updateState(ScannerUiSnapshot(status = ScannerStatus.READY, offlineOnlyMode = false, isInternetConnected = true))
            assertEquals("Online", modeBtn.text.toString())
        } finally {
            composeTestRule.runOnUiThread { hostParent.removeView(root) }
        }
    }

    @Test
    fun `top app mode toggle synchronizes DataStore offlineOnlyMode cleanly`() {
        val repo = (composeTestRule.activity.application as MathPilotApp).settingsRepository
        runBlocking { repo.setOfflineOnlyMode(false) }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("top_mode_toggle_switch").assertIsDisplayed()
        composeTestRule.onNodeWithTag("top_mode_toggle_switch").performClick()
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Offline • Math Only").fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onAllNodesWithText("Offline • Math Only")[0].assertIsDisplayed()
        assertTrue(runBlocking { repo.settingsFlow.first().offlineOnlyMode })

        composeTestRule.onNodeWithTag("top_mode_toggle_switch").performClick()
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Online • Connected").fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onAllNodesWithText("Online • Connected")[0].assertIsDisplayed()
        assertFalse(runBlocking { repo.settingsFlow.first().offlineOnlyMode })
    }

    @Test
    fun `main question detector selects coherent block ignores UI chrome and flags ambiguous screens`() {
        val singleScreen = listOf(
            "9:41" to Rect(20, 10, 100, 35),
            "Score: 120" to Rect(500, 75, 680, 115),
            "What is the third equation of motion?" to Rect(60, 260, 660, 340),
            "Timer 00:15" to Rect(40, 1210, 200, 1250)
        )
        val singleRes = MainQuestionDetector.detectMainQuestion(singleScreen, 720, 1280)
        assertTrue(singleRes is MainQuestionSelection.Single)
        assertEquals("What is the third equation of motion?", (singleRes as MainQuestionSelection.Single).primary.normalizedStem)

        val ambiguousScreen = listOf(
            "1. What is the capital of France?" to Rect(60, 240, 650, 310),
            "2. What is potential energy?" to Rect(60, 560, 650, 630)
        )
        val ambigRes = MainQuestionDetector.detectMainQuestion(ambiguousScreen, 720, 1280)
        assertTrue(ambigRes is MainQuestionSelection.Ambiguous)
        assertEquals(2, (ambigRes as MainQuestionSelection.Ambiguous).candidates.size)

        val emptyChrome = listOf(
            "Score: 10" to Rect(40, 80, 200, 120),
            "Continue" to Rect(200, 1180, 500, 1240)
        )
        assertTrue(MainQuestionDetector.detectMainQuestion(emptyChrome, 720, 1280) is MainQuestionSelection.None)
    }

    @Test
    fun `answer option finder rejects stale rotated frame when orientation aspect ratio mismatches`() {
        val sol = MathEngine.solve("5 * 12") as MathSolveResult.Success
        val tokens = listOf(OcrBoxedText("60", Rect(100, 500, 220, 580), isStandaloneElement = true))
        val match = AnswerOptionFinder.findBestAnswerOption(
            solution = sol,
            questionBox = Rect(100, 200, 500, 280),
            tokens = tokens,
            bitmapWidth = 1280,
            bitmapHeight = 720, // Landscape bitmap
            screenWidth = 1080,
            screenHeight = 1920 // Portrait screen!
        )
        assertNull(match)
    }

    @Test
    fun `stacked mcq stem boundingBox never blocks answer clicking across any overlay placement`() {
        val lines = listOf(
            "Score: 60" to Rect(520, 90, 680, 130),
            "What is 5 × 12?" to Rect(60, 220, 540, 280),
            "A) 50" to Rect(80, 340, 260, 410),
            "B) 60" to Rect(80, 440, 260, 510),
            "C) 70" to Rect(80, 540, 260, 610),
            "D) 80" to Rect(80, 640, 260, 710)
        )
        val selection = MainQuestionDetector.detectMainQuestion(lines, 720, 1280)
        assertTrue(selection is MainQuestionSelection.Single)
        val primary = (selection as MainQuestionSelection.Single).primary
        val stemBox = primary.boundingBox
        assertNotNull(stemBox)
        // Must cover only the stem ("What is 5 × 12?"), NOT extend down into A) / B) / C) / D)
        assertTrue("Expected stemBox.bottom <= 290, was ${stemBox!!.bottom}", stemBox.bottom <= 290)

        val sol = MathSolveResult.Success(
            rawInput = "What is 5 × 12?",
            interpretedExpression = "5 × 12",
            answer = "B) 60",
            steps = listOf("Multiply 5 by 12 = 60"),
            subject = SubjectCategory.MATHEMATICS,
            source = ProblemSource.SCREEN_SCAN
        )
        val tokens = listOf(
            OcrBoxedText("Score: 60", Rect(520, 90, 680, 130), isStandaloneElement = false, parentLineText = "Score: 60"),
            OcrBoxedText("60", Rect(625, 90, 680, 130), isStandaloneElement = true, parentLineText = "Score: 60"),
            OcrBoxedText("What is 5 × 12?", Rect(60, 220, 540, 280), isStandaloneElement = false, parentLineText = "What is 5 × 12?"),
            OcrBoxedText("A) 50", Rect(80, 340, 260, 410), isStandaloneElement = false, parentLineText = "A) 50"),
            OcrBoxedText("B) 60", Rect(80, 440, 260, 510), isStandaloneElement = false, parentLineText = "B) 60"),
            OcrBoxedText("60", Rect(145, 440, 260, 510), isStandaloneElement = true, parentLineText = "B) 60"),
            OcrBoxedText("C) 70", Rect(80, 540, 260, 610), isStandaloneElement = false, parentLineText = "C) 70"),
            OcrBoxedText("D) 80", Rect(80, 640, 260, 710), isStandaloneElement = false, parentLineText = "D) 80")
        )

        // Test clicking works identically regardless of where floating overlay sits (top, side, bottom, or empty)
        val overlayPlacements = listOf(
            emptyList(),
            listOf(Rect(320, 40, 700, 120)),                  // Top header
            listOf(Rect(320, 330, 700, 420), Rect(320, 425, 680, 520)), // Right beside Option A/B
            listOf(Rect(40, 820, 680, 960))                   // Bottom above navbar
        )
        for (overlayRects in overlayPlacements) {
            val match = AnswerOptionFinder.findBestAnswerOption(
                solution = sol,
                questionBox = stemBox,
                tokens = tokens,
                bitmapWidth = 720,
                bitmapHeight = 1280,
                screenWidth = 720,
                screenHeight = 1280,
                overlayScreenRects = overlayRects
            )
            assertNotNull("Expected answer match for overlay=$overlayRects", match)
            assertTrue("Expected match in B) 60 y-band (440..510), got ${match!!.screenY}", match.screenY in 440f..510f)
        }
    }

    @Test
    fun `answer option finder handles units subscripts and preferred option letters`() {
        val speedSol = MathSolveResult.Success(
            rawInput = "120 km / 2 h",
            interpretedExpression = "120 km / 2 h",
            answer = "60 km/h",
            steps = listOf("Speed = 120 km / 2 h = 60 km/h"),
            subject = SubjectCategory.PHYSICS,
            source = ProblemSource.SCREEN_SCAN
        )
        val speedTokens = listOf(
            OcrBoxedText("A) 240", Rect(60, 420, 260, 490), parentLineText = "A) 240"),
            OcrBoxedText("B) 60", Rect(60, 520, 260, 590), parentLineText = "B) 60")
        )
        val speedMatch = AnswerOptionFinder.findBestAnswerOption(
            solution = speedSol,
            questionBox = Rect(40, 180, 680, 300),
            tokens = speedTokens,
            bitmapWidth = 720,
            bitmapHeight = 1280,
            screenWidth = 720,
            screenHeight = 1280
        )
        assertNotNull(speedMatch)
        assertEquals("B) 60", speedMatch!!.matchedText)

        val chemSol = MathSolveResult.Success(
            rawInput = "Gas used in photosynthesis?",
            interpretedExpression = "Gas used in photosynthesis?",
            answer = "Carbon dioxide (CO₂)",
            steps = listOf("Plants absorb CO₂ during photosynthesis"),
            subject = SubjectCategory.BIOLOGY,
            source = ProblemSource.SCREEN_SCAN
        )
        val chemTokens = listOf(
            OcrBoxedText("A) O2", Rect(60, 420, 260, 490), parentLineText = "A) O2"),
            OcrBoxedText("B) CO2", Rect(60, 520, 260, 590), parentLineText = "B) CO2")
        )
        val chemMatch = AnswerOptionFinder.findBestAnswerOption(
            solution = chemSol,
            questionBox = Rect(40, 180, 680, 300),
            tokens = chemTokens,
            bitmapWidth = 720,
            bitmapHeight = 1280,
            screenWidth = 720,
            screenHeight = 1280
        )
        assertNotNull(chemMatch)
        assertEquals("B) CO2", chemMatch!!.matchedText)
    }

    @Test
    fun `frame processor masks overlay bitmap regions and keeps separate mcq tiles unfused`() {
        val processor = FrameOcrProcessor()
        val bmp = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        val overlayRect = Rect(20, 20, 120, 70)
        val masked = processor.maskOverlayRegionsOnBitmap(bmp, listOf(overlayRect))
        try {
            // Inside masked overlay region -> dark slate mask (#0F172A)
            assertEquals(Color.rgb(15, 23, 42), masked.getPixel(50, 45))
            // Outside overlay region -> untouched white background
            assertEquals(Color.WHITE, masked.getPixel(150, 150))
        } finally {
            if (!masked.isRecycled) masked.recycle()
        }

        // Side-by-side MCQ tiles on same row MUST NOT merge across option gap
        val sideBySideOptions = listOf(
            "24" to Rect(80, 500, 160, 550),
            "-6" to Rect(280, 500, 360, 550)
        )
        val optionMerged = FrameOcrProcessor.mergeSameRowLines(sideBySideOptions)
        assertTrue("Expected side-by-side bare option tiles not to fuse, got $optionMerged", optionMerged.isEmpty())

        val prefixedOptions = listOf(
            "A) 24" to Rect(80, 500, 210, 550),
            "B) 60" to Rect(240, 500, 370, 550)
        )
        assertTrue(FrameOcrProcessor.mergeSameRowLines(prefixedOptions).isEmpty())

        // Split horizontal arithmetic expression tiles SHOULD still merge
        val splitExpr = listOf(
            "14" to Rect(100, 250, 150, 300),
            "+" to Rect(165, 255, 195, 295),
            "27" to Rect(210, 250, 260, 300)
        )
        val exprMerged = FrameOcrProcessor.mergeSameRowLines(splitExpr)
        assertEquals(1, exprMerged.size)
        assertEquals("14 + 27", exprMerged.first().first)
    }

    @Test
    fun `floating overlay visible rects report only bar when pill hidden and separate rects when shown`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = FloatingOverlayController(
            context = context,
            onScanNow = {},
            onTogglePause = {},
            onCloseOverlay = {}
        )
        val (root, _) = controller.buildOverlayViewTree()
        val hostParent = composeTestRule.activity.findViewById<ViewGroup>(android.R.id.content)
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        )
        composeTestRule.runOnUiThread {
            hostParent.addView(root, lp)
            root.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.AT_MOST)
            )
            root.layout(0, 0, root.measuredWidth.coerceAtLeast(600), root.measuredHeight.coerceAtLeast(180))
        }
        shadowOf(Looper.getMainLooper()).idle()

        try {
            // Pill hidden initially -> only 1 visible section (control bar)
            val rectsNoPill = controller.getOverlayVisibleRectsOnScreen()
            assertEquals(1, rectsNoPill.size)

            // Show result -> pill becomes visible -> 2 distinct visible sections
            val sol = MathEngine.solve("5 * 12") as MathSolveResult.Success
            controller.updateState(
                ScannerUiSnapshot(
                    status = ScannerStatus.RESULT_FOUND,
                    latestResult = sol,
                    offlineOnlyMode = true,
                    isInternetConnected = false
                )
            )
            composeTestRule.runOnUiThread {
                root.measure(
                    View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.AT_MOST)
                )
                root.layout(0, 0, root.measuredWidth.coerceAtLeast(600), root.measuredHeight.coerceAtLeast(240))
            }
            shadowOf(Looper.getMainLooper()).idle()

            val rectsWithPill = controller.getOverlayVisibleRectsOnScreen()
            assertEquals(2, rectsWithPill.size)
        } finally {
            composeTestRule.runOnUiThread { hostParent.removeView(root) }
        }
    }

    private fun assertFalse(value: Boolean) {
        org.junit.Assert.assertFalse(value)
    }
}
