package com.polino.app.data;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

/** Compare the displayed civil day, never the time of day.
 * Existing nonzero timestamps are not rewritten or reinterpreted as UTC picker tokens. */
public final class ChequeCivilDays {
    private ChequeCivilDays() {}

    public static int compare(long dueMillis, long nowMillis, ZoneId zone) {
        if (dueMillis == 0L) {
            // Preserve the legacy zero-date classification exactly.
            long startOfToday = nowMillis - Math.floorMod(nowMillis, 86_400_000L);
            if (dueMillis < startOfToday) return -1;
            return dueMillis < startOfToday + 86_400_000L ? 0 : 1;
        }
        LocalDate due = Instant.ofEpochMilli(dueMillis).atZone(zone).toLocalDate();
        LocalDate today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate();
        return Integer.signum(due.compareTo(today));
    }
}
