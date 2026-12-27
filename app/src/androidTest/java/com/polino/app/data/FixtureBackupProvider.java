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

    private static boolean isFile(String id) { return "valid".equals(id) || "malformed".equals(id); }
    private static byte[] fileBytes(String id) {
        return (SAF_FIXTURE_JSON + ("malformed".equals(id) ? " trailing" : "")).getBytes(StandardCharsets.UTF_8);
    }

    private static void addDoc(MatrixCursor cursor, String id) throws FileNotFoundException {
        boolean root = "fixture-root".equals(id);
        if (!root && !isFile(id)) throw new FileNotFoundException("Unknown synthetic document");
        MatrixCursor.RowBuilder row = cursor.newRow();
        row.add(Document.COLUMN_DOCUMENT_ID, id);
        row.add(Document.COLUMN_DISPLAY_NAME, root ? "Polino Test Fixtures" : "valid".equals(id) ? "p132b-good.json" : "p132b-bad.json");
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
