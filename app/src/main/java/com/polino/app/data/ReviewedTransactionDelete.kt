package com.polino.app.data

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException

internal enum class ReviewedTransactionDeleteStatus(val message:String) {
    APPLIED(""),
    SOURCE_STALE(ReviewedTransactionStatus.SOURCE_STALE.message),
    FAILED("حذف اطلاعات ناموفق بود. دوباره تلاش کنید.")
}

/** Home/History only. Compare the entire immutable reviewed source under
 * the same primary Room write transaction before deleting exactly one row.
 * Existing SMS provenance/tombstones, payment linkage and generic deletion
 * routes keep their existing semantics; no related records are modified. */
internal suspend fun applyReviewedTransactionDelete(
    database:PolinoDatabase,expected:MoneyTransaction
):ReviewedTransactionDeleteStatus {
    return try {
        database.withTransaction {
            val dao=database.transactionDao()
            if(dao.getById(expected.id)!=expected.toEntity())
                return@withTransaction ReviewedTransactionDeleteStatus.SOURCE_STALE
            check(dao.deleteReviewedById(expected.id)==1)
            ReviewedTransactionDeleteStatus.APPLIED
        }
    } catch(e:CancellationException) {
        throw e
    } catch(_:Exception) {
        ReviewedTransactionDeleteStatus.FAILED
    }
}
