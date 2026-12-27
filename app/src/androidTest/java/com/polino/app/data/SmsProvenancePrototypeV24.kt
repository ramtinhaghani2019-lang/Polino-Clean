package com.polino.app.data

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.polino.app.sms.*
import kotlinx.coroutines.CancellationException

/**
 * TEST-ONLY schema/prototype. In androidTest, not a production database,
 * migration, repository, backup format, or live SMS entry point.
 *
 * The existing ledger is physically in the same Room/SQLite database.
 * No FK cascade: deleting/editing the linked ledger must not erase identity.
 */
@Entity(
    tableName = "sms_provenance_v1",
    primaryKeys = ["namespace", "providerRowId"],
    indices = [Index(value = ["transactionId"], unique = true)]
)
internal data class PrototypeSmsProvenance(
    val namespace: String,
    val providerRowId: Long,
    val receivedMillis: Long,
    val sentMillis: Long?,
    val proof: String,
    val status: String,
    val transactionId: String?
) {
    fun binding() = SmsKnownBinding(
        SmsSourceToken(SmsProviderKey(namespace, providerRowId), receivedMillis, sentMillis, proof),
        SmsBindingStatus.valueOf(status),
        transactionId
    )
    override fun toString(): String = "PrototypeSmsProvenance(redacted)"
}

private fun SmsSourceToken.asPrototype(status: SmsBindingStatus, transactionId: String?) =
    PrototypeSmsProvenance(key.namespace, key.rowId, receivedMillis, sentMillis, proof, status.name, transactionId)

@Dao
internal interface PrototypeSmsDao {
    @Query("SELECT * FROM sms_provenance_v1 ORDER BY namespace, providerRowId")
    suspend fun allBindings(): List<PrototypeSmsProvenance>

    @Query("SELECT * FROM sms_provenance_v1 WHERE namespace = :namespace AND providerRowId = :providerRowId")
    suspend fun find(namespace: String, providerRowId: Long): PrototypeSmsProvenance?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertProvenance(value: PrototypeSmsProvenance)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertLedger(value: TransactionEntity)
}

@Database(
    entities = [
        TransactionEntity::class, AccountEntity::class, CategoryEntity::class,
        RecurringEntity::class, GoalEntity::class, InstallmentEntity::class,
        DebtEntity::class, TaskEntity::class, EventEntity::class, AssetEntity::class,
        SmsPatternEntity::class, ChequeReminderEntity::class, AccountSmsSenderEntity::class,
        PlanEntity::class, NoteEntity::class, PrototypeSmsProvenance::class
    ],
    version = 24,
    exportSchema = false
)
internal abstract class SmsProvenancePrototypeV24 : RoomDatabase() {
    abstract fun transactionDao(): TransactionDao
    abstract fun accountDao(): AccountDao
    abstract fun categoryDao(): CategoryDao
    abstract fun recurringDao(): RecurringDao
    abstract fun goalDao(): GoalDao
    abstract fun installmentDao(): InstallmentDao
    abstract fun debtDao(): DebtDao
    abstract fun taskDao(): TaskDao
    abstract fun eventDao(): EventDao
    abstract fun assetDao(): AssetDao
    abstract fun smsPatternDao(): SmsPatternDao
    abstract fun chequeReminderDao(): ChequeReminderDao
    abstract fun accountSmsSenderDao(): AccountSmsSenderDao
    abstract fun planDao(): PlanDao
    abstract fun noteDao(): NoteDao
    abstract fun provenanceDao(): PrototypeSmsDao

