package com.polino.app.data

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.polino.app.BuildConfig
import com.polino.app.sms.*
import kotlinx.coroutines.*
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompleteBackupV4ActiveRoomTest {
    @Test fun physicalMigrationAndGuardedV4RoundTripRollback() = runBlocking {
        assertTrue(BuildConfig.DEBUG && android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "stage132b_active_" + UUID.randomUUID()
        val budgetName = name + "_budget"
        val targetName = name + "_target"
        val targetBudgetName = name + "_target_budget"
        val old = Room.databaseBuilder(context, HistoricalPolinoV23::class.java, name).build()
        val oldBudget = Room.databaseBuilder(context, BudgetDatabase::class.java, budgetName).build()
        var migrated: PolinoDatabase? = null
        var target = Room.databaseBuilder(context, PolinoDatabase::class.java, targetName).build()
        var targetBudget = Room.databaseBuilder(context, BudgetDatabase::class.java, targetBudgetName).build()
        val fixture = completeManualFixtureV3()
        val stamp = fixture.primary.transactions.first().dateMillis
        fun metadata(id: Long, link: String?) = SmsProvenanceRecord(
            SmsSourceToken(SmsProviderKey("stage132b_fixture", id), stamp + id, stamp, "b".repeat(64)),
            if (link == null) SmsBindingStatus.DISMISSED else SmsBindingStatus.RECORDED, link)
        val rows = listOf(metadata(1, "tx-01"), metadata(2, "gone-ledger"), metadata(3, null))
        try {
            old.withTransaction {
                with(fixture.primary) {
                    accounts.forEach { old.accountDao().upsert(it) }
                    categories.forEach { old.categoryDao().upsert(it) }
                    transactions.forEach { old.transactionDao().upsert(it) }
                    recurring.forEach { old.recurringDao().upsert(it) }
                    goals.forEach { old.goalDao().upsert(it) }
                    installments.forEach { old.installmentDao().upsert(it) }
                    debts.forEach { old.debtDao().upsert(it) }
                    tasks.forEach { old.taskDao().upsert(it) }
                    events.forEach { old.eventDao().upsert(it) }
                    assets.forEach { old.assetDao().upsert(it) }
                    smsPatterns.forEach { old.smsPatternDao().upsert(it) }
                    chequeReminders.forEach { old.chequeReminderDao().upsert(it) }
                    accountSmsSenders.forEach { old.accountSmsSenderDao().upsert(it) }
                    plans.forEach { old.planDao().upsert(it) }
                    notes.forEach { old.noteDao().upsert(it) }
                }
            }
            oldBudget.withTransaction { fixture.budgets.forEach { oldBudget.budgetDao().upsert(it) } }
            assertEquals(fixture.primary, old.oldPrimarySnapshot())
            old.close()
            val active = Room.databaseBuilder(context, PolinoDatabase::class.java, name)
                .addMigrations(PolinoDatabase.MIGRATION_23_24).build()
            migrated = active
            assertEquals(fixture, captureCompleteBackupV3(active, oldBudget))
            assertTrue(active.smsProvenanceDao().all().isEmpty())
            active.withTransaction { active.smsProvenanceDao().insert(rows.map { it.entity() }) }
            suspend fun capture(db: PolinoDatabase, budget: BudgetDatabase) = db.withTransaction {
                CompleteBackupV4(CompleteBackupV3(readPrimaryRowsInTransactionV3(db), snapshotBudgetsV3(budget)),
                    readProvenanceInTransaction(db))
            }
            val full = capture(active, oldBudget)
            assertEquals(17, full.tableCounts().size)
            assertTrue(full.tableCounts().values.all { it > 0 })
            assertEquals(rows, full.provenance)
            val columns = withContext(Dispatchers.IO) {
                active.openHelper.readableDatabase.query("PRAGMA table_info(sms_provenance_v1)").use {
                    val ix = it.getColumnIndexOrThrow("name"); buildSet { while(it.moveToNext()) add(it.getString(ix)) }
                }
            }
            assertEquals(setOf("namespace","providerRowId","receivedMillis","sentMillis","proof","status","transactionId"), columns)
            val encoded = (encodeCompleteBackupV4(full) as CompleteV3Result.Accepted<String>).value
            val decoded = (inspectBackupDocument(encoded) as BackupDocument.V4).data
            assertEquals(full, decoded)
            suspend fun plan() = (V3PrimaryMergePlan.review(target, decoded.legacy.primary, decoded.provenance) as V3MergePreview.Ready).plan
            val empty = capture(target, targetBudget)
            withContext(Dispatchers.IO) {
                target.openHelper.writableDatabase.execSQL("CREATE TRIGGER fixture_abort_provenance BEFORE INSERT ON sms_provenance_v1 BEGIN SELECT RAISE(ABORT, 'fixture'); END")
            }
            assertTrue(plan().apply(target) is V3MergeApply.Failed)
            assertEquals(empty, capture(target, targetBudget))
            withContext(Dispatchers.IO) { target.openHelper.writableDatabase.execSQL("DROP TRIGGER fixture_abort_provenance") }
            assertTrue(plan().apply(target) is V3MergeApply.Applied)
            assertTrue(snapshotBudgetsV3(targetBudget).isEmpty())
            val bp = (V3BudgetMergePlan.review(target, targetBudget, decoded.legacy.budgets) as V3MergePreview.Ready).plan
            assertTrue(bp.apply(target, targetBudget) is V3MergeApply.Applied)
            assertEquals(full, capture(target, targetBudget))
            val repeat = plan().apply(target) as V3MergeApply.Applied
            assertEquals(0, repeat.summary.newRows)
            assertEquals(full, capture(target, targetBudget))
            target.close(); targetBudget.close()
            target = Room.databaseBuilder(context, PolinoDatabase::class.java, targetName).build()
            targetBudget = Room.databaseBuilder(context, BudgetDatabase::class.java, targetBudgetName).build()
            assertEquals(full, capture(target, targetBudget))
            val resurrection = fixture.primary.copy(transactions = fixture.primary.transactions +
                fixture.primary.transactions.first().copy(id = "gone-ledger"))
            assertTrue(V3PrimaryMergePlan.review(target, resurrection) is V3MergePreview.Rejected)
            assertTrue(V3PrimaryMergePlan.review(target, resurrection, rows) is V3MergePreview.Rejected)
            assertEquals(full, capture(target, targetBudget))
            val changed = fixture.primary.copy(transactions = fixture.primary.transactions.map {
                if (it.id == "tx-01") it.copy(amount = it.amount + 1) else it
            })
            assertTrue(V3PrimaryMergePlan.review(target, changed) is V3MergePreview.Rejected)
            assertEquals(full, capture(target, targetBudget))
            val stale = plan()
            target.smsProvenanceDao().insert(listOf(metadata(4, null).entity()))
            val state = capture(target, targetBudget)
            assertTrue(stale.apply(target) is V3MergeApply.Rejected)
            assertEquals(state, capture(target, targetBudget))
        } finally {
            old.close(); oldBudget.close(); migrated?.close(); target.close(); targetBudget.close()
            listOf(name,budgetName,targetName,targetBudgetName).forEach {
                assertTrue(it.startsWith("stage132b_active_")); context.deleteDatabase(it)
            }
        }
    }
}
