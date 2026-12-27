package com.polino.app.sms

import android.content.ContentResolver
import android.net.Uri
import androidx.room.withTransaction
import com.polino.app.data.PolinoDatabase
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException

/**
 * Stage133C1 isolated coordinator. No runtime receiver, rescan, discovery, UI or
 * real key lifecycle wiring. Real key access is injected; this file never creates
 * or exports a production key. Per-row atomicity is not inbox-wide atomicity.
 */
internal sealed class SmsIdentityAccessResult {
    class Available(val signer: SmsIdentitySigner) : SmsIdentityAccessResult()
    object Missing : SmsIdentityAccessResult()
    object Failed : SmsIdentityAccessResult()
}

/** Implementations must open/create-if-absent atomically, never replace or export an existing key. */
internal interface SmsIdentityAccess {
    suspend fun openExisting(): SmsIdentityAccessResult
    suspend fun createIfAbsent(): SmsIdentityAccessResult
}

internal interface SmsObservationSource {
    suspend fun page(signer: SmsIdentitySigner, request: SmsProviderPageRequest): SmsProviderPage
    suspend fun exact(signer: SmsIdentitySigner, rowId: Long): SmsExactRead
}

internal class ContentResolverSmsSource(private val resolver: ContentResolver, private val uri: Uri = SMS_INBOX_URI) :
    SmsObservationSource {
    override suspend fun page(signer: SmsIdentitySigner, request: SmsProviderPageRequest) =
        readSmsProviderPage(resolver, signer, request, uri)
    override suspend fun exact(signer: SmsIdentitySigner, rowId: Long) =
        readExactSmsProviderRow(resolver, signer, rowId, uri)
}

internal enum class SmsCoordinatorIdentityFailure { MISSING, LOST_WITH_METADATA, ACCESS_FAILED, NAMESPACE_MISMATCH }
internal sealed class SmsCoordinatorBlock {
    data class Identity(val reason: SmsCoordinatorIdentityFailure) : SmsCoordinatorBlock()
    data class Provider(val reason: SmsAdapterFailure) : SmsCoordinatorBlock()
    data class Atomic(val reason: SmsAtomicRejection) : SmsCoordinatorBlock()
    data class LiveReview(val reason: SmsReviewReason) : SmsCoordinatorBlock()
    object SourceMissing : SmsCoordinatorBlock()
    object SourceChanged : SmsCoordinatorBlock()
    object InvalidRequest : SmsCoordinatorBlock()
    object InvalidPage : SmsCoordinatorBlock()
    object ReviewUsed : SmsCoordinatorBlock()
}

internal sealed class SmsCoordinatorResult {
    data class Applied(val result: SmsAtomicResult) : SmsCoordinatorResult()
    data class Blocked(val block: SmsCoordinatorBlock) : SmsCoordinatorResult()
}

private sealed class OpenIdentity {
    class Ready(val signer: SmsIdentitySigner) : OpenIdentity()
    data class Failed(val failure: SmsCoordinatorBlock.Identity) : OpenIdentity()
}
private sealed class FreshSource {
    class Ready(val row: SmsProviderObservation) : FreshSource()
    data class Failed(val block: SmsCoordinatorBlock) : FreshSource()
}

internal data class SmsScanCounts(
    val recorded: Int = 0, val pending: Int = 0, val handled: Int = 0,
    val nonFinancial: Int = 0, val rejected: Int = 0
) {
    val examined: Int get() = recorded + pending + handled + nonFinancial + rejected
}
internal enum class SmsScanBound { ROWS, PAGES, TIME }
internal sealed class SmsScanEnd {
    object Complete : SmsScanEnd()
    data class Bounded(val reason: SmsScanBound) : SmsScanEnd()
    data class Failed(val block: SmsCoordinatorBlock) : SmsScanEnd()
}
/** afterRowId is the last fully processed row, not a cursor claiming global snapshot consistency. */
internal data class SmsScanReport(val counts: SmsScanCounts, val end: SmsScanEnd, val afterRowId: Long)
internal data class SmsScanBudget(val pageSize: Int = 500, val maxRows: Int = 2000,
    val maxPages: Int = 8, val maxMillis: Long = 45_000L) {
    fun isValid() = pageSize in 1..MAX_SMS_PROVIDER_PAGE && maxRows in 1..10_000 &&
        maxPages in 1..20 && maxMillis in 1L..120_000L
}

