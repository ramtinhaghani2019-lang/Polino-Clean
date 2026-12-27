package com.polino.app.sms

import com.polino.app.data.AccountSmsSenderEntity
import com.polino.app.data.MoneyTransaction
import com.polino.app.data.SmsPatternEntity
import com.polino.app.data.smsPatternKeywords
import java.util.Locale

/**
 * Pure observation contract, now used through the Stage133 atomic coordinator.
 * Stage134 financial evidence requires whole-token exact amount and direction.
 * This pure assessment cannot itself authorize a write; the gate must recheck
 * authoritative inputs, source proof and provenance inside a Room transaction.
 */
internal enum class SmsReviewReason {
    PROVIDER_READ_UNAVAILABLE, ROUTING_READ_UNAVAILABLE, LEDGER_READ_UNAVAILABLE,
    PROVENANCE_READ_UNAVAILABLE, INVALID_OBSERVATION, INVALID_MULTIPART,
    PROVIDER_NOT_VISIBLE, PROVIDER_TIMESTAMP_MISMATCH, MULTIPLE_PROVIDER_ROWS,
    DUPLICATE_PROVIDER_KEY, PROVIDER_IDENTITY_CHANGED, PENDING_REVIEW,
    PROVENANCE_INCONSISTENT, LEDGER_INCONSISTENT,
    ROUTE_ACCOUNT_CONFLICT, ROUTE_ACCOUNT_MISSING, ROUTE_CATEGORY_MISSING, PATTERN_CONFLICT,
    UNPARSEABLE, AMOUNT_MALFORMED, AMOUNT_AMBIGUOUS, AMOUNT_NOT_REPRESENTABLE,
    DIRECTION_AMBIGUOUS, FINANCIAL_STATUS_UNCLEAR, POSSIBLE_HISTORICAL_MATCH
}

internal enum class SmsReadFailure { UNAVAILABLE, INVALID_PROJECTION, DENIED, FAILED }
internal data class SmsProviderKey(val namespace: String, val rowId: Long)
internal data class SmsSourceToken(
    val key: SmsProviderKey,
    val receivedMillis: Long,
    val sentMillis: Long?,
    /** Future caller's opaque identity token. No token/key is generated here. */
    val proof: String
) {
    fun isValid(): Boolean = key.namespace.matches(Regex("[A-Za-z0-9_-]{1,128}")) && key.rowId > 0L &&
        receivedMillis > 0L && (sentMillis == null || sentMillis > 0L) &&
        proof.matches(Regex("[0-9a-f]{64}"))
    override fun toString(): String = "SmsSourceToken(key=opaque, proof=redacted)"
}

/** Message content is only an in-memory observation; never log it or store it. */
internal class SmsProviderObservation(
    val source: SmsSourceToken,
    internal val sender: String,
    internal val body: String
) {
    override fun toString(): String = "SmsProviderObservation(redacted)"
}

internal class SmsLivePart(internal val sender: String?, internal val body: String?, val sentMillis: Long?) {
    override fun toString(): String = "SmsLivePart(redacted)"
}

internal class SmsLiveEnvelope private constructor(
    internal val sender: String,
    internal val body: String,
    val sentMillis: Long
) {
    override fun toString(): String = "SmsLiveEnvelope(redacted)"

    companion object {
        /**
         * Android supplies the ordered PDUs of a received logical envelope.
         * Do not fabricate concatenation metadata; mixed/missing observations
         * are not safe to combine. Never parse each fragment as a separate payment.
         */
        fun assemble(parts: List<SmsLivePart>): SmsEnvelopeResult {
            if (parts.isEmpty() || parts.size > 255) return SmsEnvelopeResult.Review(SmsReviewReason.INVALID_MULTIPART)
            val first = parts.first()
            val sender = first.sender?.normalizeSender()?.takeIf { it.isNotBlank() }
                ?: return SmsEnvelopeResult.Review(SmsReviewReason.INVALID_MULTIPART)
            val timestamp = first.sentMillis?.takeIf { it > 0L }
                ?: return SmsEnvelopeResult.Review(SmsReviewReason.INVALID_MULTIPART)
            if (parts.any { it.sender?.normalizeSender() != sender || it.sentMillis != timestamp || it.body.isNullOrEmpty() })
                return SmsEnvelopeResult.Review(SmsReviewReason.INVALID_MULTIPART)
            val total = parts.sumOf { it.body!!.length.toLong() }
            if (total !in 1L..65536L) return SmsEnvelopeResult.Review(SmsReviewReason.INVALID_MULTIPART)
            val body = parts.joinToString("") { it.body!! }
            if (body.isBlank()) return SmsEnvelopeResult.Review(SmsReviewReason.INVALID_MULTIPART)
            return SmsEnvelopeResult.Ready(SmsLiveEnvelope(sender, body, timestamp))
        }
    }
}

