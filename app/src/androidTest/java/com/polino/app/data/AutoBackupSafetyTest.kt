package com.polino.app.data

import android.content.Context
import android.os.Build
import android.provider.MediaStore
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
import com.polino.app.backup.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class AutoBackupSafetyTest {
    @get:Rule val composeRule = createEmptyComposeRule()

    @Test
    fun privateV3AndLegacyDocumentsPreservePreviousFilesOnFailureAndRestoreExplicitly() = runBlocking {
        assertTrue(BuildConfig.DEBUG)
        assertTrue("Disposable emulator only", Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = TransactionRepository(context)
        val budgets = BudgetRepository(context)
        assertTrue(repository.getAll().isEmpty())
        assertTrue(listPrivateAutoCompleteBackups(context).isEmpty())
        repository.getAccounts()
        repository.getCategories()
        val sentinel = MoneyTransaction("fixture-auto-live", "autobackup", 250L, false, "سایر", 1762300000000L)
        repository.upsert(sentinel)
        repository.addDebt(DebtEntity("fixture-auto-debt", "fixture", 90L, true))
        budgets.setBudget("1405-08", "سایر", 1000L)
        val snapshot = repository.captureManualBackupV4(budgets)
        assertTrue(validateStandaloneV4(snapshot).valid)
        val day = 86400000L
        // Future fixed day avoids any collision with normal startup's real clock.
        val now = (epochDay(System.currentTimeMillis()) + 15L) * day + day / 2
        val oldTime = now - 8L * day
        val old = writePrivateAutoV3(context, snapshot.legacy, oldTime)
        val sameDayOld = writePrivateAutoV3(context, snapshot.legacy, now)
        val sameDayBytes = sameDayOld.readBytes()
        val manual = writeVerifiedManualV4(context, snapshot, oldTime)
        val oldBytes = old.readBytes()
        val manualBytes = manual.readBytes()
        assertTrue(old.parentFile!!.canonicalPath.startsWith(context.noBackupFilesDir.canonicalPath + "/"))
        assertTrue(!old.canonicalPath.startsWith(context.filesDir.canonicalPath + "/"))
        assertEquals(snapshot.legacy, (inspectBackupDocument(old.readText()) as BackupDocument.V3).data)
        assertFalse(listBackupFiles(context).any { it.name == old.name })

        // Invalid snapshot must not publish, mark the day or prune the old valid file.
        val invalid = sentinel.copy(id = "fixture-auto-invalid", category = "DOES_NOT_EXIST")
        repository.upsert(invalid)
        assertEquals(AutoBackupResult.FAILED, runDailyPrivateV4BackupIfNeeded(context, repository, budgets, now))
        assertTrue(old.exists())
        assertArrayEquals(oldBytes, old.readBytes())
        assertArrayEquals(manualBytes, manual.readBytes())
        assertEquals(2, listPrivateAutoCompleteBackups(context).size)
        assertArrayEquals(sameDayBytes, sameDayOld.readBytes())
        repository.delete(invalid.id)
        assertEquals(AutoBackupResult.CREATED, runDailyPrivateV4BackupIfNeeded(context, repository, budgets, now))
        assertFalse(old.exists())
        assertArrayEquals(manualBytes, manual.readBytes())
        assertArrayEquals(sameDayBytes, sameDayOld.readBytes())
        val today = listPrivateAutoCompleteBackups(context).single { it.name.startsWith("polino-v4-") }
        val todayFile = privateAutoCompleteFile(context, today.name)
        assertEquals(snapshot, (inspectBackupDocument(todayFile.readText()) as BackupDocument.V4).data)
        assertEquals(AutoBackupResult.TODAY_VERIFIED, runDailyPrivateV4BackupIfNeeded(context, repository, budgets, now + 1))
        assertEquals(2, listPrivateAutoCompleteBackups(context).size)

        // Same-day name alone is not trust: simulate a corrupted copy, require a
        // new verified publication without overwriting the old name or manual copy.
        todayFile.writeText("synthetic-corrupted-file")
        assertEquals(AutoBackupResult.CREATED, runDailyPrivateV4BackupIfNeeded(context, repository, budgets, now + 2))
        assertEquals("synthetic-corrupted-file", todayFile.readText())
        val newest = listPrivateAutoCompleteBackups(context).first { it.name.startsWith("polino-v4-") }
        assertNotEquals(today.name, newest.name)
        assertEquals(snapshot, (inspectBackupDocument(privateAutoCompleteFile(context, newest.name).readText()) as BackupDocument.V4).data)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val raw = """[{"backupVersion":2},{"type":"transaction","id":"fixture-doc","title":"legacy","amount":42,"income":false,"category":"سایر","accountId":"main"}]"""
            val oldUri = writeDocumentsAutoBackup(context, raw, oldTime) ?: error("old Documents fixture publication failed")
            val oldDoc = readDocumentsBackupText(context, oldUri)
            assertEquals(raw, oldDoc)
            val staged = withContext(Dispatchers.IO) {
                StagedDocumentsV2.create(context, raw, now + 10)
            } ?: error("pending Documents fixture creation failed")
            // Pending files must not be listed. Corrupt only the newly staged
            // fixture bytes; the actual finalize must refuse it and remove it.
            assertFalse(listDocumentsAutoBackups(context).any { it.uri == staged.uri })
            context.contentResolver.openOutputStream(staged.uri, "w")!!.use { it.write("bad".toByteArray()) }
            assertNull(withContext(Dispatchers.IO) { staged.finish() })
            assertFalse(listDocumentsAutoBackups(context).any { it.uri == staged.uri })
            val remainingPending = context.contentResolver.query(MediaStore.setIncludePending(staged.uri),
                arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.count } ?: 0
            assertEquals("Failed staging URI must be removed, not merely hidden", 0, remainingPending)
            assertEquals(oldDoc, readDocumentsBackupText(context, oldUri))
            assertNull(writeDocumentsAutoBackup(context, raw + " trailing", now + 11))
            assertEquals(oldDoc, readDocumentsBackupText(context, oldUri))

            // Scheduler failure with malformed real DB content leaves all prior V2 bytes.
            val bad = sentinel.copy(id = "fixture-doc-invalid", title = "")
            repository.upsert(bad)
            assertEquals(AutoBackupResult.FAILED, runDailyAutoBackupIfNeeded(context, repository, budgets, now + 20))
            assertEquals(oldDoc, readDocumentsBackupText(context, oldUri))
            repository.delete(bad.id)
            assertEquals(AutoBackupResult.CREATED, runDailyAutoBackupIfNeeded(context, repository, budgets, now + 20))
            assertFalse(listDocumentsAutoBackups(context).any { it.uri == oldUri })
            val current = listDocumentsAutoBackups(context).single { epochDay(it.info.createdMillis) == epochDay(now) }
            val currentUri = current.uri!!
            val actual = readDocumentsBackupText(context, currentUri)
            assertEquals(BackupFormat.V2, (inspectBackupDocument(actual) as BackupDocument.Older).accepted.format)
            assertEquals(AutoBackupResult.TODAY_VERIFIED, runDailyAutoBackupIfNeeded(context, repository, budgets, now + 21))
            assertEquals(actual, readDocumentsBackupText(context, currentUri))
            assertEquals(1, listDocumentsAutoBackups(context).count { epochDay(it.info.createdMillis) == epochDay(now) })
            // Existing marker is now set for today. Corrupt only our synthetic
            // current file and prove the marker alone cannot suppress a repair.
            context.contentResolver.openOutputStream(currentUri, "w")!!.use { it.write("synthetic-v2-corrupt".toByteArray()) }
            // MediaStore "w" may overwrite without truncating. Preserve the
            // provider's actual corrupted bytes, not an assumed file length.
            val actualCorruptBytes = context.contentResolver.openInputStream(currentUri)!!.use { it.readBytes() }
            val actualCorrupt = actualCorruptBytes.toString(Charsets.UTF_8)
            assertTrue(actualCorrupt.startsWith("synthetic-v2-corrupt"))
            assertTrue(inspectBackupDocument(actualCorrupt) is BackupDocument.Rejected)
            assertEquals(AutoBackupResult.CREATED, runDailyAutoBackupIfNeeded(context, repository, budgets, now + 22))
            assertArrayEquals(actualCorruptBytes, context.contentResolver.openInputStream(currentUri)!!.use { it.readBytes() })
            val currentDayFiles = listDocumentsAutoBackups(context).filter { epochDay(it.info.createdMillis) == epochDay(now) }
            assertEquals(2, currentDayFiles.size)
            val repaired = currentDayFiles.single { it.uri != currentUri }
            assertEquals(BackupFormat.V2, (inspectBackupDocument(readDocumentsBackupText(context, repaired.uri!!)) as BackupDocument.Older).accepted.format)
        } else {
            assertEquals(AutoBackupResult.UNSUPPORTED, runDailyAutoBackupIfNeeded(context, repository, budgets, now))
        }

        // Real UI: private automatic origin is explicitly visible, no share path,
        // primary/budget restore reviews still require separate confirmations.
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        fun requireText(label: String, substring: Boolean = false) {
            try {
                composeRule.waitUntil(15000) { composeRule.onAllNodes(hasText(label, substring = substring)).fetchSemanticsNodes().isNotEmpty() }
            } catch (e: Throwable) {
                val roots = composeRule.onAllNodes(isRoot(), useUnmergedTree = true)
                throw AssertionError("Missing $label\n" + (0 until roots.fetchSemanticsNodes().size).joinToString("\n") { roots[it].printToString(20) }, e)
            }
        }
        fun tap(label: String) {
            val matcher = hasText(label) and hasClickAction()
            composeRule.waitForIdle()
            if (composeRule.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()) {
                val count = composeRule.onAllNodes(hasScrollAction()).fetchSemanticsNodes().size
                for (i in count - 1 downTo 0) {
                    try { composeRule.onAllNodes(hasScrollAction())[i].performScrollToNode(matcher) }
                    catch (_: AssertionError) {} catch (_: IllegalStateException) {}
                    if (composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()) break
                }
            }
            val button = composeRule.onNode(matcher).assertExists()
            try { button.performScrollTo() } catch (_: AssertionError) {} catch (_: IllegalStateException) {}
            button.performClick()
            composeRule.waitForIdle()
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            // Await the real startup path: automatic V4 must appear after normal
            // Home initialization, and Q+ V2 remains on its original startup cadence.
            val realDay = epochDay(System.currentTimeMillis())
            var startupReady = false
            repeat(120) {
                if (!startupReady) {
                    startupReady = context.getSharedPreferences("polino_finance_v1", Context.MODE_PRIVATE)
                        .getBoolean("sms_pattern_seeds_v1", false) &&
                        listPrivateAutoCompleteBackups(context).any { epochDay(it.createdMillis) == realDay } &&
                        (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                            listDocumentsAutoBackups(context).any { epochDay(it.info.createdMillis) == realDay })
                    if (!startupReady) delay(250)
                }
            }
            assertTrue("Real startup automatic copies not observed", startupReady)
            // Synchronize with the actual daily mutexes before creating old-file
            // fixtures. This guarantees retention has finished before sheet open.
            assertEquals(AutoBackupResult.TODAY_VERIFIED, runDailyPrivateV4BackupIfNeeded(context, repository, budgets))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                assertEquals(AutoBackupResult.TODAY_VERIFIED, runDailyAutoBackupIfNeeded(context, repository, budgets))
            val uiOldStamp = (realDay - 8L) * day + day / 3
            val uiOld = writePrivateAutoV4(context, repository.captureManualBackupV4(budgets), uiOldStamp)
            val uiOldBytes = uiOld.readBytes()
            val uiOldDoc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                writeDocumentsAutoBackup(context, """[{"backupVersion":2}]""", uiOldStamp)
                    ?: error("expired UI fixture publication failed")
                else null
            val uiOldDocBytes = uiOldDoc?.let { readDocumentsBackupText(context, it) }
            listOf("com.android.permissioncontroller", "com.google.android.permissioncontroller", "com.android.packageinstaller").forEach { pkg ->
                device.findObject(By.res(pkg, "permission_deny_button"))?.click()
            }
            tap("مدیریت")
            requireText("مدیریت مالی")
            tap("پشتیبان‌گیری و دارایی")
            requireText("پشتیبان‌گیری و بازیابی")
            requireText("خودکار خصوصی، نسخهٔ ۴", substring = true)
            // Mere opening/listing is never retention authority.
            assertArrayEquals(uiOldBytes, uiOld.readBytes())
            if (uiOldDoc != null) assertEquals(uiOldDocBytes, readDocumentsBackupText(context, uiOldDoc))
            val before = repository.captureManualBackupV4(budgets)
            val row = hasTestTag("backup-row-${newest.name}")
            val restore = composeRule.onNode(hasText("بازیابی") and hasClickAction() and hasAnyAncestor(row))
            composeRule.onNode(hasContentDescription("اشتراک پشتیبان") and hasAnyAncestor(row)).assertDoesNotExist()
            restore.performScrollTo().assertIsDisplayed().performClick()
            requireText("بررسی داده‌های اصلی نسخهٔ ۴")
            assertEquals(before, repository.captureManualBackupV4(budgets))
            tap("تأیید ورود داده‌های اصلی")
            requireText("بودجه‌ها هنوز وارد نشده‌اند", substring = true)
            tap("بررسی جداگانه بودجه‌ها")
            requireText("بررسی مستقل بودجه‌های نسخهٔ ۴")
            tap("تأیید ورود بودجه‌ها")
            requireText("ورود دو بخش نسخهٔ ۴ پایان یافت", substring = true)
            assertEquals(before, repository.captureManualBackupV4(budgets))
            // Actual list-origin Documents import uses the same strict classifier.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val listedRaw = """[{"backupVersion":2},{"type":"transaction","id":"fixture-listed-doc","title":"listed","amount":42,"income":false,"category":"سایر","accountId":"main","dateMillis":1762300200000}]"""
                val listedStamp = now + 3000
                val listedUri = writeDocumentsAutoBackup(context, listedRaw, listedStamp) ?: error("listed fixture")
                val listedInfo = listDocumentsAutoBackups(context).single { it.uri == listedUri }.info
                tap("بستن")
                tap("پشتیبان‌گیری و دارایی")
                val listedRow = hasTestTag("backup-row-${listedInfo.name}")
                composeRule.waitUntil(15000) { composeRule.onAllNodes(listedRow).fetchSemanticsNodes().isNotEmpty() }
                composeRule.onNode(hasText("بازیابی") and hasClickAction() and hasAnyAncestor(listedRow))
                    .performScrollTo().assertIsDisplayed().performClick()
                requireText("بازیابی از فایل")
                assertEquals(before, repository.captureManualBackupV4(budgets))
                tap("تأیید بازیابی")
                requireText("ورود بخش‌های پشتیبانی‌شده پایان یافت", substring = true)
                assertTrue(repository.getAll().any { it.id == "fixture-listed-doc" })
            }
        }
    }
}
