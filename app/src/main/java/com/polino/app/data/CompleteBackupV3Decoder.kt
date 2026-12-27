package com.polino.app.data

/**
 * Internal V3 decoder. It has no write operations and is not called by
 * inspectBackupImport or any current backup/restore screen.
 */
internal fun decodeCompleteBackupV3(raw: String): CompleteV3Result<CompleteBackupV3> {
    if (raw.length > MAX_IMPORT_BYTES || raw.toByteArray(Charsets.UTF_8).size > MAX_IMPORT_BYTES)
        return CompleteV3Result.Rejected(BackupImportIssue.TOO_LARGE)
    return try {
        CompleteV3Result.Accepted(decodeV3Rows(FlatBackupJson(raw, allowDecimals = true).read()))
    } catch (e: InvalidBackup) {
        CompleteV3Result.Rejected(e.issue, e.row)
    }
}

private val V3_TABLES = listOf(
    "transactions", "accounts", "categories", "recurring", "goals", "installments",
    "debts", "tasks", "events", "assets", "sms_patterns", "cheque_reminders",
    "account_sms_senders", "plans", "notes", "budgets"
)

private fun decodeV3Rows(rows: List<Map<String, Any?>>): CompleteBackupV3 {
    val first = rows.firstOrNull() ?: throw InvalidBackup(BackupImportIssue.INVALID_MARKER, 1)
    val header = BackupRow(first, 1)
    val version = first["backupVersion"]
    if (version !is Long) header.fail(BackupImportIssue.INVALID_MARKER)
    if (version != 3L) header.fail(BackupImportIssue.UNSUPPORTED_VERSION)
    header.exactFields("backupVersion", *V3_TABLES.toTypedArray())
    val expected = V3_TABLES.associateWith { header.int(it, 0, MAX_IMPORT_ROWS - 1) }
    if (expected.values.sumOf { it.toLong() } != (rows.size - 1).toLong())
        header.fail(BackupImportIssue.INVALID_VALUE)

    val transactions = mutableListOf<TransactionEntity>()
    val accounts = mutableListOf<AccountEntity>()
    val categories = mutableListOf<CategoryEntity>()
    val recurring = mutableListOf<RecurringEntity>()
    val goals = mutableListOf<GoalEntity>()
    val installments = mutableListOf<InstallmentEntity>()
    val debts = mutableListOf<DebtEntity>()
    val tasks = mutableListOf<TaskEntity>()
    val events = mutableListOf<EventEntity>()
    val assets = mutableListOf<AssetEntity>()
    val smsPatterns = mutableListOf<SmsPatternEntity>()
    val chequeReminders = mutableListOf<ChequeReminderEntity>()
    val accountSmsSenders = mutableListOf<AccountSmsSenderEntity>()
    val plans = mutableListOf<PlanEntity>()
    val notes = mutableListOf<NoteEntity>()
    val budgets = mutableListOf<BudgetEntity>()
    val identities = mutableSetOf<List<String>>()
    val normalizedSenders = mutableSetOf<String>()

    for (index in 1 until rows.size) {
        val row = BackupRow(rows[index], index + 1)
        if (row.values.containsKey("backupVersion")) row.fail(BackupImportIssue.INVALID_MARKER)
        val type = row.text("type", nonBlank = true)
        fun unique(vararg components: String) {
            if (!identities.add(listOf(type) + components)) row.fail(BackupImportIssue.DUPLICATE)
        }
        fun schema(vararg fields: String) { row.exactFields("type", *fields) }

        with(row) {
            when (type) {
                "transaction" -> {
                    schema("id", "title", "amount", "income", "category", "dateMillis", "accountId", "note", "store")
                    val id = id()
                    unique(id)
                    transactions += TransactionEntity(id, text("title", nonBlank = true),
                        amount("amount"), bool("income"), text("category"), date("dateMillis"),
                        text("accountId"), text("note"), text("store"))
                }
                "account" -> {
                    schema("id", "name", "bankName")
                    val id = id()
                    unique(id)
                    // Empty bankName is not normalized into null.
                    accounts += AccountEntity(id, text("name", nonBlank = true), nullableText("bankName"))
                }
                "category" -> {
                    schema("name", "isIncome", "isInvestment", "parentId", "iconKey", "colorArgb")
                    val name = text("name", nonBlank = true)
                    unique(name)
                    val color = long("colorArgb")
                    if (color !in Int.MIN_VALUE.toLong()..0xFFFFFFFFL) fail(BackupImportIssue.INVALID_VALUE)
                    categories += CategoryEntity(name, bool("isIncome"), bool("isInvestment"),
                        nullableText("parentId"), text("iconKey"), color)
                }
                "recurring" -> {
                    schema("id", "title", "amount", "income", "category", "accountId", "dayOfMonth", "startYearMonth", "lastAppliedYearMonth", "active")
                    val id = id()
                    unique(id)
                    recurring += RecurringEntity(id, text("title", nonBlank = true), amount("amount"),
                        bool("income"), text("category"), text("accountId"), int("dayOfMonth", 1, 31),
                        yearMonth("startYearMonth")!!, yearMonth("lastAppliedYearMonth", optional = true), bool("active"))
                }
                "goal" -> {
                    schema("id", "name", "target", "accountId", "savedAmount", "dueMillis", "priority", "category", "note")
                    val id = id()
                    unique(id)
                    goals += GoalEntity(id, text("name", nonBlank = true), amount("target"),
                        text("accountId"), amount("savedAmount", zeroAllowed = true), nullableDate("dueMillis"),
                        text("priority"), text("category"), text("note"))
                }
                "installment" -> {
                    schema("id", "title", "totalAmount", "monthCount", "paidCount", "bankName", "installmentAmount", "startMillis", "accountId")
                    val id = id()
                    unique(id)
                    val count = int("monthCount", 1, Int.MAX_VALUE)
                    installments += InstallmentEntity(id, text("title", nonBlank = true),
                        amount("totalAmount"), count, int("paidCount", 0, count), nullableText("bankName"),
                        amount("installmentAmount"), nullableDate("startMillis"), text("accountId"))
                }
                "debt" -> {
                    schema("id", "personName", "amount", "isReceivable", "settled", "accountId", "dueMillis")
                    val id = id()
                    unique(id)
                    debts += DebtEntity(id, text("personName", nonBlank = true), amount("amount"),
                        bool("isReceivable"), bool("settled"), text("accountId"), nullableDate("dueMillis"))
                }
                "task" -> {
                    schema("id", "title", "dueMillis", "done")
                    val id = id()
                    unique(id)
                    tasks += TaskEntity(id, text("title", nonBlank = true), date("dueMillis"), bool("done"))
                }
                "event" -> {
                    schema("id", "title", "dateMillis", "note")
                    val id = id()
                    unique(id)
                    events += EventEntity(id, text("title", nonBlank = true), date("dateMillis"), text("note"))
                }
                "asset" -> {
                    schema("id", "name", "assetType", "unit", "quantity", "buyPrice", "currentPrice", "accountId", "note")
                    val id = id()
                    unique(id)
                    val quantity = finiteDouble("quantity")
                    val buy = finiteDouble("buyPrice")
                    val current = nullableFiniteDouble("currentPrice")
                    if (quantity <= 0.0 || buy < 0.0 || (current != null && current < 0.0))
                        fail(BackupImportIssue.INVALID_VALUE)
                    fun checkProduct(price: Double) {
                        val value = quantity * price
                        if (!value.isFinite() || (price > 0.0 && value == 0.0))
                            fail(BackupImportIssue.INVALID_VALUE)
                    }
                    checkProduct(buy)
                    checkProduct(current ?: buy)
                    assets += AssetEntity(id, text("name", nonBlank = true), text("assetType", nonBlank = true),
                        text("unit"), quantity, buy, current, text("accountId"), text("note"))
                }
                "smsPattern" -> {
                    schema("id", "sender", "keywords", "isFinancial", "isIncome")
                    val id = id()
                    unique(id)
                    // Multiple keyword/direction rules for one sender are intentional.
                    smsPatterns += SmsPatternEntity(id, text("sender", nonBlank = true),
                        text("keywords"), bool("isFinancial"), bool("isIncome"))
                }
                "chequeReminder" -> {
                    schema("id", "title", "amount", "dueMillis", "settled", "note")
                    val id = id()
                    unique(id)
                    chequeReminders += ChequeReminderEntity(id, text("title", nonBlank = true),
                        amount("amount"), date("dueMillis"), bool("settled"), text("note"))
                }
                "accountSmsSender" -> {
                    schema("accountId", "sender")
                    val account = text("accountId", nonBlank = true)
                    val sender = text("sender", nonBlank = true)
                    unique(account, sender)
                    if (!normalizedSenders.add(sender.trim().lowercase(java.util.Locale.ROOT)))
                        fail(BackupImportIssue.DUPLICATE)
                    accountSmsSenders += AccountSmsSenderEntity(account, sender)
                }
                "plan" -> {
                    schema("id", "title", "note", "dueMillis", "done")
                    val id = id()
                    unique(id)
                    plans += PlanEntity(id, text("title", nonBlank = true), text("note"),
                        nullableDate("dueMillis"), bool("done"))
                }
                "note" -> {
                    schema("id", "title", "body", "createdMillis", "updatedMillis")
                    val id = id()
                    unique(id)
                    notes += NoteEntity(id, text("title", nonBlank = true), text("body"),
                        date("createdMillis"), date("updatedMillis"))
                }
                "budget" -> {
                    schema("yearMonth", "category", "limitAmount")
                    val month = yearMonth("yearMonth")!!
                    val category = text("category", nonBlank = true)
                    unique(month, category)
                    budgets += BudgetEntity(month, category, amount("limitAmount", zeroAllowed = true))
                }
                else -> fail(BackupImportIssue.UNKNOWN_TYPE)
            }
        }
    }

    // Treat overflow in the real portfolio computations as a failed contract, not Infinity.
    val cost = assets.sumOf { it.quantity * it.buyPrice }
    val value = assets.sumOf { it.quantity * (it.currentPrice ?: it.buyPrice) }
    val percent = if (cost > 0.0) (value - cost) / cost * 100.0 else 0.0
    if (!cost.isFinite() || !value.isFinite() || !percent.isFinite())
        throw InvalidBackup(BackupImportIssue.INVALID_VALUE)

    val snapshot = CompleteBackupV3(
        PrimaryBackupSnapshotV3(
            transactions.toList(), accounts.toList(), categories.toList(), recurring.toList(),
            goals.toList(), installments.toList(), debts.toList(), tasks.toList(), events.toList(),
            assets.toList(), smsPatterns.toList(), chequeReminders.toList(), accountSmsSenders.toList(),
            plans.toList(), notes.toList()
        ), budgets.toList()
    )
    if (snapshot.tableCounts() != expected) header.fail(BackupImportIssue.INVALID_VALUE)
    return snapshot
}
