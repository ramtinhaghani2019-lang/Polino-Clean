package com.polino.app.dashboard;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

/** Date-only bridge for Material3's UTC-at-midnight picker values and legacy
 * real epoch timestamps. All choices operate in the supplied, captured zone. */
public final class ManualTransactionPickerDates {
    private ManualTransactionPickerDates() {}
    private static LocalDate local(long millis, ZoneId zone) {
        return Instant.ofEpochMilli(millis).atZone(zone).toLocalDate();
    }
    private static boolean allowed(LocalDate day, int first, int last) {
        return day.getYear() >= first && day.getYear() <= last;
    }
    private static long utcMidnight(LocalDate day) {
        return day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
    }
    public static Long initialSelection(long raw, ZoneId zone, int first, int last) {
        if (raw == 0L) return null; // historical unknown-date sentinel
        LocalDate day = local(raw, zone);
        return allowed(day, first, last) ? utcMidnight(day) : null;
    }
    public static long initialDisplay(long raw, long now, ZoneId zone, int first, int last) {
        Long selected = initialSelection(raw, zone, first, last);
        if (selected != null) return selected;
        LocalDate today = local(now, zone);
        if (allowed(today, first, last)) return utcMidnight(today);
        return utcMidnight(LocalDate.of(today.getYear() < first ? first : last, 1, 1));
    }
    /** Null means no valid explicit selection; never normalize a malformed
     * UTC picker value, skipped local day, or out-of-range choice. */
    public static Long explicitlySelected(long raw, Long selected, ZoneId zone, int first, int last) {
        if (selected == null) return null;
        LocalDate day = local(selected, ZoneOffset.UTC);
        if (!allowed(day, first, last) || utcMidnight(day) != selected.longValue()) return null;
        if (raw != 0L && local(raw, zone).equals(day)) return raw;
        ZonedDateTime start = day.atStartOfDay(zone);
        if (!start.toLocalDate().equals(day)) return null;
        long result = start.toInstant().toEpochMilli();
        // Zero is reserved by existing display/storage as "without date".
        if (result == 0L) result = 1L;
        return local(result, zone).equals(day) ? result : null;
    }
}