    companion object {
        /**
         * Prototype only. Add table/index to an actual disposable v23 DB.
         * No legacy UUID backfill, row updates, deletes or inferred identity.
         */
        val TEST_MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS sms_provenance_v1 (
                    namespace TEXT NOT NULL, providerRowId INTEGER NOT NULL,
                    receivedMillis INTEGER NOT NULL, sentMillis INTEGER,
                    proof TEXT NOT NULL, status TEXT NOT NULL, transactionId TEXT,
                    PRIMARY KEY(namespace, providerRowId)
                )""".trimIndent())
                db.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS index_sms_provenance_v1_transactionId
                    ON sms_provenance_v1(transactionId)""".trimIndent())
            }
        }
    }

    /** Test-only exact old-table snapshot, same canonical ordering as V3. */
    suspend fun oldPrimarySnapshot(): PrimaryBackupSnapshotV3 = withTransaction {
        PrimaryBackupSnapshotV3(
            transactionDao().getAll().sortedBy { it.id },
            accountDao().getAll().sortedBy { it.id },
            categoryDao().getAll().sortedBy { it.name },
            recurringDao().getAll().sortedBy { it.id },
            goalDao().getAll().sortedBy { it.id },
            installmentDao().getAll().sortedBy { it.id },
            debtDao().getAll().sortedBy { it.id },
            taskDao().getAll().sortedBy { it.id },
            eventDao().getAll().sortedBy { it.id },
            assetDao().getAll().sortedBy { it.id },
            smsPatternDao().getAll().sortedBy { it.id },
            chequeReminderDao().getAll().sortedBy { it.id },
            accountSmsSenderDao().getAll().sortedWith(compareBy({ it.accountId }, { it.sender })),
            planDao().getAll().sortedBy { it.id },
            noteDao().getAll().sortedBy { it.id }
        )
    }

    private suspend fun assessCurrent(row: SmsProviderObservation): SmsObservationDecision {
        val rules = SmsRoutingRead.Available(
            smsPatternDao().getAll(),
            accountSmsSenderDao().getAll(),
            accountDao().getAll().map { it.id }.toSet()
        )
        val ledger = SmsLedgerRead.Available(transactionDao().getAll().map { it.toDomain() })
        val provenance = SmsProvenanceRead.Available(provenanceDao().allBindings().map { it.binding() })
        return assessProviderObservation(row, rules, ledger, provenance)
    }

    suspend fun review(row: SmsProviderObservation): SmsObservationDecision = try {
        withTransaction { assessCurrent(row) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        SmsObservationDecision.Review(SmsReviewReason.PROVENANCE_READ_UNAVAILABLE)
    }

    /**
     * Test-only physical commit. A UI review from earlier cannot authorize
     * insertion unless the same candidate is recomputed inside the transaction.
     * Ledger + identity are both ABORT inserts, not REPLACE or IGNORE.
     */
    suspend fun applyReviewed(
        row: SmsProviderObservation,
        expected: SmsObservationDecision.Candidate,
        newLedgerId: String
    ): PrototypeApply = try {
        withTransaction {
            when (val current = assessCurrent(row)) {
                is SmsObservationDecision.AlreadyHandled -> PrototypeApply.AlreadyHandled(current.status)
                is SmsObservationDecision.Review -> PrototypeApply.Review(current.reason)
                SmsObservationDecision.ExplicitNonFinancialRule -> PrototypeApply.NonFinancial
                is SmsObservationDecision.Candidate -> {
                    if (current != expected) return@withTransaction PrototypeApply.StaleReview
                    if (!newLedgerId.matches(Regex("[A-Za-z0-9_-]{1,128}")))
                        return@withTransaction PrototypeApply.InvalidLedgerId
                    if (categoryDao().getAll().none { it.name == "سایر" })
                        return@withTransaction PrototypeApply.MissingCategory
                    val financial = current.financial
                    val ledger = TransactionEntity(
                        newLedgerId, "تراکنش بانکی", financial.amount, financial.income,
                        "سایر", financial.dateMillis, financial.accountId, "", ""
                    )
                    // Both actual Room-generated DAO writes share this transaction.
                    provenanceDao().insertLedger(ledger)
                    provenanceDao().insertProvenance(current.source.asPrototype(SmsBindingStatus.RECORDED, newLedgerId))
                    PrototypeApply.Applied(newLedgerId)
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        PrototypeApply.WriteFailed
    }

    /**
     * Explicit, re-reviewed dismissal creates only a tombstone; it doesn't
     * link/modify/delete historical financial data. Invalid/missing-read plans
     * cannot be persisted. No caller outside instrumentation uses this.
     */
    suspend fun dismissReviewed(row: SmsProviderObservation, expected: SmsObservationDecision): PrototypeApply = try {
        withTransaction {
            val current = assessCurrent(row)
            if (current is SmsObservationDecision.AlreadyHandled)
                return@withTransaction PrototypeApply.AlreadyHandled(current.status)
            if (current != expected) return@withTransaction PrototypeApply.StaleReview
            if (current is SmsObservationDecision.Review && current.reason !in setOf(
                    SmsReviewReason.POSSIBLE_HISTORICAL_MATCH,
                    SmsReviewReason.PATTERN_CONFLICT,
                    SmsReviewReason.ROUTE_ACCOUNT_CONFLICT,
                    SmsReviewReason.UNPARSEABLE
                ))
                return@withTransaction PrototypeApply.Review(current.reason)
            if (!row.source.isValid()) return@withTransaction PrototypeApply.Review(SmsReviewReason.INVALID_OBSERVATION)
            provenanceDao().insertProvenance(row.source.asPrototype(SmsBindingStatus.DISMISSED, null))
            PrototypeApply.Dismissed
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        PrototypeApply.WriteFailed
    }
}

internal sealed class PrototypeApply {
    data class Applied(val transactionId: String) : PrototypeApply()
    data class AlreadyHandled(val status: SmsBindingStatus) : PrototypeApply()
    data class Review(val reason: SmsReviewReason) : PrototypeApply()
    object Dismissed : PrototypeApply()
    object NonFinancial : PrototypeApply()
    object MissingCategory : PrototypeApply()
    object StaleReview : PrototypeApply()
    object InvalidLedgerId : PrototypeApply()
    object WriteFailed : PrototypeApply()
}
