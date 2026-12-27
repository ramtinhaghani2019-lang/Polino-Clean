package com.polino.app.data

import com.polino.app.sms.SmsBindingStatus
import com.polino.app.sms.SmsProviderKey
import com.polino.app.sms.SmsSourceToken
import org.junit.Assert.*
import org.junit.Test

internal fun syntheticV4Record(
    row: Long,
    status: SmsBindingStatus,
    transactionId: String?,
    namespace: String = "fixture_install_A",
    proof: String = "a".repeat(64),
    received: Long = 1762300002000L,
    sent: Long? = 1762300000000L
): SmsProvenanceRecord = SmsProvenanceRecord(
    SmsSourceToken(SmsProviderKey(namespace, row), received, sent, proof), status, transactionId
)

internal fun completeFixtureV4(): CompleteBackupV4 = CompleteBackupV4(
    completeFixtureV3(),
    listOf(
        syntheticV4Record(1, SmsBindingStatus.RECORDED, "tx-01"),
        syntheticV4Record(2, SmsBindingStatus.RECORDED, "fixture-deleted-ledger"),
        syntheticV4Record(3, SmsBindingStatus.DISMISSED, null, sent = null),
        syntheticV4Record(4, SmsBindingStatus.PENDING_REVIEW, null),
        syntheticV4Record(1, SmsBindingStatus.RECORDED, "tx-02", namespace = "fixture_install_B", proof = "b".repeat(64))
    )
)

class CompleteBackupV4Test {
    private fun encoded(data: CompleteBackupV4 = completeFixtureV4()): String =
        (encodeCompleteBackupV4(data) as CompleteV3Result.Accepted<String>).value
    private fun decoded(raw: String): CompleteBackupV4 =
        (decodeCompleteBackupV4(raw) as CompleteV3Result.Accepted<CompleteBackupV4>).value
    private fun reject(raw: String, issue: BackupImportIssue? = null) {
        val result = decodeCompleteBackupV4(raw)
        assertTrue("V4 input must be rejected", result is CompleteV3Result.Rejected)
        if (issue != null) assertEquals(issue, (result as CompleteV3Result.Rejected).issue)
    }

    @Test fun fullV3FixtureBytesMatchFrozenStage131EncoderOracle() {
        val fixture = completeFixtureV3()
        val actual = (encodeCompleteBackupV3(fixture) as CompleteV3Result.Accepted<String>).value
        assertArrayEquals(frozenStage131V3Bytes(fixture), actual.toByteArray(Charsets.UTF_8))
    }

    @Test fun fullSeventeenTableRoundTripAndLegacyRowsAreExactlyUnchanged() {
        val fixture = completeFixtureV4()
        val raw = encoded(fixture)
        assertEquals(17, fixture.tableCounts().size)
        assertTrue(fixture.tableCounts().values.all { it > 0 })
        assertEquals(fixture, decoded(raw))
        assertEquals(raw, encoded(decoded(raw)))
        val oldRaw = (encodeCompleteBackupV3(fixture.legacy) as CompleteV3Result.Accepted<String>).value
        val oldRows = FlatBackupJson(oldRaw, allowDecimals = true).read()
        val newRows = FlatBackupJson(raw, allowDecimals = true).read()
        assertEquals(oldRows.drop(1), newRows.drop(1).take(oldRows.size - 1))
        assertEquals(fixture.legacy, (decodeCompleteBackupV3(oldRaw) as CompleteV3Result.Accepted<CompleteBackupV3>).value)
        val newHeader = newRows.first().toMutableMap().apply { remove(SMS_PROVENANCE_V4_TABLE); put("backupVersion", 3L) }
        assertEquals(oldRows.first(), newHeader)
        // The active classifier still does NOT expose the experimental V4.
        assertEquals(fixture, (inspectBackupDocument(raw) as BackupDocument.V4).data)
        assertEquals(fixture.legacy, (inspectBackupDocument(oldRaw) as BackupDocument.V3).data)
        assertTrue(inspectBackupDocument("""[{"id":"stable","title":"old","amount":11,"income":false}]""") is BackupDocument.Older)
        assertTrue(inspectBackupDocument("""[{"backupVersion":2}]""") is BackupDocument.Older)
        assertTrue(validateStandaloneV4(fixture).valid)
    }

