package com.polino.app.sms

import androidx.room.withTransaction
import com.polino.app.data.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException

/**
 * Stage133 atomic gate, connected through the exact-source coordinator.
 * The caller must pass a freshly observed provider row and a local trusted signer. The gate recomputes proof, then reads authoritative Room values
 * and commits exact identity + ledger together. No raw SMS/observed sender persistence.
 */
internal enum class SmsAtomicRejection {
    INVALID_PROOF, READ_OR_WRITE_FAILED, INCONSISTENT_STATE, NOT_PENDING, STALE_REVIEW,
    REVIEW_USED, ACTION_NOT_AVAILABLE
}
internal sealed class SmsAtomicResult {
    object Recorded : SmsAtomicResult()
    data class AlreadyHandled(val status: SmsBindingStatus) : SmsAtomicResult()
    data class Pending(val reason: SmsReviewReason) : SmsAtomicResult()
    object Dismissed : SmsAtomicResult()
    object NotFinancial : SmsAtomicResult()
    data class Rejected(val reason: SmsAtomicRejection) : SmsAtomicResult()
}
internal enum class SmsPendingAction { RECORD_SEPARATELY, DISMISS }

internal sealed class SmsPendingReview {
    class Ready(val plan: SmsPendingPlan) : SmsPendingReview()
    data class Rejected(val reason: SmsAtomicRejection) : SmsPendingReview()
}

/** Private baseline, no incoming raw content or signer key. */
internal data class SmsReviewBaseline(
    val rules: List<SmsPatternEntity>,
    val links: List<AccountSmsSenderEntity>,
    val accounts: List<AccountEntity>,
    val otherCategory: CategoryEntity?,
    val pending: SmsProvenanceRecord,
    val decision: SmsObservationDecision,
    val evidence: SmsFinancialEvidence,
    val historicRows: List<TransactionEntity>
) {
    override fun toString() = "SmsReviewBaseline(redacted)"
}

/** Single-use immutable review; never store the observed sender/body in a plan. */
internal class SmsPendingPlan internal constructor(
    private val owner: SmsAtomicIngestion,
    private val baseline: SmsReviewBaseline
) {
    private val used = AtomicBoolean(false)
    val source: SmsSourceToken get() = baseline.pending.source
    val financial: SmsFinancialCandidate? get() =
        baseline.evidence.candidate.takeIf { canRecordSeparately }
    val historicalCount: Int get() = baseline.historicRows.size
    val accountName: String? get() = financial?.let { candidate ->
        baseline.accounts.singleOrNull { it.id == candidate.accountId }?.name
    }
    val reason: SmsReviewReason? get() = if (baseline.otherCategory == null && baseline.evidence.candidate != null)
        SmsReviewReason.ROUTE_CATEGORY_MISSING else (baseline.decision as? SmsObservationDecision.Review)?.reason
    val canRecordSeparately: Boolean get() = baseline.otherCategory != null &&
        baseline.evidence.candidate != null &&
        (baseline.decision is SmsObservationDecision.Candidate ||
            (baseline.decision as? SmsObservationDecision.Review)?.reason == SmsReviewReason.POSSIBLE_HISTORICAL_MATCH)
    internal fun claim(gate: SmsAtomicIngestion) = gate === owner && used.compareAndSet(false, true)
    internal fun matches(current: SmsReviewBaseline): Boolean = current == baseline
    suspend fun apply(fresh: SmsProviderObservation, action: SmsPendingAction): SmsAtomicResult =
        owner.applyReviewed(this, fresh, action)
    override fun toString() = "SmsPendingPlan(redacted)"
}

private class GateAbort : Exception("SMS atomic state changed")

