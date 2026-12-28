package com.polino.app.data

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException

internal enum class ReviewedTransactionKind { EDIT, COPY, NEW }
internal enum class ReviewedTransactionStatus(val message:String) {
    APPLIED(""),
    SOURCE_STALE("تراکنش تغییر کرده یا حذف شده است؛ فرم را ببندید و نسخهٔ فعلی را دوباره باز کنید. مقادیر واردشده حفظ شده‌اند."),
    ACCOUNT_STALE("حساب انتخاب‌شده دیگر معتبر نیست. حساب را دوباره انتخاب کنید."),
    CATEGORY_STALE("دسته انتخاب‌شده دیگر معتبر نیست. دسته را دوباره انتخاب کنید."),
    INVALID("عنوان، مبلغ و انتخاب‌های تراکنش معتبر نیستند."),
    ID_CONFLICT("شناسهٔ تراکنش از قبل وجود دارد؛ چیزی بازنویسی نشد. فرم را دوباره باز کنید."),
    FAILED("ذخیره اطلاعات ناموفق بود. دوباره تلاش کنید.")
}
internal data class ReviewedTransactionWrite(
    val kind:ReviewedTransactionKind,
    val expectedSource:MoneyTransaction?,
    val proposed:MoneyTransaction,
    val account:AccountEntity,
    val category:CategoryEntity
)

/** Shared Home/History dialog only. Existing import, SMS, deletion and
 * historical migration writers are not altered. A stable mounted ID is
 * never an excuse to accept an arbitrary pre-existing identical record. */
internal suspend fun applyReviewedTransactionWrite(database:PolinoDatabase,input:ReviewedTransactionWrite):ReviewedTransactionStatus {
    val row=input.proposed
    val expected=input.expectedSource
    if(row.id.isBlank()||row.title.isBlank()||row.amount<=0L||row.accountId!=input.account.id||row.category!=input.category.name)
        return ReviewedTransactionStatus.INVALID
    val validKind=when(input.kind) {
        ReviewedTransactionKind.EDIT -> expected!=null&&row.id==expected.id
        ReviewedTransactionKind.COPY -> expected!=null&&row.id!=expected.id&&row==expected.copy(id=row.id)
        ReviewedTransactionKind.NEW -> expected==null
    }
    if(!validKind)return ReviewedTransactionStatus.INVALID
    return try {
        database.withTransaction {
            val dao=database.transactionDao()
            if(expected!=null&&dao.getById(expected.id)!=expected.toEntity())
                return@withTransaction ReviewedTransactionStatus.SOURCE_STALE
            val account=database.accountDao().getAll().singleOrNull{it.id==row.accountId}
            if(account!=input.account)return@withTransaction ReviewedTransactionStatus.ACCOUNT_STALE
            val categories=database.categoryDao().getAll()
            val category=categories.singleOrNull{it.name==row.category}
            if(category==null||category!=input.category||!isManualCategoryAvailable(category,categories,row.income))
                return@withTransaction ReviewedTransactionStatus.CATEGORY_STALE
            if(input.kind==ReviewedTransactionKind.EDIT) {
                check(dao.updateReviewedTransaction(row.toEntity())==1)
            } else {
                // A pre-existing ID is a conflict even when all row fields
                // happen to be equal; no operation journal proves ownership.
                if(dao.getById(row.id)!=null)return@withTransaction ReviewedTransactionStatus.ID_CONFLICT
                dao.insertPayment(row.toEntity())
            }
            ReviewedTransactionStatus.APPLIED
        }
    } catch(e:CancellationException) {
        throw e
    } catch(_:Exception) {
        ReviewedTransactionStatus.FAILED
    }
}