private class ExactLiveEnvelope(val sender: String, val body: String, val sentMillis: Long) {
    override fun toString() = "ExactLiveEnvelope(redacted)"
    companion object {
        fun from(parts: List<SmsLivePart>): ExactLiveEnvelope? {
            if (parts.isEmpty() || parts.size > 255) return null
            val sender = parts.first().sender?.takeIf { it.isNotBlank() && it.length <= MAX_OBSERVED_SENDER_CHARS } ?: return null
            val sent = parts.first().sentMillis?.takeIf(::isSmsProviderTimestampValid) ?: return null
            if (parts.any { it.sender != sender || it.sentMillis != sent || it.body.isNullOrEmpty() }) return null
            val length = parts.sumOf { it.body!!.length.toLong() }
            if (length !in 1L..MAX_OBSERVED_BODY_CHARS.toLong()) return null
            val body = parts.joinToString("") { it.body!! }
            if (body.isBlank()) return null
            return ExactLiveEnvelope(sender,body,sent)
        }
    }
}

internal sealed class SmsCoordinatorReview {
    class Ready(val plan: SmsCoordinatorPendingPlan) : SmsCoordinatorReview()
    data class Blocked(val block: SmsCoordinatorBlock) : SmsCoordinatorReview()
}
internal class SmsCoordinatorPendingPlan internal constructor(
    private val coordinator: SmsIngestionCoordinator, private val plan: SmsPendingPlan
) {
    private val used = AtomicBoolean(false)
    val source: SmsSourceToken get() = plan.source
    val financial: SmsFinancialCandidate? get() = plan.financial
    val canRecordSeparately: Boolean get() = plan.canRecordSeparately
    val historicalCount: Int get() = plan.historicalCount
    val accountName: String? get() = plan.accountName
    val reason: SmsReviewReason? get() = plan.reason
    internal fun claim(owner: SmsIngestionCoordinator): SmsPendingPlan? =
        plan.takeIf { owner === coordinator && used.compareAndSet(false,true) }
    suspend fun apply(action: SmsPendingAction): SmsCoordinatorResult = coordinator.apply(this,action)
    override fun toString() = "SmsCoordinatorPendingPlan(redacted)"
}