internal class SmsAtomicIngestion(private val db: PolinoDatabase, private val signer: SmsIdentitySigner) {
    private data class Snapshot(
        val rules: List<SmsPatternEntity>,
        val links: List<AccountSmsSenderEntity>,
        val accounts: List<AccountEntity>,
        val otherCategory: CategoryEntity?,
        val transactions: List<TransactionEntity>,
        val provenance: List<SmsProvenanceRecord>
    ) {
        fun routes() = SmsRoutingRead.Available(rules, links, accounts.map { it.id }.toSet())
        fun decision(row: SmsProviderObservation, without: SmsProvenanceRecord? = null) =
            assessProviderObservation(row, routes(), SmsLedgerRead.Available(transactions.map { it.toDomain() }),
                SmsProvenanceRead.Available(provenance.filterNot { it == without }.map {
                    SmsKnownBinding(it.source, it.status, it.transactionId)
                }))
        override fun toString() = "SmsAtomicSnapshot(redacted)"
    }

    private fun verifies(row: SmsProviderObservation): Boolean {
        val token = signer.token(row.source.key.rowId, row.source.receivedMillis, row.source.sentMillis,
            row.sender, row.body) as? SmsTokenResult.Available ?: return false
        return token.token == row.source
    }

    private suspend fun snapshot(): Snapshot = Snapshot(
        db.smsPatternDao().getAll().sortedBy { it.id },
        db.accountSmsSenderDao().getAll().sortedWith(compareBy({ it.accountId }, { it.sender })),
        db.accountDao().getAll().sortedBy { it.id },
        db.categoryDao().getAll().singleOrNull { it.name == "سایر" },
        db.transactionDao().getAll().sortedBy { it.id },
        readProvenanceInTransaction(db)
    )

    private suspend fun <T> guarded(failed: T, block: suspend () -> T): T =
        try { db.withTransaction { block() } }
        catch (cancellation: CancellationException) { throw cancellation }
        catch (_: Exception) { failed }

    private fun reject(reason: SmsAtomicRejection) = SmsAtomicResult.Rejected(reason)

    /** No replacement/seed; the only automatically inserted ledger row has an ABORT insert. */
    private suspend fun insertLedger(candidate: SmsFinancialCandidate): String {
        val id = UUID.randomUUID().toString()
        db.transactionDao().insertPayment(TransactionEntity(id, "تراکنش بانکی", candidate.amount,
            candidate.income, "سایر", candidate.dateMillis, candidate.accountId, "", ""))
        return id
    }

    private suspend fun insertMetadata(source: SmsSourceToken, status: SmsBindingStatus, link: String?) {
        db.smsProvenanceDao().insert(listOf(SmsProvenanceRecord(source, status, link).entity()))
    }

    suspend fun ingest(row: SmsProviderObservation): SmsAtomicResult =
        guarded<SmsAtomicResult>(reject(SmsAtomicRejection.READ_OR_WRITE_FAILED)) {
            if (!verifies(row)) return@guarded reject(SmsAtomicRejection.INVALID_PROOF)
            val state = snapshot()
            when (val decision = state.decision(row)) {
                is SmsObservationDecision.AlreadyHandled -> SmsAtomicResult.AlreadyHandled(decision.status)
                SmsObservationDecision.ExplicitNonFinancialRule -> SmsAtomicResult.NotFinancial
                is SmsObservationDecision.Candidate -> {
                    if (state.otherCategory == null) {
                        insertMetadata(row.source, SmsBindingStatus.PENDING_REVIEW, null)
                        SmsAtomicResult.Pending(SmsReviewReason.ROUTE_CATEGORY_MISSING)
                    } else {
                        val id = insertLedger(decision.financial)
                        insertMetadata(row.source, SmsBindingStatus.RECORDED, id)
                        SmsAtomicResult.Recorded
                    }
                }
                is SmsObservationDecision.Review -> when (decision.reason) {
                    SmsReviewReason.PENDING_REVIEW -> SmsAtomicResult.Pending(decision.reason)
                    SmsReviewReason.UNPARSEABLE -> SmsAtomicResult.NotFinancial
                    SmsReviewReason.PATTERN_CONFLICT, SmsReviewReason.ROUTE_ACCOUNT_CONFLICT,
                    SmsReviewReason.ROUTE_ACCOUNT_MISSING, SmsReviewReason.POSSIBLE_HISTORICAL_MATCH,
                    SmsReviewReason.AMOUNT_MALFORMED, SmsReviewReason.AMOUNT_AMBIGUOUS,
                    SmsReviewReason.AMOUNT_NOT_REPRESENTABLE, SmsReviewReason.DIRECTION_AMBIGUOUS,
                    SmsReviewReason.FINANCIAL_STATUS_UNCLEAR -> {
                        if (!financialEvidence(row, state.routes()).recognizedPositive)
                            SmsAtomicResult.NotFinancial
                        else {
                            insertMetadata(row.source, SmsBindingStatus.PENDING_REVIEW, null)
                            SmsAtomicResult.Pending(decision.reason)
                        }
                    }
                    else -> reject(SmsAtomicRejection.INCONSISTENT_STATE)
                }
            }
        }

