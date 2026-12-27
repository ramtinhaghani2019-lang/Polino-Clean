package com.polino.app.data;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.util.Log;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Test APK-only standalone provider. Android launches this process without
 * the target app's classpath; use Java + Android SDK only, not Kotlin or
 * target application classes. All bytes are fixed synthetic fixtures.
 */
public final class FixtureBackupProvider extends DocumentsProvider {
    public static final String SAF_FIXTURE_JSON = "[{\"backupVersion\":4,\"transactions\":0,\"accounts\":0,\"categories\":0,\"recurring\":0,\"goals\":0,\"installments\":0,\"debts\":0,\"tasks\":0,\"events\":0,\"assets\":0,\"sms_patterns\":0,\"cheque_reminders\":0,\"account_sms_senders\":0,\"plans\":0,\"notes\":0,\"budgets\":0,\"sms_provenance_v1\":1},{\"type\":\"smsProvenance\",\"namespace\":\"stage132b_saf\",\"providerRowId\":6,\"receivedMillis\":1762300000000,\"sentMillis\":null,\"proof\":\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\",\"status\":\"DISMISSED\",\"transactionId\":null}]";
    public static final String REPORTS_V4 = "[{\"backupVersion\":4,\"transactions\":0,\"accounts\":0,\"categories\":1,\"recurring\":0,\"goals\":0,\"installments\":0,\"debts\":0,\"tasks\":0,\"events\":0,\"assets\":0,\"sms_patterns\":0,\"cheque_reminders\":0,\"account_sms_senders\":0,\"plans\":0,\"notes\":0,\"budgets\":1,\"sms_provenance_v1\":1},{\"type\":\"category\",\"name\":\"Reports synthetic\",\"isIncome\":false,\"isInvestment\":false,\"parentId\":null,\"iconKey\":\"\",\"colorArgb\":0},{\"type\":\"budget\",\"yearMonth\":\"1405-07\",\"category\":\"Reports synthetic\",\"limitAmount\":725},{\"type\":\"smsProvenance\",\"namespace\":\"reports_fixture_tombstone\",\"providerRowId\":7,\"receivedMillis\":1762300000000,\"sentMillis\":null,\"proof\":\"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\",\"status\":\"RECORDED\",\"transactionId\":\"fixture-deleted\"}]";
    public static final String REPORTS_LEGACY = "[{\"id\":\"fixture-deleted\",\"title\":\"synthetic prohibited resurrection\",\"amount\":77,\"income\":false,\"category\":\"سایر\",\"accountId\":\"main\",\"dateMillis\":1762300000000}]";
    private static final String TAG = "PolinoFixtureProvider";
    private static final String[] ROOTS = {
        Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
        Root.COLUMN_FLAGS, Root.COLUMN_MIME_TYPES, Root.COLUMN_SUMMARY,
        Root.COLUMN_ICON, Root.COLUMN_AVAILABLE_BYTES
    };
    private static final String[] DOCS = {
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_FLAGS, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED,
        Document.COLUMN_ICON, Document.COLUMN_SUMMARY
    };

    @Override public boolean onCreate() { return true; }

