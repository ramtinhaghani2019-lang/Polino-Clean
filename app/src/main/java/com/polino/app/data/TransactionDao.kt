package com.polino.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update

@Dao
internal interface TransactionDao {

    @Query("SELECT * FROM transactions ORDER BY dateMillis DESC")
    suspend fun getAll(): List<TransactionEntity>

    @Query("SELECT * FROM transactions WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): TransactionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: TransactionEntity)

    // A payment may never overwrite a ledger row; any conflict rolls back the transaction.
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertPayment(item: TransactionEntity)

    /** Reviewed edit only: count the actual row; never resurrect a missing ID. */
    @Update(onConflict = OnConflictStrategy.ABORT)
    suspend fun updateReviewedTransaction(item:TransactionEntity):Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(items: List<TransactionEntity>)

    @Query("DELETE FROM transactions WHERE id = :id")
    suspend fun deleteById(id: String)

    /** Reviewed deletion only; require exactly one affected row in its transaction. */
    @Query("DELETE FROM transactions WHERE id = :id")
    suspend fun deleteReviewedById(id:String):Int

    /** انتقال همه تراکنش‌های یک دسته به دسته‌ای دیگر (برای حذف دسته). */
    @Query("UPDATE transactions SET category = :newCategory WHERE category = :oldCategory")
    suspend fun reassignCategory(oldCategory: String, newCategory: String)
}