    @Test fun exactEmptyV3GoldenAndV4MustDeclareZeroProvenance() {
        val empty = CompleteBackupV3(
            PrimaryBackupSnapshotV3(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
                emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
                emptyList(), emptyList(), emptyList(), emptyList()), emptyList()
        )
        val expected = """[{"backupVersion":3,"transactions":0,"accounts":0,"categories":0,"recurring":0,"goals":0,"installments":0,"debts":0,"tasks":0,"events":0,"assets":0,"sms_patterns":0,"cheque_reminders":0,"account_sms_senders":0,"plans":0,"notes":0,"budgets":0}]"""
        assertEquals(expected, (encodeCompleteBackupV3(empty) as CompleteV3Result.Accepted<String>).value)
        val full = CompleteBackupV4(empty, emptyList())
        val raw = encoded(full)
        assertEquals(full, decoded(raw))
        assertEquals(17, decoded(raw).tableCounts().count { it.value == 0 })
        reject(raw.replace(",\"sms_provenance_v1\":0", ""), BackupImportIssue.REQUIRED_FIELD)
        reject(raw.replace("\"sms_provenance_v1\":0", "\"sms_provenance_v1\":1"), BackupImportIssue.INVALID_VALUE)
        reject(raw.replace("\"assets\":0", "\"extra_table\":0"), BackupImportIssue.UNKNOWN_FIELD)
    }

    @Test fun exactHeaderVersionCountsAndTrailingBytesNeverFallBack() {
        val raw = encoded()
        reject(raw.replace("\"backupVersion\":4", "\"backupVersion\":3"), BackupImportIssue.UNSUPPORTED_VERSION)
        reject(raw.replace("\"backupVersion\":4", "\"backupVersion\":5"), BackupImportIssue.UNSUPPORTED_VERSION)
        reject(raw.replace("\"backupVersion\":4", "\"backupVersion\":4.0"), BackupImportIssue.INVALID_MARKER)
        reject(raw.replace("\"backupVersion\":4", "\"backupVersion\":4,\"backupVersion\":4"), BackupImportIssue.DUPLICATE)
        reject(raw.replace("\"sms_provenance_v1\":5", "\"sms_provenance_v1\":4"), BackupImportIssue.INVALID_VALUE)
        reject(raw.replace("\"sms_provenance_v1\":5", "\"sms_provenance_v1\":4294967297"), BackupImportIssue.INVALID_VALUE)
        reject(raw.replace("\"sms_provenance_v1\":5", "\"sms_provenance_v1\":-1"), BackupImportIssue.INVALID_VALUE)
        reject(raw + " trailing", BackupImportIssue.MALFORMED)
        reject(raw.replace("\"type\":\"smsProvenance\"", "\"backupVersion\":4,\"type\":\"smsProvenance\""), BackupImportIssue.INVALID_MARKER)
        reject(raw.replace("\"type\":\"smsProvenance\"", "\"type\":\"unknown\""), BackupImportIssue.UNKNOWN_TYPE)
    }

    @Test fun provenanceExactFieldsStatusLinkAndOpaqueProofValidation() {
        val raw = encoded()
        reject(raw.replaceFirst("\"providerRowId\":1", "\"providerRowId\":0"))
        reject(raw.replaceFirst("\"providerRowId\":1", "\"providerRowId\":-1"))
        reject(raw.replaceFirst("\"providerRowId\":1", "\"providerRowId\":1.5"))
        reject(raw.replaceFirst("\"providerRowId\":1", "\"providerRowId\":9223372036854775808"))
        reject(raw.replaceFirst("\"receivedMillis\":1762300002000", "\"receivedMillis\":0"))
        reject(raw.replaceFirst("\"receivedMillis\":1762300002000", "\"receivedMillis\":9223372036854775807"))
        reject(raw.replaceFirst("\"sentMillis\":1762300000000", "\"sentMillis\":-1"))
        reject(raw.replaceFirst(",\"sentMillis\":1762300000000", ""), BackupImportIssue.REQUIRED_FIELD)
        reject(raw.replaceFirst("\"namespace\":\"fixture_install_A\"", "\"namespace\":\"invalid namespace\""))
        reject(raw.replaceFirst("\"proof\":\"" + "a".repeat(64) + "\"", "\"proof\":\"SYNTHETIC_RAW_BODY\""))
        reject(raw.replaceFirst("\"status\":\"RECORDED\"", "\"status\":\"UNKNOWN\""))
        reject(raw.replaceFirst("\"transactionId\":\"tx-01\"", "\"transactionId\":null"))
        reject(raw.replaceFirst("\"transactionId\":null", "\"transactionId\":\"unexpected-link\""))
        reject(raw.replaceFirst("\"transactionId\":\"tx-01\"", "\"transactionId\":\"bad link\""))
        for (forbidden in listOf("sender", "body", "pdu", "key", "secret")) {
            reject(raw.replaceFirst("\"type\":\"smsProvenance\"", "\"type\":\"smsProvenance\",\"$forbidden\":\"canary\""),
                BackupImportIssue.UNKNOWN_FIELD)
        }
    }

