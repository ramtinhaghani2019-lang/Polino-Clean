package com.polino.app.data

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.util.Log
import java.io.FileNotFoundException

/** Served by the instrumentation APK; no actual local files or app data. */
const val SAF_FIXTURE_JSON = """[{"backupVersion":4,"transactions":0,"accounts":0,"categories":0,"recurring":0,"goals":0,"installments":0,"debts":0,"tasks":0,"events":0,"assets":0,"sms_patterns":0,"cheque_reminders":0,"account_sms_senders":0,"plans":0,"notes":0,"budgets":0,"sms_provenance_v1":1},{"type":"smsProvenance","namespace":"stage132b_saf","providerRowId":6,"receivedMillis":1762300000000,"sentMillis":null,"proof":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","status":"DISMISSED","transactionId":null}]"""

class FixtureBackupProvider : DocumentsProvider() {
    override fun onCreate() = true
    private val roots = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_FLAGS, Root.COLUMN_MIME_TYPES)
    private val docs = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_FLAGS, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
    override fun queryRoots(projection: Array<out String>?): Cursor {
        Log.d("PolinoFixtureProvider", "queryRoots synthetic")
        val cursor = MatrixCursor(projection?.toList()?.toTypedArray() ?: roots)
        cursor.newRow().apply {
            add(Root.COLUMN_ROOT_ID, "fixture-root")
            add(Root.COLUMN_DOCUMENT_ID, "fixture-root")
            add(Root.COLUMN_TITLE, "Polino Test Fixtures")
            add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY)
            add(Root.COLUMN_MIME_TYPES, "application/json")
        }
        return cursor
    }
    private fun addDoc(cursor: MatrixCursor, id: String) {
        if (id !in setOf("fixture-root","valid","malformed")) throw FileNotFoundException(id)
        cursor.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, id)
            add(Document.COLUMN_DISPLAY_NAME, when(id) {
                "fixture-root" -> "Polino Test Fixtures"
                "valid" -> "p132b-good.json"
                else -> "p132b-bad.json"
            })
            add(Document.COLUMN_MIME_TYPE, if (id == "fixture-root") Document.MIME_TYPE_DIR else "application/json")
            add(Document.COLUMN_FLAGS, 0)
            add(Document.COLUMN_SIZE, if (id == "fixture-root") 0 else SAF_FIXTURE_JSON.length + if (id == "malformed") 9 else 0)
            add(Document.COLUMN_LAST_MODIFIED, 1762300000000L)
        }
    }
    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        MatrixCursor(projection?.toList()?.toTypedArray() ?: docs).also { addDoc(it, documentId); Log.d("PolinoFixtureProvider", "queryDocument synthetic count=${it.count}") }
    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        if (parentDocumentId != "fixture-root") throw FileNotFoundException(parentDocumentId)
        return MatrixCursor(projection?.toList()?.toTypedArray() ?: docs).also { addDoc(it,"valid"); addDoc(it,"malformed"); Log.d("PolinoFixtureProvider", "queryChildren synthetic count=${it.count}") }
    }
    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (mode != "r" || documentId !in setOf("valid","malformed")) throw FileNotFoundException(documentId)
        Log.d("PolinoFixtureProvider", "openDocument synthetic $documentId")
        val bytes = (SAF_FIXTURE_JSON + if (documentId == "malformed") " trailing" else "").toByteArray(Charsets.UTF_8)
        val pipe = ParcelFileDescriptor.createPipe()
        Thread { ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(bytes) } }.start()
        return pipe[0]
    }
}
