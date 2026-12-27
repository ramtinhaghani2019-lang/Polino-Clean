package com.polino.app.data

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.ArrayList
import java.util.Collections
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Insert-only V3 merge contract. */
internal enum class V3MergeScope { PRIMARY, BUDGETS }
internal enum class V3MergeIssueCode {
    INVALID_INPUT, CONFLICT, DUPLICATE_IDENTITY, INVALID_REFERENCE,
    PROVENANCE_CONFLICT, STALE_BASELINE, PLAN_ALREADY_USED, READ_FAILED, WRITE_FAILED, FINALIZATION_WARNING
}

internal data class V3MergeIssue(
    val code: V3MergeIssueCode,
    val table: String,
    val key: String? = null,
    val field: String? = null
)

internal data class V3TableMergeCounts(val newRows: Int, val identical: Int, val retained: Int)
internal data class V3MergeSummary(val scope: V3MergeScope, val tables: Map<String, V3TableMergeCounts>) {
    val newRows: Int get() = tables.values.sumOf { it.newRows }
    val identical: Int get() = tables.values.sumOf { it.identical }
    val retained: Int get() = tables.values.sumOf { it.retained }
}

internal sealed class V3MergePreview<out Plan> {
    data class Ready<Plan>(val plan: Plan) : V3MergePreview<Plan>()
    data class Rejected(val scope: V3MergeScope, val issues: List<V3MergeIssue>) : V3MergePreview<Nothing>()
}

internal sealed class V3MergeApply {
    abstract val scope: V3MergeScope
    data class Applied(
        override val scope: V3MergeScope,
        val summary: V3MergeSummary,
        /** Budget commit is known, but a subsequent primary read-lock finalization failed. */
        val warning: V3MergeIssue? = null
    ) : V3MergeApply()
    data class Rejected(override val scope: V3MergeScope, val issues: List<V3MergeIssue>) : V3MergeApply()
    /** Transaction did not return a confirmed result. Re-preview the authoritative state before retry. */
    data class Failed(override val scope: V3MergeScope, val issue: V3MergeIssue) : V3MergeApply()
}

/** No automatic cross-DB restore. A caller must explicitly review each scope independently. */
internal data class V3RestoreProgress(val primary: V3MergeApply? = null, val budgets: V3MergeApply? = null) {
    init {
        require(primary == null || primary.scope == V3MergeScope.PRIMARY)
        require(budgets == null || budgets.scope == V3MergeScope.BUDGETS)
    }
    val primaryCommitted: Boolean get() = primary is V3MergeApply.Applied
    val budgetsCommitted: Boolean get() = budgets is V3MergeApply.Applied
    val complete: Boolean get() = (primary as? V3MergeApply.Applied)?.let { it.warning == null } == true &&
        (budgets as? V3MergeApply.Applied)?.let { it.warning == null } == true
    val needsSeparateBudgetReview: Boolean get() = primaryCommitted && !budgetsCommitted
}

private fun <T> freeze(values: List<T>): List<T> = Collections.unmodifiableList(ArrayList(values))
private fun PrimaryBackupSnapshotV3.frozen(): PrimaryBackupSnapshotV3 = PrimaryBackupSnapshotV3(
    freeze(transactions), freeze(accounts), freeze(categories), freeze(recurring), freeze(goals),
    freeze(installments), freeze(debts), freeze(tasks), freeze(events), freeze(assets), freeze(smsPatterns),
    freeze(chequeReminders), freeze(accountSmsSenders), freeze(plans), freeze(notes)
)
private fun emptyPrimary(): PrimaryBackupSnapshotV3 = PrimaryBackupSnapshotV3(
    emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
    emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList()
)

private fun invalidInput(data: CompleteBackupV3): V3MergeIssue? =
    (encodeCompleteBackupV3(data) as? CompleteV3Result.Rejected)?.let {
        V3MergeIssue(V3MergeIssueCode.INVALID_INPUT, "backup", it.row?.toString(), it.issue.name)
    }

private fun issue(code: V3MergeIssueCode, section: String): V3MergeIssue = V3MergeIssue(code, section)

/** Every incoming row is compared against an authoritative primary/composite key. */
private class ProposalBuilder(val scope: V3MergeScope) {
    val issues = mutableListOf<V3MergeIssue>()
    private val counts = linkedMapOf<String, V3TableMergeCounts>()

