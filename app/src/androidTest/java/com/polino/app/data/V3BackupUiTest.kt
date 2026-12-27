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
import com.polino.app.sms.*
import com.polino.app.backup.writeBackupFile
import com.polino.app.backup.writeVerifiedManualV4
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
class V3BackupUiTest {
    @get:Rule val composeRule = createEmptyComposeRule()

    @Test
    fun manualV3ExportAndTwoIndependentReviewsPreserveLocalData() = runBlocking {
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
        val stamp = System.currentTimeMillis() + 60000L
        val fixture = completeManualFixtureV3().let {
            it.copy(primary = it.primary.copy(recurring = it.primary.recurring.map { row -> row.copy(active = false) }))
        }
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

        fun encoded(data: CompleteBackupV3) = (encodeCompleteBackupV3(data) as CompleteV3Result.Accepted<String>).value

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
            val snapshotBefore = snapshot()
            val before = repository.captureManualBackupV3(budgets)
            assertEquals("Fixture must be a valid standalone document", emptyList<V3MergeIssue>(), validateStandaloneV3(before))

            tap("ایجاد پشتیبان دستی نسخهٔ ۴ (Export)")
            // Diagnose actual publication separately from the visible success result.
            try {
                awaitState("verified manual file publication") {
                    listBackupFiles(context).any { it.name.startsWith("polino-v4-backup-") }
                }
            } catch (e: AssertionError) {
                val roots = composeRule.onAllNodes(isRoot(), useUnmergedTree = true)
                val dump = (0 until roots.fetchSemanticsNodes().size).joinToString("\n") { roots[it].printToString(20) }
                throw AssertionError("Manual V4 file was not published.\n$dump", e)
            }
            requireText("پشتیبان دستی نسخهٔ ۴ ساخته و بازخوانی شد", substring = true)
            composeRule.onNode(hasText("پشتیبان دستی نسخهٔ ۴ ساخته و بازخوانی شد", substring = true)).assertIsDisplayed()
            val exported = listBackupFiles(context).first { it.name.startsWith("polino-v4-backup-") }
            val file = File(backupDir(context), exported.name)
            val beforeV4 = repository.captureManualBackupV4(budgets)
            assertEquals(beforeV4, (inspectBackupDocument(file.readText()) as BackupDocument.V4).data)
            assertEquals(17, beforeV4.tableCounts().size)
            assertEquals(snapshotBefore, snapshot())
            // Same timestamp must never overwrite the existing artifact.
            val originalBytes = file.readBytes()
            val different = beforeV4.copy(legacy = before.copy(primary = before.primary.copy(notes = before.primary.notes +
                NoteEntity("fixture-collision-only", "collision", "different", 0L, 0L))))
            val collision = writeVerifiedManualV4(context, different, exported.createdMillis)
            assertNotEquals(file.name, collision.name)
            assertArrayEquals(originalBytes, file.readBytes())
            assertEquals(different, (inspectBackupDocument(collision.readText()) as BackupDocument.V4).data)
            val another = beforeV4.copy(legacy = before.copy(primary = before.primary.copy(notes = before.primary.notes +
                NoteEntity("fixture-concurrent-only", "concurrent", "different", 0L, 0L))))
            val (parallelA, parallelB) = coroutineScope {
                val a = async(Dispatchers.IO) { writeVerifiedManualV4(context, different, exported.createdMillis) }
                val b = async(Dispatchers.IO) { writeVerifiedManualV4(context, another, exported.createdMillis) }
                a.await() to b.await()
            }
            assertEquals(4, setOf(file.name, collision.name, parallelA.name, parallelB.name).size)
            assertArrayEquals(originalBytes, file.readBytes())
            assertEquals(different, (inspectBackupDocument(collision.readText()) as BackupDocument.V4).data)
            assertEquals(different, (inspectBackupDocument(parallelA.readText()) as BackupDocument.V4).data)
            assertEquals(another, (inspectBackupDocument(parallelB.readText()) as BackupDocument.V4).data)
            assertTrue(backupDir(context).listFiles()!!.none { it.name.endsWith(".pending") })

            tap("بستن")
            // Malformed V3 and conflict are rejected before any write.
            writeBackupFile(context, encoded(fixture) + " trailing", stamp)
            tap("پشتیبان‌گیری و دارایی")
            firstRestore()
            requireText("ساختار فایل یا پایان آن معتبر نیست", substring = true)
            assertEquals(snapshotBefore, snapshot())
            tap("بستن")

            val sentinelEntity = before.primary.transactions.single { it.id == sentinel.id }
            val conflict = fixture.copy(primary = fixture.primary.copy(
                accounts = (fixture.primary.accounts + before.primary.accounts).distinctBy { it.id }.sortedBy { it.id },
                categories = (fixture.primary.categories + before.primary.categories).distinctBy { it.name }.sortedBy { it.name },
                transactions = (fixture.primary.transactions + sentinelEntity.copy(title = "conflict")).sortedBy { it.id }
            ))
            writeBackupFile(context, encoded(conflict), stamp + 1000)
            tap("پشتیبان‌گیری و دارایی")
            firstRestore()
            requireText("رکورد هم‌شناسه متفاوت است", substring = true)
            assertEquals(snapshotBefore, snapshot())
            tap("بستن")

            writeBackupFile(context, encoded(fixture), stamp + 2000)
            tap("پشتیبان‌گیری و دارایی")
            firstRestore()
            requireText("بررسی داده‌های اصلی نسخهٔ ۳")
            assertEquals(snapshotBefore, snapshot())
            // Introduce a change after review (not via import); stale plan must reject.
            val later = MoneyTransaction("fixture-later", "later", 99L, false, "سایر", 1762300100000L)
            repository.upsert(later)
            val changed = snapshot()
            tap("تأیید ورود داده‌های اصلی")
            requireText("اطلاعات پس از بررسی تغییر کرده", substring = true)
            assertEquals(changed, snapshot())
            tap("بررسی دوباره داده‌های اصلی")
            requireText("بررسی داده‌های اصلی نسخهٔ ۳")
            tap("تأیید ورود داده‌های اصلی")
            requireText("بودجه‌ها هنوز وارد نشده‌اند", substring = true)
            assertTrue(repository.getAll().any { it.id == "tx-01" })
            assertEquals(before.budgets, budgets.getAllBudgets().sortedWith(compareBy({ it.yearMonth }, { it.category })))
            assertEquals(4, repository.getAll().size)
            assertTrue(repository.getDebts().any { it.id == "d-01" && it.settled })
            tap("بررسی جداگانه بودجه‌ها")
            requireText("بررسی مستقل بودجه‌های نسخهٔ ۳")
            assertEquals(before.budgets, budgets.getAllBudgets().sortedWith(compareBy({ it.yearMonth }, { it.category })))
            tap("انصراف بودجه‌ها")
            requireText("بازیابی دو بخشی هنوز کامل نیست", substring = true)
            tap("بررسی جداگانه بودجه‌ها")
            requireText("بررسی مستقل بودجه‌های نسخهٔ ۳")
            tap("تأیید ورود بودجه‌ها")
            requireText("ورود دو بخش نسخهٔ ۳ پایان یافت", substring = true)
            val complete = repository.captureManualBackupV3(budgets)
            assertTrue(complete.primary.transactions.containsAll(fixture.primary.transactions))
            assertTrue(complete.primary.assets.containsAll(fixture.primary.assets))
            assertTrue(complete.primary.categories.containsAll(fixture.primary.categories))
            assertTrue(complete.primary.debts.containsAll(fixture.primary.debts))
            assertTrue(complete.primary.chequeReminders.containsAll(fixture.primary.chequeReminders))
            assertTrue(complete.budgets.containsAll(fixture.budgets))
            assertTrue(complete.budgets.containsAll(before.budgets))

            firstRestore()
            requireText("بررسی داده‌های اصلی نسخهٔ ۳")
            requireText("جدید: 0", substring = true)
            tap("تأیید ورود داده‌های اصلی")
            requireText("بودجه‌ها هنوز وارد نشده‌اند", substring = true)
            tap("بررسی جداگانه بودجه‌ها")
            requireText("بررسی مستقل بودجه‌های نسخهٔ ۳")
            requireText("جدید: 0", substring = true)
            tap("تأیید ورود بودجه‌ها")
            requireText("ورود دو بخش نسخهٔ ۳ پایان یافت", substring = true)
            assertEquals(complete, repository.captureManualBackupV3(budgets))

            // An authentic V2 header still reaches the older explicit partial-import dialog.
            tap("بستن")
            writeBackupFile(context, """[{"backupVersion":2},{"type":"transaction","id":"fixture-v2","title":"V2","amount":42,"income":false,"category":"سایر","accountId":"main","dateMillis":1762300200000}]""", stamp + 3000)
            tap("پشتیبان‌گیری و دارایی")
            firstRestore()
            requireText("بازیابی از فایل")
            requireText("ورود بخش‌های نسخهٔ ۲", substring = true)
            assertEquals(complete, repository.captureManualBackupV3(budgets))
            tap("تأیید بازیابی")
            requireText("ورود بخش‌های پشتیبانی‌شده پایان یافت", substring = true)
            assertTrue(repository.getAll().any { it.id == "fixture-v2" })
            // Real V4 input through the listed file UI; metadata is explicit,
            // not inferred from old UUIDs. Both review scopes remain separate.
            tap("بستن")
            val fullNow = repository.captureManualBackupV3(budgets)
            val linked = fullNow.primary.transactions.single { it.id == "tx-01" }
            val metadata = listOf(
                SmsProvenanceRecord(SmsSourceToken(SmsProviderKey("stage132b_ui", 1L), linked.dateMillis, null, "c".repeat(64)),
                    SmsBindingStatus.RECORDED, linked.id),
                SmsProvenanceRecord(SmsSourceToken(SmsProviderKey("stage132b_ui", 2L), linked.dateMillis + 1, null, "d".repeat(64)),
                    SmsBindingStatus.RECORDED, "fixture-deleted-ledger")
            )
            val v4 = CompleteBackupV4(fullNow, metadata)
            val v4Raw = (encodeCompleteBackupV4(v4) as CompleteV3Result.Accepted<String>).value
            writeBackupFile(context, v4Raw, stamp + 4000)
            tap("پشتیبان‌گیری و دارایی")
            firstRestore()
            requireText("بررسی داده‌های اصلی نسخهٔ ۴")
            assertTrue(repository.captureManualBackupV4(budgets).provenance.isEmpty())
            tap("تأیید ورود داده‌های اصلی")
            requireText("بودجه‌ها هنوز وارد نشده‌اند", substring = true)
            assertEquals(v4, repository.captureManualBackupV4(budgets))
            tap("بررسی جداگانه بودجه‌ها")
            requireText("بررسی مستقل بودجه‌های نسخهٔ ۴")
            tap("تأیید ورود بودجه‌ها")
            requireText("ورود دو بخش نسخهٔ ۴ پایان یافت", substring = true)
            assertEquals(v4, repository.captureManualBackupV4(budgets))
            tap("بستن")

            // Old V2 files may contain account/budget changes BEFORE the
            // protected transaction. Entire primary scope must reject first.
            val protectedV2 = """[{"backupVersion":2},{"type":"account","id":"fixture-blocked-account","name":"blocked"},{"type":"transaction","id":"fixture-deleted-ledger","title":"resurrection","amount":42,"income":false,"category":"سایر","accountId":"main","dateMillis":1762300200000}]"""
            writeBackupFile(context, protectedV2, stamp + 5000)
            tap("پشتیبان‌گیری و دارایی")
            firstRestore()
            requireText("بازیابی از فایل")
            tap("تأیید بازیابی")
            requireText("هیچ داده‌ای از فایل وارد نشد", substring = true)
            assertEquals(v4, repository.captureManualBackupV4(budgets))
            tap("بستن")

            val protectedV1 = """[{"id":"fixture-deleted-ledger","title":"resurrection","amount":42,"income":false,"category":"سایر","accountId":"main","dateMillis":1762300200000}]"""
            writeBackupFile(context, protectedV1, stamp + 6000)
            tap("پشتیبان‌گیری و دارایی")
            firstRestore()
            requireText("بازیابی از فایل")
            tap("تأیید بازیابی")
            requireText("هیچ داده‌ای از فایل وارد نشد", substring = true)
            assertEquals(v4, repository.captureManualBackupV4(budgets))

        }
    }
}