    private fun baseline(state: Snapshot, row: SmsProviderObservation): SmsReviewBaseline? {
        // This verifies the complete provenance invariant and exact PENDING identity
        // before temporarily excluding that one row from explicit re-assessment.
        if ((state.decision(row) as? SmsObservationDecision.Review)?.reason != SmsReviewReason.PENDING_REVIEW)
            return null
        val pending = state.provenance.single { it.source == row.source }
        val decision = state.decision(row, without = pending)
        val evidence = financialEvidence(row, state.routes())
        val historicIds = (decision as? SmsObservationDecision.Review)?.candidateTransactionIds.orEmpty().toSet()
        return SmsReviewBaseline(state.rules, state.links, state.accounts, state.otherCategory, pending,
            decision, evidence, state.transactions.filter { it.id in historicIds })
    }

    suspend fun reviewPending(fresh: SmsProviderObservation): SmsPendingReview =
        guarded<SmsPendingReview>(SmsPendingReview.Rejected(SmsAtomicRejection.READ_OR_WRITE_FAILED)) {
            if (!verifies(fresh)) return@guarded SmsPendingReview.Rejected(SmsAtomicRejection.INVALID_PROOF)
            val reviewed = baseline(snapshot(), fresh)
                ?: return@guarded SmsPendingReview.Rejected(SmsAtomicRejection.NOT_PENDING)
            SmsPendingReview.Ready(SmsPendingPlan(this, reviewed))
        }

    internal suspend fun applyReviewed(plan: SmsPendingPlan, fresh: SmsProviderObservation,
        action: SmsPendingAction): SmsAtomicResult {
        if (!plan.claim(this)) return reject(SmsAtomicRejection.REVIEW_USED)
        return guarded<SmsAtomicResult>(reject(SmsAtomicRejection.READ_OR_WRITE_FAILED)) {
            if (!verifies(fresh) || fresh.source != plan.source)
                return@guarded reject(SmsAtomicRejection.INVALID_PROOF)
            val current = baseline(snapshot(), fresh)
                ?: return@guarded reject(SmsAtomicRejection.NOT_PENDING)
            if (!plan.matches(current)) return@guarded reject(SmsAtomicRejection.STALE_REVIEW)
            if (action == SmsPendingAction.RECORD_SEPARATELY && !plan.canRecordSeparately)
                return@guarded reject(SmsAtomicRejection.ACTION_NOT_AVAILABLE)
            val id = if (action == SmsPendingAction.RECORD_SEPARATELY) insertLedger(requireNotNull(plan.financial)) else null
            val status = if (id == null) SmsBindingStatus.DISMISSED else SmsBindingStatus.RECORDED
            val source = fresh.source
            // A zero CAS result is an exception, not an ordinary return: a prior ledger
            // insertion must roll back. Metadata-only dismissal does not create ledger.
            if (db.smsProvenanceDao().resolvePending(source.key.namespace, source.key.rowId, source.receivedMillis,
                    source.sentMillis, source.proof, status.name, id) != 1) throw GateAbort()
            if (id == null) SmsAtomicResult.Dismissed else SmsAtomicResult.Recorded
        }

    }
    override fun toString() = "SmsAtomicIngestion(redacted)"
}