internal sealed class SmsEnvelopeResult {
    class Ready(val envelope: SmsLiveEnvelope) : SmsEnvelopeResult()
    data class Review(val reason: SmsReviewReason) : SmsEnvelopeResult()
}

private fun String.normalizeSender(): String = trim().lowercase(Locale.ROOT)

internal sealed class SmsProviderRead {
    class Available(val rows: List<SmsProviderObservation>) : SmsProviderRead()
    data class Unavailable(val failure: SmsReadFailure) : SmsProviderRead()
}
internal sealed class SmsLiveBindingResult {
    /** Unique observation in this provider read. Not a durable or cross-device proof. */
    data class Unique(val source: SmsSourceToken) : SmsLiveBindingResult()
    data class Review(val reason: SmsReviewReason, val candidateCount: Int = 0) : SmsLiveBindingResult()
}

private fun SmsProviderObservation.valid(): Boolean = source.isValid() &&
    sender.normalizeSender().isNotBlank() && body.isNotBlank() && body.length <= 65536

/**
 * Bind a live message only to a unique exact provider observation in the same
 * provider namespace/read. A received date is not a sent timestamp. Identical
 * text/time on multiple distinct provider rows is ambiguous for the live event,
 * not evidence those provider rows are duplicates.
 */
internal fun bindLiveEnvelope(envelope: SmsLiveEnvelope, read: SmsProviderRead): SmsLiveBindingResult {
    if (read is SmsProviderRead.Unavailable)
        return SmsLiveBindingResult.Review(SmsReviewReason.PROVIDER_READ_UNAVAILABLE)
    val rows = (read as SmsProviderRead.Available).rows
    if (rows.any { !it.valid() }) return SmsLiveBindingResult.Review(SmsReviewReason.INVALID_OBSERVATION)
    if (rows.map { it.source.key }.toSet().size != rows.size)
        return SmsLiveBindingResult.Review(SmsReviewReason.DUPLICATE_PROVIDER_KEY)
    if (rows.map { it.source.key.namespace }.toSet().size > 1)
        return SmsLiveBindingResult.Review(SmsReviewReason.INVALID_OBSERVATION)
    val content = rows.filter { it.sender.normalizeSender() == envelope.sender && it.body == envelope.body }
    val exact = content.filter { it.source.sentMillis == envelope.sentMillis }
    return when {
        exact.size == 1 -> SmsLiveBindingResult.Unique(exact.single().source)
        exact.size > 1 -> SmsLiveBindingResult.Review(SmsReviewReason.MULTIPLE_PROVIDER_ROWS, exact.size)
        content.isNotEmpty() -> SmsLiveBindingResult.Review(SmsReviewReason.PROVIDER_TIMESTAMP_MISMATCH, content.size)
        else -> SmsLiveBindingResult.Review(SmsReviewReason.PROVIDER_NOT_VISIBLE)
    }
}

internal enum class SmsBindingStatus { RECORDED, DISMISSED, PENDING_REVIEW }

/**
 * Conceptual future persisted metadata, not a Room entity. Never store raw SMS.
 * A RECORDED binding remains handled if its ledger row was edited or deleted.
 * A different namespace has no proven identity equivalence.
 */
internal data class SmsKnownBinding(
    val source: SmsSourceToken,
    val status: SmsBindingStatus,
    val transactionId: String? = null
)
internal sealed class SmsProvenanceRead {
    data class Available(val bindings: List<SmsKnownBinding>) : SmsProvenanceRead()
    data class Unavailable(val failure: SmsReadFailure) : SmsProvenanceRead()
}
internal sealed class SmsLedgerRead {
    class Available(val rows: List<MoneyTransaction>) : SmsLedgerRead() {
        override fun toString(): String = "SmsLedgerRead.Available(redacted)"
    }
    data class Unavailable(val failure: SmsReadFailure) : SmsLedgerRead()
}
internal sealed class SmsRoutingRead {
    class Available(
        val patterns: List<SmsPatternEntity>,
        val accountLinks: List<AccountSmsSenderEntity>,
        val accountIds: Set<String>
    ) : SmsRoutingRead() {
        override fun toString(): String = "SmsRoutingRead.Available(redacted)"
    }
    data class Unavailable(val failure: SmsReadFailure) : SmsRoutingRead()
}

