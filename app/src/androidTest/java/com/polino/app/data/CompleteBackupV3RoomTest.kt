package com.polino.app.data

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.polino.app.BuildConfig
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompleteBackupV3RoomTest {
    @Test
    fun isolatedDurableRoomRoundTripPreservesAllTablesFieldsAndLedger() = runBlocking {
        assertTrue(BuildConfig.DEBUG)
        assertTrue("Disposable Android emulator only", android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefix = "stage126_fixture_" + UUID.randomUUID().toString()
        val srcName = prefix + "_src"
        val srcBudgetName = prefix + "_src_budget"
        val dstName = prefix + "_dst"
        val dstBudgetName = prefix + "_dst_budget"
        val names = listOf(srcName, srcBudgetName, dstName, dstBudgetName)
        fun primary(name: String) = Room.databaseBuilder(context, PolinoDatabase::class.java, name).build()
        fun budget(name: String) = Room.databaseBuilder(context, BudgetDatabase::class.java, name).build()
        val source = primary(srcName)
        val sourceBudget = budget(srcBudgetName)
        var destination = primary(dstName)
        var destinationBudget = budget(dstBudgetName)
        try {
            val wanted = completeManualFixtureV3()
            assertTrue(captureCompleteBackupV3(source, sourceBudget).tableCounts().values.all { it == 0 })
            seedEmptyFixture(source, sourceBudget, wanted)
            val snapshot = captureCompleteBackupV3(source, sourceBudget)
            assertEquals(wanted, snapshot)
            assertEquals(16, snapshot.tableCounts().size)
            assertTrue(snapshot.tableCounts().values.all { it > 0 })

            // Compare the actual live SQLite schema, not just a manually claimed count.
            assertEquals(snapshot.tableCounts().keys - "budgets" + SMS_PROVENANCE_V4_TABLE, appTables(source))
            assertTrue(source.smsProvenanceDao().all().isEmpty())
            assertEquals(setOf("budgets"), appTables(sourceBudget))
            assertSchemaFields(source, sourceBudget)

            val encoded = encodeCompleteBackupV3(snapshot) as? CompleteV3Result.Accepted<String>
                ?: error("valid database snapshot rejected by V3 encoder")
            val decoded = decodeCompleteBackupV3(encoded.value) as? CompleteV3Result.Accepted<CompleteBackupV3>
                ?: error("V3 decoder rejected own valid snapshot")
            assertEquals(snapshot, decoded.value)
            assertTrue("Legacy-only classifier must not accept V3", inspectBackupImport(encoded.value) is BackupImport.Rejected)
            assertEquals(snapshot, (inspectBackupDocument(encoded.value) as BackupDocument.V3).data)
            assertNull(parseBackup(encoded.value))
            assertEquals(snapshot, captureCompleteBackupV3(source, sourceBudget))

            // Test-only raw inserts into a NEW empty isolated target. This is not a
            // production import/merge implementation, and invokes no pay/settle actions.
            assertTrue(captureCompleteBackupV3(destination, destinationBudget).tableCounts().values.all { it == 0 })
            seedEmptyFixture(destination, destinationBudget, decoded.value)
            assertEquals(snapshot, captureCompleteBackupV3(destination, destinationBudget))
            destination.close()
            destinationBudget.close()

            // Actual persisted SQLite records survive closing and reopening both files.
            destination = primary(dstName)
            destinationBudget = budget(dstBudgetName)
            val restored = captureCompleteBackupV3(destination, destinationBudget)
            assertEquals(snapshot, restored)
            assertEquals(snapshot.tableCounts(), restored.tableCounts())
            assertEquals(snapshot.primary.transactions, restored.primary.transactions)
            assertEquals(2, restored.primary.transactions.size)
            assertTrue(restored.primary.debts.first().settled)
            assertTrue(restored.primary.chequeReminders.first().settled)
            assertEquals(1, restored.primary.installments.first().paidCount)
            assertEquals(2, restored.primary.installments.last().paidCount)
            assertEquals("asset", restored.primary.categories[1].parentId)
            assertTrue(restored.primary.categories[1].isInvestment)
            assertEquals("car", restored.primary.categories[1].iconKey)
            assertEquals(0xFF112233L, restored.primary.categories[1].colorArgb)
            assertNull(restored.primary.accounts.first().bankName)
            assertEquals("", restored.primary.accounts.last().bankName)
            assertNull(restored.primary.assets.first().currentPrice)
            assertEquals(0.125, restored.primary.assets.first().quantity, 0.0)
            assertEquals(2.375, restored.primary.assets[1].currentPrice!!, 0.0)
            assertEquals(snapshot, captureCompleteBackupV3(source, sourceBudget))
        } finally {
            source.close()
            sourceBudget.close()
            destination.close()
            destinationBudget.close()
            // Cleanup only newly generated fixture DB names, never app databases.
            names.forEach { name ->
                assertTrue(name.startsWith("stage126_fixture_"))
                context.deleteDatabase(name)
            }
        }
    }

    private suspend fun seedEmptyFixture(db: PolinoDatabase, budget: BudgetDatabase, data: CompleteBackupV3) {
        assertTrue(captureCompleteBackupV3(db, budget).tableCounts().values.all { it == 0 })
        db.withTransaction {
            with(data.primary) {
                accounts.forEach { db.accountDao().upsert(it) }
                categories.forEach { db.categoryDao().upsert(it) }
                transactions.forEach { db.transactionDao().upsert(it) }
                recurring.forEach { db.recurringDao().upsert(it) }
                goals.forEach { db.goalDao().upsert(it) }
                installments.forEach { db.installmentDao().upsert(it) }
                debts.forEach { db.debtDao().upsert(it) }
                tasks.forEach { db.taskDao().upsert(it) }
                events.forEach { db.eventDao().upsert(it) }
                assets.forEach { db.assetDao().upsert(it) }
                smsPatterns.forEach { db.smsPatternDao().upsert(it) }
                chequeReminders.forEach { db.chequeReminderDao().upsert(it) }
                accountSmsSenders.forEach { db.accountSmsSenderDao().upsert(it) }
                plans.forEach { db.planDao().upsert(it) }
                notes.forEach { db.noteDao().upsert(it) }
            }
        }
        // Separate DB transaction. Not an atomic cross-DB restore.
        budget.withTransaction { data.budgets.forEach { budget.budgetDao().upsert(it) } }
    }

    private suspend fun appTables(db: RoomDatabase): Set<String> = withContext(Dispatchers.IO) {
        db.openHelper.readableDatabase.query("SELECT name FROM sqlite_master WHERE type='table'").use { cursor ->
            buildSet {
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0)
                    if (!name.startsWith("sqlite_") && name !in setOf("android_metadata", "room_master_table", "room_table_modification_log"))
                        add(name)
                }
            }
        }
    }

    private suspend fun columns(db: RoomDatabase, table: String): Set<String> = withContext(Dispatchers.IO) {
        db.openHelper.readableDatabase.query("PRAGMA table_info($table)").use { cursor ->
            val columnName = cursor.getColumnIndexOrThrow("name")
            buildSet { while (cursor.moveToNext()) add(cursor.getString(columnName)) }
        }
    }

    private suspend fun assertSchemaFields(db: PolinoDatabase, budget: BudgetDatabase) {
        // A newly added Room column or table that the codec forgot fails this test.
        val expected = mapOf(
            "transactions" to "id title amount income category dateMillis accountId note store",
            "accounts" to "id name bankName",
            "categories" to "name isIncome isInvestment parentId iconKey colorArgb",
            "recurring" to "id title amount income category accountId dayOfMonth startYearMonth lastAppliedYearMonth active",
            "goals" to "id name target accountId savedAmount dueMillis priority category note",
            "installments" to "id title totalAmount monthCount paidCount bankName installmentAmount startMillis accountId",
            "debts" to "id personName amount isReceivable settled accountId dueMillis",
            "tasks" to "id title dueMillis done",
            "events" to "id title dateMillis note",
            "assets" to "id name type unit quantity buyPrice currentPrice accountId note",
            "sms_patterns" to "id sender keywords isFinancial isIncome",
            "cheque_reminders" to "id title amount dueMillis settled note",
            "account_sms_senders" to "accountId sender",
            "plans" to "id title note dueMillis done",
            "notes" to "id title body createdMillis updatedMillis",
            SMS_PROVENANCE_V4_TABLE to "namespace providerRowId receivedMillis sentMillis proof status transactionId"
        )
        for ((table, fields) in expected) assertEquals(table, fields.split(' ').toSet(), columns(db, table))
        assertEquals(setOf("yearMonth", "category", "limitAmount"), columns(budget, "budgets"))
    }
}

