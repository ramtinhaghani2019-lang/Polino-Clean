package com.polino.app.data

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.polino.app.BuildConfig
import com.polino.app.sms.*
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SmsProvenancePrototypeRoomTest {
    private val t = 1762300000000L
    private val proofA = "a".repeat(64)
    private val proofB = "b".repeat(64)
    private val ns = "stage131_synthetic_A"
    private val sender = "FIXTURE-SMS"
    private fun observation(
        rowId: Long,
        namespace: String = ns,
        received: Long = t + 2000,
        proof: String = proofA,
        amount: Int = 100
    ) = SmsProviderObservation(
        SmsSourceToken(SmsProviderKey(namespace, rowId), received, t, proof),
        sender, "واریز $amount تومان"
    )
    private fun checkEmulator() {
        assertTrue(BuildConfig.DEBUG)
        assertTrue("Disposable Android emulator only", android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
    }

    private class Fixture(
        val context: Context,
        val name: String,
        val budgetName: String,
        val original: PrimaryBackupSnapshotV3,
        val originalBudgets: List<BudgetEntity>,
        val budgets: BudgetDatabase,
        val db: SmsProvenancePrototypeV24
    ) : AutoCloseable {
        override fun close() {
            db.close()
            budgets.close()
            // Cleanup only newly generated, test-specific DB names.
            assertTrue(name.startsWith("stage131_prototype_"))
            assertTrue(budgetName.startsWith("stage131_prototype_"))
            context.deleteDatabase(name)
            context.deleteDatabase(budgetName)
        }
    }

    private suspend fun seedV23(source: HistoricalPolinoV23, budget: BudgetDatabase) {
        val fixture = completeManualFixtureV3()
        source.withTransaction {
            with(fixture.primary) {
                accounts.forEach { source.accountDao().upsert(it) }
                categories.forEach { source.categoryDao().upsert(it) }
                transactions.forEach { source.transactionDao().upsert(it) }
                recurring.forEach { source.recurringDao().upsert(it) }
                goals.forEach { source.goalDao().upsert(it) }
                installments.forEach { source.installmentDao().upsert(it) }
                debts.forEach { source.debtDao().upsert(it) }
                tasks.forEach { source.taskDao().upsert(it) }
                events.forEach { source.eventDao().upsert(it) }
                assets.forEach { source.assetDao().upsert(it) }
                smsPatterns.forEach { source.smsPatternDao().upsert(it) }
                chequeReminders.forEach { source.chequeReminderDao().upsert(it) }
                accountSmsSenders.forEach { source.accountSmsSenderDao().upsert(it) }
                plans.forEach { source.planDao().upsert(it) }
                notes.forEach { source.noteDao().upsert(it) }
            }
            source.accountDao().upsert(AccountEntity("main", "fixture main"))
            source.accountDao().upsert(AccountEntity("wallet", "fixture other"))
            source.categoryDao().upsert(CategoryEntity("سایر", false))
        }
        budget.withTransaction { fixture.budgets.forEach { budget.budgetDao().upsert(it) } }
    }

    private suspend fun makeFixture(): Fixture {
        checkEmulator()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "stage131_prototype_" + UUID.randomUUID().toString()
        val budgetName = name + "_budget"
        val source = Room.databaseBuilder(context, HistoricalPolinoV23::class.java, name).build()
        val budgets = Room.databaseBuilder(context, BudgetDatabase::class.java, budgetName).build()
        var migrated: SmsProvenancePrototypeV24? = null
        try {
            // Actual production Room v23 schema in a new disposable *different*
            // database filename; never open "polino_db" or user data.
            assertEquals(23, version(source))
            seedV23(source, budgets)
            val snapshot = CompleteBackupV3(source.oldPrimarySnapshot(), snapshotBudgetsV3(budgets))
            assertEquals(16, snapshot.tableCounts().size)
            assertTrue(snapshot.tableCounts().values.all { it > 0 })
            assertEquals(snapshot.tableCounts().keys - "budgets", appTables(source))
            source.close()

            // Actual Room opens the SAME physical file using test-only v24 and
            // validates all entity schemas after running the additive migration.
            val db = Room.databaseBuilder(context, SmsProvenancePrototypeV24::class.java, name)
                .addMigrations(SmsProvenancePrototypeV24.TEST_MIGRATION_23_24).build()
            migrated = db
            assertEquals(24, version(db))
            assertEquals(snapshot.primary, db.oldPrimarySnapshot())
            assertEquals(snapshot.budgets, snapshotBudgetsV3(budgets))
            assertTrue(db.provenanceDao().allBindings().isEmpty())
            assertEquals((snapshot.tableCounts().keys - "budgets") + "sms_provenance_v1", appTables(db))
            return Fixture(context, name, budgetName, snapshot.primary, snapshot.budgets, budgets, db)
        } catch (e: Throwable) {
            source.close()
            migrated?.close()
            budgets.close()
            context.deleteDatabase(name)
            context.deleteDatabase(budgetName)
            throw e
        }
    }

    private suspend fun version(db: RoomDatabase): Int = withContext(Dispatchers.IO) {
        db.openHelper.readableDatabase.query("PRAGMA user_version").use {
            assertTrue(it.moveToFirst())
            it.getInt(0)
        }
    }
    private suspend fun appTables(db: RoomDatabase): Set<String> = withContext(Dispatchers.IO) {
        db.openHelper.readableDatabase.query("SELECT name FROM sqlite_master WHERE type='table'").use { cursor ->
            buildSet {
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0)
                    if (!name.startsWith("sqlite_") && name !in setOf("android_metadata", "room_master_table", "room_table_modification_log")) add(name)
                }
            }
        }
    }

    @Test fun physicalMigrationRetainsEveryOldEntityAndAddsNoInferredIdentity() = runBlocking {
        makeFixture().use { f ->
            val db = f.db
            val columns = withContext(Dispatchers.IO) {
                db.openHelper.readableDatabase.query("PRAGMA table_info(sms_provenance_v1)").use { cursor ->
                    val nameIndex = cursor.getColumnIndexOrThrow("name")
                    buildSet { while (cursor.moveToNext()) add(cursor.getString(nameIndex)) }
                }
            }
            assertEquals(setOf("namespace", "providerRowId", "receivedMillis", "sentMillis", "proof", "status", "transactionId"), columns)
            val primaryKey = withContext(Dispatchers.IO) {
                db.openHelper.readableDatabase.query("PRAGMA table_info(sms_provenance_v1)").use { cursor ->
                    val nameIndex = cursor.getColumnIndexOrThrow("name")
                    val pkIndex = cursor.getColumnIndexOrThrow("pk")
                    buildMap { while (cursor.moveToNext()) if (cursor.getInt(pkIndex) > 0) put(cursor.getString(nameIndex), cursor.getInt(pkIndex)) }
                }
            }
            assertEquals(mapOf("namespace" to 1, "providerRowId" to 2), primaryKey)
            val uniqueIndex = withContext(Dispatchers.IO) {
                db.openHelper.readableDatabase.query("PRAGMA index_list(sms_provenance_v1)").use { cursor ->
                    val nameIndex = cursor.getColumnIndexOrThrow("name")
                    val uniqueIndex = cursor.getColumnIndexOrThrow("unique")
                    var found = false
                    while (cursor.moveToNext()) {
                        if (cursor.getString(nameIndex) == "index_sms_provenance_v1_transactionId" && cursor.getInt(uniqueIndex) == 1) found = true
                    }
                    found
                }
            }
            assertTrue(uniqueIndex)
            assertEquals(f.original, db.oldPrimarySnapshot())
            assertEquals(f.originalBudgets, snapshotBudgetsV3(f.budgets))
            assertTrue(db.provenanceDao().allBindings().isEmpty())
        }
    }

    @Test fun simultaneousLiveAndRescanClaimSamePhysicalIdentityOnceThenRetainDistinctRows() = runBlocking {
        makeFixture().use { f ->
            val db = f.db
            val other = Room.databaseBuilder(f.context, SmsProvenancePrototypeV24::class.java, f.name).build()
            try {
                assertEquals(24, version(other))
                val obs = observation(1)
                val expectedA = db.review(obs) as SmsObservationDecision.Candidate
                val expectedB = other.review(obs) as SmsObservationDecision.Candidate
                assertEquals(expectedA, expectedB)
                // Independently constructed Room instances on the SAME physical
                // SQLite file; both optimistic reads precede both commits.
                val (firstResult, secondResult) = coroutineScope {
                    val gate = CompletableDeferred<Unit>()
                    val live = async(Dispatchers.IO) {
                        gate.await()
                        db.applyReviewed(obs, expectedA, "fixture-live-candidate")
                    }
                    val scan = async(Dispatchers.IO) {
                        gate.await()
                        other.applyReviewed(obs, expectedB, "fixture-scan-candidate")
                    }
                    gate.complete(Unit)
                    live.await() to scan.await()
                }
                val results = listOf(firstResult, secondResult)
                assertEquals(1, results.count { it is PrototypeApply.Applied })
                assertEquals(1, results.count { it == PrototypeApply.AlreadyHandled(SmsBindingStatus.RECORDED) })
                val linked = (results.single { it is PrototypeApply.Applied } as PrototypeApply.Applied).transactionId
                val bindings = db.provenanceDao().allBindings()
                assertEquals(1, bindings.size)
                assertEquals(linked, bindings.single().transactionId)
                assertEquals(obs.source, bindings.single().binding().source)
                val ledger = db.transactionDao().getAll()
                assertEquals(f.original.transactions.size + 1, ledger.size)
                assertTrue(ledger.containsAll(f.original.transactions))
                assertEquals(100L, ledger.single { it.id == linked }.amount)
                assertEquals("", ledger.single { it.id == linked }.note)
                assertEquals("", ledger.single { it.id == linked }.store)

                // Identical text/time/proof, distinct provider row ID remains distinct
                // even within the previously destructive five-minute window.
                val distinct = observation(2)
                val reviewedDistinct = db.review(distinct) as SmsObservationDecision.Candidate
                assertEquals(PrototypeApply.Applied("fixture-second-distinct"),
                    other.applyReviewed(distinct, reviewedDistinct, "fixture-second-distinct"))
                assertEquals(2, db.provenanceDao().allBindings().size)
                assertEquals(f.original.transactions.size + 2, db.transactionDao().getAll().size)
                assertEquals(PrototypeApply.AlreadyHandled(SmsBindingStatus.RECORDED),
                    db.applyReviewed(obs, expectedA, "fixture-never-inserted"))

                // Actual DB constraints reject duplicate key or a second link to
                // the same ledger transaction, even if a future caller errs.
                val first = db.provenanceDao().find(ns, 1)!!
                assertTrue(runCatching { db.withTransaction { db.provenanceDao().insertProvenance(first) } }.isFailure)
                assertTrue(runCatching {
                    db.withTransaction { db.provenanceDao().insertProvenance(first.copy(providerRowId = 99L)) }
                }.isFailure)
                assertEquals(2, db.provenanceDao().allBindings().size)
                assertEquals(f.originalBudgets, snapshotBudgetsV3(f.budgets))

                // New installation namespace is not the previous source proof.
                val cross = observation(2, namespace = "stage131_synthetic_B")
                val crossReview = db.review(cross) as SmsObservationDecision.Review
                assertEquals(SmsReviewReason.POSSIBLE_HISTORICAL_MATCH, crossReview.reason)
                assertTrue(crossReview.candidateTransactionIds.contains("fixture-second-distinct"))
                assertEquals(PrototypeApply.Review(SmsReviewReason.POSSIBLE_HISTORICAL_MATCH),
                    db.applyReviewed(cross, reviewedDistinct, "fixture-no-cross-write"))
                assertEquals(2, db.provenanceDao().allBindings().size)
            } finally { other.close() }
        }
    }

    @Test fun migrationPrototypeRejectsStaleInvalidAndHistoricalReviewThenPreservesTombstones() = runBlocking {
        makeFixture().use { f ->
            val db = f.db
            val obs = observation(10)
            val initial = db.review(obs) as SmsObservationDecision.Candidate
            assertEquals("main", initial.financial.accountId)
            val originalLedger = db.transactionDao().getAll().toSet()
            // Authoritative route changed after review: no unsafe old-account post.
            db.accountSmsSenderDao().upsert(AccountSmsSenderEntity("wallet", "FIXTURE"))
            assertEquals(PrototypeApply.StaleReview, db.applyReviewed(obs, initial, "fixture-stale"))
            assertEquals(originalLedger, db.transactionDao().getAll().toSet())
            assertTrue(db.provenanceDao().allBindings().isEmpty())
            val refreshed = db.review(obs) as SmsObservationDecision.Candidate
            assertEquals("wallet", refreshed.financial.accountId)
            assertEquals(PrototypeApply.InvalidLedgerId, db.applyReviewed(obs, refreshed, ""))
            assertTrue(db.provenanceDao().allBindings().isEmpty())
            val invalid = observation(0)
            assertEquals(PrototypeApply.Review(SmsReviewReason.INVALID_OBSERVATION),
                db.applyReviewed(invalid, refreshed.copy(source = invalid.source), "fixture-invalid"))
            assertEquals(originalLedger, db.transactionDao().getAll().toSet())

            assertEquals(PrototypeApply.Applied("fixture-recorded"), db.applyReviewed(obs, refreshed, "fixture-recorded"))
            val record = db.transactionDao().getAll().single { it.id == "fixture-recorded" }
            assertEquals("wallet", record.accountId)
            // User edits/deletes in this synthetic DB. Identity survives and never resurrects.
            db.transactionDao().upsert(record.copy(title = "owner edited", amount = 999L))
            assertEquals(PrototypeApply.AlreadyHandled(SmsBindingStatus.RECORDED),
                db.applyReviewed(obs, refreshed, "fixture-no-repeat-edit"))
            assertEquals("owner edited", db.transactionDao().getAll().single { it.id == "fixture-recorded" }.title)
            db.transactionDao().deleteById("fixture-recorded")
            assertEquals(PrototypeApply.AlreadyHandled(SmsBindingStatus.RECORDED),
                db.applyReviewed(obs, refreshed, "fixture-no-repeat-delete"))
            assertEquals("fixture-recorded", db.provenanceDao().find(ns, 10)!!.transactionId)
            assertEquals(originalLedger, db.transactionDao().getAll().toSet())
            val changedToken = observation(10, proof = proofB)
            assertEquals(PrototypeApply.Review(SmsReviewReason.PROVIDER_IDENTITY_CHANGED),
                db.applyReviewed(changedToken, refreshed, "fixture-no-reused-id"))

            // A legacy/manual row near source time requires explicit review, not
            // title-based auto-dedup or a link guessed from historical UUID.
            val legacy = TransactionEntity("fixture-legacy-uuid", "manual title", 100L, true, "سایر",
                t + 1000, "wallet", "", "")
            db.transactionDao().upsert(legacy)
            val ambiguous = observation(11)
            val review = db.review(ambiguous) as SmsObservationDecision.Review
            assertEquals(SmsReviewReason.POSSIBLE_HISTORICAL_MATCH, review.reason)
            assertEquals(listOf(legacy.id), review.candidateTransactionIds)
            assertEquals(PrototypeApply.Review(SmsReviewReason.POSSIBLE_HISTORICAL_MATCH),
                db.applyReviewed(ambiguous, refreshed, "fixture-no-historical-link"))
            val beforeDismiss = db.transactionDao().getAll().toSet()
            assertEquals(PrototypeApply.Dismissed, db.dismissReviewed(ambiguous, review))
            assertEquals(beforeDismiss, db.transactionDao().getAll().toSet())
            assertEquals(SmsBindingStatus.DISMISSED, db.provenanceDao().find(ns, 11)!!.binding().status)
            assertNull(db.provenanceDao().find(ns, 11)!!.transactionId)
            assertEquals(PrototypeApply.AlreadyHandled(SmsBindingStatus.DISMISSED), db.dismissReviewed(ambiguous, review))
            assertEquals(PrototypeApply.AlreadyHandled(SmsBindingStatus.DISMISSED),
                db.applyReviewed(ambiguous, refreshed, "fixture-no-resurrection"))
            assertEquals(2, db.provenanceDao().allBindings().size)
            assertEquals(beforeDismiss, db.transactionDao().getAll().toSet())
            assertEquals(f.originalBudgets, snapshotBudgetsV3(f.budgets))
        }
    }

    @Test fun lateProvenanceFailureAndLedgerCollisionRollBackBothThenFreshRetry() = runBlocking {
        makeFixture().use { f ->
            val db = f.db
            val obs = observation(80, amount = 170)
            val expected = db.review(obs) as SmsObservationDecision.Candidate
            val original = db.oldPrimarySnapshot()
            assertTrue(db.provenanceDao().allBindings().isEmpty())
            // Deterministic failure AFTER the actual ledger ABORT insert.
            withContext(Dispatchers.IO) {
                db.openHelper.writableDatabase.execSQL("""
                    CREATE TRIGGER fixture_abort_provenance BEFORE INSERT ON sms_provenance_v1
                    WHEN NEW.providerRowId = 80
                    BEGIN SELECT RAISE(ABORT, 'fixture failure'); END
                """.trimIndent())
            }
            assertEquals(PrototypeApply.WriteFailed, db.applyReviewed(obs, expected, "fixture-rollback-ledger"))
            assertEquals(original, db.oldPrimarySnapshot())
            assertTrue(db.provenanceDao().allBindings().isEmpty())
            assertNull(db.provenanceDao().find(ns, 80))
            withContext(Dispatchers.IO) {
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER fixture_abort_provenance")
            }

            // Existing actual old ledger ID cannot be replaced by a failed claim.
            val collisionId = original.transactions.first().id
            assertEquals(PrototypeApply.WriteFailed, db.applyReviewed(obs, expected, collisionId))
            assertEquals(original, db.oldPrimarySnapshot())
            assertTrue(db.provenanceDao().allBindings().isEmpty())
            val fresh = db.review(obs) as SmsObservationDecision.Candidate
            assertEquals(expected, fresh)
            assertEquals(PrototypeApply.Applied("fixture-rollback-ledger"),
                db.applyReviewed(obs, fresh, "fixture-rollback-ledger"))
            assertEquals(1, db.provenanceDao().allBindings().size)
            assertEquals(original.transactions.size + 1, db.transactionDao().getAll().size)
            assertTrue(db.transactionDao().getAll().containsAll(original.transactions))
            assertEquals(f.originalBudgets, snapshotBudgetsV3(f.budgets))
        }
    }
}
