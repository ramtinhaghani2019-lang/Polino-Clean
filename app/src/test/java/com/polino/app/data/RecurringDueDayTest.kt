package com.polino.app.data

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/** Deterministic proposed day-aware calendar tests, no Android clock mutations. */
class RecurringDueDayTest {
    private val zone=ZoneId.of("Asia/Tehran")
    private fun asOf(month:String,day:Int)=RecurringAsOf(month,day,zone)
    private fun plan(start:String,last:String?,month:String,day:Int,rule:Int)=
        checkedRecurringDueMonthsOnDate(start,last,asOf(month,day),rule)
    private fun months(start:String,last:String?,month:String,day:Int,rule:Int):List<String> =
        (plan(start,last,month,day,rule) as RecurringDuePlan.Ready).months.map{it.canonical}

    @Test fun dueDayBoundaryAndMarkerIdempotence() {
        for(d in listOf(1,15,30)) assertEquals(emptyList<String>(),months("1404-01",null,"1404-01",d,31))
        assertEquals(listOf("1404-01"),months("1404-01",null,"1404-01",31,31))
        assertEquals(emptyList<String>(),months("1404-01","1404-01","1404-01",31,31))
        assertEquals(emptyList<String>(),months("1404-01","1404-01","1404-02",1,31))
    }
    @Test fun previousMonthsCatchUpWithoutEarlyCurrentMonth() {
        assertEquals(listOf("1403-12"),months("1403-12",null,"1404-01",30,31))
        assertEquals(listOf("1403-12","1404-01"),months("1403-12",null,"1404-01",31,31))
        assertEquals(listOf("1404-01"),months("1403-12","1403-12","1404-01",31,31))
    }
    @Test fun shortMonthAndLeapYearClamp() {
        for((month,last) in listOf("1404-07" to 30,"1403-12" to 30,"1404-12" to 29)) {
            for(rule in 29..31) {
                val due=minOf(rule,last)
                assertEquals(emptyList<String>(),months(month,null,month,due-1,rule))
                assertEquals(listOf(month),months(month,null,month,due,rule))
            }
        }
    }
    @Test fun countOnlyGenuinelyDueMonthsAndFirstSupportedYear() {
        assertEquals(1200,months("1304-01",null,"1404-01",1,31).size)
        assertEquals(RecurringDuePlan.Blocked(RecurringCalendarIssue.TOO_MANY_MONTHS),plan("1304-01",null,"1404-01",31,31))
        assertEquals(emptyList<String>(),months("0001-01",null,"0001-01",1,31))
        assertEquals(emptyList<String>(),months("1404-02",null,"1404-01",31,31))
        assertEquals(emptyList<String>(),months("1404-01","1404-02","1404-01",31,31))
    }
    @Test fun invalidDayCalendarAndRuleFailClosed() {
        assertEquals(RecurringDuePlan.Blocked(RecurringCalendarIssue.INVALID_MONTH),plan("1404-00",null,"1404-01",1,31))
        assertEquals(RecurringDuePlan.Blocked(RecurringCalendarIssue.INVALID_DAY),plan("1404-01",null,"1404-01",32,31))
        assertEquals(RecurringDuePlan.Blocked(RecurringCalendarIssue.INVALID_RULE_DAY),plan("1404-01",null,"1404-01",1,0))
        assertEquals(RecurringDuePlan.Blocked(RecurringCalendarIssue.MARKER_BEFORE_START),plan("1404-01","1403-12","1404-01",1,31))
    }
    @Test fun fixedInstantUsesSuppliedLocalZoneAtMidnight() {
        val instant=Instant.parse("2026-03-20T20:30:00Z")
        val local=RecurringAsOf.capture(instant,zone)
        assertEquals(asOf("1405-01",1),local)
        val utc=RecurringAsOf.capture(instant,ZoneId.of("UTC"))
        assertEquals("1404-12",utc.yearMonth)
        assertEquals(29,utc.dayOfMonth)
        assertEquals(ZoneId.of("UTC"),utc.zone)
    }
}