    fun <T, K : Any> table(table: String, current: List<T>, incoming: List<T>, key: (T) -> K): List<T> {
        val existing = current.associateBy(key)
        if (existing.size != current.size)
            issues += V3MergeIssue(V3MergeIssueCode.DUPLICATE_IDENTITY, table)
        val seen = mutableSetOf<K>()
        val added = mutableListOf<T>()
        var identical = 0
        for (row in incoming) {
            val identity = key(row)
            if (!seen.add(identity)) {
                issues += V3MergeIssue(V3MergeIssueCode.DUPLICATE_IDENTITY, table, identity.toString())
                continue
            }
            val old = existing[identity]
            if (old == null) added += row
            else if (old == row) identical++
            else issues += V3MergeIssue(V3MergeIssueCode.CONFLICT, table, identity.toString())
        }
        counts[table] = V3TableMergeCounts(added.size, identical, current.count { key(it) !in seen })
        return added
    }

    fun summary(): V3MergeSummary = V3MergeSummary(scope, Collections.unmodifiableMap(LinkedHashMap(counts)))
}

private data class PrimaryProposal(
    val additions: PrimaryBackupSnapshotV3,
    val summary: V3MergeSummary,
    val issues: List<V3MergeIssue>
)

private fun proposePrimary(base: PrimaryBackupSnapshotV3, incoming: PrimaryBackupSnapshotV3): PrimaryProposal {
    val b = ProposalBuilder(V3MergeScope.PRIMARY)
    val additions = PrimaryBackupSnapshotV3(
        b.table("transactions", base.transactions, incoming.transactions) { it.id },
        b.table("accounts", base.accounts, incoming.accounts) { it.id },
        b.table("categories", base.categories, incoming.categories) { it.name },
        b.table("recurring", base.recurring, incoming.recurring) { it.id },
        b.table("goals", base.goals, incoming.goals) { it.id },
        b.table("installments", base.installments, incoming.installments) { it.id },
        b.table("debts", base.debts, incoming.debts) { it.id },
        b.table("tasks", base.tasks, incoming.tasks) { it.id },
        b.table("events", base.events, incoming.events) { it.id },
        b.table("assets", base.assets, incoming.assets) { it.id },
        b.table("sms_patterns", base.smsPatterns, incoming.smsPatterns) { it.id },
        b.table("cheque_reminders", base.chequeReminders, incoming.chequeReminders) { it.id },
        b.table("account_sms_senders", base.accountSmsSenders, incoming.accountSmsSenders) { it.accountId to it.sender },
        b.table("plans", base.plans, incoming.plans) { it.id },
        b.table("notes", base.notes, incoming.notes) { it.id }
    )
    if (b.issues.isEmpty()) b.issues += primaryReferenceIssues(base, additions)
    return PrimaryProposal(additions, b.summary(), freeze(b.issues))
}

private const val MAX_REVIEWED_SMS_LINKS = 2048
private const val MAX_REVIEWED_SENDER_LENGTH = 256