internal class SmsIngestionCoordinator(
    private val db: PolinoDatabase,
    private val access: SmsIdentityAccess,
    private val provider: SmsObservationSource,
    private val elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    /**
     * Only a future explicit manual action may permit initialization; live,
     * review and apply never call create. Read metadata in the same primary
     * Room transaction before a possible create-if-absent. A lost key with
     * ANY existing metadata is not silently reset, even foreign namespace.
     */
    private suspend fun identity(explicitManualInitialization: Boolean): OpenIdentity = try {
        db.withTransaction {
            fun failure(reason: SmsCoordinatorIdentityFailure) = OpenIdentity.Failed(SmsCoordinatorBlock.Identity(reason))
            when (val existing = access.openExisting()) {
                is SmsIdentityAccessResult.Available -> OpenIdentity.Ready(existing.signer)
                SmsIdentityAccessResult.Failed -> failure(SmsCoordinatorIdentityFailure.ACCESS_FAILED)
                SmsIdentityAccessResult.Missing -> when {
                    db.smsProvenanceDao().hasAny() -> failure(SmsCoordinatorIdentityFailure.LOST_WITH_METADATA)
                    !explicitManualInitialization -> failure(SmsCoordinatorIdentityFailure.MISSING)
                    else -> when (val created = access.createIfAbsent()) {
                        is SmsIdentityAccessResult.Available -> OpenIdentity.Ready(created.signer)
                        else -> failure(SmsCoordinatorIdentityFailure.ACCESS_FAILED)
                    }
                }
            }
        }
    } catch (c: CancellationException) { throw c }
      catch (_: Exception) { OpenIdentity.Failed(SmsCoordinatorBlock.Identity(SmsCoordinatorIdentityFailure.ACCESS_FAILED)) }

    private suspend fun readPage(signer: SmsIdentitySigner, request: SmsProviderPageRequest): SmsProviderPage =
        try { provider.page(signer,request) }
        catch (c: CancellationException) { throw c }
        catch (_: Exception) { SmsProviderPage.Failed(SmsAdapterFailure.READ_FAILED) }

    private suspend fun fresh(signer: SmsIdentitySigner, expected: SmsSourceToken): FreshSource {
        if (expected.key.namespace != signer.namespace)
            return FreshSource.Failed(SmsCoordinatorBlock.Identity(SmsCoordinatorIdentityFailure.NAMESPACE_MISMATCH))
        if (!expected.isValid()) return FreshSource.Failed(SmsCoordinatorBlock.InvalidRequest)
        val actual = try { provider.exact(signer,expected.key.rowId) }
            catch (c: CancellationException) { throw c }
            catch (_: Exception) { SmsExactRead.Failed(SmsAdapterFailure.READ_FAILED) }
        return when (actual) {
            is SmsExactRead.Failed -> FreshSource.Failed(SmsCoordinatorBlock.Provider(actual.failure))
            SmsExactRead.Missing -> FreshSource.Failed(SmsCoordinatorBlock.SourceMissing)
            is SmsExactRead.Found -> if (actual.row.source != expected) FreshSource.Failed(SmsCoordinatorBlock.SourceChanged)
            else FreshSource.Ready(actual.row)
        }
    }

    private fun validPage(rows: List<SmsProviderObservation>, request: SmsProviderPageRequest,
        signer: SmsIdentitySigner): Boolean {
        var after = request.afterRowId
        if (rows.size > request.limit) return false
        for (row in rows) {
            val token = row.source
            if (!token.isValid() || token.key.rowId <= after || token.key.namespace != signer.namespace ||
                (request.exactSentMillis != null && token.sentMillis != request.exactSentMillis)) return false
            after = token.key.rowId
        }
        return true
    }

    private fun atomic(result: SmsAtomicResult): SmsCoordinatorResult = when (result) {
        is SmsAtomicResult.Rejected -> SmsCoordinatorResult.Blocked(SmsCoordinatorBlock.Atomic(result.reason))
        else -> SmsCoordinatorResult.Applied(result)
    }

    /** Strict original bytes/string sender + ordered body + exact date_sent. Never use received-time proximity. */
    suspend fun ingestLive(parts: List<SmsLivePart>): SmsCoordinatorResult {
        val envelope = ExactLiveEnvelope.from(parts)
            ?: return SmsCoordinatorResult.Blocked(SmsCoordinatorBlock.LiveReview(SmsReviewReason.INVALID_MULTIPART))
        val opened = identity(false)
        if (opened is OpenIdentity.Failed) return SmsCoordinatorResult.Blocked(opened.failure)
        val signer = (opened as OpenIdentity.Ready).signer
        val query = SmsProviderPageRequest(limit = MAX_SMS_PROVIDER_PAGE, exactSentMillis = envelope.sentMillis)
        val page = readPage(signer,query)
        if (page is SmsProviderPage.Failed) return SmsCoordinatorResult.Blocked(SmsCoordinatorBlock.Provider(page.failure))
        if (page !is SmsProviderPage.Complete)
            return SmsCoordinatorResult.Blocked(SmsCoordinatorBlock.LiveReview(SmsReviewReason.PROVIDER_READ_UNAVAILABLE))
        if (!validPage(page.rows,query,signer)) return SmsCoordinatorResult.Blocked(SmsCoordinatorBlock.InvalidPage)
        val matches = page.rows.filter { it.sender == envelope.sender && it.body == envelope.body &&
            it.source.sentMillis == envelope.sentMillis }
        if (matches.size != 1) return SmsCoordinatorResult.Blocked(SmsCoordinatorBlock.LiveReview(
            if (matches.isEmpty()) SmsReviewReason.PROVIDER_NOT_VISIBLE else SmsReviewReason.MULTIPLE_PROVIDER_ROWS))
        return when (val verified = fresh(signer,matches.single().source)) {
            is FreshSource.Failed -> SmsCoordinatorResult.Blocked(verified.block)
            is FreshSource.Ready -> if (verified.row.sender != envelope.sender || verified.row.body != envelope.body ||
                verified.row.source.sentMillis != envelope.sentMillis)
                SmsCoordinatorResult.Blocked(SmsCoordinatorBlock.SourceChanged)
            else atomic(SmsAtomicIngestion(db,signer).ingest(verified.row))
        }
    }

    /**
     * Bounded pages, independently requery each exact ID before its individual
     * atomic write. A partial page itself never authorizes a write. Explicit
     * status preserves earlier committed counts when a later row/page fails or
     * soft deadline is reached. A hung provider call is not a hard deadline.
     */
    suspend fun scan(explicitManualInitialization: Boolean, budget: SmsScanBudget = SmsScanBudget(),
        startAfterRowId: Long = 0L): SmsScanReport {
        var counts = SmsScanCounts()
        var after = startAfterRowId
        fun end(result: SmsScanEnd) = SmsScanReport(counts,result,after)
        fun fail(block: SmsCoordinatorBlock) = end(SmsScanEnd.Failed(block))
        if (!budget.isValid() || startAfterRowId < 0L) return fail(SmsCoordinatorBlock.InvalidRequest)
        val started = elapsedMillis()
        fun expired() = elapsedMillis() - started >= budget.maxMillis
        val opened = identity(explicitManualInitialization)
        if (opened is OpenIdentity.Failed) return fail(opened.failure)
        val signer = (opened as OpenIdentity.Ready).signer
        val gate = SmsAtomicIngestion(db,signer)
        var pages = 0
        while (true) {
            if (expired()) return end(SmsScanEnd.Bounded(SmsScanBound.TIME))
            if (counts.examined >= budget.maxRows) return end(SmsScanEnd.Bounded(SmsScanBound.ROWS))
            if (pages >= budget.maxPages) return end(SmsScanEnd.Bounded(SmsScanBound.PAGES))
            val request = SmsProviderPageRequest(after,minOf(budget.pageSize,budget.maxRows-counts.examined))
            val page = readPage(signer,request)
            pages++
            if (page is SmsProviderPage.Failed) return fail(SmsCoordinatorBlock.Provider(page.failure))
            val rows = when (page) {
                is SmsProviderPage.Complete -> page.rows
                is SmsProviderPage.Partial -> page.rows
                else -> return fail(SmsCoordinatorBlock.InvalidPage)
            }
            if (!validPage(rows,request,signer) || (page is SmsProviderPage.Partial &&
                    (rows.isEmpty() || page.nextAfterId != rows.last().source.key.rowId)))
                return fail(SmsCoordinatorBlock.InvalidPage)
            for (row in rows) {
                if (expired()) return end(SmsScanEnd.Bounded(SmsScanBound.TIME))
                val verified = fresh(signer,row.source)
                if (verified is FreshSource.Failed) {
                    counts = counts.copy(rejected = counts.rejected + 1)
                    return fail(verified.block)
                }
                val current = (verified as FreshSource.Ready).row
                if (current.sender != row.sender || current.body != row.body) {
                    counts = counts.copy(rejected = counts.rejected + 1)
                    return fail(SmsCoordinatorBlock.SourceChanged)
                }
                if (expired()) return end(SmsScanEnd.Bounded(SmsScanBound.TIME))
                when (val result = gate.ingest(current)) {
                    SmsAtomicResult.Recorded -> counts = counts.copy(recorded = counts.recorded+1)
                    is SmsAtomicResult.Pending -> counts = counts.copy(pending = counts.pending+1)
                    is SmsAtomicResult.AlreadyHandled -> counts = counts.copy(handled = counts.handled+1)
                    SmsAtomicResult.NotFinancial -> counts = counts.copy(nonFinancial = counts.nonFinancial+1)
                    is SmsAtomicResult.Rejected -> {
                        counts = counts.copy(rejected = counts.rejected+1)
                        return fail(SmsCoordinatorBlock.Atomic(result.reason))
                    }
                    SmsAtomicResult.Dismissed -> {
                        counts = counts.copy(rejected = counts.rejected+1)
                        return fail(SmsCoordinatorBlock.InvalidPage)
                    }
                }
                after = row.source.key.rowId
            }
            if (page is SmsProviderPage.Complete) return end(SmsScanEnd.Complete)
        }
    }

    suspend fun review(source: SmsSourceToken): SmsCoordinatorReview {
        val opened = identity(false)
        if (opened is OpenIdentity.Failed) return SmsCoordinatorReview.Blocked(opened.failure)
        val signer = (opened as OpenIdentity.Ready).signer
        return when (val verified = fresh(signer,source)) {
            is FreshSource.Failed -> SmsCoordinatorReview.Blocked(verified.block)
            is FreshSource.Ready -> when (val prepared = SmsAtomicIngestion(db,signer).reviewPending(verified.row)) {
                is SmsPendingReview.Rejected -> SmsCoordinatorReview.Blocked(SmsCoordinatorBlock.Atomic(prepared.reason))
                is SmsPendingReview.Ready -> SmsCoordinatorReview.Ready(SmsCoordinatorPendingPlan(this,prepared.plan))
            }
        }
    }

    internal suspend fun apply(wrapper: SmsCoordinatorPendingPlan, action: SmsPendingAction): SmsCoordinatorResult {
        val plan = wrapper.claim(this) ?: return SmsCoordinatorResult.Blocked(SmsCoordinatorBlock.ReviewUsed)
        val opened = identity(false)
        if (opened is OpenIdentity.Failed) return SmsCoordinatorResult.Blocked(opened.failure)
        val signer = (opened as OpenIdentity.Ready).signer
        return when (val verified = fresh(signer,plan.source)) {
            is FreshSource.Failed -> SmsCoordinatorResult.Blocked(verified.block)
            is FreshSource.Ready -> atomic(plan.apply(verified.row,action))
        }
    }
}
