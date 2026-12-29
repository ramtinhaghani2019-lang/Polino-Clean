package com.polino.app.data

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException

internal enum class ReviewedObligationDeleteStatus { APPLIED, STALE, FAILED }

/** Only the dedicated reviewed deletion UI uses these functions. Full
 * immutable expected row is compared under the same primary write
 * transaction; no ledger, payment or provenance records are changed. */
internal suspend fun applyReviewedDebtDelete(db:PolinoDatabase,expected:DebtEntity):ReviewedObligationDeleteStatus =
    try {
        db.withTransaction {
            val dao=db.debtDao()
            if(dao.getById(expected.id)!=expected)return@withTransaction ReviewedObligationDeleteStatus.STALE
            check(dao.deleteReviewedById(expected.id)==1)
            ReviewedObligationDeleteStatus.APPLIED
        }
    } catch(e:CancellationException){throw e}
    catch(_:Exception){ReviewedObligationDeleteStatus.FAILED}

internal suspend fun applyReviewedInstallmentDelete(db:PolinoDatabase,expected:InstallmentEntity):ReviewedObligationDeleteStatus =
    try {
        db.withTransaction {
            val dao=db.installmentDao()
            if(dao.getById(expected.id)!=expected)return@withTransaction ReviewedObligationDeleteStatus.STALE
            check(dao.deleteReviewedById(expected.id)==1)
            ReviewedObligationDeleteStatus.APPLIED
        }
    } catch(e:CancellationException){throw e}
    catch(_:Exception){ReviewedObligationDeleteStatus.FAILED}
