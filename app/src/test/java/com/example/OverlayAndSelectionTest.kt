package com.example

import android.content.Context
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
import com.example.scanner.AnswerOptionFinder
import com.example.scanner.FloatingOverlayController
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

    private fun assertFalse(value: Boolean) {
        org.junit.Assert.assertFalse(value)
    }
}
