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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36]) // Keep pinned to 36; Robolectric 4.16.1 does not support API 37
class ExampleRobolectricTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun `app name and manifest permissions and FGS configuration are valid`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("MathPilot", context.getString(R.string.app_name))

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
        composeTestRule.onNodeWithTag("result_answer_text").assertIsDisplayed()
        composeTestRule.onNodeWithText("x = 5").assertIsDisplayed()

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
    }
}
