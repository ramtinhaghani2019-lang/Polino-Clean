package com.polino.app.data

import com.polino.app.sms.SmsBindingStatus
import com.polino.app.sms.SmsProviderKey
import com.polino.app.sms.SmsSourceToken
import java.time.Instant
import java.time.ZoneOffset

/**
 * Stage132A internal V4 contract, not wired to current app classification,
 * storage, schema, manual/auto backup, or restore. There is NO raw sender/body,
 * PDU, local secret or cross-device identity proof in this metadata.
 */
internal const val SMS_PROVENANCE_V4_TABLE = "sms_provenance_v1"
private const val SMS_PROVENANCE_ROW_TYPE = "smsProvenance"
private val V4_LINK_ID = Regex("[A-Za-z0-9_-]{1,128}")

internal data class SmsProvenanceRecord(
    val source: SmsSourceToken,
    val status: SmsBindingStatus,
    val transactionId: String?
) {
    override fun toString(): String = "SmsProvenanceRecord(redacted)"
}

internal data class CompleteBackupV4(
    val legacy: CompleteBackupV3,
    val provenance: List<SmsProvenanceRecord>
) {
    fun tableCounts(): Map<String, Int> =
        LinkedHashMap(legacy.tableCounts()).apply { put(SMS_PROVENANCE_V4_TABLE, provenance.size) }
}

internal enum class ProvenanceIssueCode {
    INVALID_RECORD, DUPLICATE_SOURCE, DUPLICATE_LINK, DUPLICATE_LEDGER, REVIEW_LIMIT,
    SOURCE_CONFLICT, LINK_CONFLICT, PROTECTED_LEDGER_CHANGED,
    PROTECTED_TOMBSTONE, INCOMING_TOMBSTONE_CONFLICT, UNPROVEN_HISTORY
}
internal data class ProvenanceIssue(
    val code: ProvenanceIssueCode,
    val source: SmsProviderKey? = null,
    val transactionId: String? = null,
    val relatedTransactionId: String? = null
)

private fun validTimestamp(millis: Long): Boolean =
    millis > 0L && runCatching { Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).year in 560..3798 }.getOrDefault(false)

internal fun SmsProvenanceRecord.isValidV4(): Boolean =
    source.isValid() && validTimestamp(source.receivedMillis) &&
        (source.sentMillis == null || validTimestamp(source.sentMillis)) &&
        when (status) {
            SmsBindingStatus.RECORDED -> transactionId != null && V4_LINK_ID.matches(transactionId)
            SmsBindingStatus.DISMISSED, SmsBindingStatus.PENDING_REVIEW -> transactionId == null
        }

/**
 * RECORDED links may be absent from the ledger (owner deleted transaction);
 * that is intentional tombstone state, not an invalid reference to repair.
 */
internal fun validateProvenanceRecords(records: List<SmsProvenanceRecord>): List<ProvenanceIssue> {
    val issues = mutableListOf<ProvenanceIssue>()
    val seenKeys = mutableSetOf<SmsProviderKey>()
    val seenLinks = mutableSetOf<String>()
    records.forEach { record ->
        if (!record.isValidV4())
            issues += ProvenanceIssue(ProvenanceIssueCode.INVALID_RECORD, record.source.key, record.transactionId)
        if (!seenKeys.add(record.source.key))
            issues += ProvenanceIssue(ProvenanceIssueCode.DUPLICATE_SOURCE, record.source.key)
        record.transactionId?.let { id ->
            if (!seenLinks.add(id))
                issues += ProvenanceIssue(ProvenanceIssueCode.DUPLICATE_LINK, record.source.key, id)
        }
    }
    return issues
}

internal data class V4StandaloneValidation(
    val legacyIssues: List<V3MergeIssue>,
    val provenanceIssues: List<ProvenanceIssue>
) {
    val valid: Boolean get() = legacyIssues.isEmpty() && provenanceIssues.isEmpty()
}

internal fun validateStandaloneV4(data: CompleteBackupV4): V4StandaloneValidation =
    V4StandaloneValidation(validateStandaloneV3(data.legacy), validateProvenanceRecords(data.provenance))

/**
 * V4 must declare all 17 table counts. Canonical field/row serialization of
 * the legacy block is EXACTLY V3's writer. Provenance is a trailing block.
 * Verify full typed round-trip before returning any bytes.
 */
