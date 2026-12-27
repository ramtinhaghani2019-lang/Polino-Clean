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
import androidx.test.uiautomator.Until
import com.polino.app.BuildConfig
import com.polino.app.MainActivity
import com.polino.app.backup.writeBackupFile
import com.polino.app.backup.listBackupFiles
import com.polino.app.backup.backupDir
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class BackupSafV4UiTest {
    @get:Rule val composeRule = createEmptyComposeRule()

    @Test
    fun realOpenDocumentPickerUsesStrictV4ClassifierAndSeparateScopes() = runBlocking {
        assertTrue(BuildConfig.DEBUG)
        assertTrue("Only disposable Android emulators are allowed", android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = TransactionRepository(context)
        val budgets = BudgetRepository(context)
        assertTrue("Fresh disposable emulator required", repository.getAll().isEmpty())
        assertTrue(repository.getDebts().isEmpty())
        assertTrue(budgets.getAllBudgets().isEmpty())

        // Build a legitimate fixture using the app's normal account/category
        // initialization before recording a transaction or budget.
        repository.getAccounts()
        repository.getCategories()
        val sentinel = MoneyTransaction("fixture-live", "original", 345L, false, "سایر", 1762300000000L)
        repository.upsert(sentinel)
        repository.addDebt(DebtEntity("fixture-debt", "fixture-person", 50L, true))
        budgets.setBudget("1405-08", "سایر", 600L)
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

        fun requireText(label: String, substring: Boolean = false) {
            try {
                composeRule.waitUntil(15000) {
                    composeRule.onAllNodes(hasText(label, substring = substring)).fetchSemanticsNodes().isNotEmpty()
                }
            } catch (e: Throwable) {
                val roots = composeRule.onAllNodes(isRoot(), useUnmergedTree = true)
                val dump = (0 until roots.fetchSemanticsNodes().size).joinToString("\n") { roots[it].printToString(20) }
                throw AssertionError("Missing UI text: $label\n$dump", e)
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

        suspend fun awaitState(description: String, condition: suspend () -> Boolean) {
            repeat(80) {
                if (condition()) return
                delay(250)
            }
            fail("Timeout waiting for $description")
        }


        fun selectFixture(name: String) {
            tap("انتخاب فایل پشتیبان از حافظه (Import)")
            // Actual system DocumentsUI. A prior pick can reopen this root.
            var file = device.wait(Until.findObject(By.text(name)), 2500)
            if (file == null) {
                val menu = device.findObject(By.desc("Show roots"))
                    ?: device.findObject(By.desc("Open navigation drawer"))
                    ?: device.findObject(By.res("com.google.android.documentsui", "toolbar")).let {
                        it?.children?.firstOrNull()
                    }
                assertNotNull("DocumentsUI root drawer missing", menu)
                menu!!.click()
                val root = device.wait(Until.findObject(By.text("Polino Test Fixtures")), 10000)
                assertNotNull("Test APK document provider root missing", root)
                root!!.click()
                file = device.wait(Until.findObject(By.text(name)), 10000)
            }
            assertNotNull("Synthetic document not visible in actual picker: $name", file)
            file!!.click()
        }

        ActivityScenario.launch(MainActivity::class.java).use {
            awaitState("dashboard startup") {
                context.getSharedPreferences("polino_finance_v1", Context.MODE_PRIVATE)
                    .getBoolean("sms_pattern_seeds_v1", false)
            }
            listOf("com.android.permissioncontroller", "com.google.android.permissioncontroller", "com.android.packageinstaller").forEach { pkg ->
                device.findObject(By.res(pkg, "permission_deny_button"))?.click()
            }
            assertTrue(inspectBackupDocument(SAF_FIXTURE_JSON) is BackupDocument.V4)
            tap("مدیریت")
            requireText("مدیریت مالی")
            tap("پشتیبان‌گیری و دارایی")
            requireText("پشتیبان‌گیری و بازیابی")
            val before = repository.captureManualBackupV4(budgets)
            selectFixture("polino-malformed-v4.json")
            requireText("ساختار فایل یا پایان آن معتبر نیست", substring = true)
            assertEquals(before, repository.captureManualBackupV4(budgets))
            selectFixture("polino-valid-v4.json")
            requireText("بررسی داده‌های اصلی نسخهٔ ۴")
            assertEquals(before, repository.captureManualBackupV4(budgets))
            tap("تأیید ورود داده‌های اصلی")
            requireText("بودجه‌ها هنوز وارد نشده‌اند", substring = true)
            val added = (inspectBackupDocument(SAF_FIXTURE_JSON) as BackupDocument.V4).data.provenance
            val after = before.copy(provenance = added)
            assertEquals(after, repository.captureManualBackupV4(budgets))
            tap("بررسی جداگانه بودجه‌ها")
            requireText("بررسی مستقل بودجه‌های نسخهٔ ۴")
            tap("تأیید ورود بودجه‌ها")
            requireText("ورود دو بخش نسخهٔ ۴ پایان یافت", substring = true)
            assertEquals(after, repository.captureManualBackupV4(budgets))
        }
    }
}
