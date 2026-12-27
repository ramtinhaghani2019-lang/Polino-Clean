package com.polino.app.data

import androidx.room.withTransaction

/**
 * Internal V3 contract only. Never used by the current UI/export/autosave.
 * Restore planning and conflict handling are intentionally a separate stage.
 */
internal data class PrimaryBackupSnapshotV3(
    val transactions: List<TransactionEntity>,
    val accounts: List<AccountEntity>,
    val categories: List<CategoryEntity>,
    val recurring: List<RecurringEntity>,
    val goals: List<GoalEntity>,
    val installments: List<InstallmentEntity>,
    val debts: List<DebtEntity>,
    val tasks: List<TaskEntity>,
    val events: List<EventEntity>,
    val assets: List<AssetEntity>,
    val smsPatterns: List<SmsPatternEntity>,
    val chequeReminders: List<ChequeReminderEntity>,
    val accountSmsSenders: List<AccountSmsSenderEntity>,
    val plans: List<PlanEntity>,
    val notes: List<NoteEntity>
)

internal data class CompleteBackupV3(
    val primary: PrimaryBackupSnapshotV3,
    val budgets: List<BudgetEntity>
) {
    /** Exactly the 15 tables declared in PolinoDatabase plus BudgetDatabase's independent table. */
    fun tableCounts(): Map<String, Int> = with(primary) {
        linkedMapOf(
            "transactions" to transactions.size,
            "accounts" to accounts.size,
            "categories" to categories.size,
            "recurring" to recurring.size,
            "goals" to goals.size,
            "installments" to installments.size,
            "debts" to debts.size,
            "tasks" to tasks.size,
            "events" to events.size,
            "assets" to assets.size,
            "sms_patterns" to smsPatterns.size,
            "cheque_reminders" to chequeReminders.size,
            "account_sms_senders" to accountSmsSenders.size,
            "plans" to plans.size,
            "notes" to notes.size,
            "budgets" to budgets.size
        )
    }
}

/**
 * Read all raw primary DAO rows in ONE Room transaction, without calling any
 * repository method that seeds, migrates, settles, pays, or modifies data.
 * Canonical ordering makes equal snapshots comparable independent of SQL tie order.
 */
internal suspend fun snapshotPrimaryV3(db: PolinoDatabase): PrimaryBackupSnapshotV3 =
    db.withTransaction { readPrimaryRowsInTransactionV3(db) }

/** Caller must hold the primary Room transaction; used for authoritative merge reread. */
internal suspend fun readPrimaryRowsInTransactionV3(db: PolinoDatabase): PrimaryBackupSnapshotV3 =
    PrimaryBackupSnapshotV3(
        db.transactionDao().getAll().sortedBy { it.id },
        db.accountDao().getAll().sortedBy { it.id },
        db.categoryDao().getAll().sortedBy { it.name },
        db.recurringDao().getAll().sortedBy { it.id },
        db.goalDao().getAll().sortedBy { it.id },
        db.installmentDao().getAll().sortedBy { it.id },
        db.debtDao().getAll().sortedBy { it.id },
        db.taskDao().getAll().sortedBy { it.id },
        db.eventDao().getAll().sortedBy { it.id },
        db.assetDao().getAll().sortedBy { it.id },
        db.smsPatternDao().getAll().sortedBy { it.id },
        db.chequeReminderDao().getAll().sortedBy { it.id },
        db.accountSmsSenderDao().getAll().sortedWith(compareBy({ it.accountId }, { it.sender })),
        db.planDao().getAll().sortedBy { it.id },
        db.noteDao().getAll().sortedBy { it.id }
    )

/** Separate DB transaction. It is not coordinated atomically with the primary snapshot. */
internal suspend fun snapshotBudgetsV3(db: BudgetDatabase): List<BudgetEntity> =
    db.withTransaction { readBudgetRowsInTransactionV3(db) }

/** Caller must hold the budget Room transaction. */
internal suspend fun readBudgetRowsInTransactionV3(db: BudgetDatabase): List<BudgetEntity> =
    db.budgetDao().getAll().sortedWith(compareBy({ it.yearMonth }, { it.category }))

/**
 * Two sequential, internally consistent snapshots, NOT a cross-database atomic snapshot.
 * This is only a codec fixture/contract until a safe export/restore coordinator exists.
 */
internal suspend fun captureCompleteBackupV3(
    primary: PolinoDatabase, budgets: BudgetDatabase
): CompleteBackupV3 = CompleteBackupV3(snapshotPrimaryV3(primary), snapshotBudgetsV3(budgets))

internal sealed class CompleteV3Result<out T> {
    data class Accepted<T>(val value: T) : CompleteV3Result<T>()
    data class Rejected(val issue: BackupImportIssue, val row: Int? = null) : CompleteV3Result<Nothing>()
}

private class CompleteV3Writer {
    private val out = StringBuilder("[")
    private var row = 0

    fun row(vararg fields: Pair<String, Any?>) {
        if (row > 0) out.append(',')
        row++
        out.append('{')
        fields.forEachIndexed { index, (key, value) ->
            if (index > 0) out.append(',')
            out.append('"').append(escapeJsonString(key)).append("\":")
            when (value) {
                null -> out.append("null")
                is String -> out.append('"').append(escapeJsonString(value)).append('"')
                is Boolean, is Long, is Int -> out.append(value)
                is Double -> {
                    if (!value.isFinite()) throw InvalidBackup(BackupImportIssue.INVALID_VALUE, row)
                    out.append(value.toString())
                }
                else -> throw InvalidBackup(BackupImportIssue.INVALID_VALUE, row)
            }
        }
        out.append('}')
        if (out.length > MAX_IMPORT_BYTES) throw InvalidBackup(BackupImportIssue.TOO_LARGE)
    }

