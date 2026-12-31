package com.polino.app.dashboard

import java.time.ZoneOffset
import java.time.ZoneId
import java.time.LocalDate
import com.polino.app.data.isChequeReminderOverdue
import org.junit.Assert.assertEquals
import org.junit.Test

class ChequeDueStatusTest {

    // An arbitrary midday timestamp; only the floorMod day-window math matters.
    private val noon = 1_762_765_800_000L
    private val startOfDay = noon - Math.floorMod(noon, 86_400_000L)

    @Test
    fun settledIsSettledRegardlessOfDate() {
        assertEquals(ChequeDueStatus.SETTLED, chequeDueStatus(startOfDay - 10_000L, noon, true, ZoneOffset.UTC))
        assertEquals(ChequeDueStatus.SETTLED, chequeDueStatus(startOfDay + 10_000L, noon, true, ZoneOffset.UTC))
    }

    @Test
    fun pastDueIsOverdue() {
        assertEquals(ChequeDueStatus.OVERDUE, chequeDueStatus(startOfDay - 1L, noon, false, ZoneOffset.UTC))
        assertEquals(ChequeDueStatus.OVERDUE, chequeDueStatus(startOfDay - 86_400_000L, noon, false, ZoneOffset.UTC))
    }

    @Test
    fun todayWindowIsDueToday() {
        assertEquals(ChequeDueStatus.DUE_TODAY, chequeDueStatus(startOfDay, noon, false, ZoneOffset.UTC))
        assertEquals(ChequeDueStatus.DUE_TODAY, chequeDueStatus(noon, noon, false, ZoneOffset.UTC))
        assertEquals(
            ChequeDueStatus.DUE_TODAY,
            chequeDueStatus(startOfDay + 86_400_000L - 1L, noon, false, ZoneOffset.UTC)
        )
    }

    @Test
    fun futureIsUpcoming() {
        assertEquals(
            ChequeDueStatus.UPCOMING,
            chequeDueStatus(startOfDay + 86_400_000L, noon, false, ZoneOffset.UTC)
        )
    }

    @Test
    fun localDayStatusAtTehranMidnightAndLegacyRaw() {
        val zone = ZoneId.of("Asia/Tehran")
        val today = LocalDate.of(2027, 1, 1)
        val now = today.atStartOfDay(zone).plusMinutes(30).toInstant().toEpochMilli()
        val rawToday = today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val rawYesterday = today.minusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val localStart = today.atStartOfDay(zone).toInstant().toEpochMilli()
        assertEquals(ChequeDueStatus.DUE_TODAY, chequeDueStatus(rawToday, now, false, zone))
        assertEquals(ChequeDueStatus.OVERDUE, chequeDueStatus(rawYesterday, now, false, zone))
        assertEquals(ChequeDueStatus.DUE_TODAY, chequeDueStatus(localStart, rawToday, false, zone))
        assertEquals(false, isChequeReminderOverdue(localStart, rawToday, false, zone))
        assertEquals(true, isChequeReminderOverdue(rawYesterday, now, false, zone))
        assertEquals(ChequeDueStatus.SETTLED, chequeDueStatus(rawYesterday, now, true, zone))
        assertEquals(false, isChequeReminderOverdue(rawYesterday, now, true, zone))
    }

    @Test
    fun negativeZoneUsesDisplayedDayWithoutInventingOriginalPickerDay() {
        val zone = ZoneId.of("America/Los_Angeles")
        val day = LocalDate.of(2027, 1, 1)
        val legacyUtc = day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val now = day.atStartOfDay(zone).toInstant().toEpochMilli()
        assertEquals(ChequeDueStatus.OVERDUE, chequeDueStatus(legacyUtc, now, false, zone))
        assertEquals(true, isChequeReminderOverdue(legacyUtc, now, false, zone))
        assertEquals(ChequeDueStatus.DUE_TODAY, chequeDueStatus(now, now, false, zone))
    }
}