internal fun completeManualFixtureV3(): CompleteBackupV3 {
    val now = 1762300000000L
    return CompleteBackupV3(
        PrimaryBackupSnapshotV3(
            transactions = listOf(
                TransactionEntity("tx-01", "خرید \"الف\" 😀", 345L, false, "expense", now, "a-main", "متن\nبعد", "فروشگاه"),
                TransactionEntity("tx-02", "تسویهٔ تاریخی", 600L, true, "income", now + 1, "b-bank", "", "")
            ),
            accounts = listOf(
                AccountEntity("a-main", "اصلی", null),
                AccountEntity("b-bank", "پس‌انداز", "بانک"),
                AccountEntity("c-empty", "آزمایشی", "")
            ),
            categories = listOf(
                CategoryEntity("asset", false, true, null, "bag", 0xFFE53935L),
                CategoryEntity("asset.child", false, true, "asset", "car", 0xFF112233L),
                CategoryEntity("expense", false, false, null, "", -16711936L),
                CategoryEntity("income", true, false, null, "wallet", 0L)
            ),
            recurring = listOf(
                RecurringEntity("r-01", "حقوق", 1000L, true, "income", "b-bank", 1, "1405-07", null, true),
                RecurringEntity("r-02", "اجاره", 500L, false, "expense", "a-main", 31, "1405-01", "1405-08", false)
            ),
            goals = listOf(
                GoalEntity("g-01", "سفر", 5000L, "b-bank", 50L, null, "متوسط", "", ""),
                GoalEntity("g-02", "خانه", 7000L, "a-main", 123L, now, "زیاد", "پس‌انداز", "یادداشت")
            ),
            installments = listOf(
                InstallmentEntity("i-01", "وام", 1200L, 3, 1, null, 400L, now, "a-main"),
                InstallmentEntity("i-02", "خرید", 600L, 2, 2, "", 300L, null, "b-bank")
            ),
            debts = listOf(
                DebtEntity("d-01", "شخص الف", 600L, true, true, "b-bank", null),
                DebtEntity("d-02", "شخص ب", 450L, false, false, "a-main", now)
            ),
            tasks = listOf(TaskEntity("t-01", "کار باز", now, false), TaskEntity("t-02", "کار بسته", now + 1, true)),
            events = listOf(EventEntity("e-01", "رویداد", now, "متن تقویم"), EventEntity("e-02", "رویداد دوم", now + 1, "")),
            assets = listOf(
                AssetEntity("as-01", "طلا", "طلا", "گرم", 0.125, 123.456, null, "a-main", "جزئیات"),
                AssetEntity("as-02", "ارز", "ارز", "واحد", 1.75, 0.5, 2.375, "b-bank", ""),
                AssetEntity("as-03", "واحد کوچک", "سایر", "", 1.0E-9, 1.2E9, 1.3E9, "a-main", "توان")
            ),
            smsPatterns = listOf(
                SmsPatternEntity("s-01", "BANK", "برداشت، خرید", true, false),
                SmsPatternEntity("s-02", "BANK", "واریز", true, true),
                SmsPatternEntity("s-03", "INFO", "", false, false)
            ),
            chequeReminders = listOf(
                ChequeReminderEntity("c-01", "چک پرداخت شده", 900L, now, true, "سوابق"),
                ChequeReminderEntity("c-02", "قبض", 200L, now + 1, false, "")
            ),
            accountSmsSenders = listOf(AccountSmsSenderEntity("a-main", "BANK-A"), AccountSmsSenderEntity("b-bank", "BANK-B")),
            plans = listOf(PlanEntity("p-01", "برنامهٔ باز", "یادداشت", null, false), PlanEntity("p-02", "تمام شده", "", now, true)),
            notes = listOf(NoteEntity("n-01", "یادداشت", "متن\nخط دوم 😀", now, now + 1), NoteEntity("n-02", "خالی", "", 0L, 0L))
        ),
        budgets = listOf(BudgetEntity("1405-07", "expense", 200L), BudgetEntity("1405-08", "asset", 500L), BudgetEntity("1405-08", "expense", 0L))
    )
}
