package com.polino.app.data

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException

internal enum class BudgetWriteResult { APPLIED, STALE, INVALID, FAILED }

internal data class ReviewedBudgetWrite(val expected:BudgetEntity?,val proposed:BudgetEntity)

/** Same BudgetDatabase only. Primary category lifecycle is independent. */
internal suspend fun saveReviewedBudget(database:BudgetDatabase,input:ReviewedBudgetWrite):BudgetWriteResult {
    val expected=input.expected
    val proposed=input.proposed
    if(proposed.yearMonth.isBlank()||proposed.category.isBlank()||proposed.limitAmount<=0L||
        (expected!=null&&(expected.yearMonth!=proposed.yearMonth||expected.category!=proposed.category)))
        return BudgetWriteResult.INVALID
    return try {
        database.withTransaction {
            val dao=database.budgetDao()
            if(dao.getByKey(proposed.yearMonth,proposed.category)!=expected)
                return@withTransaction BudgetWriteResult.STALE
            if(expected==null)dao.insertReviewed(proposed)
            else check(dao.updateReviewed(proposed)==1){"Reviewed budget update must affect one row"}
            BudgetWriteResult.APPLIED
        }
    }catch(e:CancellationException){throw e}
    catch(_:Exception){BudgetWriteResult.FAILED}
}

/** Compare the immutable displayed budget and delete one exact row in the
 * same BudgetDatabase transaction. Never delete a replacement row. */
internal suspend fun deleteReviewedBudget(database:BudgetDatabase,expected:BudgetEntity):BudgetWriteResult {
    if(expected.yearMonth.isBlank()||expected.category.isBlank())return BudgetWriteResult.INVALID
    return try {
        database.withTransaction {
            val dao=database.budgetDao()
            if(dao.getByKey(expected.yearMonth,expected.category)!=expected)
                return@withTransaction BudgetWriteResult.STALE
            check(dao.deleteReviewed(expected.yearMonth,expected.category,expected.limitAmount)==1){
                "Reviewed budget delete must affect one row"
            }
            BudgetWriteResult.APPLIED
        }
    }catch(e:CancellationException){throw e}
    catch(_:Exception){BudgetWriteResult.FAILED}
}

internal class BudgetRepository(context: Context) {
    private val database = Room.databaseBuilder(
        context.applicationContext, BudgetDatabase::class.java, "polino_budgets_db"
    ).build()
    private val dao = database.budgetDao()
    suspend fun snapshotV3() = snapshotBudgetsV3(database)
    suspend fun reviewV3(primary: PolinoDatabase, input: List<BudgetEntity>) =
        V3BudgetMergePlan.review(primary, database, input)
    suspend fun applyV3(primary: PolinoDatabase, plan: V3BudgetMergePlan) =
        plan.apply(primary, database)

    suspend fun getBudgets(yearMonth: String): List<BudgetEntity> =
        dao.getForMonth(yearMonth)

    suspend fun getAllBudgets(): List<BudgetEntity> = dao.getAll()

    suspend fun currentReviewedBudget(yearMonth:String,category:String):BudgetEntity? =
        dao.getByKey(yearMonth,category)

    suspend fun writeReviewedBudget(input:ReviewedBudgetWrite):BudgetWriteResult =
        saveReviewedBudget(database,input)

    suspend fun setBudget(yearMonth: String, category: String, limitAmount: Long) {
        dao.upsert(BudgetEntity(yearMonth, category, limitAmount))
    }

    suspend fun removeReviewedBudget(expected:BudgetEntity):BudgetWriteResult =
        deleteReviewedBudget(database,expected)

    suspend fun deleteBudget(yearMonth: String, category: String) {
        dao.delete(yearMonth, category)
    }
}
