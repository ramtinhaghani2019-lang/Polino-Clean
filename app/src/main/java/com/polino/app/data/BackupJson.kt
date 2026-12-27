package com.polino.app.data

import java.util.Locale

/** بخش‌های پشتیبانی‌شده در قالب نسخهٔ ۲؛ این مدل شامل تمام داده‌های برنامه نیست. */
internal data class BackupData(
    val transactions: List<MoneyTransaction>,
    val budgets: List<BudgetEntity>,
    val categories: List<CategoryEntity>,
    val accounts: List<AccountEntity>,
    val recurring: List<RecurringEntity>,
    val goals: List<GoalEntity>,
    /** اتصال‌های سرشماره پیامک به حساب‌ها؛ خالی یعنی نسخه قدیمی پشتیبان. */
    val accountSmsSenders: List<AccountSmsSenderEntity> = emptyList(),
    /** اقساط؛ خالی یعنی نسخه قدیمی پشتیبان. */
    val installments: List<InstallmentEntity> = emptyList(),
    /** برنامه‌ها؛ خالی یعنی نسخه قدیمی پشتیبان. */
    val plans: List<PlanEntity> = emptyList(),
    /** یادداشت‌ها؛ خالی یعنی نسخه قدیمی پشتیبان. */
    val notes: List<NoteEntity> = emptyList()
)

/**
 * خروجی JSON تراکنش‌ها برای پشتیبان‌گیری قدیمی. فرمت دقیقاً همان فرمت
 * قدیمی است تا ورود آن با همان تجزیه‌کننده مهاجرت انجام شود؛
 * خروجی جاری برنامه fullBackupToJson است.
 */
internal fun transactionsToJson(transactions: List<MoneyTransaction>): String = buildString {
    append('[')
    transactions.forEachIndexed { index, t ->
        if (index > 0) append(',')
        append(
            "{\"id\":\"${escapeJsonString(t.id)}\"," +
                "\"title\":\"${escapeJsonString(t.title)}\"," +
                "\"amount\":${t.amount}," +
                "\"income\":${t.income}," +
                "\"category\":\"${escapeJsonString(t.category)}\"," +
                "\"dateMillis\":${t.dateMillis}," +
                "\"accountId\":\"${escapeJsonString(t.accountId)}\"}"
        )
    }
    append(']')
}

internal fun escapeJsonString(value: String): String = buildString {
    for (c in value) {
        when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> {
                if (c < ' ') append("\\u%04x".format(Locale.US, c.code)) else append(c)
            }
        }
    }
}

/**
 * خروجی بخش‌های پشتیبانی‌شدهٔ نسخه ۲: آرایه‌ای با نشانگر نسخه در عنصر اول و
 * بقیه عناصر بر اساس "type". واردکننده قدیمی (parseLegacyTransactions)
 * نشانگر و عناصر غیرتراکنش را نادیده می‌گیرد و فقط تراکنش‌ها را می‌خواند،
 * پس فایل جدید با نسخه‌های قدیمی هم سازگار است.
 */