/** Financial candidate contains no body or sender. */
internal data class SmsFinancialCandidate(
    val amount: Long,
    val income: Boolean,
    val accountId: String,
    val dateMillis: Long
)
internal sealed class SmsObservationDecision {
    /** Only eligible for a later atomic, freshly rechecked transaction; not an insertion. */
    data class Candidate(val source: SmsSourceToken, val financial: SmsFinancialCandidate) : SmsObservationDecision()
    data class AlreadyHandled(val status: SmsBindingStatus) : SmsObservationDecision()
    object ExplicitNonFinancialRule : SmsObservationDecision()
    data class Review(val reason: SmsReviewReason, val candidateTransactionIds: List<String> = emptyList()) : SmsObservationDecision()
}
internal sealed class SmsBatchDecision {
    data class Reviewed(val decisions: List<Pair<SmsProviderKey, SmsObservationDecision>>) : SmsBatchDecision()
    data class Review(val reason: SmsReviewReason) : SmsBatchDecision()
}

private fun matchedPatterns(patterns: List<SmsPatternEntity>, sender: String, body: String): List<SmsPatternEntity> =
    patterns.filter { pattern ->
        val patternSender = pattern.sender.normalizeSender()
        patternSender.isNotBlank() && sender.normalizeSender().contains(patternSender) &&
            smsPatternKeywords(pattern.keywords).let { words ->
                words.isEmpty() || words.any { body.contains(it, ignoreCase = true) }
            }
    }

private fun nearPositiveTime(a: Long, b: Long): Boolean =
    a > 0L && b > 0L && kotlin.math.abs(a - b) <= SMS_DUPLICATE_WINDOW_MILLIS

private fun review(reason: SmsReviewReason): SmsObservationDecision.Review =
    SmsObservationDecision.Review(reason)

/** Shared evidence for the unused atomic gate: no body/sender in the result. */
internal data class SmsFinancialEvidence(
    val recognizedPositive: Boolean,
    val candidate: SmsFinancialCandidate? = null,
    val blocked: SmsObservationDecision? = null
)

internal fun financialEvidence(row: SmsProviderObservation, rules: SmsRoutingRead.Available): SmsFinancialEvidence {
    if (!row.valid()) return SmsFinancialEvidence(false, blocked = review(SmsReviewReason.INVALID_OBSERVATION))
    val matches = matchedPatterns(rules.patterns, row.sender, row.body)
    val outcomes = matches.map { it.isFinancial to (it.isFinancial && it.isIncome) }.toSet()
    if (matches.isNotEmpty() && matches.none { it.isFinancial })
        return SmsFinancialEvidence(false, blocked = SmsObservationDecision.ExplicitNonFinancialRule)
    val exactAmount = strictSmsAmount(row.body)
    if (outcomes.size > 1)
        return SmsFinancialEvidence(matches.any { it.isFinancial } && exactAmount.positiveProven,
            blocked = review(SmsReviewReason.PATTERN_CONFLICT))
    val direction = strictSmsDirection(row.body, matches.firstOrNull()?.isIncome)
    if (!direction.financialSignal)
        return SmsFinancialEvidence(false, blocked = review(SmsReviewReason.UNPARSEABLE))
    val recognized = exactAmount.positiveProven
    exactAmount.blocked?.let { return SmsFinancialEvidence(recognized, blocked = review(it)) }
    direction.blocked?.let { return SmsFinancialEvidence(recognized, blocked = review(it)) }
    val amount = exactAmount.amount ?: return SmsFinancialEvidence(false, blocked = review(SmsReviewReason.UNPARSEABLE))
    val income = direction.income ?: return SmsFinancialEvidence(recognized, blocked = review(SmsReviewReason.DIRECTION_AMBIGUOUS))
    val sender = row.sender.normalizeSender()
    val destinations = rules.accountLinks.filter {
        val link = it.sender.normalizeSender()
        link.isNotBlank() && sender.contains(link)
    }.map { it.accountId }.toSet()
    if (destinations.size > 1)
        return SmsFinancialEvidence(true, blocked = review(SmsReviewReason.ROUTE_ACCOUNT_CONFLICT))
    val account = destinations.singleOrNull() ?: "main"
    if (account !in rules.accountIds)
        return SmsFinancialEvidence(true, blocked = review(SmsReviewReason.ROUTE_ACCOUNT_MISSING))
    return SmsFinancialEvidence(true, SmsFinancialCandidate(amount, income, account, row.source.receivedMillis))
}

/**
 * The old time window is ONLY a review signal for previously unlinked ledger
 * rows, regardless of title. It never proves identity or silently suppresses a
 * different provider row. Transactions with proven distinct source bindings
 * are excluded from this historical-candidate scan.
 */
