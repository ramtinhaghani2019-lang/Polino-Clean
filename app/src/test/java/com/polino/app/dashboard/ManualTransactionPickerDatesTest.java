package com.polino.app.dashboard;
import java.time.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class ManualTransactionPickerDatesTest {
    private static final int FIRST=1900,LAST=2100;
    private static final ZoneId TEHRAN=ZoneId.of("Asia/Tehran"), UTC=ZoneOffset.UTC;
    private static long utc(LocalDate d){return d.atStartOfDay(UTC).toInstant().toEpochMilli();}
    private static long instant(String s){return Instant.parse(s).toEpochMilli();}
    private static LocalDate day(long m,ZoneId z){return Instant.ofEpochMilli(m).atZone(z).toLocalDate();}
    private static Long initial(long m,ZoneId z){return ManualTransactionPickerDates.initialSelection(m,z,FIRST,LAST);}
    private static Long select(long m,Long v,ZoneId z){return ManualTransactionPickerDates.explicitlySelected(m,v,z,FIRST,LAST);}
    @Test public void localDateAtTehranMidnight() {
        long raw=instant("2026-12-30T21:00:00Z");
        LocalDate expected=LocalDate.of(2026,12,31);
        assertEquals(expected.minusDays(1),day(raw,UTC));
        assertEquals(expected,day(raw,TEHRAN));
        assertEquals(Long.valueOf(utc(expected)),initial(raw,TEHRAN));
    }
    @Test public void sameDayPreservesExactTimeAndDifferentDayRoundTrips() {
        for(String name:new String[]{"Asia/Tehran","UTC","America/Los_Angeles","America/New_York","Pacific/Kiritimati","Australia/Sydney"}) {
            ZoneId z=ZoneId.of(name);
            for(LocalDate date:new LocalDate[]{LocalDate.of(2026,12,31),LocalDate.of(2024,2,29),LocalDate.of(2026,3,8),LocalDate.of(2026,11,1)}) {
                long raw=date.atTime(15,27,18,123000000).atZone(z).toInstant().toEpochMilli();
                assertEquals(Long.valueOf(utc(date)),initial(raw,z));
                assertEquals(Long.valueOf(raw),select(raw,utc(date),z));
                long changed=select(raw,utc(date.plusDays(1)),z);
                assertEquals(date.plusDays(1),day(changed,z));
                assertEquals(Long.valueOf(utc(date.plusDays(1))),initial(changed,z));
                assertNull(select(raw,null,z));
            }
        }
    }
    @Test public void unknownDateDoesNotInventSelection() {
        long now=instant("2026-12-30T21:00:00Z");LocalDate today=LocalDate.of(2026,12,31);
        assertNull(initial(0,TEHRAN));assertNull(select(0,null,TEHRAN));
        assertEquals(utc(today),ManualTransactionPickerDates.initialDisplay(0,now,TEHRAN,FIRST,LAST));
        assertEquals(today,day(select(0,utc(today),TEHRAN),TEHRAN));
    }
    @Test public void malformedOutOfRangeAndExtremeReject() {
        long raw=instant("2026-12-30T21:00:00Z");LocalDate today=LocalDate.of(2026,12,31);
        assertNull(select(raw,utc(today)+1,TEHRAN));assertNull(select(raw,Long.MAX_VALUE,TEHRAN));
        assertNull(initial(Long.MIN_VALUE,TEHRAN));assertNull(initial(Long.MAX_VALUE,TEHRAN));
        assertNull(select(raw,utc(LocalDate.of(1899,12,31)),TEHRAN));assertNull(select(raw,utc(LocalDate.of(2101,1,1)),TEHRAN));
        assertEquals(utc(today),ManualTransactionPickerDates.initialDisplay(Long.MAX_VALUE,raw,TEHRAN,FIRST,LAST));
    }
    @Test public void epochDayDoesNotBecomeUnknownSentinel() {
        assertEquals(Long.valueOf(1L),select(0L,0L,UTC));assertEquals(Long.valueOf(0L),initial(1L,UTC));
    }
    @Test public void skippedDayRejectedAndMidnightGapRemainsSameDay() {
        assertNull(select(1L,utc(LocalDate.of(2011,12,30)),ZoneId.of("Pacific/Apia")));
        LocalDate gap=LocalDate.of(2018,11,4);ZoneId sao=ZoneId.of("America/Sao_Paulo");
        assertEquals(gap,day(select(0L,utc(gap),sao),sao));
    }
}
