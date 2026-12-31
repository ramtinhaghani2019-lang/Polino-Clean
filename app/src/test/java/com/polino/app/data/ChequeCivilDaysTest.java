package com.polino.app.data;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class ChequeCivilDaysTest {
    private static long start(LocalDate day, ZoneId zone) {
        return day.atStartOfDay(zone).toInstant().toEpochMilli();
    }

    @Test public void bothDstBoundaryLengthsUseCalendarDays() {
        ZoneId zone = ZoneId.of("America/New_York");
        for (LocalDate day : new LocalDate[]{LocalDate.of(2026, 3, 8), LocalDate.of(2026, 11, 1)}) {
            long a = start(day, zone), b = start(day.plusDays(1), zone);
            assertEquals(-1, ChequeCivilDays.compare(a - 1, a, zone));
            assertEquals(0, ChequeCivilDays.compare(b - 1, a, zone));
            assertEquals(1, ChequeCivilDays.compare(b, a, zone));
            assertEquals(0, ChequeCivilDays.compare(a, b - 1, zone));
        }
    }

    @Test public void zeroRetainsLegacyClassificationInEveryZone() {
        for (long now : new long[]{-86_400_001, -86_400_000, -1, 0, 1, 86_399_999, 86_400_000}) {
            long oldStart = now - Math.floorMod(now, 86_400_000L);
            int expected = 0 < oldStart ? -1 : 0 < oldStart + 86_400_000L ? 0 : 1;
            for (ZoneId zone : new ZoneId[]{ZoneOffset.UTC, ZoneId.of("Asia/Tehran"), ZoneId.of("America/Los_Angeles")})
                assertEquals(expected, ChequeCivilDays.compare(0, now, zone));
        }
    }
}