private fun primaryReferenceIssues(base: PrimaryBackupSnapshotV3, added: PrimaryBackupSnapshotV3): List<V3MergeIssue> {
    val issues = mutableListOf<V3MergeIssue>()
    val accounts = (base.accounts + added.accounts).map { it.id }.toSet()
    val categories = (base.categories + added.categories).associateBy { it.name }

    fun invalid(table: String, key: String, field: String) {
        issues += V3MergeIssue(V3MergeIssueCode.INVALID_REFERENCE, table, key, field)
    }
    fun account(table: String, key: String, id: String) {
        if (id.isBlank() || id !in accounts) invalid(table, key, "accountId")
    }
    fun category(table: String, key: String, name: String) {
        if (name.isBlank() || name !in categories) invalid(table, key, "category")
    }

    // Only one subcategory level is supported. Preserve flags and exact reference names.
    categories.values.forEach { child ->
        child.parentId?.let { parentId ->
            val parent = categories[parentId]
            if (parent == null || parentId == child.name || parent.parentId != null ||
                child.isIncome != parent.isIncome || child.isInvestment != parent.isInvestment
            ) invalid("categories", child.name, "parentId")
        }
    }

    (base.transactions + added.transactions).forEach {
        account("transactions", it.id, it.accountId); category("transactions", it.id, it.category)
    }
    (base.recurring + added.recurring).forEach {
        account("recurring", it.id, it.accountId); category("recurring", it.id, it.category)
    }
    // Goal category is a free-form label, not a financial-category foreign key.
    (base.goals + added.goals).forEach { account("goals", it.id, it.accountId) }
    (base.installments + added.installments).forEach { account("installments", it.id, it.accountId) }
    (base.debts + added.debts).forEach { account("debts", it.id, it.accountId) }

    val assets = base.assets + added.assets
    assets.forEach {
        account("assets", it.id, it.accountId)
        val cost = it.quantity * it.buyPrice
        val price = it.currentPrice ?: it.buyPrice
        val value = it.quantity * price
        if (!it.quantity.isFinite() || it.quantity <= 0.0 || !it.buyPrice.isFinite() || it.buyPrice < 0 ||
            (it.currentPrice != null && (!it.currentPrice.isFinite() || it.currentPrice < 0)) ||
            !cost.isFinite() || !value.isFinite() || (it.buyPrice > 0 && cost == 0.0) ||
            (price > 0 && value == 0.0)
        ) issues += V3MergeIssue(V3MergeIssueCode.INVALID_INPUT, "assets", it.id, "price/quantity")
    }
    val totals = portfolioTotals(assets)
    if (!totals.totalCost.isFinite() || !totals.totalValue.isFinite() ||
        !totals.profitLoss.isFinite() || !totals.profitLossPercent.isFinite()
    ) issues += V3MergeIssue(V3MergeIssueCode.INVALID_INPUT, "assets", field = "portfolioTotals")

    val links = base.accountSmsSenders + added.accountSmsSenders
    links.forEach { account("account_sms_senders", it.accountId, it.accountId) }
    // Matching production uses trimmed lowercase substring routing. Do not rewrite
    // stored senders. Reject exact ambiguities or overlapping matches across accounts.
    if (links.size > MAX_REVIEWED_SMS_LINKS || links.any { it.sender.length > MAX_REVIEWED_SENDER_LENGTH }) {
        issues += V3MergeIssue(V3MergeIssueCode.INVALID_INPUT, "account_sms_senders", field = "routingReviewLimit")
    } else {
        val seen = linkedMapOf<String, AccountSmsSenderEntity>()
        links.forEach { link ->
            val normalized = link.sender.trim().lowercase(Locale.ROOT)
            if (normalized.isEmpty()) invalid("account_sms_senders", link.accountId, "sender")
            else {
                if (seen.containsKey(normalized)) invalid("account_sms_senders", link.accountId, "sender")
                else {
                    if (seen.any { (other, existing) ->
                        existing.accountId != link.accountId &&
                            (other.contains(normalized) || normalized.contains(other))
                    }) invalid("account_sms_senders", link.accountId, "senderOverlap")
                    seen[normalized] = link
                }
            }
        }
    }
    return issues
}

private suspend fun insertPrimaryAdditions(db: PolinoDatabase, rows: PrimaryBackupSnapshotV3) {
    val dao = db.v3PrimaryMergeDao()
    // Accounts and category parents first. All writes are insert-only ABORT,
    // including historical paid/settled records; no financial operation is called.
    if (rows.accounts.isNotEmpty()) dao.insertAccounts(rows.accounts)
    if (rows.categories.isNotEmpty()) dao.insertCategories(rows.categories.sortedBy { it.parentId != null })
    if (rows.transactions.isNotEmpty()) dao.insertTransactions(rows.transactions)
    if (rows.recurring.isNotEmpty()) dao.insertRecurring(rows.recurring)
    if (rows.goals.isNotEmpty()) dao.insertGoals(rows.goals)
    if (rows.installments.isNotEmpty()) dao.insertInstallments(rows.installments)
    if (rows.debts.isNotEmpty()) dao.insertDebts(rows.debts)
    if (rows.tasks.isNotEmpty()) dao.insertTasks(rows.tasks)
    if (rows.events.isNotEmpty()) dao.insertEvents(rows.events)
    if (rows.assets.isNotEmpty()) dao.insertAssets(rows.assets)
    if (rows.smsPatterns.isNotEmpty()) dao.insertSmsPatterns(rows.smsPatterns)
    if (rows.chequeReminders.isNotEmpty()) dao.insertChequeReminders(rows.chequeReminders)
    if (rows.accountSmsSenders.isNotEmpty()) dao.insertAccountSmsSenders(rows.accountSmsSenders)
    if (rows.plans.isNotEmpty()) dao.insertPlans(rows.plans)
    if (rows.notes.isNotEmpty()) dao.insertNotes(rows.notes)
}

internal fun provenanceMergeIssues(guard: ProvenanceGuardPlan) = guard.issues.map {
    V3MergeIssue(V3MergeIssueCode.PROVENANCE_CONFLICT, SMS_PROVENANCE_V4_TABLE, field = it.code.name)
}

private fun summaryWithProvenance(summary: V3MergeSummary, guard: ProvenanceGuardPlan, hasMetadata: Boolean): V3MergeSummary =
    if (!hasMetadata) summary else summary.copy(tables = Collections.unmodifiableMap(
        LinkedHashMap(summary.tables).apply {
            put(SMS_PROVENANCE_V4_TABLE, V3TableMergeCounts(guard.additions.size, guard.identical, guard.retained))
        }))