internal fun assessProviderObservation(
    row: SmsProviderObservation,
    routing: SmsRoutingRead,
    ledger: SmsLedgerRead,
    provenance: SmsProvenanceRead
): SmsObservationDecision {
    if (!row.valid()) return review(SmsReviewReason.INVALID_OBSERVATION)
    if (routing is SmsRoutingRead.Unavailable) return review(SmsReviewReason.ROUTING_READ_UNAVAILABLE)
    if (ledger is SmsLedgerRead.Unavailable) return review(SmsReviewReason.LEDGER_READ_UNAVAILABLE)
    if (provenance is SmsProvenanceRead.Unavailable) return review(SmsReviewReason.PROVENANCE_READ_UNAVAILABLE)
    val rules = routing as SmsRoutingRead.Available
    val current = (ledger as SmsLedgerRead.Available).rows
    val bindings = (provenance as SmsProvenanceRead.Available).bindings
    if (bindings.map { it.source.key }.toSet().size != bindings.size)
        return review(SmsReviewReason.DUPLICATE_PROVIDER_KEY)
    val recordedIds = bindings.filter { it.status == SmsBindingStatus.RECORDED }.map { it.transactionId }
    if (bindings.any { !it.source.isValid() } || recordedIds.any { it.isNullOrBlank() } ||
        recordedIds.toSet().size != recordedIds.size ||
        bindings.any { it.status != SmsBindingStatus.RECORDED && it.transactionId != null })
        return review(SmsReviewReason.PROVENANCE_INCONSISTENT)
    if (current.map { it.id }.toSet().size != current.size)
        return review(SmsReviewReason.LEDGER_INCONSISTENT)
    val existing = bindings.firstOrNull { it.source.key == row.source.key }
    if (existing != null) {
        if (existing.source != row.source) return review(SmsReviewReason.PROVIDER_IDENTITY_CHANGED)
        return if (existing.status == SmsBindingStatus.PENDING_REVIEW) review(SmsReviewReason.PENDING_REVIEW)
        else SmsObservationDecision.AlreadyHandled(existing.status)
    }

    val evidence = financialEvidence(row, rules)
    evidence.blocked?.let { return it }
    val candidate = requireNotNull(evidence.candidate)
    val (amount, income, account) = candidate

    // A prior binding from a different installation is not an authoritative
    // identity in this namespace. Treat its ledger row as historical review.
    val linkedHere = bindings.filter {
        it.source.key.namespace == row.source.key.namespace && it.status == SmsBindingStatus.RECORDED
    }.mapNotNull { it.transactionId }.toSet()
    val historical = current.filter {
        it.id !in linkedHere && it.amount == amount && it.income == income && it.accountId == account &&
            (nearPositiveTime(it.dateMillis, row.source.receivedMillis) ||
                row.source.sentMillis?.let { sent -> nearPositiveTime(it.dateMillis, sent) } == true)
    }.map { it.id }.distinct().sorted()
    if (historical.isNotEmpty())
        return SmsObservationDecision.Review(SmsReviewReason.POSSIBLE_HISTORICAL_MATCH, historical)
    return SmsObservationDecision.Candidate(row.source, candidate)
}

internal fun assessProviderRead(
    read: SmsProviderRead,
    routing: SmsRoutingRead,
    ledger: SmsLedgerRead,
    provenance: SmsProvenanceRead
): SmsBatchDecision {
    if (read is SmsProviderRead.Unavailable) return SmsBatchDecision.Review(SmsReviewReason.PROVIDER_READ_UNAVAILABLE)
    if (routing is SmsRoutingRead.Unavailable) return SmsBatchDecision.Review(SmsReviewReason.ROUTING_READ_UNAVAILABLE)
    if (ledger is SmsLedgerRead.Unavailable) return SmsBatchDecision.Review(SmsReviewReason.LEDGER_READ_UNAVAILABLE)
    if (provenance is SmsProvenanceRead.Unavailable) return SmsBatchDecision.Review(SmsReviewReason.PROVENANCE_READ_UNAVAILABLE)
    val rows = (read as SmsProviderRead.Available).rows
    if (rows.map { it.source.key }.toSet().size != rows.size)
        return SmsBatchDecision.Review(SmsReviewReason.DUPLICATE_PROVIDER_KEY)
    if (rows.map { it.source.key.namespace }.toSet().size > 1)
        return SmsBatchDecision.Review(SmsReviewReason.INVALID_OBSERVATION)
    return SmsBatchDecision.Reviewed(rows.map { it.source.key to assessProviderObservation(it, routing, ledger, provenance) })
}
