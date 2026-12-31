package com.polino.app.dashboard

import com.polino.app.data.ChequeCivilDays
import java.time.ZoneId

/**
 * وضعیت سررسید یک یادآور چک/قبض نسبت به امروز؛ سررسیدِ امروز هنوز
 * سررسیدگذشته نیست، چون سررسید تاریخ است نه ساعت (همان قرارداد
 * [com.polino.app.data.isChequeReminderOverdue]).
 */
internal enum class ChequeDueStatus {
    SETTLED,
    OVERDUE,
    DUE_TODAY,
    UPCOMING
}

/** وضعیت سررسید یادآور؛ ورودی‌ها فقط عددند تا در تست JVM هم اجرا شود. */
internal fun chequeDueStatus(
    dueMillis: Long,
    nowMillis: Long,
    settled: Boolean,
    zone: ZoneId = ZoneId.systemDefault()
): ChequeDueStatus {
    if (settled) return ChequeDueStatus.SETTLED
    return when (ChequeCivilDays.compare(dueMillis, nowMillis, zone)) {
        -1 -> ChequeDueStatus.OVERDUE
        0 -> ChequeDueStatus.DUE_TODAY
        else -> ChequeDueStatus.UPCOMING
    }
}
