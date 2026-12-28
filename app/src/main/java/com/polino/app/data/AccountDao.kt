package com.polino.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
internal interface AccountDao {

    @Query("SELECT * FROM accounts ORDER BY name")
    suspend fun getAll(): List<AccountEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(account: AccountEntity)

    @Query("DELETE FROM accounts WHERE id = :id")
    suspend fun deleteById(id: String)

    /** انتقال همه تراکنش‌های یک حساب به حسابی دیگر (برای حذف حساب). */
    @Query("UPDATE transactions SET accountId = :newId WHERE accountId = :oldId")
    suspend fun reassignTransactions(oldId: String, newId: String)
    @Query("SELECT COUNT(*) FROM transactions WHERE accountId = :id")
    suspend fun countTransactionsForDeletion(id: String): Long

    @Query("SELECT COUNT(*) FROM goals WHERE accountId = :id")
    suspend fun countGoalsForDeletion(id: String): Long

    @Query("SELECT COUNT(*) FROM recurring WHERE accountId = :id")
    suspend fun countRecurringForDeletion(id: String): Long

    @Query("SELECT COUNT(*) FROM installments WHERE accountId = :id")
    suspend fun countInstallmentsForDeletion(id: String): Long

    @Query("SELECT COUNT(*) FROM debts WHERE accountId = :id")
    suspend fun countDebtsForDeletion(id: String): Long

    @Query("SELECT COUNT(*) FROM assets WHERE accountId = :id")
    suspend fun countAssetsForDeletion(id: String): Long

    @Query("SELECT COUNT(*) FROM account_sms_senders WHERE accountId = :id")
    suspend fun countSendersForDeletion(id: String): Long

    @Query("DELETE FROM accounts WHERE id = :id")
    suspend fun deleteReviewedEmptyById(id: String): Int

}
