package com.polino.app.data

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException

internal data class AccountDeletionDependencies(
    val transactions: Long,
    val goals: Long,
    val recurring: Long,
    val installments: Long,
    val debts: Long,
    val assets: Long,
    val smsSenders: Long
) {
    val hasAny: Boolean get() = listOf(transactions,goals,recurring,installments,debts,assets,smsSenders).any { it != 0L }
}

internal enum class AccountDeletionStatus {
    READY, BLOCKED_DEPENDENCIES, PROTECTED_MAIN, LAST_ACCOUNT, MISSING, STALE, FAILED, DELETED
}

/** Immutable reviewed account; the count snapshot is disclosure, never authority for a write. */
internal data class AccountDeletionDecision(
    val account: AccountEntity,
    val status: AccountDeletionStatus,
    val dependencies: AccountDeletionDependencies? = null
)

private suspend fun inspectDeletionInTransaction(db: PolinoDatabase, expected: AccountEntity): AccountDeletionDecision {
    val dao = db.accountDao()
    val accounts = dao.getAll()
    val actual = accounts.singleOrNull { it.id == expected.id }
        ?: return AccountDeletionDecision(expected, AccountDeletionStatus.MISSING)
    if (actual != expected) return AccountDeletionDecision(expected, AccountDeletionStatus.STALE)
    val counts = AccountDeletionDependencies(
        dao.countTransactionsForDeletion(actual.id),
        dao.countGoalsForDeletion(actual.id),
        dao.countRecurringForDeletion(actual.id),
        dao.countInstallmentsForDeletion(actual.id),
        dao.countDebtsForDeletion(actual.id),
        dao.countAssetsForDeletion(actual.id),
        dao.countSendersForDeletion(actual.id)
    )
    val status = when {
        actual.id == "main" -> AccountDeletionStatus.PROTECTED_MAIN
        counts.hasAny -> AccountDeletionStatus.BLOCKED_DEPENDENCIES
        accounts.size <= 1 -> AccountDeletionStatus.LAST_ACCOUNT
        else -> AccountDeletionStatus.READY
    }
    return AccountDeletionDecision(expected, status, counts)
}

internal suspend fun reviewEmptyAccountDeletion(db: PolinoDatabase, expected: AccountEntity): AccountDeletionDecision =
    try {
        db.withTransaction { inspectDeletionInTransaction(db, expected) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        AccountDeletionDecision(expected, AccountDeletionStatus.FAILED)
    }

/**
 * No transfer or unlink operation is implicit. One authoritative Room write
 * transaction serializes count checks and deletion against other guarded
 * writers, including reviewed manual entry. Nonempty, stale, protected,
 * missing and last-account cases leave every row unchanged.
 */
internal suspend fun deleteReviewedEmptyAccount(db: PolinoDatabase, review: AccountDeletionDecision): AccountDeletionDecision {
    if (review.status != AccountDeletionStatus.READY || review.dependencies?.hasAny != false)
        return AccountDeletionDecision(review.account, AccountDeletionStatus.STALE)
    return try {
        db.withTransaction {
            val current = inspectDeletionInTransaction(db, review.account)
            if (current.status != AccountDeletionStatus.READY) return@withTransaction current
            check(db.accountDao().deleteReviewedEmptyById(review.account.id) == 1) {
                "Reviewed account deletion did not remove exactly one row"
            }
            current.copy(status = AccountDeletionStatus.DELETED)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        AccountDeletionDecision(review.account, AccountDeletionStatus.FAILED)
    }
}
