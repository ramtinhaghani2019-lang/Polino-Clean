package com.polino.app.dashboard

import com.polino.app.data.BudgetEntity
import com.polino.app.data.MoneyTransaction
import java.math.BigInteger

/** Report contents use the same exact read model as on-screen totals. */
internal fun monthlyPdfLines(
    yearMonth: String, accountLabel: String,
    viewed: List<MoneyTransaction>, all: List<MoneyTransaction>, budgets: List<BudgetEntity>
): List<String> {
    val totals = monthTotals(viewed)
    val spent = spentByCategory(viewed)
    val spentAll = spentByCategory(transactionsInMonth(all,yearMonth)).toMap()
    return buildList {
        add("گزارش ماه ${JalaliDate.jalaliMonthDisplay(yearMonth)} ($accountLabel)")
        add("درآمد: ${money(totals.income)}")
        add("هزینه: ${money(totals.expense)}")
        add("مانده: ${money(totals.income - totals.expense)}")
        add("")
        add("هزینه‌ها به تفکیک دسته:")
        spent.forEach { (category,amount) -> add("$category: ${money(amount)}") }
        add("")
        add("بودجه‌ها:")
        budgets.forEach { budget ->
            val amount = spentAll[budget.category] ?: BigInteger.ZERO
            add("${budget.category}: ${money(amount)} از ${money(budget.limitAmount)}")
        }
    }
}
