package com.polino.app.data

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiObject2
import java.io.ByteArrayOutputStream
import com.polino.app.BuildConfig
import com.polino.app.MainActivity
import com.polino.app.backup.writeBackupFile
import com.polino.app.backup.listBackupFiles
import com.polino.app.backup.backupDir
import java.io.File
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
        fun marker(stage: String) { android.util.Log.i("PolinoSafV4Fixture",stage) }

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

        fun pickerDiagnostics(): String {
            val xml = ByteArrayOutputStream()
            runCatching { device.dumpWindowHierarchy(xml) }
            val providerLog = runCatching {
                device.executeShellCommand("logcat -d -s PolinoFixtureProvider:D DocumentsUI:E") + "\n" +
                    device.executeShellCommand("logcat -d -b crash -s AndroidRuntime:E")
            }.getOrDefault("")
            return "package=${device.currentPackageName}\n${xml.toString("UTF-8").take(26000)}\n${providerLog.takeLast(12000)}"
        }
        // DocumentsUI asynchronously refreshes root/row nodes. Always
        // reacquire the specific real UI node immediately before clicking.
        fun clickFresh(find: () -> UiObject2?, timeoutMs: Long): Boolean {
            val until = System.currentTimeMillis() + timeoutMs
            do {
                try {
                    val node = find()
                    if (node != null) {
                        node.click()
                        return true
                    }
                } catch (_: StaleObjectException) {
                    // Lifecycle redraw: reacquire; never substitute a fake launch result.
                }
                Thread.sleep(150)
            } while (System.currentTimeMillis() < until)
            return false
        }
        fun selectFixture(name: String) {
            marker("actual SAF opening $name")
            tap("انتخاب فایل پشتیبان از حافظه (Import)")
            val prefix = name.substringBefore(".json")
            fun row(): UiObject2? = device.findObject(By.text(name))
                ?: device.findObject(By.textContains(prefix))
                ?: device.findObject(By.descContains(prefix))
            fun rootMenu(): UiObject2? = device.findObject(By.desc("Show roots"))
                ?: device.findObject(By.desc("Open navigation drawer"))
                ?: listOf("com.android.documentsui", "com.google.android.documentsui").firstNotNullOfOrNull { pkg ->
                    device.findObject(By.res(pkg, "toolbar"))?.children?.firstOrNull {
                        it.contentDescription in setOf("Show roots", "Open navigation drawer")
                    }
                }
            repeat(2) {
                if (clickFresh(::row, 2000)) { marker("actual SAF selected $name"); return }
                if (!clickFresh(::rootMenu, 8000)) fail("Actual picker root drawer not opened\n" + pickerDiagnostics())
                if (!clickFresh({ device.findObject(By.text("Polino Test Fixtures")) }, 12000))
                    fail("Test APK document provider root missing\n" + pickerDiagnostics())
                // Wait for root navigation + provider child query, not fixed sleeps.
                if (clickFresh(::row, 12000)) { marker("actual SAF selected $name"); return }
            }
            fail("Synthetic document not visible in actual picker: $name\n" + pickerDiagnostics())
        }

        ActivityScenario.launch(MainActivity::class.java).use {
            marker("actual MainActivity launched; waiting for dashboard startup with v2 clock")
            try {
                // v2 queues composition effects. Use its auto-advancing wait, not
                // wall-clock delay polling that leaves the test scheduler undriven.
                composeRule.waitUntil(timeoutMillis = 20_000) {
                    context.getSharedPreferences("polino_finance_v1", Context.MODE_PRIVATE)
                        .getBoolean("sms_pattern_seeds_v1", false)
                }
            } catch (e: Throwable) {
                val diagnostics = runCatching { pickerDiagnostics() }.getOrDefault("Device hierarchy unavailable")
                throw AssertionError("Timeout waiting for dashboard startup\n$diagnostics", e)
            }
            marker("actual dashboard startup marker observed")
            listOf("com.android.permissioncontroller", "com.google.android.permissioncontroller", "com.android.packageinstaller").forEach { pkg ->
                device.findObject(By.res(pkg, "permission_deny_button"))?.click()
            }
            assertTrue(inspectBackupDocument(SAF_FIXTURE_JSON) is BackupDocument.V4)
            requireText("مدیریت")
            tap("مدیریت")
            requireText("مدیریت مالی")
            tap("پشتیبان‌گیری و دارایی")
            requireText("پشتیبان‌گیری و بازیابی")
            val before = repository.captureManualBackupV4(budgets)
            marker("actual backup UI loaded, physical baseline captured")
            selectFixture("p132b-bad.json")
            requireText("ساختار فایل یا پایان آن معتبر نیست", substring = true)
            assertEquals(before, repository.captureManualBackupV4(budgets))
            marker("malformed fixture rejected and physical baseline unchanged")
            selectFixture("p132b-good.json")
            requireText("بررسی داده‌های اصلی نسخهٔ ۴")
            assertEquals(before, repository.captureManualBackupV4(budgets))
            marker("actual primary review shown; physical baseline still unchanged")
            tap("تأیید ورود داده‌های اصلی")
            requireText("بودجه‌ها هنوز وارد نشده‌اند", substring = true)
            val added = (inspectBackupDocument(SAF_FIXTURE_JSON) as BackupDocument.V4).data.provenance
            val after = before.copy(provenance = added)
            assertEquals(after, repository.captureManualBackupV4(budgets))
            marker("primary confirmed: physical provenance only; separate budget pending")
            tap("بررسی جداگانه بودجه‌ها")
            requireText("بررسی مستقل بودجه‌های نسخهٔ ۴")
            marker("actual separate budget review shown")
            tap("تأیید ورود بودجه‌ها")
            requireText("ورود دو بخش نسخهٔ ۴ پایان یافت", substring = true)
            assertEquals(after, repository.captureManualBackupV4(budgets))
            marker("both actual confirmations completed; exact physical final snapshot verified")
        }
    }
}
