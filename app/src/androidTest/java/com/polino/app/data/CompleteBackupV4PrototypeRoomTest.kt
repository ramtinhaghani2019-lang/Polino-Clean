package com.polino.app.data

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.polino.app.BuildConfig
import com.polino.app.sms.SmsBindingStatus
import com.polino.app.sms.SmsProviderKey
import com.polino.app.sms.SmsSourceToken
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompleteBackupV4PrototypeRoomTest {
    private fun metadata(
        id: Long, status: SmsBindingStatus, tx: String?, namespace: String = "fixture_install_A",
        proof: String = "a".repeat(64), sent: Long? = 1762300000000L
    ) = SmsProvenanceRecord(
        SmsSourceToken(SmsProviderKey(namespace, id), 1762300002000L, sent, proof), status, tx)

    private fun fixture(): CompleteBackupV4 = CompleteBackupV4(
        completeManualFixtureV3(),
        listOf(
            metadata(1, SmsBindingStatus.RECORDED, "tx-01"),
            metadata(2, SmsBindingStatus.RECORDED, "fixture-deleted-ledger"),
            metadata(3, SmsBindingStatus.DISMISSED, null, sent = null),
            metadata(4, SmsBindingStatus.PENDING_REVIEW, null),
            metadata(1, SmsBindingStatus.RECORDED, "tx-02", namespace = "fixture_install_B", proof = "b".repeat(64))
        )
    )

    /** TEST-ONLY raw seeding of new empty isolated v24 databases. No production restore route. */
    private suspend fun seed(db: SmsProvenancePrototypeV24, budget: BudgetDatabase, full: CompleteBackupV4) {
        assertTrue(snapshot(db, budget).tableCounts().values.all { it == 0 })
        db.withTransaction {
            with(full.legacy.primary) {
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
            full.provenance.forEach { p ->
                db.provenanceDao().insertProvenance(PrototypeSmsProvenance(
                    p.source.key.namespace, p.source.key.rowId, p.source.receivedMillis, p.source.sentMillis,
                    p.source.proof, p.status.name, p.transactionId))
            }
        }
        // Independent budget transaction, not a cross-DB atomic operation.
        budget.withTransaction { full.legacy.budgets.forEach { budget.budgetDao().upsert(it) } }
    }

    private suspend fun snapshot(db: SmsProvenancePrototypeV24, budget: BudgetDatabase): CompleteBackupV4 =
        db.withTransaction {
            val old = db.oldPrimarySnapshot()
            val provenance = db.provenanceDao().allBindings().map {
                val b = it.binding()
                SmsProvenanceRecord(b.source, b.status, b.transactionId)
            }
            // Separate internally consistent budget snapshot, primary rows and
            // provenance under the same test-only primary read transaction.
            CompleteBackupV4(CompleteBackupV3(old, snapshotBudgetsV3(budget)), provenance)
        }

    private suspend fun tables(db: RoomDatabase): Set<String> = withContext(Dispatchers.IO) {
        db.openHelper.readableDatabase.query("SELECT name FROM sqlite_master WHERE type='table'").use { cursor ->
            buildSet {
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0)
                    if (!name.startsWith("sqlite_") && name !in setOf("android_metadata", "room_master_table", "room_table_modification_log")) add(name)
                }
            }
        }
    }

    private suspend fun columns(db: RoomDatabase, table: String): Set<String> = withContext(Dispatchers.IO) {
        db.openHelper.readableDatabase.query("PRAGMA table_info($table)").use { cursor ->
            val idx = cursor.getColumnIndexOrThrow("name")
            buildSet { while (cursor.moveToNext()) add(cursor.getString(idx)) }
        }
    }

    private suspend fun assertFullSchema(db: SmsProvenancePrototypeV24, budget: BudgetDatabase, full: CompleteBackupV4) {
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
        assertEquals(expected.keys, tables(db))
        assertEquals(expected.keys + "budgets", full.tableCounts().keys)
        for ((table, fields) in expected) assertEquals(table, fields.split(' ').toSet(), columns(db, table))
        assertEquals(setOf("budgets"), tables(budget))
        assertEquals(setOf("yearMonth", "category", "limitAmount"), columns(budget, "budgets"))
    }

    @Test fun isolatedV24FullSeventeenTablesRoundTripDurablyWithoutActivatingV4() = runBlocking {
        assertTrue(BuildConfig.DEBUG)
        assertTrue("Disposable emulator only", android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefix = "stage132a_v4_fixture_" + UUID.randomUUID()
        val srcName = prefix + "_src"
        val srcBudgetName = prefix + "_src_budget"
        val dstName = prefix + "_dst"
        val dstBudgetName = prefix + "_dst_budget"
        val names = listOf(srcName, srcBudgetName, dstName, dstBudgetName)
        fun primary(name: String) = Room.databaseBuilder(context, SmsProvenancePrototypeV24::class.java, name).build()
        fun budget(name: String) = Room.databaseBuilder(context, BudgetDatabase::class.java, name).build()
        val source = primary(srcName)
        val sourceBudget = budget(srcBudgetName)
        var destination = primary(dstName)
        var destinationBudget = budget(dstBudgetName)
        try {
            val wanted = fixture()
            seed(source, sourceBudget, wanted)
            val actual = snapshot(source, sourceBudget)
            assertEquals(wanted.legacy, actual.legacy)
            assertEquals(wanted.provenance.toSet(), actual.provenance.toSet())
            assertEquals(17, actual.tableCounts().size)
            assertTrue(actual.tableCounts().values.all { it > 0 })
            assertFullSchema(source, sourceBudget, actual)
            assertTrue(validateStandaloneV4(actual).valid)
            val raw = (encodeCompleteBackupV4(actual) as CompleteV3Result.Accepted<String>).value
            val decoded = (decodeCompleteBackupV4(raw) as CompleteV3Result.Accepted<CompleteBackupV4>).value
            assertEquals(actual, decoded)
            assertTrue("Active app still rejects V4", inspectBackupDocument(raw) is BackupDocument.Rejected)
            val old = (encodeCompleteBackupV3(actual.legacy) as CompleteV3Result.Accepted<String>).value
            assertEquals(actual.legacy, (inspectBackupDocument(old) as BackupDocument.V3).data)

            // Actual test-only physical persistence into new empty v24 target.
            // Not a production merge: paired active gate is still pending.
            val initial = snapshot(destination, destinationBudget)
            assertTrue(initial.tableCounts().values.all { it == 0 })
            seed(destination, destinationBudget, decoded)
            assertEquals(actual, snapshot(destination, destinationBudget))
            destination.close()
            destinationBudget.close()
            destination = primary(dstName)
            destinationBudget = budget(dstBudgetName)
            val restored = snapshot(destination, destinationBudget)
            assertEquals(actual, restored)
            assertFullSchema(destination, destinationBudget, restored)
            assertEquals(2, restored.legacy.primary.transactions.size)
            assertTrue(restored.legacy.primary.debts.first().settled)
            assertTrue(restored.legacy.primary.chequeReminders.first().settled)
            assertTrue(restored.provenance.any { it.status == SmsBindingStatus.RECORDED && it.transactionId == "fixture-deleted-ledger" })
            assertFalse(restored.legacy.primary.transactions.any { it.id == "fixture-deleted-ledger" })
            assertTrue(restored.provenance.any { it.status == SmsBindingStatus.DISMISSED && it.transactionId == null && it.source.sentMillis == null })

            // Pure guard on actual isolated snapshots: exact repeat/no new
            // metadata; no active Room apply integration yet.
            val repeat = assessProvenanceMerge(restored.legacy.primary.transactions, restored.provenance,
                actual.legacy.primary.transactions, actual.provenance)
            assertTrue(repeat.accepted)
            assertEquals(actual.provenance.size, repeat.identical)
            assertTrue(repeat.additions.isEmpty())
            assertEquals(setOf("tx-01", "tx-02"), repeat.protectedLedgerNoOps)
            destination.transactionDao().deleteById("tx-01") // owner action in disposable DB only
            val deleted = snapshot(destination, destinationBudget)
            assertTrue(deleted.provenance.any { it.transactionId == "tx-01" })
            val oldV4 = assessProvenanceMerge(deleted.legacy.primary.transactions, deleted.provenance,
                actual.legacy.primary.transactions, actual.provenance)
            assertFalse(oldV4.accepted)
            assertTrue(oldV4.issues.any { it.code == ProvenanceIssueCode.PROTECTED_TOMBSTONE })
            val oldV3 = assessProvenanceMerge(deleted.legacy.primary.transactions, deleted.provenance,
                actual.legacy.primary.transactions, null)
            assertFalse(oldV3.accepted)
            assertTrue(oldV3.issues.any { it.code == ProvenanceIssueCode.PROTECTED_TOMBSTONE })
            assertEquals(deleted, snapshot(destination, destinationBudget))
            assertEquals(actual, snapshot(source, sourceBudget))
        } finally {
            source.close()
            sourceBudget.close()
            destination.close()
            destinationBudget.close()
            names.forEach { name ->
                assertTrue(name.startsWith("stage132a_v4_fixture_"))
                context.deleteDatabase(name)
            }
        }
    }
}
