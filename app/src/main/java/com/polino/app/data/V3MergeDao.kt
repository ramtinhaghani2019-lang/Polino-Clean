package com.polino.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy

/** Dedicated insert-only DAOs. A constraint failure aborts the caller's Room transaction. */
@Dao
internal interface V3PrimaryMergeDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertTransactions(rows: List<TransactionEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAccounts(rows: List<AccountEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCategories(rows: List<CategoryEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRecurring(rows: List<RecurringEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertGoals(rows: List<GoalEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertInstallments(rows: List<InstallmentEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertDebts(rows: List<DebtEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertTasks(rows: List<TaskEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertEvents(rows: List<EventEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAssets(rows: List<AssetEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSmsPatterns(rows: List<SmsPatternEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertChequeReminders(rows: List<ChequeReminderEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAccountSmsSenders(rows: List<AccountSmsSenderEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertPlans(rows: List<PlanEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertNotes(rows: List<NoteEntity>)
}

@Dao
internal interface V3BudgetMergeDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertBudgets(rows: List<BudgetEntity>)
}
