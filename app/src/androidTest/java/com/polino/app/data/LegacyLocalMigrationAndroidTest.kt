package com.polino.app.data

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import com.polino.app.BuildConfig
import com.polino.app.MainActivity
import com.polino.app.sms.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class LegacyLocalMigrationAndroidTest {
    @get:Rule val composeRule = createEmptyComposeRule()
    private fun context(): Context {
        assertTrue(BuildConfig.DEBUG && android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        return ApplicationProvider.getApplicationContext()
    }
    private val stamp = 1762300000000L
    private fun row(id: String, amount: Long = 123L) =
        MoneyTransaction(id, "synthetic ${id}", amount, false, "سایر", stamp, "main")
    private fun metadata(id: Long, link: String) = SmsProvenanceRecord(
        SmsSourceToken(SmsProviderKey("legacy_local_fixture", id), stamp + id, stamp, "b".repeat(64)),
        SmsBindingStatus.RECORDED, link)
    private fun raw(vararg rows: MoneyTransaction): String = transactionsToJson(rows.toList())
    private suspend fun saved(db: PolinoDatabase) = db.withTransaction {
        readPrimaryRowsInTransactionV3(db) to readProvenanceInTransaction(db)
    }

    /** Only unique disposable prefs; inject no actual user/device data. */
    private fun source(prefs: SharedPreferences, raw: String) {
        assertTrue(prefs.edit().putString(LEGACY_LOCAL_SOURCE_KEY, raw).remove(LEGACY_LOCAL_MARKER_KEY).commit())
    }

    @Test fun physicalLegacyMigrationStrictIdentityConflictAndTombstonePreservation() = runBlocking {
        val ctx = context()
        val name = "stage135a0b_identity_" + UUID.randomUUID()
        val prefName = name + "_prefs"
        val prefs = ctx.getSharedPreferences(prefName, Context.MODE_PRIVATE)
        val state = SharedPrefsLegacyLocalState(prefs)
        val db = Room.databaseBuilder(ctx, PolinoDatabase::class.java, name).build()
        try {
            val linked = row("fixture-linked")
            val local = row("fixture-local", 345L)
            val added = row("fixture-new", 678L)
            db.withTransaction {
                db.accountDao().upsert(AccountEntity("main", "Synthetic account"))
                db.categoryDao().upsert(CategoryEntity("سایر", false))
                db.transactionDao().insertPayment(linked.toEntity())
                db.transactionDao().insertPayment(local.toEntity())
                db.debtDao().upsert(DebtEntity("fixture-debt", "synthetic person", 500L, true))
                db.smsProvenanceDao().insert(listOf(metadata(1,"fixture-linked").entity(), metadata(2,"fixture-deleted").entity()))
            }
            val before = saved(db)
            val invalid = listOf(
                """[{"title":"no id","amount":45,"income":false}]""",
                """[{"id":"","title":"blank id","amount":45,"income":false}]""",
                raw(added, added),
                raw(added) + " trailing",
                """[{"backupVersion":2}]""",
                """[{"backupVersion":99}]""",
                """[{"id":"bad-amount","title":"bad","amount":9223372036854775808,"income":false}]""",
                """[{"id":"missing","title":"bad","income":false}]""",
                ""
            )
            for (file in invalid) {
                source(prefs, file)
                val original = state.snapshot()
                assertEquals(LegacyMigrationResult.INVALID_SOURCE, migrateLegacyLocal(db, state))
                assertEquals(original, state.snapshot())
                assertEquals(before, saved(db))
                assertTrue(legacyLocalSourceUnconfirmed(state))
            }

            // Before any write, even if an otherwise valid new row is first.
            for (conflict in listOf(
                raw(added, linked.copy(amount = 999L)),
                raw(added, row("fixture-deleted")),
                raw(added, local.copy(title = "different unprotected row"))
            )) {
                source(prefs, conflict)
                val original = state.snapshot()
                assertEquals(LegacyMigrationResult.CONFLICT, migrateLegacyLocal(db, state))
                assertEquals(original, state.snapshot())
                assertEquals(before, saved(db))
            }

            val valid = raw(linked, added, local)
            source(prefs, valid)
            assertEquals(LegacyMigrationResult.MIGRATED, migrateLegacyLocal(db, state))
            assertEquals(LegacyLocalSnapshot(valid, true, true), state.snapshot())
            assertFalse(legacyLocalSourceUnconfirmed(state))
            val expected = before.first.copy(transactions =
                (before.first.transactions + added.toEntity()).sortedBy { it.id }) to before.second
            assertEquals(expected, saved(db))
            assertEquals(LegacyMigrationResult.ALREADY_MIGRATED, migrateLegacyLocal(db, state))
            assertEquals(expected, saved(db))

            // Genuine historical empty array may be marked, never clear Room.
            source(prefs, " [ ] ")
            assertEquals(LegacyMigrationResult.MIGRATED, migrateLegacyLocal(db, state))
            assertEquals(LegacyLocalSnapshot(" [ ] ", true, true), state.snapshot())
            assertEquals(expected, saved(db))
        } finally {
            db.close()
            assertTrue(name.startsWith("stage135a0b_identity_"))
            ctx.deleteDatabase(name)
            ctx.deleteSharedPreferences(prefName)
        }
    }

    /** Simulate the documented commit-false/cache-changed outcome only on fixture prefs. */
    private class FailMarkerCommitOnce(private val actual: SharedPreferences) : SharedPreferences by actual {
        private val fail = AtomicBoolean(true)
        override fun edit(): SharedPreferences.Editor {
            val editor = actual.edit()
            return object : SharedPreferences.Editor by editor {
                override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                    editor.putBoolean(key, value)
                    return this
                }
                override fun commit(): Boolean {
                    val committed = editor.commit()
                    assertTrue("Fixture disk write itself must succeed", committed)
                    // Return false AFTER the real disposable cache/disk changed.
                    return !fail.compareAndSet(true, false)
                }
            }
        }
    }

    @Test fun physicalLateRollbackStaleSourceMarkerFailureAndConcurrentLostFlagRetry() = runBlocking {
        val ctx = context()
        val name = "stage135a0b_retry_" + UUID.randomUUID()
        val prefName = name + "_prefs"
        val prefs = ctx.getSharedPreferences(prefName, Context.MODE_PRIVATE)
        val state = SharedPrefsLegacyLocalState(prefs)
        var db = Room.databaseBuilder(ctx, PolinoDatabase::class.java, name).build()
        var second: PolinoDatabase? = null
        try {
            val local = row("fixture-existing", 50L)
            val first = row("fixture-first", 100L)
            val late = row("fixture-late", 200L)
            db.transactionDao().insertPayment(local.toEntity())
            val before = saved(db)
            val originalRaw = raw(first, late, local)
            source(prefs, originalRaw)
            val original = state.snapshot()
            withContext(Dispatchers.IO) {
                db.openHelper.writableDatabase.execSQL(
                    "CREATE TRIGGER fixture_abort_late BEFORE INSERT ON transactions WHEN NEW.id='fixture-late' BEGIN SELECT RAISE(ABORT, 'fixture'); END")
            }
            assertEquals(LegacyMigrationResult.WRITE_FAILED, migrateLegacyLocal(db, state))
            assertEquals(original, state.snapshot())
            assertEquals(before, saved(db))
            withContext(Dispatchers.IO) {
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER fixture_abort_late")
            }

            // The input changes after inserts but before Room commits; the
            // entire stale candidate must rollback, and the new raw is retained.
            val newer = raw(row("fixture-newer", 300L))
            val staleState = object : LegacyLocalState by state {
                var reads = 0
                override fun snapshot(): LegacyLocalSnapshot? {
                    reads++
                    if (reads == 3) assertTrue(prefs.edit().putString(LEGACY_LOCAL_SOURCE_KEY, newer).commit())
                    return state.snapshot()
                }
            }
            assertEquals(LegacyMigrationResult.SOURCE_CHANGED, migrateLegacyLocal(db, staleState))
            assertEquals(LegacyLocalSnapshot(newer, false, false), state.snapshot())
            assertEquals(before, saved(db))

            source(prefs, originalRaw)
            val failState = SharedPrefsLegacyLocalState(FailMarkerCommitOnce(prefs))
            assertEquals(LegacyMigrationResult.MARKER_UNCONFIRMED, migrateLegacyLocal(db, failState))
            // A false commit may update the in-memory flag: the adapter must
            // restore the preexisting absence of that flag without touching raw.
            assertEquals(original, state.snapshot())
            assertTrue(legacyLocalSourceUnconfirmed(state))
            val committed = before.first.copy(transactions =
                (before.first.transactions + first.toEntity() + late.toEntity()).sortedBy { it.id }) to before.second
            assertEquals(committed, saved(db))

            // An explicit false marker is also restored (not silently removed).
            assertTrue(prefs.edit().putBoolean(LEGACY_LOCAL_MARKER_KEY, false).commit())
            val explicitFalse = LegacyLocalSnapshot(originalRaw, true, false)
            assertEquals(explicitFalse, state.snapshot())
            assertEquals(LegacyMigrationResult.MARKER_UNCONFIRMED,
                migrateLegacyLocal(db, SharedPrefsLegacyLocalState(FailMarkerCommitOnce(prefs))))
            assertEquals(explicitFalse, state.snapshot())
            assertEquals(committed, saved(db))

            db.close()
            db = Room.databaseBuilder(ctx, PolinoDatabase::class.java, name).build()
            val other = Room.databaseBuilder(ctx, PolinoDatabase::class.java, name).build()
            second = other
            // Lost/unconfirmed marker after durable DB commit: two real handles
            // race, but the replay is an exact no-op, not REPLACE or double insert.
            val results = coroutineScope {
                listOf(async(Dispatchers.IO) { migrateLegacyLocal(db, state) },
                    async(Dispatchers.IO) { migrateLegacyLocal(other, SharedPrefsLegacyLocalState(prefs)) }).awaitAll()
            }
            assertEquals(setOf(LegacyMigrationResult.MIGRATED, LegacyMigrationResult.ALREADY_MIGRATED), results.toSet())
            assertEquals(LegacyLocalSnapshot(originalRaw, true, true), state.snapshot())
            assertEquals(committed, saved(db))
            assertEquals(committed, saved(other))
        } finally {
            db.close(); second?.close()
            assertTrue(name.startsWith("stage135a0b_retry_"))
            ctx.deleteDatabase(name)
            ctx.deleteSharedPreferences(prefName)
        }
    }

    @Test fun actualStartupAndReportsDiscloseBlockedLegacyWhileCurrentLedgerLoads() = runBlocking {
        val ctx = context()
        val prefs = ctx.getSharedPreferences("polino_finance_v1", Context.MODE_PRIVATE)
        val repository = TransactionRepository(ctx)
        assertTrue("Fresh disposable emulator required", repository.getAll().isEmpty())
        assertFalse(prefs.contains(LEGACY_LOCAL_SOURCE_KEY))
        assertFalse(prefs.contains(LEGACY_LOCAL_MARKER_KEY))
        val current = row("fixture-ui-current", 510L)
        repository.getAccounts()
        repository.getCategories()
        repository.upsert(current)
        // Real historical local key in a disposable emulator only. A row
        // without stable identity cannot be guessed or silently skipped.
        val originalRaw = """[{"title":"synthetic old","amount":66,"income":false}]"""
        source(prefs, originalRaw)
        val original = SharedPrefsLegacyLocalState(prefs).snapshot()
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

        fun requireText(label: String, substring: Boolean = false) {
            composeRule.waitUntil(20000) {
                if (device.currentPackageName != ctx.packageName) false
                else try {
                    composeRule.onAllNodes(hasText(label, substring=substring)).fetchSemanticsNodes().isNotEmpty()
                } catch (unready: IllegalStateException) {
                    if (unready.message?.contains("No compose hierarchies found")==true) false else throw unready
                }
            }
        }
        fun tap(label: String) {
            val matcher = hasText(label) and hasClickAction()
            composeRule.waitForIdle()
            if (composeRule.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()) {
                val n = composeRule.onAllNodes(hasScrollAction()).fetchSemanticsNodes().size
                for (i in n-1 downTo 0) {
                    try { composeRule.onAllNodes(hasScrollAction())[i].performScrollToNode(matcher) }
                    catch (_: AssertionError) {} catch (_: IllegalStateException) {}
                    if (composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()) break
                }
            }
            val target = composeRule.onNode(matcher).assertExists()
            try { target.performScrollTo() } catch (_: AssertionError) {} catch (_: IllegalStateException) {}
            target.assertIsDisplayed().performClick()
            composeRule.waitForIdle()
        }
        fun showText(label: String) {
            val matcher = hasText(label)
            if (composeRule.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()) {
                val n = composeRule.onAllNodes(hasScrollAction()).fetchSemanticsNodes().size
                for (i in n-1 downTo 0) {
                    try { composeRule.onAllNodes(hasScrollAction())[i].performScrollToNode(matcher) }
                    catch (_: AssertionError) {} catch (_: IllegalStateException) {}
                    if (composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()) break
                }
            }
            val actual = composeRule.onNode(matcher).assertExists()
            try { actual.performScrollTo() } catch (_: AssertionError) {} catch (_: IllegalStateException) {}
            actual.assertIsDisplayed()
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            // Startup still seeds existing defaults and loads the actual room ledger.
            repeat(120) {
                if (!prefs.getBoolean("sms_pattern_seeds_v1", false)) delay(200)
            }
            assertTrue(prefs.getBoolean("sms_pattern_seeds_v1", false))
            listOf("com.android.permissioncontroller","com.google.android.permissioncontroller","com.android.packageinstaller").forEach { pkg ->
                device.findObject(By.res(pkg, "permission_deny_button"))?.click()
            }
            requireText("مهاجرت سوابق قدیمی انجام نشد", substring=true)
            requireText("بخش واردنشده در دفتر کل و پشتیبان فعلی نیست", substring=true)
            showText(current.title)
            assertEquals(listOf(current), repository.getAll())
            assertEquals(original, SharedPrefsLegacyLocalState(prefs).snapshot())
            tap("گزارش‌ها")
            requireText("مهاجرت سوابق قدیمی انجام نشد", substring=true)
            tap("پشتیبان بانک فعلی و بازیابی")
            requireText("مهاجرت منبع سوابق قدیمی هنوز تأیید نشده است", substring=true)
            requireText("۱۷ جدول بانک اطلاعات فعلی", substring=true)
            assertEquals(listOf(current), repository.getAll())
            assertEquals(original, SharedPrefsLegacyLocalState(prefs).snapshot())
            tap("بستن")
        }
    }
}