internal fun encodeCompleteBackupV4(data: CompleteBackupV4): CompleteV3Result<String> {
    if (data.tableCounts().values.sumOf { it.toLong() } + 1 > MAX_IMPORT_ROWS)
        return CompleteV3Result.Rejected(BackupImportIssue.TOO_LARGE)
    val validation = validateProvenanceRecords(data.provenance)
    if (validation.isNotEmpty())
        return CompleteV3Result.Rejected(
            if (validation.any { it.code == ProvenanceIssueCode.DUPLICATE_SOURCE || it.code == ProvenanceIssueCode.DUPLICATE_LINK })
                BackupImportIssue.DUPLICATE else BackupImportIssue.INVALID_VALUE
        )
    return try {
        val w = CompleteV3Writer()
        w.row("backupVersion" to 4, *data.tableCounts().map { it.key to it.value }.toTypedArray())
        writeLegacyV3Rows(w, data.legacy)
        data.provenance.forEach { p ->
            w.row("type" to SMS_PROVENANCE_ROW_TYPE,
                "namespace" to p.source.key.namespace, "providerRowId" to p.source.key.rowId,
                "receivedMillis" to p.source.receivedMillis, "sentMillis" to p.source.sentMillis,
                "proof" to p.source.proof, "status" to p.status.name, "transactionId" to p.transactionId)
        }
        val text = w.finish()
        if (text.toByteArray(Charsets.UTF_8).size > MAX_IMPORT_BYTES)
            return CompleteV3Result.Rejected(BackupImportIssue.TOO_LARGE)
        when (val decoded = decodeCompleteBackupV4(text)) {
            is CompleteV3Result.Rejected -> decoded
            is CompleteV3Result.Accepted -> {
                if (decoded.value == data) CompleteV3Result.Accepted(text)
                else CompleteV3Result.Rejected(BackupImportIssue.INVALID_VALUE)
            }
        }
    } catch (e: InvalidBackup) {
        CompleteV3Result.Rejected(e.issue, e.row)
    }
}

internal fun decodeCompleteBackupV4(raw: String): CompleteV3Result<CompleteBackupV4> {
    if (raw.length > MAX_IMPORT_BYTES || raw.toByteArray(Charsets.UTF_8).size > MAX_IMPORT_BYTES)
        return CompleteV3Result.Rejected(BackupImportIssue.TOO_LARGE)
    return try {
        val rows = FlatBackupJson(raw, allowDecimals = true).read()
        val first = rows.firstOrNull() ?: throw InvalidBackup(BackupImportIssue.INVALID_MARKER, 1)
        val header = BackupRow(first, 1)
        if (first["backupVersion"] !is Long) header.fail(BackupImportIssue.INVALID_MARKER)
        if (first["backupVersion"] != 4L) header.fail(BackupImportIssue.UNSUPPORTED_VERSION)
        header.exactFields("backupVersion", *V3_TABLES.toTypedArray(), SMS_PROVENANCE_V4_TABLE)
        val oldCount = V3_TABLES.sumOf { header.int(it, 0, MAX_IMPORT_ROWS - 1).toLong() }
        val metadataCount = header.int(SMS_PROVENANCE_V4_TABLE, 0, MAX_IMPORT_ROWS - 1)
        if (oldCount + metadataCount != (rows.size - 1).toLong())
            header.fail(BackupImportIssue.INVALID_VALUE)
        // The trailing block makes projected V3 row numbers exact in diagnostics.
        val boundary = 1 + oldCount.toInt()
        val projectedHeader = LinkedHashMap<String, Any?>().apply {
            put("backupVersion", 3L)
            V3_TABLES.forEach { key -> put(key, first[key]) }
        }
        val projected = ArrayList<Map<String, Any?>>(boundary)
        projected.add(projectedHeader)
        projected.addAll(rows.subList(1, boundary))
        val legacy = decodeV3Rows(projected)
        val metadata = mutableListOf<SmsProvenanceRecord>()
        val keys = mutableSetOf<SmsProviderKey>()
        val linked = mutableSetOf<String>()
        for (index in boundary until rows.size) {
            val row = BackupRow(rows[index], index + 1)
            if (row.values.containsKey("backupVersion")) row.fail(BackupImportIssue.INVALID_MARKER)
            if (row.text("type") != SMS_PROVENANCE_ROW_TYPE) row.fail(BackupImportIssue.UNKNOWN_TYPE)
            row.exactFields("type", "namespace", "providerRowId", "receivedMillis", "sentMillis", "proof", "status", "transactionId")
            val source = SmsSourceToken(
                SmsProviderKey(row.text("namespace"), row.long("providerRowId")),
                row.date("receivedMillis"), row.nullableDate("sentMillis"), row.text("proof")
            )
            val status = try { SmsBindingStatus.valueOf(row.text("status")) }
                catch (_: IllegalArgumentException) { row.fail(BackupImportIssue.INVALID_VALUE) }
            val record = SmsProvenanceRecord(source, status, row.nullableText("transactionId"))
            if (!record.isValidV4()) row.fail(BackupImportIssue.INVALID_VALUE)
            if (!keys.add(source.key)) row.fail(BackupImportIssue.DUPLICATE)
            record.transactionId?.let { id ->
                if (!linked.add(id)) row.fail(BackupImportIssue.DUPLICATE)
            }
            metadata += record
        }
        CompleteV3Result.Accepted(CompleteBackupV4(legacy, metadata.toList()))
    } catch (e: InvalidBackup) {
        CompleteV3Result.Rejected(e.issue, e.row)
    }
}
