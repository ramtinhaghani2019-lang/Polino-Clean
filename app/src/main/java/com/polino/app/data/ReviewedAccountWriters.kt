package com.polino.app.data

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException

internal enum class AccountWriterResult {
    APPLIED, ACCOUNT_STALE, ROW_STALE, ID_CONFLICT, INVALID, FAILED
}
internal data class ReviewedDebtWrite(val expected: DebtEntity?, val proposed: DebtEntity, val account: AccountEntity)
internal data class ReviewedGoalWrite(val expected: GoalEntity?, val proposed: GoalEntity, val account: AccountEntity)
internal data class ReviewedAssetWrite(val expected: AssetEntity?, val proposed: AssetEntity, val account: AccountEntity)

/** New user-reviewed form writes only. Historical import APIs remain separate.
 * Check exact account and exact existing row in the same Room write transaction.
 * Insert ABORT for new rows; update exactly one existing row, never REPLACE.
 */
private suspend fun <T> writeReviewedAccountRow(
    db: PolinoDatabase,
    account: AccountEntity,
    expected: T?,
    proposed: T,
    valid: Boolean,
    current: suspend () -> T?,
    insert: suspend (T) -> Unit,
    update: suspend (T) -> Int
): AccountWriterResult {
    if (!valid) return AccountWriterResult.INVALID
    return try {
        db.withTransaction {
            if (db.accountDao().getAll().singleOrNull { it.id == account.id } != account)
                return@withTransaction AccountWriterResult.ACCOUNT_STALE
            val actual = current()
            if (expected == null) {
                if (actual != null) return@withTransaction AccountWriterResult.ID_CONFLICT
                insert(proposed)
            } else {
                if (actual != expected) return@withTransaction AccountWriterResult.ROW_STALE
                check(update(proposed) == 1) { "Reviewed account row changed during update" }
            }
            AccountWriterResult.APPLIED
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        AccountWriterResult.FAILED
    }
}

internal suspend fun writeReviewedDebt(db: PolinoDatabase, input: ReviewedDebtWrite): AccountWriterResult {
    val row=input.proposed
    return writeReviewedAccountRow(db,input.account,input.expected,row,
        row.id.isNotBlank() && row.personName.isNotBlank() && row.amount>0L &&
            row.accountId==input.account.id &&
            (input.expected==null || input.expected.id==row.id) &&
            row.settled==(input.expected?.settled ?: false),
        { db.debtDao().getById(row.id) },
        { db.v3PrimaryMergeDao().insertDebts(listOf(it)) },
        { db.debtDao().updateExisting(it) })
}
internal suspend fun writeReviewedGoal(db: PolinoDatabase, input: ReviewedGoalWrite): AccountWriterResult {
    val row=input.proposed
    return writeReviewedAccountRow(db,input.account,input.expected,row,
        row.id.isNotBlank() && row.name.isNotBlank() && row.target>0L && row.savedAmount>=0L &&
            row.accountId==input.account.id && (input.expected==null || input.expected.id==row.id),
        { db.goalDao().getById(row.id) },
        { db.v3PrimaryMergeDao().insertGoals(listOf(it)) },
        { db.goalDao().updateExisting(it) })
}
internal suspend fun writeReviewedAsset(db: PolinoDatabase, input: ReviewedAssetWrite): AccountWriterResult {
    val row=input.proposed
    return writeReviewedAccountRow(db,input.account,input.expected,row,
        row.id.isNotBlank() && row.name.isNotBlank() && row.accountId==input.account.id &&
            (input.expected==null || input.expected.id==row.id) &&
            isValidAssetInput(row.quantity,row.buyPrice) &&
            row.quantity.isFinite() && row.buyPrice.isFinite() &&
            (row.currentPrice==null || (row.currentPrice.isFinite() && row.currentPrice>=0.0)),
        { db.assetDao().getById(row.id) },
        { db.v3PrimaryMergeDao().insertAssets(listOf(it)) },
        { db.assetDao().updateExisting(it) })
}