    @Override public Cursor queryRoots(String[] projection) {
        MatrixCursor cursor = new MatrixCursor(projection == null ? ROOTS : projection);
        MatrixCursor.RowBuilder row = cursor.newRow();
        row.add(Root.COLUMN_ROOT_ID, "fixture-root");
        row.add(Root.COLUMN_DOCUMENT_ID, "fixture-root");
        row.add(Root.COLUMN_TITLE, "Polino Test Fixtures");
        row.add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY);
        row.add(Root.COLUMN_MIME_TYPES, "application/json");
        row.add(Root.COLUMN_SUMMARY, "Synthetic test files");
        row.add(Root.COLUMN_ICON, android.R.drawable.ic_menu_save);
        row.add(Root.COLUMN_AVAILABLE_BYTES, 0L);
        Log.d(TAG, "queryRoots synthetic count=" + cursor.getCount());
        return cursor;
    }

    private static boolean isFile(String id) {
        return "valid".equals(id) || "malformed".equals(id) || "reports-v4".equals(id) ||
               "reports-legacy".equals(id) || "reports-future".equals(id);
    }
    private static String displayName(String id) {
        switch (id) {
            case "valid": return "p132b-good.json";
            case "malformed": return "p132b-bad.json";
            case "reports-v4": return "p135-reports-v4.json";
            case "reports-legacy": return "p135-reports-legacy.json";
            case "reports-future": return "p135-reports-future.json";
            default: throw new IllegalArgumentException("Unknown synthetic document");
        }
    }
    private static byte[] fileBytes(String id) {
        final String text;
        switch (id) {
            case "valid": text = SAF_FIXTURE_JSON; break;
            case "malformed": text = SAF_FIXTURE_JSON + " trailing"; break;
            case "reports-v4": text = REPORTS_V4; break;
            case "reports-legacy": text = REPORTS_LEGACY; break;
            case "reports-future": text = "[{\"backupVersion\":99}]"; break;
            default: throw new IllegalArgumentException("Unknown synthetic document");
        }
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static void addDoc(MatrixCursor cursor, String id) throws FileNotFoundException {
        boolean root = "fixture-root".equals(id);
        if (!root && !isFile(id)) throw new FileNotFoundException("Unknown synthetic document");
        MatrixCursor.RowBuilder row = cursor.newRow();
        row.add(Document.COLUMN_DOCUMENT_ID, id);
        row.add(Document.COLUMN_DISPLAY_NAME, root ? "Polino Test Fixtures" : displayName(id));
        row.add(Document.COLUMN_MIME_TYPE, root ? Document.MIME_TYPE_DIR : "application/json");
        row.add(Document.COLUMN_FLAGS, 0);
        row.add(Document.COLUMN_SIZE, root ? 0L : (long) fileBytes(id).length);
        row.add(Document.COLUMN_LAST_MODIFIED, 1762300000000L);
        row.add(Document.COLUMN_ICON, 0);
        row.add(Document.COLUMN_SUMMARY, null);
    }

    @Override public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        MatrixCursor cursor = new MatrixCursor(projection == null ? DOCS : projection);
        addDoc(cursor, documentId);
        Log.d(TAG, "queryDocument synthetic count=" + cursor.getCount());
        return cursor;
    }

    @Override public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder)
            throws FileNotFoundException {
        if (!"fixture-root".equals(parentDocumentId)) throw new FileNotFoundException("Unknown synthetic root");
        MatrixCursor cursor = new MatrixCursor(projection == null ? DOCS : projection);
        addDoc(cursor, "valid");
        addDoc(cursor, "malformed");
        addDoc(cursor, "reports-v4");
        addDoc(cursor, "reports-legacy");
        addDoc(cursor, "reports-future");
        Log.d(TAG, "queryChildren synthetic count=" + cursor.getCount());
        return cursor;
    }

    @Override public ParcelFileDescriptor openDocument(String documentId, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        if (!"r".equals(mode) || !isFile(documentId)) throw new FileNotFoundException("Read-only synthetic fixture");
        try {
            Log.d(TAG, "openDocument synthetic " + documentId);
            final ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            final byte[] bytes = fileBytes(documentId);
            new Thread(new Runnable() {
                @Override public void run() {
                    try (ParcelFileDescriptor.AutoCloseOutputStream out =
                             new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                        out.write(bytes);
                    } catch (IOException ignored) { Log.d(TAG, "synthetic reader closed"); }
                }
            }).start();
            return pipe[0];
        } catch (IOException failure) {
            FileNotFoundException result = new FileNotFoundException("Synthetic fixture unavailable");
            result.initCause(failure);
            throw result;
        }
    }
}
