package com.polino.app.data;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.database.SQLException;
import android.database.sqlite.SQLiteException;
import android.net.Uri;
import android.os.Binder;
import android.os.Process;
import java.util.Arrays;

/**
 * Test-only standalone Java provider; no target app/Kotlin runtime, no
 * actual SMS, no write or storage path. All rows are static fixtures.
 */
public final class FixtureSmsProvider extends ContentProvider {
    public static final long RECEIVED = 1762300000000L;
    public static final long SENT = RECEIVED - 1000L;
    private static final String[] OBSERVATION = {"_id", "address", "body", "date", "date_sent"};
    private static final String[] ADDRESS = {"address"};
    private static final String SENDER = "FIXTURE-BANK";
    private static final String BODY = "واریز 100 تومان";

    @Override public boolean onCreate() { return true; }

    private void verifyCaller() {
        if (getContext().getPackageManager().checkSignatures(Binder.getCallingUid(), Process.myUid())
                != PackageManager.SIGNATURE_MATCH)
            throw new SecurityException("Synthetic test provider only");
    }

    private static Object[][] rows() {
        return new Object[][] {
            {1L, SENDER, BODY, RECEIVED, SENT},
            {2L, SENDER, BODY, RECEIVED, SENT},
            {3L, SENDER, "واریز 250 تومان", RECEIVED + 2000L, SENT + 1000L},
            {4L, SENDER, "واریز 500 تومان", RECEIVED + 3000L, 0L},
            {5L, SENDER, "واریز 750 تومان", RECEIVED + 4000L, null}
        };
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) {
        verifyCaller();
        String path = uri.getLastPathSegment();
        if ("denied".equals(path)) throw new SecurityException("Synthetic denied");
        if ("null".equals(path)) return null;
        // Concrete SQLiteException is supported by Android DatabaseUtils parcel transport.
        if ("failed".equals(path)) throw new SQLiteException("Synthetic observable read failure");
        // Generic SQLException is not parcel-supported on tested Android versions;
        // Binder may deliver null instead. It must remain explicit unavailable.
        if ("transport-null".equals(path)) throw new SQLException("Synthetic unmarshalable read failure");
        if ("address-only".equals(path)) {
            if (!Arrays.equals(projection, ADDRESS) || selection != null || selectionArgs != null)
                throw new IllegalArgumentException("Address-only projection required");
            MatrixCursor c = new MatrixCursor(ADDRESS);
            c.addRow(new Object[]{" A "});
            c.addRow(new Object[]{"A"});
            c.addRow(new Object[]{"B"});
            c.addRow(new Object[]{null});
            c.addRow(new Object[]{" "});
            return c;
        }
        if ("address-malformed".equals(path)) {
            if (!Arrays.equals(projection, ADDRESS)) throw new IllegalArgumentException("Address-only");
            MatrixCursor c = new MatrixCursor(ADDRESS);
            c.addRow(new Object[]{1L});
            return c;
        }
        if (!Arrays.equals(projection, OBSERVATION) || !"_id ASC".equals(sortOrder))
            throw new IllegalArgumentException("Exact observation projection/order required");
        if ("_id = ?".equals(selection)) {
            if (selectionArgs == null || selectionArgs.length != 1)
                throw new IllegalArgumentException("One exact row argument required");
            long requested = Long.parseLong(selectionArgs[0]);
            MatrixCursor c = new MatrixCursor(OBSERVATION);
            if ("exact-missing".equals(path)) return c;
            if ("exact-wrong-row".equals(path)) { c.addRow(rows()[0]); return c; }
            if ("exact-duplicate".equals(path)) { c.addRow(rows()[0]); c.addRow(rows()[0]); return c; }
            if ("projection".equals(path)) return new MatrixCursor(new String[]{"_id","address","body","date"});
            if (!Arrays.asList("complete","exact-stale","fail-second-page","partial-live","nonfinancial").contains(path))
                throw new IllegalArgumentException("Unknown exact fixture");
            if ("partial-live".equals(path) && requested > 0L && requested <= 2001L) {
                c.addRow(new Object[]{requested,SENDER,BODY,RECEIVED,SENT}); return c;
            }
            if ("nonfinancial".equals(path)) {
                if (requested == 10L) c.addRow(new Object[]{10L,SENDER,"Fixture ordinary",RECEIVED,SENT});
                if (requested == 11L) c.addRow(new Object[]{11L,SENDER,"100 تومان",RECEIVED,SENT});
                return c;
            }
            for (Object[] row : rows()) {
                if (((Long) row[0]) != requested) continue;
                if ("exact-stale".equals(path)) row[2] = "واریز 999 تومان";
                c.addRow(row);
            }
            return c;
        }
        boolean exact = "_id > ? AND date_sent = ?".equals(selection);
        if (!exact && !"_id > ?".equals(selection))
            throw new IllegalArgumentException("Unexpected selection");
        if (selectionArgs == null || selectionArgs.length != (exact ? 2 : 1))
            throw new IllegalArgumentException("Unexpected arguments");
        long after = Long.parseLong(selectionArgs[0]);
        long sent = exact ? Long.parseLong(selectionArgs[1]) : 0L;
        if ("fail-second-page".equals(path) && after >= 2L)
            throw new SQLiteException("Synthetic later-page failure");
        if ("projection".equals(path)) return new MatrixCursor(new String[]{"_id","address","body","date"});
        MatrixCursor c = new MatrixCursor(OBSERVATION);
        if ("duplicate".equals(path)) {
            c.addRow(rows()[0]); c.addRow(rows()[0]); return c;
        }
        if ("wrong-order".equals(path)) {
            c.addRow(rows()[1]); c.addRow(rows()[0]); return c;
        }
        if ("malformed-id".equals(path)) {
            c.addRow(new Object[]{"1", SENDER, BODY, RECEIVED, SENT}); return c;
        }
        if ("malformed-body".equals(path)) {
            c.addRow(new Object[]{1L, SENDER, "", RECEIVED, SENT}); return c;
        }
        if ("malformed-date".equals(path)) {
            c.addRow(new Object[]{1L, SENDER, BODY, 0L, SENT}); return c;
        }
        if ("large".equals(path)) {
            char[] chars = new char[60000];
            Arrays.fill(chars, 'x');
            String body = new String(chars);
            for (long id = 1; id <= 40; id++) {
                if (id > after && (!exact || sent == SENT))
                    c.addRow(new Object[]{id, SENDER, body, RECEIVED, SENT});
            }
            return c;
        }
        if ("partial-live".equals(path)) {
            for (long id = 1; id <= 2001L; id++) {
                if (id > after && (!exact || sent == SENT))
                    c.addRow(new Object[]{id,SENDER,BODY,RECEIVED,SENT});
            }
            return c;
        }
        if ("nonfinancial".equals(path)) {
            if ((!exact || sent == SENT) && after < 10L) c.addRow(new Object[]{10L,SENDER,"Fixture ordinary",RECEIVED,SENT});
            if ((!exact || sent == SENT) && after < 11L) c.addRow(new Object[]{11L,SENDER,"100 تومان",RECEIVED,SENT});
            return c;
        }
        if (!Arrays.asList("complete","exact-stale","fail-second-page").contains(path))
            throw new IllegalArgumentException("Unknown fixture");
        for (Object[] row : rows()) {
            if (((Long) row[0]) <= after) continue;
            if (exact && (row[4] == null || ((Long) row[4]) != sent)) continue;
            c.addRow(row);
        }
        return c;
    }

    @Override public String getType(Uri uri) { return "vnd.android.cursor.dir/synthetic"; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
