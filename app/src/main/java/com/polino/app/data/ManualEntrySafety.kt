package com.polino.app.data

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException

internal data class ManualEntryChoices(
    val accounts: List<AccountEntity>,
    val categories: List<CategoryEntity>
)

internal data class ReviewedManualEntry(
    val transaction: MoneyTransaction,
    val account: AccountEntity,
    val category: CategoryEntity
)

internal enum class ManualEntrySaveResult {
    APPLIED, ALREADY_APPLIED, INVALID, ACCOUNT_STALE, CATEGORY_STALE, ID_CONFLICT, FAILED
}

/** Only unsigned integer digits in the accepted ASCII/Persian/Arabic scripts. */
private fun parseExactUnsignedToman(raw: String): Long? {
    if(raw.isEmpty() || raw.length > 19) return null
    val normalized = buildString(raw.length) {
        for(ch in raw) append(when(ch) {
            in '0'..'9' -> ch
            in '۰'..'۹' -> '0' + (ch - '۰')
            in '٠'..'٩' -> '0' + (ch - '٠')
            else -> return null
        })
    }
    return normalized.toLongOrNull()
}

/** Required monetary fields: exact positive integer, no sign/fraction/grouping. */
internal fun parseManualEntryAmount(raw: String): Long? =
    parseExactUnsignedToman(raw)?.takeIf { it > 0L }

/** Optional saved amount: only deliberately empty raw text means zero. */
internal fun parseOptionalSavedAmount(raw: String): Long? =
    if(raw.isEmpty()) 0L else parseExactUnsignedToman(raw)

internal fun isManualCategoryAvailable(category: CategoryEntity, categories: List<CategoryEntity>, income: Boolean): Boolean {
    if(categories.none { it == category }) return false
    val type = if(income) CategoryType.INCOME else CategoryType.EXPENSE
    if(category.name == FALLBACK_CATEGORY)
        return category.parentId == null && !category.isInvestment
    if(categoryType(category) != type) return false
    val parentId = category.parentId ?: return true
    val parent = categories.singleOrNull { it.name == parentId } ?: return false
    return parent.parentId == null && categoryType(parent) == type
}

/** New manual draft only. Existing edit/restore routes are deliberately unchanged. */
internal suspend fun insertReviewedManualEntry(database: PolinoDatabase, input: ReviewedManualEntry): ManualEntrySaveResult {
    val row = input.transaction
    if(row.id.isBlank() || row.amount <= 0L || row.accountId != input.account.id ||
        row.category != input.category.name || row.title.isBlank())
        return ManualEntrySaveResult.INVALID
    return try {
        database.withTransaction {
            val dao = database.transactionDao()
            val existing = dao.getById(row.id)
            if(existing != null) {
                return@withTransaction if(existing == row.toEntity()) ManualEntrySaveResult.ALREADY_APPLIED
                else ManualEntrySaveResult.ID_CONFLICT
            }
            // Read authoritative choices in the same transaction as the ABORT insert.
            val account = database.accountDao().getAll().singleOrNull { it.id == row.accountId }
            if(account != input.account) return@withTransaction ManualEntrySaveResult.ACCOUNT_STALE
            val categories = database.categoryDao().getAll()
            val category = categories.singleOrNull { it.name == row.category }
            if(category == null || category != input.category || !isManualCategoryAvailable(category,categories,row.income))
                return@withTransaction ManualEntrySaveResult.CATEGORY_STALE
            dao.insertPayment(row.toEntity())
            ManualEntrySaveResult.APPLIED
        }
    } catch(e: CancellationException) {
        throw e
    } catch(_: Exception) {
        ManualEntrySaveResult.FAILED
    }
}
