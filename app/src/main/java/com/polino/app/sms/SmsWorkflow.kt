package com.polino.app.sms

import com.polino.app.data.PolinoDatabase
import kotlinx.coroutines.CancellationException
import androidx.room.withTransaction

internal sealed class SmsPendingList {
    class Available(val sources: List<SmsSourceToken>, val more: Boolean) : SmsPendingList() {
        override fun toString() = "SmsPendingList.Available(count=${sources.size}, more=$more)"
    }
    object Failed : SmsPendingList()
}

/** Shared actual UI workflow; the test uses the same class with a disposable DB/provider/access. */
internal class SmsWorkflow(
    private val db: PolinoDatabase,
    private val coordinator: SmsIngestionCoordinator,
    private val canRead: () -> Boolean,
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
    suspend fun pending(): SmsPendingList = try {
        db.withTransaction {
            val rows = db.smsProvenanceDao().pending(101).map { it.record() }
            if (rows.any { !it.source.isValid() || it.status != SmsBindingStatus.PENDING_REVIEW || it.transactionId != null })
                SmsPendingList.Failed
            else SmsPendingList.Available(rows.take(100).map { it.source },rows.size > 100)
        }
    } catch (c: CancellationException) { throw c }
      catch (_: Exception) { SmsPendingList.Failed }

    suspend fun review(source: SmsSourceToken): SmsCoordinatorReview =
        if (!canRead()) SmsCoordinatorReview.Blocked(denied()) else coordinator.review(source)

    suspend fun apply(plan: SmsCoordinatorPendingPlan, action: SmsPendingAction): SmsCoordinatorResult =
        if (!canRead()) SmsCoordinatorResult.Blocked(denied()) else plan.apply(action)
}