/** Constructible only by review. Snapshot/rows are defensively copied and never exposed. */
internal class V3PrimaryMergePlan private constructor(
    private val reviewedDb: PolinoDatabase,
    private val baseline: PrimaryBackupSnapshotV3,
    private val baselineProvenance: List<SmsProvenanceRecord>,
    private val incoming: PrimaryBackupSnapshotV3,
    private val incomingProvenance: List<SmsProvenanceRecord>?,
    val summary: V3MergeSummary
) {
    private val used = AtomicBoolean(false)
    companion object {
        suspend fun review(db: PolinoDatabase, input: PrimaryBackupSnapshotV3, provenance: List<SmsProvenanceRecord>? = null): V3MergePreview<V3PrimaryMergePlan> {
            val scope = V3MergeScope.PRIMARY
            val incoming = input.frozen()
            val incomingMetadata = provenance?.let(::freeze)
            withContext(Dispatchers.Default) { invalidInput(CompleteBackupV3(incoming, emptyList())) }?.let {
                return V3MergePreview.Rejected(scope, listOf(it))
            }
            return try {
                val (baseline, baselineMetadata) = db.withTransaction {
                    readPrimaryRowsInTransactionV3(db).frozen() to freeze(readProvenanceInTransaction(db))
                }
                val proposal = withContext(Dispatchers.Default) { proposePrimary(baseline, incoming) }
                if (proposal.issues.isNotEmpty()) V3MergePreview.Rejected(scope, proposal.issues)
                else {
                    val guard = withContext(Dispatchers.Default) {
                        assessProvenanceMerge(baseline.transactions, baselineMetadata, incoming.transactions, incomingMetadata)
                    }
                    if (!guard.accepted) V3MergePreview.Rejected(scope, provenanceMergeIssues(guard))
                    else V3MergePreview.Ready(V3PrimaryMergePlan(db, baseline, baselineMetadata, incoming,
                        incomingMetadata, summaryWithProvenance(proposal.summary, guard, incomingMetadata != null)))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                V3MergePreview.Rejected(scope, listOf(issue(V3MergeIssueCode.READ_FAILED, "primary")))
            }
        }
    }

    suspend fun apply(db: PolinoDatabase): V3MergeApply {
        val scope = V3MergeScope.PRIMARY
        if (db !== reviewedDb) return V3MergeApply.Rejected(scope, listOf(issue(V3MergeIssueCode.STALE_BASELINE, "primary")))
        if (!used.compareAndSet(false, true)) return V3MergeApply.Rejected(scope, listOf(issue(V3MergeIssueCode.PLAN_ALREADY_USED, "primary")))
        return try {
            db.withTransaction {
                val current = readPrimaryRowsInTransactionV3(db)
                val currentMetadata = readProvenanceInTransaction(db)
                if (current != baseline || currentMetadata != baselineProvenance)
                    return@withTransaction V3MergeApply.Rejected(scope, listOf(issue(V3MergeIssueCode.STALE_BASELINE, "primary")))
                val proposal = proposePrimary(current, incoming)
                if (proposal.issues.isNotEmpty())
                    return@withTransaction V3MergeApply.Rejected(scope, proposal.issues)
                val guard = assessProvenanceMerge(current.transactions, currentMetadata, incoming.transactions, incomingProvenance)
                if (!guard.accepted) return@withTransaction V3MergeApply.Rejected(scope, provenanceMergeIssues(guard))
                insertPrimaryAdditions(db, proposal.additions)
                if (guard.additions.isNotEmpty()) db.smsProvenanceDao().insert(guard.additions.map { it.entity() })
                V3MergeApply.Applied(scope, summaryWithProvenance(proposal.summary, guard, incomingProvenance != null))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            V3MergeApply.Failed(scope, issue(V3MergeIssueCode.WRITE_FAILED, "primary"))
        }
    }
}

private data class BudgetProposal(
    val additions: List<BudgetEntity>,
    val summary: V3MergeSummary,
    val issues: List<V3MergeIssue>
)

private fun proposeBudgets(base: List<BudgetEntity>, incoming: List<BudgetEntity>, categories: List<CategoryEntity>): BudgetProposal {
    val b = ProposalBuilder(V3MergeScope.BUDGETS)
    val additions = b.table("budgets", base, incoming) { it.yearMonth to it.category }
    val categoryNames = categories.map { it.name }.toSet()
    if (b.issues.isEmpty()) (base + additions).forEach {
        if (it.category.isBlank() || it.category !in categoryNames)
            b.issues += V3MergeIssue(V3MergeIssueCode.INVALID_REFERENCE, "budgets", "${it.yearMonth}:${it.category}", "category")
    }
    return BudgetProposal(additions, b.summary(), freeze(b.issues))
}

private suspend fun readCategories(db: PolinoDatabase): List<CategoryEntity> =
    db.categoryDao().getAll().sortedBy { it.name }

/** Independent budget plan. Review after the primary scope is committed or explicitly skipped. */
internal class V3BudgetMergePlan private constructor(
    private val reviewedPrimary: PolinoDatabase,
    private val reviewedBudget: BudgetDatabase,
    private val baseline: List<BudgetEntity>,
    private val baselineCategories: List<CategoryEntity>,
    private val incoming: List<BudgetEntity>,
    val summary: V3MergeSummary
) {
    private val used = AtomicBoolean(false)
    companion object {
        suspend fun review(primary: PolinoDatabase, budget: BudgetDatabase, input: List<BudgetEntity>): V3MergePreview<V3BudgetMergePlan> {
            val scope = V3MergeScope.BUDGETS
            val incoming = freeze(input)
            withContext(Dispatchers.Default) { invalidInput(CompleteBackupV3(emptyPrimary(), incoming)) }?.let {
                return V3MergePreview.Rejected(scope, listOf(it))
            }
            return try {
                val categories = freeze(primary.withTransaction { readCategories(primary) })
                val baseline = freeze(snapshotBudgetsV3(budget))
                val proposal = withContext(Dispatchers.Default) { proposeBudgets(baseline, incoming, categories) }
                if (proposal.issues.isNotEmpty()) V3MergePreview.Rejected(scope, proposal.issues)
                else V3MergePreview.Ready(V3BudgetMergePlan(primary, budget, baseline, categories, incoming, proposal.summary))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                V3MergePreview.Rejected(scope, listOf(issue(V3MergeIssueCode.READ_FAILED, "budgets")))
            }
        }
    }

    suspend fun apply(primary: PolinoDatabase, budget: BudgetDatabase): V3MergeApply {
        val scope = V3MergeScope.BUDGETS
        if (primary !== reviewedPrimary || budget !== reviewedBudget)
            return V3MergeApply.Rejected(scope, listOf(issue(V3MergeIssueCode.STALE_BASELINE, "budgets")))
        if (!used.compareAndSet(false, true)) return V3MergeApply.Rejected(scope, listOf(issue(V3MergeIssueCode.PLAN_ALREADY_USED, "budgets")))
        var committed: V3MergeApply.Applied? = null
        return try {
            // Primary is read-only here: hold its transaction while validating
            // category references and applying the independent budget transaction.
            // There are NO primary writes in this scope and no cross-DB atomic claim.
            primary.withTransaction {
                val categories = readCategories(primary)
                if (categories != baselineCategories)
                    return@withTransaction V3MergeApply.Rejected(scope, listOf(issue(V3MergeIssueCode.STALE_BASELINE, "categories")))
                val result: V3MergeApply = budget.withTransaction budgetScope@ {
                    val current = readBudgetRowsInTransactionV3(budget)
                    if (current != baseline)
                        return@budgetScope V3MergeApply.Rejected(scope, listOf(issue(V3MergeIssueCode.STALE_BASELINE, "budgets")))
                    val proposal = proposeBudgets(current, incoming, categories)
                    if (proposal.issues.isNotEmpty())
                        return@budgetScope V3MergeApply.Rejected(scope, proposal.issues)
                    if (proposal.additions.isNotEmpty()) budget.v3BudgetMergeDao().insertBudgets(proposal.additions)
                    V3MergeApply.Applied(scope, proposal.summary)
                }
                // The budget transaction has returned successfully; track the commit
                // separately even if releasing the primary read lock later fails.
                committed = result as? V3MergeApply.Applied
                result
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            committed?.copy(warning = issue(V3MergeIssueCode.FINALIZATION_WARNING, "categories"))
                ?: V3MergeApply.Failed(scope, issue(V3MergeIssueCode.WRITE_FAILED, "budgets"))
        }
    }
}

/** A manually exported document must also be restorable into an empty database. */
internal fun validateStandaloneV3(data: CompleteBackupV3): List<V3MergeIssue> {
    invalidInput(data)?.let { return listOf(it) }
    val primary = proposePrimary(emptyPrimary(), data.primary)
    if (primary.issues.isNotEmpty()) return primary.issues
    return proposeBudgets(emptyList(), data.budgets, data.primary.categories).issues
}
