package com.polino.app.data

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        TransactionEntity::class,
        AccountEntity::class,
        CategoryEntity::class,
        RecurringEntity::class,
        GoalEntity::class,
        InstallmentEntity::class,
        DebtEntity::class,
        TaskEntity::class,
        EventEntity::class,
        AssetEntity::class,
        SmsPatternEntity::class,
        ChequeReminderEntity::class,
        AccountSmsSenderEntity::class,
        PlanEntity::class,
        NoteEntity::class
    ],
    version = 23,
    exportSchema = false
)
internal abstract class HistoricalPolinoV23 : RoomDatabase() {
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
    abstract fun v3PrimaryMergeDao(): V3PrimaryMergeDao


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


}
