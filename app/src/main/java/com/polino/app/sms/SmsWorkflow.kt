package com.polino.app.sms

import com.polino.app.data.PolinoDatabase
import kotlinx.coroutines.CancellationException
import com.polino.app.data.SmsProvenanceEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal sealed class SmsPendingList {
    class Available(val sources: List<SmsSourceToken>, val more: Boolean) : SmsPendingList() {
        override fun toString() = "SmsPendingList.Available(count=${sources.size}, more=$more)"
    }
    object Failed : SmsPendingList()
    object TimedOut : SmsPendingList()
}

/** One bounded, metadata-only SELECT. The deadline runs on a real IO dispatcher;
 * no transaction executor reservation is needed, and no write/review is timed here.
 * Cancellation of a superseded request or closed dialog is not a read failure. */
internal class SmsPendingReader(
    private val readRows: suspend () -> List<SmsProvenanceEntity>,
    private val timeoutMillis: Long = 6000L
) {
    suspend fun read(): SmsPendingList = withContext(Dispatchers.IO) {
        try {
            withTimeoutOrNull(timeoutMillis) {
                val rows = readRows().map { it.record() }
                if (rows.any { !it.source.isValid() || it.status != SmsBindingStatus.PENDING_REVIEW || it.transactionId != null })
                    SmsPendingList.Failed
                else SmsPendingList.Available(rows.take(100).map { it.source }, rows.size > 100)
            } ?: SmsPendingList.TimedOut
        } catch (c: CancellationException) { throw c }
          catch (_: Exception) { SmsPendingList.Failed }
    }
}

/** Shared actual UI workflow; the test uses the same class with a disposable DB/provider/access. */
internal class SmsWorkflow(
    private val db: PolinoDatabase,
    private val coordinator: SmsIngestionCoordinator,
    private val canRead: () -> Boolean,
    private val pendingReader: SmsPendingReader = SmsPendingReader({ db.smsProvenanceDao().pending(101) }),
    private val discoverAddresses: suspend () -> SmsAddressDiscovery
) {
    private fun denied() = SmsCoordinatorBlock.Provider(SmsAdapterFailure.DENIED)
    // Called only by explicit scan/continuation buttons and their existing permission callback.
    suspend fun scan(after: Long = 0L): SmsScanReport =
        if (!canRead()) SmsScanReport(SmsScanCounts(),SmsScanEnd.Failed(denied()),after)
        else coordinator.scan(explicitManualInitialization=true,startAfterRowId=after)

    suspend fun discover(): SmsAddressDiscovery =
        if (!canRead()) SmsAddressDiscovery.Failed(SmsAdapterFailure.DENIED)
        else discoverAddresses()

    // Bounded metadata only, no provider read, no raw SMS or sender.
    suspend fun pending(): SmsPendingList = pendingReader.read()

    suspend fun review(source: SmsSourceToken): SmsCoordinatorReview =
        if (!canRead()) SmsCoordinatorReview.Blocked(denied()) else coordinator.review(source)

    suspend fun apply(plan: SmsCoordinatorPendingPlan, action: SmsPendingAction): SmsCoordinatorResult =
        if (!canRead()) SmsCoordinatorResult.Blocked(denied()) else plan.apply(action)
}