    @Test fun duplicateSourceAndLinkedIdAreRejectedEvenAcrossNamespaces() {
        val fixture = completeFixtureV4()
        val raw = encoded(fixture)
        reject(raw.replaceFirst("\"providerRowId\":2", "\"providerRowId\":1"), BackupImportIssue.DUPLICATE)
        reject(raw.replaceFirst("\"transactionId\":\"tx-02\"", "\"transactionId\":\"tx-01\""), BackupImportIssue.DUPLICATE)
        reject(raw.replaceFirst("\"providerRowId\":1", "\"providerRowId\":1,\"providerRowId\":1"), BackupImportIssue.DUPLICATE)
        assertTrue(encodeCompleteBackupV4(fixture.copy(provenance = fixture.provenance + fixture.provenance.first())) is CompleteV3Result.Rejected)
        assertTrue(encodeCompleteBackupV4(fixture.copy(provenance = fixture.provenance +
            syntheticV4Record(99, SmsBindingStatus.RECORDED, "tx-01", namespace = "fixture_other"))) is CompleteV3Result.Rejected)
        // The same exact provider ID in a different namespace is distinct,
        // not an asserted cross-device identity. Valid separate linked IDs remain.
        assertEquals(fixture, decoded(raw))
    }

    @Test fun provenanceBlockMustTrailLegacyAndTombstoneAbsenceRemainsExact() {
        val raw = encoded()
        val start = raw.indexOf("{\"type\":\"smsProvenance\"")
        val end = raw.indexOf('}', start) + 1
        val row = raw.substring(start, end)
        val legacyStart = raw.indexOf("{\"type\":\"transaction\"")
        val interleaved = raw.substring(0, legacyStart) + row + "," +
            raw.substring(legacyStart, start) + raw.substring(end + 1)
        reject(interleaved, BackupImportIssue.UNKNOWN_TYPE)
        val decoded = decoded(raw)
        assertTrue(decoded.provenance.any { it.status == SmsBindingStatus.RECORDED && it.transactionId == "fixture-deleted-ledger" })
        assertFalse(decoded.legacy.primary.transactions.any { it.id == "fixture-deleted-ledger" })
        assertTrue(decoded.provenance.any { it.status == SmsBindingStatus.DISMISSED && it.transactionId == null && it.source.sentMillis == null })
        assertTrue(decoded.provenance.any { it.status == SmsBindingStatus.PENDING_REVIEW && it.transactionId == null })
        // Exact new metadata row fields cannot contain raw sender, message or key.
        val rows = FlatBackupJson(raw, allowDecimals = true).read().filter { it["type"] == "smsProvenance" }
        assertTrue(rows.all { it.keys == setOf("type","namespace","providerRowId","receivedMillis","sentMillis","proof","status","transactionId") })
    }

    @Test fun boundedParsingAndStandaloneValidationSeparateSyntaxFromMergeSafety() {
        val fixture = completeFixtureV4()
        val raw = encoded(fixture)
        // Reject oversize UTF-16 input early and numeric count/field overflow.
        reject(" ".repeat(MAX_IMPORT_BYTES + 1), BackupImportIssue.TOO_LARGE)
        val invalidReference = fixture.legacy.primary.transactions.first().copy(accountId = "missing")
        val invalidLegacy = fixture.legacy.copy(primary = fixture.legacy.primary.copy(
            transactions = listOf(invalidReference) + fixture.legacy.primary.transactions.drop(1)))
        assertFalse(validateStandaloneV4(fixture.copy(legacy = invalidLegacy)).valid)
        assertTrue(encodeCompleteBackupV4(fixture.copy(provenance = fixture.provenance.mapIndexed { i, p ->
            if (i == 0) p.copy(source = p.source.copy(proof = "plaintext")) else p
        })) is CompleteV3Result.Rejected)
        assertEquals(fixture, decoded(raw))
    }
}

/** Frozen prior committed writer/row statements from def214e, test-only byte oracle. */
private class FrozenStage131V3Writer {
    private val out = StringBuilder("[")
    private var row = 0

    fun row(vararg fields: Pair<String, Any?>) {
        if (row > 0) out.append(',')
        row++
        out.append('{')
        fields.forEachIndexed { index, (key, value) ->
            if (index > 0) out.append(',')
            out.append('"').append(escapeJsonString(key)).append("\":")
            when (value) {
                null -> out.append("null")
                is String -> out.append('"').append(escapeJsonString(value)).append('"')
                is Boolean, is Long, is Int -> out.append(value)
                is Double -> {
                    if (!value.isFinite()) throw InvalidBackup(BackupImportIssue.INVALID_VALUE, row)
                    out.append(value.toString())
                }
                else -> throw InvalidBackup(BackupImportIssue.INVALID_VALUE, row)
            }
        }
        out.append('}')
        if (out.length > MAX_IMPORT_BYTES) throw InvalidBackup(BackupImportIssue.TOO_LARGE)
    }

