package com.polino.app.data

import android.content.Context
import androidx.room.Room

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

    suspend fun setBudget(yearMonth: String, category: String, limitAmount: Long) {
        dao.upsert(BudgetEntity(yearMonth, category, limitAmount))
    }

    suspend fun deleteBudget(yearMonth: String, category: String) {
        dao.delete(yearMonth, category)
    }
}
