package com.polino.app.data

import java.util.Locale
import java.time.Instant
import java.time.ZoneId
import com.polino.app.dashboard.JalaliDate

/** ماه شمسی بعد از ماه داده‌شده؛ «۱۴۰۵-۱۲» → «۱۴۰۶-۰۱». */
internal fun nextJalaliYearMonth(yearMonth: String): String {
    val parts = yearMonth.split("-")
    if (parts.size != 2) return yearMonth
    var jy = parts[0].toIntOrNull() ?: return yearMonth
    var jm = parts[1].toIntOrNull() ?: return yearMonth
    jm++
    if (jm > 12) {
        jm = 1
        jy++
    }
    return "%04d-%02d".format(Locale.US, jy, jm)
}

/** Calendar algorithm's last break is 3178 (exclusive); Esfand length
 * also needs next year, so use positive canonical years 1..3176. */
internal data class RecurringMonth(val year:Int,val month:Int) {
    val ordinal:Int get()=year*12+month-1
    val canonical:String get()="%04d-%02d".format(Locale.US,year,month)
}
internal const val MAX_RECURRING_MONTHS_PER_RULE=1200
internal const val MAX_RECURRING_MONTHS_PER_RUN=10000
internal enum class RecurringCalendarIssue { INVALID_MONTH, MARKER_BEFORE_START, TOO_MANY_MONTHS, INVALID_DAY, INVALID_RULE_DAY }
internal sealed interface RecurringDuePlan {
    data class Ready(val months:List<RecurringMonth>):RecurringDuePlan
    data class Blocked(val issue:RecurringCalendarIssue):RecurringDuePlan
}
internal fun parseRecurringMonth(text:String):RecurringMonth? {
    if(!text.matches(Regex("[0-9]{4}-(0[1-9]|1[0-2])")))return null
    val year=text.substring(0,4).toInt()
    val month=text.substring(5,7).toInt()
    return if(year in 1..3176)RecurringMonth(year,month) else null
}

/** The intended monthly cadence is unchanged. Ordinals guarantee forward
 * progression, and over-limit rules fail closed rather than truncate or hang. */
internal fun checkedRecurringDueMonths(startYearMonth:String,lastAppliedYearMonth:String?,currentYearMonth:String):RecurringDuePlan {
    val start=parseRecurringMonth(startYearMonth)?:return RecurringDuePlan.Blocked(RecurringCalendarIssue.INVALID_MONTH)
    val current=parseRecurringMonth(currentYearMonth)?:return RecurringDuePlan.Blocked(RecurringCalendarIssue.INVALID_MONTH)
    val last=lastAppliedYearMonth?.let {
        parseRecurringMonth(it)?:return RecurringDuePlan.Blocked(RecurringCalendarIssue.INVALID_MONTH)
    }
    if(last!=null && last.ordinal<start.ordinal)return RecurringDuePlan.Blocked(RecurringCalendarIssue.MARKER_BEFORE_START)
    val first=last?.ordinal?.plus(1)?:start.ordinal
    val count=current.ordinal-first+1
    if(count<=0)return RecurringDuePlan.Ready(emptyList())
    if(count>MAX_RECURRING_MONTHS_PER_RULE)return RecurringDuePlan.Blocked(RecurringCalendarIssue.TOO_MANY_MONTHS)
    return RecurringDuePlan.Ready(List(count) { offset ->
        val ordinal=first+offset
        RecurringMonth(ordinal/12,ordinal%12+1)
    })
}

/** Compatibility for existing valid callers/tests; invalid values are never
 * converted to an empty list that could silently skip a broken due rule. */
internal fun dueYearMonths(startYearMonth:String,lastAppliedYearMonth:String?,currentYearMonth:String):List<String> =
    when(val plan=checkedRecurringDueMonths(startYearMonth,lastAppliedYearMonth,currentYearMonth)) {
        is RecurringDuePlan.Ready -> plan.months.map{it.canonical}
        is RecurringDuePlan.Blocked -> throw IllegalArgumentException("Invalid recurring calendar: ${plan.issue}")
    }


/** A single local calendar observation; the same zone is used for all
 * due timestamps. Fixed values are allowed for deterministic tests only
 * through this internal API; no device date or preference is changed. */
internal data class RecurringAsOf(val yearMonth: String, val dayOfMonth: Int, val zone: ZoneId) {
    fun isValid(): Boolean {
        val month = parseRecurringMonth(yearMonth) ?: return false
        return dayOfMonth in 1..JalaliDate.daysInJalaliMonth(month.year, month.month)
    }
    companion object {
        fun capture(instant: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): RecurringAsOf {
            val local = instant.atZone(zone).toLocalDate()
            val (year, month, day) = JalaliDate.gregorianToJalali(local.year, local.monthValue, local.dayOfMonth)
            return RecurringAsOf(RecurringMonth(year, month).canonical, day, zone)
        }
    }
}

/** Month-only helper above is retained for old pure-calendar tests; ledger
 * materialization must use this explicit day-aware planner. Clamp first,
 * then count genuinely due months, preserving all prior fail-closed guards. */
internal fun checkedRecurringDueMonthsOnDate(
    startYearMonth: String, lastAppliedYearMonth: String?, asOf: RecurringAsOf, ruleDay: Int
): RecurringDuePlan {
    val start = parseRecurringMonth(startYearMonth) ?: return RecurringDuePlan.Blocked(RecurringCalendarIssue.INVALID_MONTH)
    val current = parseRecurringMonth(asOf.yearMonth) ?: return RecurringDuePlan.Blocked(RecurringCalendarIssue.INVALID_MONTH)
    if (!asOf.isValid()) return RecurringDuePlan.Blocked(RecurringCalendarIssue.INVALID_DAY)
    val last = lastAppliedYearMonth?.let {
        parseRecurringMonth(it) ?: return RecurringDuePlan.Blocked(RecurringCalendarIssue.INVALID_MONTH)
    }
    if (last != null && last.ordinal < start.ordinal)
        return RecurringDuePlan.Blocked(RecurringCalendarIssue.MARKER_BEFORE_START)
    val first = last?.ordinal?.plus(1) ?: start.ordinal
    if (first > current.ordinal) return RecurringDuePlan.Ready(emptyList())
    if (ruleDay !in 1..31) return RecurringDuePlan.Blocked(RecurringCalendarIssue.INVALID_RULE_DAY)
    val dueDay = minOf(ruleDay, JalaliDate.daysInJalaliMonth(current.year, current.month))
    val end = if (asOf.dayOfMonth >= dueDay) current.ordinal else current.ordinal - 1
    val count = end - first + 1
    if (count <= 0) return RecurringDuePlan.Ready(emptyList())
    if (count > MAX_RECURRING_MONTHS_PER_RULE)
        return RecurringDuePlan.Blocked(RecurringCalendarIssue.TOO_MANY_MONTHS)
    return RecurringDuePlan.Ready(List(count) { offset ->
        val ordinal = first + offset
        RecurringMonth(ordinal / 12, ordinal % 12 + 1)
    })
}