    fun finish(): String = out.append(']').toString()
}


private fun frozenStage131V3Bytes(data: CompleteBackupV3): ByteArray {
    val w = FrozenStage131V3Writer()
    w.row("backupVersion" to 3, *data.tableCounts().map { it.key to it.value }.toTypedArray())
    with(data.primary) {
        transactions.forEach { t -> w.row("type" to "transaction", "id" to t.id,
            "title" to t.title, "amount" to t.amount, "income" to t.income, "category" to t.category,
            "dateMillis" to t.dateMillis, "accountId" to t.accountId, "note" to t.note, "store" to t.store) }
        accounts.forEach { a -> w.row("type" to "account", "id" to a.id,
            "name" to a.name, "bankName" to a.bankName) }
        categories.forEach { c -> w.row("type" to "category", "name" to c.name,
            "isIncome" to c.isIncome, "isInvestment" to c.isInvestment, "parentId" to c.parentId,
            "iconKey" to c.iconKey, "colorArgb" to c.colorArgb) }
        recurring.forEach { r -> w.row("type" to "recurring", "id" to r.id,
            "title" to r.title, "amount" to r.amount, "income" to r.income, "category" to r.category,
            "accountId" to r.accountId, "dayOfMonth" to r.dayOfMonth, "startYearMonth" to r.startYearMonth,
            "lastAppliedYearMonth" to r.lastAppliedYearMonth, "active" to r.active) }
        goals.forEach { g -> w.row("type" to "goal", "id" to g.id,
            "name" to g.name, "target" to g.target, "accountId" to g.accountId, "savedAmount" to g.savedAmount,
            "dueMillis" to g.dueMillis, "priority" to g.priority, "category" to g.category, "note" to g.note) }
        installments.forEach { i -> w.row("type" to "installment", "id" to i.id,
            "title" to i.title, "totalAmount" to i.totalAmount, "monthCount" to i.monthCount,
            "paidCount" to i.paidCount, "bankName" to i.bankName, "installmentAmount" to i.installmentAmount,
            "startMillis" to i.startMillis, "accountId" to i.accountId) }
        debts.forEach { d -> w.row("type" to "debt", "id" to d.id,
            "personName" to d.personName, "amount" to d.amount, "isReceivable" to d.isReceivable,
            "settled" to d.settled, "accountId" to d.accountId, "dueMillis" to d.dueMillis) }
        tasks.forEach { t -> w.row("type" to "task", "id" to t.id,
            "title" to t.title, "dueMillis" to t.dueMillis, "done" to t.done) }
        events.forEach { e -> w.row("type" to "event", "id" to e.id,
            "title" to e.title, "dateMillis" to e.dateMillis, "note" to e.note) }
        assets.forEach { a -> w.row("type" to "asset", "id" to a.id,
            "name" to a.name, "assetType" to a.type, "unit" to a.unit, "quantity" to a.quantity,
            "buyPrice" to a.buyPrice, "currentPrice" to a.currentPrice, "accountId" to a.accountId, "note" to a.note) }
        smsPatterns.forEach { p -> w.row("type" to "smsPattern", "id" to p.id,
            "sender" to p.sender, "keywords" to p.keywords, "isFinancial" to p.isFinancial, "isIncome" to p.isIncome) }
        chequeReminders.forEach { c -> w.row("type" to "chequeReminder", "id" to c.id,
            "title" to c.title, "amount" to c.amount, "dueMillis" to c.dueMillis, "settled" to c.settled, "note" to c.note) }
        accountSmsSenders.forEach { l -> w.row("type" to "accountSmsSender",
            "accountId" to l.accountId, "sender" to l.sender) }
        plans.forEach { p -> w.row("type" to "plan", "id" to p.id,
            "title" to p.title, "note" to p.note, "dueMillis" to p.dueMillis, "done" to p.done) }
        notes.forEach { n -> w.row("type" to "note", "id" to n.id,
            "title" to n.title, "body" to n.body, "createdMillis" to n.createdMillis, "updatedMillis" to n.updatedMillis) }
    }
    data.budgets.forEach { b -> w.row("type" to "budget", "yearMonth" to b.yearMonth,
        "category" to b.category, "limitAmount" to b.limitAmount) }
    return w.finish().toByteArray(Charsets.UTF_8)
}
