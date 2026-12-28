package com.polino.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update

@Dao
internal interface RecurringDao {

    @Query("SELECT * FROM recurring ORDER BY title")
    suspend fun getAll(): List<RecurringEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: RecurringEntity)

    // Never resurrect or overwrite an unrelated rule while advancing its marker.
    @Update(onConflict = OnConflictStrategy.ABORT)
    suspend fun updateMaterializedRule(item:RecurringEntity):Int

    @Query("DELETE FROM recurring WHERE id = :id")
    suspend fun deleteById(id: String)

    /** تغییر نام دسته در همه قاعده‌ها (برای تغییر نام دسته). */
    @Query("UPDATE recurring SET category = :newName WHERE category = :oldName")
    suspend fun renameCategory(oldName: String, newName: String)

    /** انتقال قاعده‌های یک حساب به حسابی دیگر (برای حذف حساب). */
    @Query("UPDATE recurring SET accountId = :newId WHERE accountId = :oldId")
    suspend fun reassignAccounts(oldId: String, newId: String)
}
