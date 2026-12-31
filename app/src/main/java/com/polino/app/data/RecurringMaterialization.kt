package com.polino.app.data

import androidx.room.withTransaction
import com.polino.app.dashboard.JalaliDate
import kotlinx.coroutines.CancellationException
import java.util.UUID

/** No stale rule is silently skipped and no marker is advanced on rejection.
 * A blocked due rule stops this startup batch before any ledger writes. */
internal enum class RecurringMaterializationBlock(val message:String) {
    INVALID_CALENDAR("تاریخ یک قاعدهٔ تکرارشونده معتبر نیست؛ هیچ تراکنش تکرارشونده‌ای ثبت نشد."),
    TOO_MANY_MONTHS("تعداد ماه‌های معوق از حد امن پردازش بیشتر است؛ هیچ تراکنش تکرارشونده‌ای ثبت نشد."),
    INVALID_RULE("مبلغ، عنوان یا روز یک قاعدهٔ تکرارشونده معتبر نیست؛ هیچ تراکنش تکرارشونده‌ای ثبت نشد."),
    ACCOUNT_MISSING("حساب یک قاعدهٔ تکرارشونده موجود نیست؛ هیچ تراکنش تکرارشونده‌ای ثبت نشد."),
    CATEGORY_INVALID("دستهٔ یک قاعدهٔ تکرارشونده موجود یا سازگار نیست؛ هیچ تراکنش تکرارشونده‌ای ثبت نشد.")
}
internal sealed interface RecurringMaterializationResult {
    data class Applied(val count:Int):RecurringMaterializationResult
    data class Blocked(val reason:RecurringMaterializationBlock):RecurringMaterializationResult
    data object Failed:RecurringMaterializationResult
}
private data class DueRecurringRule(val rule:RecurringEntity,val months:List<RecurringMonth>)

/** Actual current rules, references, all generated rows and their markers
 * belong to one physical transaction. A failure late in any rule rolls back
 * the complete startup batch. Existing ledger rows are never deduplicated.
 * The internal ID supplier allows deterministic conflict testing of the same
 * ABORT insertion path; production uses a fresh UUID. */
internal suspend fun materializeRecurringStartup(
    database:PolinoDatabase,
    asOf:RecurringAsOf,
    nextId:()->String={UUID.randomUUID().toString()}
):RecurringMaterializationResult {
    if(!asOf.isValid())
        return RecurringMaterializationResult.Blocked(RecurringMaterializationBlock.INVALID_CALENDAR)
    return try {
        database.withTransaction {
            val dao=database.recurringDao()
            val active=dao.getAll().filter{it.active}
            val accounts=database.accountDao().getAll().map{it.id}.toSet()
            val categories=database.categoryDao().getAll()
            val planned=mutableListOf<DueRecurringRule>()
            var total=0
            for(rule in active) {
                val months=when(val calendar=checkedRecurringDueMonthsOnDate(rule.startYearMonth,rule.lastAppliedYearMonth,asOf,rule.dayOfMonth)) {
                    is RecurringDuePlan.Ready -> calendar.months
                    is RecurringDuePlan.Blocked -> return@withTransaction RecurringMaterializationResult.Blocked(
                        when(calendar.issue) {
                            RecurringCalendarIssue.TOO_MANY_MONTHS -> RecurringMaterializationBlock.TOO_MANY_MONTHS
                            RecurringCalendarIssue.INVALID_RULE_DAY -> RecurringMaterializationBlock.INVALID_RULE
                            else -> RecurringMaterializationBlock.INVALID_CALENDAR
                        })
                }
                // A valid not-yet-due or fully applied rule is unchanged.
                if(months.isEmpty())continue
                if(rule.id.isBlank()||rule.title.isBlank()||rule.amount<=0L||rule.dayOfMonth !in 1..31)
                    return@withTransaction RecurringMaterializationResult.Blocked(RecurringMaterializationBlock.INVALID_RULE)
                if(rule.accountId !in accounts)
                    return@withTransaction RecurringMaterializationResult.Blocked(RecurringMaterializationBlock.ACCOUNT_MISSING)
                val category=categories.singleOrNull{it.name==rule.category}
                if(category==null||!isManualCategoryAvailable(category,categories,rule.income))
                    return@withTransaction RecurringMaterializationResult.Blocked(RecurringMaterializationBlock.CATEGORY_INVALID)
                if(months.size>MAX_RECURRING_MONTHS_PER_RUN-total)
                    return@withTransaction RecurringMaterializationResult.Blocked(RecurringMaterializationBlock.TOO_MANY_MONTHS)
                planned.add(DueRecurringRule(rule,months))
                total+=months.size
            }
            // All validation is complete before the first insert.
            for((rule,months) in planned) {
                for(month in months) {
                    val day=minOf(rule.dayOfMonth,JalaliDate.daysInJalaliMonth(month.year,month.month))
                    val id=nextId()
                    check(id.isNotBlank())
                    database.transactionDao().insertPayment(TransactionEntity(
                        id,rule.title,rule.amount,rule.income,rule.category,
                        JalaliDate.jalaliToLocalDate(month.year,month.month,day).atStartOfDay(asOf.zone).toInstant().toEpochMilli(),
                        rule.accountId,"",""))
                }
                check(dao.updateMaterializedRule(rule.copy(lastAppliedYearMonth=months.last().canonical))==1)
            }
            RecurringMaterializationResult.Applied(total)
        }
    } catch(e:CancellationException) {
        throw e
    } catch(_:Exception) {
        RecurringMaterializationResult.Failed
    }
}