    fun finish(): String = out.append(']').toString()
}

/**
 * V3 header lists every table count (including 0). Encoding is refused unless
 * strict decoding preserves the complete unchanged typed value.
 * The caller must not write/share this internal format from current app UI.
 */
internal fun encodeCompleteBackupV3(data: CompleteBackupV3): CompleteV3Result<String> {
    if (data.tableCounts().values.sumOf { it.toLong() } + 1 > MAX_IMPORT_ROWS)
        return CompleteV3Result.Rejected(BackupImportIssue.TOO_LARGE)
    return try {
        val w = CompleteV3Writer()
        w.row("backupVersion" to 3, *data.tableCounts().map { it.key to it.value }.toTypedArray())
        with(data.primary) {
            transactions.forEach { t -> w.row("type" to "transaction", "id" to t.id,
                "title" to t.title, "amount" to t.amount, "income" to t.income, "category" to t.category,
                "dateMillis" to t.dateMillis, "accountId" to t.accountId, "note" to t.note, "store" to t.store) }
            accounts.forEach { a -> w.row("type" to "account", "id" to a.id,
                "name" to a.name, "bankName" to a.bankName) }
            categories.forEach { c -> w.row("type" to "category", "name" to c.name,
                "isIncome" to c.isIncome, "isInvestment" to c.isInvestment, "parentId" to c.parentId,
                "iconKey" to c.iconKey, "colorArgb" to c.colorArgb) }
            recurring.forEach { r -> w.row("type" to "recurring", "id" to r.id,
                "title" to r.title, "amount" to r.amount, "income" to r.income, "category" to r.category,
                "accountId" to r.accountId, "dayOfMonth" to r.dayOfMonth, "startYearMonth" to r.startYearMonth,
                "lastAppliedYearMonth" to r.lastAppliedYearMonth, "active" to r.active) }
            goals.forEach { g -> w.row("type" to "goal", "id" to g.id,
                "name" to g.name, "target" to g.target, "accountId" to g.accountId, "savedAmount" to g.savedAmount,
                "dueMillis" to g.dueMillis, "priority" to g.priority, "category" to g.category, "note" to g.note) }
            installments.forEach { i -> w.row("type" to "installment", "id" to i.id,
                "title" to i.title, "totalAmount" to i.totalAmount, "monthCount" to i.monthCount,
                "paidCount" to i.paidCount, "bankName" to i.bankName, "installmentAmount" to i.installmentAmount,
                "startMillis" to i.startMillis, "accountId" to i.accountId) }
            debts.forEach { d -> w.row("type" to "debt", "id" to d.id,
                "personName" to d.personName, "amount" to d.amount, "isReceivable" to d.isReceivable,
                "settled" to d.settled, "accountId" to d.accountId, "dueMillis" to d.dueMillis) }
            tasks.forEach { t -> w.row("type" to "task", "id" to t.id,
                "title" to t.title, "dueMillis" to t.dueMillis, "done" to t.done) }
            events.forEach { e -> w.row("type" to "event", "id" to e.id,
                "title" to e.title, "dateMillis" to e.dateMillis, "note" to e.note) }
            assets.forEach { a -> w.row("type" to "asset", "id" to a.id,
                "name" to a.name, "assetType" to a.type, "unit" to a.unit, "quantity" to a.quantity,
                "buyPrice" to a.buyPrice, "currentPrice" to a.currentPrice, "accountId" to a.accountId, "note" to a.note) }
            smsPatterns.forEach { p -> w.row("type" to "smsPattern", "id" to p.id,
                "sender" to p.sender, "keywords" to p.keywords, "isFinancial" to p.isFinancial, "isIncome" to p.isIncome) }
            chequeReminders.forEach { c -> w.row("type" to "chequeReminder", "id" to c.id,
                "title" to c.title, "amount" to c.amount, "dueMillis" to c.dueMillis, "settled" to c.settled, "note" to c.note) }
            accountSmsSenders.forEach { l -> w.row("type" to "accountSmsSender",
                "accountId" to l.accountId, "sender" to l.sender) }
            plans.forEach { p -> w.row("type" to "plan", "id" to p.id,
                "title" to p.title, "note" to p.note, "dueMillis" to p.dueMillis, "done" to p.done) }
            notes.forEach { n -> w.row("type" to "note", "id" to n.id,
                "title" to n.title, "body" to n.body, "createdMillis" to n.createdMillis, "updatedMillis" to n.updatedMillis) }
        }
        data.budgets.forEach { b -> w.row("type" to "budget", "yearMonth" to b.yearMonth,
            "category" to b.category, "limitAmount" to b.limitAmount) }
        val text = w.finish()
        if (text.toByteArray(Charsets.UTF_8).size > MAX_IMPORT_BYTES)
            return CompleteV3Result.Rejected(BackupImportIssue.TOO_LARGE)
        when (val decoded = decodeCompleteBackupV3(text)) {
            is CompleteV3Result.Rejected -> decoded
            is CompleteV3Result.Accepted -> {
                if (decoded.value == data) CompleteV3Result.Accepted(text)
                else CompleteV3Result.Rejected(BackupImportIssue.INVALID_VALUE)
            }
        }
    } catch (e: InvalidBackup) {
        CompleteV3Result.Rejected(e.issue, e.row)
    }
}
