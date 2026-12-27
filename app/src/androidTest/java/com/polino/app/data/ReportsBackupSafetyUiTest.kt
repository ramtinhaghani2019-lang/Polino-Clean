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
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiObject2
import java.io.ByteArrayOutputStream
import com.polino.app.BuildConfig
import com.polino.app.MainActivity
import com.polino.app.backup.listBackupFiles
import com.polino.app.backup.backupDir
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ReportsBackupSafetyUiTest {
    @get:Rule val composeRule = createEmptyComposeRule()

    @Test
    fun realReportsBackupRouteRejectsInvalidAndProtectedLegacyAndExportsV4() = runBlocking {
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
                if (clickFresh(::row, 2000)) return
                if (!clickFresh(::rootMenu, 8000)) fail("Actual picker root drawer not opened\n" + pickerDiagnostics())
                if (!clickFresh({ device.findObject(By.text("Polino Test Fixtures")) }, 12000))
                    fail("Test APK document provider root missing\n" + pickerDiagnostics())
                // Wait for root navigation + provider child query, not fixed sleeps.
                if (clickFresh(::row, 12000)) return
            }
            fail("Synthetic document not visible in actual picker: $name\n" + pickerDiagnostics())
        }

        ActivityScenario.launch(MainActivity::class.java).use {
            awaitState("dashboard startup") {
                context.getSharedPreferences("polino_finance_v1", Context.MODE_PRIVATE)
                    .getBoolean("sms_pattern_seeds_v1", false)
            }
            listOf("com.android.permissioncontroller", "com.google.android.permissioncontroller", "com.android.packageinstaller").forEach { pkg ->
                device.findObject(By.res(pkg, "permission_deny_button"))?.click()
            }
            val fixture = (inspectBackupDocument(FixtureBackupProvider.REPORTS_V4) as BackupDocument.V4).data
            assertTrue(validateStandaloneV4(fixture).valid)
            assertTrue(inspectBackupDocument(FixtureBackupProvider.REPORTS_LEGACY) is BackupDocument.Older)
            tap("گزارش‌ها")
            tap("پشتیبان کامل و بازیابی")
            requireText("پشتیبان‌گیری و بازیابی")
            val before = repository.captureManualBackupV4(budgets)

            // Actual system picker cancellation, not a mocked ActivityResult.
            tap("انتخاب فایل پشتیبان از حافظه (Import)")
            val picker = setOf("com.android.documentsui", "com.google.android.documentsui")
            val deadline = System.currentTimeMillis() + 15000L
            while (device.currentPackageName !in picker && System.currentTimeMillis() < deadline) delay(150)
            assertTrue("Actual document picker did not open: " + pickerDiagnostics(), device.currentPackageName in picker)
            device.pressBack()
            requireText("پشتیبان‌گیری و بازیابی")
            composeRule.onAllNodes(hasText("بررسی داده‌های اصلی نسخهٔ ۴")).assertCountEquals(0)
            assertEquals(before, repository.captureManualBackupV4(budgets))

            selectFixture("p132b-bad.json")
            requireText("ساختار فایل یا پایان آن معتبر نیست", substring = true)
            assertEquals(before, repository.captureManualBackupV4(budgets))
            selectFixture("p135-reports-future.json")
            requireText("نسخهٔ پشتیبان پشتیبانی نمی‌شود", substring = true)
            assertEquals(before, repository.captureManualBackupV4(budgets))

            selectFixture("p135-reports-v4.json")
            requireText("بررسی داده‌های اصلی نسخهٔ ۴")
            assertEquals(before, repository.captureManualBackupV4(budgets))
            tap("تأیید ورود داده‌های اصلی")
            requireText("بودجه‌ها هنوز وارد نشده‌اند", substring = true)
            val afterPrimary = before.copy(
                legacy = before.legacy.copy(primary = before.legacy.primary.copy(
                    categories = (before.legacy.primary.categories + fixture.legacy.primary.categories).sortedBy { it.name }
                )),
                provenance = fixture.provenance
            )
            assertEquals(afterPrimary, repository.captureManualBackupV4(budgets))
            assertEquals(before.legacy.budgets, repository.captureManualBackupV4(budgets).legacy.budgets)

            tap("بررسی جداگانه بودجه‌ها")
            requireText("بررسی مستقل بودجه‌های نسخهٔ ۴")
            assertEquals(afterPrimary, repository.captureManualBackupV4(budgets))
            tap("تأیید ورود بودجه‌ها")
            requireText("ورود دو بخش نسخهٔ ۴ پایان یافت", substring = true)
            val after = afterPrimary.copy(legacy = afterPrimary.legacy.copy(
                budgets = (before.legacy.budgets + fixture.legacy.budgets)
                    .sortedWith(compareBy({ it.yearMonth }, { it.category }))
            ))
            assertEquals(after, repository.captureManualBackupV4(budgets))

            // A genuine V1 row with the exact deleted ledger ID may be previewed,
            // but guarded confirmation must never resurrect it.
            selectFixture("p135-reports-legacy.json")
            requireText("بازیابی از فایل")
            requireText("فقط تراکنش‌های هم‌شناسهٔ غیرمحافظت‌شده جایگزین می‌شوند", substring = true)
            assertEquals(after, repository.captureManualBackupV4(budgets))
            tap("تأیید بازیابی")
            requireText("هیچ داده‌ای از فایل وارد نشد", substring = true)
            assertEquals(after, repository.captureManualBackupV4(budgets))
            assertFalse(repository.getAll().any { row -> row.id == "fixture-deleted" })

            val oldNames = listBackupFiles(context).map { file -> file.name }.toSet()
            tap("ایجاد پشتیبان دستی نسخهٔ ۴ (Export)")
            requireText("پشتیبان دستی نسخهٔ ۴ ساخته و بازخوانی شد", substring = true)
            val exports = listBackupFiles(context).filter { file ->
                file.name !in oldNames && file.name.startsWith("polino-v4-backup-")
            }
            assertEquals(1, exports.size)
            val file = File(backupDir(context), exports.single().name)
            val decoded = file.inputStream().use(::readBackupImportText)
            assertEquals(after, (inspectBackupDocument(decoded) as BackupDocument.V4).data)
            assertEquals(17, after.tableCounts().size)
            assertEquals(after, repository.captureManualBackupV4(budgets))
            tap("بستن")
            // Re-enter via the same Reports control after the refresh; no
            // alternate JSON import/export route or direct DAO invocation.
            tap("پشتیبان کامل و بازیابی")
            requireText("پشتیبان‌گیری و بازیابی")
            assertEquals(after, repository.captureManualBackupV4(budgets))
        }
    }
}
