package com.polino.app.data

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import com.polino.app.BuildConfig
import com.polino.app.MainActivity
import com.polino.app.backup.writeBackupFile
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class BackupImportUiTest {
    @get:Rule val composeRule = createEmptyComposeRule()

    @Test
    fun rejectsFutureFileWithoutMutatingWalletAndReusesStableLegacyIdentity() = runBlocking {
        assertTrue(BuildConfig.DEBUG)
        assertTrue("Only disposable Android emulators are allowed", android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = TransactionRepository(context)
        val budgets = BudgetRepository(context)
        assertTrue("Fresh disposable emulator required", repository.getAll().isEmpty())
        assertTrue(repository.getDebts().isEmpty())
        assertTrue(budgets.getAllBudgets().isEmpty())

        val sentinel = MoneyTransaction("fixture-live", "original", 345L, false, "سایر", 1762300000000L)
        repository.upsert(sentinel)
        repository.addDebt(DebtEntity("fixture-debt", "fixture-person", 50L, true))
        budgets.setBudget("1405-08", "سایر", 600L)
        val stamp = System.currentTimeMillis() + 60000L
        // Newest manual file. The previous fallback would have imported these transaction rows.
        writeBackupFile(context, """
            [{"backupVersion":99},
             {"type":"transaction","id":"fixture-live","title":"changed","amount":999,"income":true},
             {"type":"transaction","id":"fixture-bad-new","title":"bad","amount":777,"income":false}]
        """.trimIndent(), stamp)

        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

        fun requireText(label: String, substring: Boolean = false) {
            composeRule.waitUntil(15000) {
                composeRule.onAllNodes(hasText(label, substring = substring)).fetchSemanticsNodes().isNotEmpty()
            }
        }

        fun tap(label: String) {
            val matcher = hasText(label) and hasClickAction()
            composeRule.waitForIdle()
            if (composeRule.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()) {
                val count = composeRule.onAllNodes(hasScrollAction()).fetchSemanticsNodes().size
                for (i in count - 1 downTo 0) {
                    try {
                        composeRule.onAllNodes(hasScrollAction())[i].performScrollToNode(matcher)
                    } catch (_: AssertionError) {
                    } catch (_: IllegalStateException) {
                    }
                    if (composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()) break
                }
            }
            val action = composeRule.onNode(matcher).assertExists()
            try { action.performScrollTo() } catch (_: AssertionError) { } catch (_: IllegalStateException) { }
            action.performClick()
            composeRule.waitForIdle()
        }

        fun firstRestore() {
            val matcher = hasText("بازیابی") and hasClickAction()
            composeRule.waitUntil(15000) { composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
            // The manually seeded file has a strictly newer timestamp than the auto file.
            composeRule.onAllNodes(matcher)[0].performScrollTo().assertIsDisplayed().performClick()
            composeRule.waitForIdle()
        }

        suspend fun awaitState(description: String, condition: suspend () -> Boolean) {
            repeat(80) {
                if (condition()) return
                delay(250)
            }
            fail("Timeout waiting for $description")
        }

        suspend fun snapshot(): List<Any> = listOf(
            repository.getAll(), repository.getAccounts(), repository.getCategories(),
            repository.getDebts(), repository.getInstallments(), repository.getRecurring(),
            repository.getGoals(), repository.getTasks(), repository.getEvents(), repository.getAssets(),
            repository.getPatterns(), repository.getCheques(), repository.getAccountSmsLinks(),
            repository.getPlans(), repository.getNotes(), budgets.getAllBudgets()
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            awaitState("dashboard startup") {
                context.getSharedPreferences("polino_finance_v1", Context.MODE_PRIVATE)
                    .getBoolean("sms_pattern_seeds_v1", false)
            }
            listOf("com.android.permissioncontroller", "com.google.android.permissioncontroller", "com.android.packageinstaller").forEach { pkg ->
                device.findObject(By.res(pkg, "permission_deny_button"))?.click()
            }
            tap("مدیریت")
            requireText("مدیریت مالی")
            tap("پشتیبان‌گیری و دارایی")
            requireText("پشتیبان‌گیری و بازیابی")
            requireText("پشتیبان نسخهٔ ۲ همهٔ اطلاعات را شامل نمی‌شود", substring = true)
            val before = snapshot()
            firstRestore()
            requireText("نسخهٔ پشتیبان پشتیبانی نمی‌شود", substring = true)
            composeRule.onNode(hasText("هیچ داده‌ای از این فایل وارد نشد", substring = true))
                .performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText("بازیابی از فایل").assertDoesNotExist()
            assertEquals(before, snapshot())
            assertEquals(listOf(sentinel), repository.getAll())

            // Exercise the same real restore UI with an older, stable-ID transaction-only file.
            tap("بستن")
            val valid = MoneyTransaction("fixture-old", "legacy", 456L, true, "سایر", 1762300100000L)
            writeBackupFile(context, transactionsToJson(listOf(valid)), stamp + 1000L)
            tap("پشتیبان‌گیری و دارایی")
            requireText("پشتیبان‌گیری و بازیابی")
            firstRestore()
            requireText("بازیابی از فایل")
            requireText("شناسهٔ معتبر", substring = true)
            composeRule.onNode(hasText("بازیابی") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
            awaitState("legacy restore") { repository.getAll().any { it.id == valid.id } }
            requireText("تراکنش پایان یافت", substring = true)
            assertEquals(setOf(sentinel, valid), repository.getAll().toSet())
            val afterFirst = snapshot()

            firstRestore()
            requireText("بازیابی از فایل")
            composeRule.onNode(hasText("بازیابی") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
            requireText("تراکنش پایان یافت", substring = true)
            assertEquals(afterFirst, snapshot())
        }
    }
}
