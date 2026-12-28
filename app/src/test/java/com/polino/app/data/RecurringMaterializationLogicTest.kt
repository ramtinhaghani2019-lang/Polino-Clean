package com.polino.app.data

import org.junit.Assert.*
import org.junit.Test

class RecurringMaterializationLogicTest {
    @Test fun canonicalMonthValidationAndCalendarAlgorithmBoundary() {
        assertEquals(RecurringMonth(1,1),parseRecurringMonth("0001-01"))
        assertEquals(RecurringMonth(3176,12),parseRecurringMonth("3176-12"))
        listOf("0000-01","3177-12","3178-01","1405-00","1405-13","1405-1","۱۴۰۵-۰۱","1405-01 ","bad","").forEach {
            assertNull(it,parseRecurringMonth(it))
        }
    }
    @Test fun exactYearBoundaryAndOldValidCadence() {
        assertEquals(listOf("1403-12","1404-01","1404-02"),dueYearMonths("1403-12",null,"1404-02"))
        assertEquals(listOf("1404-01","1404-02"),dueYearMonths("1403-12","1403-12","1404-02"))
        assertEquals(RecurringDuePlan.Ready(emptyList()),checkedRecurringDueMonths("1405-01",null,"1404-12"))
        assertEquals(RecurringDuePlan.Ready(emptyList()),checkedRecurringDueMonths("1404-01","1405-01","1404-12"))
    }
    @Test fun malformedOrEarlierMarkerCannotHangOrSilentlySkip() {
        assertEquals(RecurringDuePlan.Blocked(RecurringCalendarIssue.INVALID_MONTH),checkedRecurringDueMonths("bad",null,"1405-01"))
        assertEquals(RecurringDuePlan.Blocked(RecurringCalendarIssue.INVALID_MONTH),checkedRecurringDueMonths("1405-01","1405-13","1405-02"))
        assertEquals(RecurringDuePlan.Blocked(RecurringCalendarIssue.MARKER_BEFORE_START),checkedRecurringDueMonths("1405-02","1405-01","1405-03"))
        assertThrows(IllegalArgumentException::class.java){dueYearMonths("bad",null,"1405-01")}
    }
    @Test fun boundedOrdinalPlanRejectsBeforeAllocation() {
        val limit=checkedRecurringDueMonths("1301-01",null,"1400-12") as RecurringDuePlan.Ready
        assertEquals(MAX_RECURRING_MONTHS_PER_RULE,limit.months.size)
        assertEquals("1301-01",limit.months.first().canonical)
        assertEquals("1400-12",limit.months.last().canonical)
        assertEquals(RecurringDuePlan.Blocked(RecurringCalendarIssue.TOO_MANY_MONTHS),
            checkedRecurringDueMonths("1301-01",null,"1401-01"))
        assertEquals(RecurringDuePlan.Blocked(RecurringCalendarIssue.TOO_MANY_MONTHS),
            checkedRecurringDueMonths("0001-01",null,"3176-12"))
    }
}