internal fun fullBackupToJson(data: BackupData): String = buildString {
    append("[{\"backupVersion\":2}")
    data.transactions.forEach { t ->
        append(
            ",{\"type\":\"transaction\"," +
                "\"id\":\"${escapeJsonString(t.id)}\"," +
                "\"title\":\"${escapeJsonString(t.title)}\"," +
                "\"amount\":${t.amount}," +
                "\"income\":${t.income}," +
                "\"category\":\"${escapeJsonString(t.category)}\"," +
                "\"dateMillis\":${t.dateMillis}," +
                "\"accountId\":\"${escapeJsonString(t.accountId)}\"," +
                "\"note\":\"${escapeJsonString(t.note)}\"," +
                "\"store\":\"${escapeJsonString(t.store)}\"}"
        )
    }
    data.budgets.forEach { b ->
        append(
            ",{\"type\":\"budget\"," +
                "\"yearMonth\":\"${escapeJsonString(b.yearMonth)}\"," +
                "\"category\":\"${escapeJsonString(b.category)}\"," +
                "\"limitAmount\":${b.limitAmount}}"
        )
    }
    data.categories.forEach { c ->
        val parentJson = c.parentId?.let { "\"${escapeJsonString(it)}\"" } ?: "null"
        append(
            ",{\"type\":\"category\"," +
                "\"name\":\"${escapeJsonString(c.name)}\"," +
                "\"isIncome\":${c.isIncome}," +
                "\"isInvestment\":${c.isInvestment}," +
                "\"parentId\":$parentJson," +
                "\"iconKey\":\"${escapeJsonString(c.iconKey)}\"," +
                "\"colorArgb\":${c.colorArgb}}"
        )
    }
    data.accounts.forEach { a ->
        val bankJson = a.bankName?.let { "\"${escapeJsonString(it)}\"" } ?: "null"
        append(
            ",{\"type\":\"account\"," +
                "\"id\":\"${escapeJsonString(a.id)}\"," +
                "\"name\":\"${escapeJsonString(a.name)}\"," +
                "\"bankName\":$bankJson}"
        )
    }
    data.accountSmsSenders.forEach { link ->
        append(
            ",{\"type\":\"accountSmsSender\"," +
                "\"accountId\":\"${escapeJsonString(link.accountId)}\"," +
                "\"sender\":\"${escapeJsonString(link.sender)}\"}"
        )
    }
    data.installments.forEach { inst ->
        val instBankJson = inst.bankName?.let { "\"${escapeJsonString(it)}\"" } ?: "null"
        val instStartJson = inst.startMillis?.toString() ?: "null"
        append(
            ",{\"type\":\"installment\"," +
                "\"id\":\"${escapeJsonString(inst.id)}\"," +
                "\"title\":\"${escapeJsonString(inst.title)}\"," +
                "\"totalAmount\":${inst.totalAmount}," +
                "\"monthCount\":${inst.monthCount}," +
                "\"paidCount\":${inst.paidCount}," +
                "\"installmentAmount\":${inst.installmentAmount}," +
                "\"bankName\":$instBankJson," +
                "\"startMillis\":$instStartJson," +
                "\"accountId\":\"${escapeJsonString(inst.accountId)}\"}"
        )
    }
    data.recurring.forEach { r ->
        val lastApplied = r.lastAppliedYearMonth?.let { "\"${escapeJsonString(it)}\"" } ?: "null"
        append(
            ",{\"type\":\"recurring\"," +
                "\"id\":\"${escapeJsonString(r.id)}\"," +
                "\"title\":\"${escapeJsonString(r.title)}\"," +
                "\"amount\":${r.amount}," +
                "\"income\":${r.income}," +
                "\"category\":\"${escapeJsonString(r.category)}\"," +
                "\"accountId\":\"${escapeJsonString(r.accountId)}\"," +
                "\"dayOfMonth\":${r.dayOfMonth}," +
                "\"startYearMonth\":\"${escapeJsonString(r.startYearMonth)}\"," +
                "\"lastAppliedYearMonth\":$lastApplied,\"active\":${r.active}}"
        )
    }
    data.goals.forEach { g ->
        val dueJson = g.dueMillis?.toString() ?: "null"
        append(
            ",{\"type\":\"goal\"," +
                "\"id\":\"${escapeJsonString(g.id)}\"," +
                "\"name\":\"${escapeJsonString(g.name)}\"," +
                "\"target\":${g.target}," +
                "\"accountId\":\"${escapeJsonString(g.accountId)}\"," +
                "\"savedAmount\":${g.savedAmount}," +
                "\"dueMillis\":$dueJson," +
                "\"priority\":\"${escapeJsonString(g.priority)}\"," +
                "\"category\":\"${escapeJsonString(g.category)}\"," +
                "\"note\":\"${escapeJsonString(g.note)}\"}"
        )
    }
    data.plans.forEach { p ->
        val planDueJson = p.dueMillis?.toString() ?: "null"
        append(
            ",{\"type\":\"plan\"," +
                "\"id\":\"${escapeJsonString(p.id)}\"," +
                "\"title\":\"${escapeJsonString(p.title)}\"," +
                "\"note\":\"${escapeJsonString(p.note)}\"," +
                "\"dueMillis\":$planDueJson," +
                "\"done\":${p.done}}"
        )
    }
    data.notes.forEach { n ->
        append(
            ",{\"type\":\"note\"," +
                "\"id\":\"${escapeJsonString(n.id)}\"," +
                "\"title\":\"${escapeJsonString(n.title)}\"," +
                "\"body\":\"${escapeJsonString(n.body)}\"," +
                "\"createdMillis\":${n.createdMillis}," +
                "\"updatedMillis\":${n.updatedMillis}}"
        )
    }
    append(']')
}
