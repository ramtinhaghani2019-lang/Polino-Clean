package com.polino.app.data

import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class StrictBackupImportTest {
    private val tx = """{"id":"stable","title":"خرید","amount":123,"income":false}"""
    private val v2Tx = """{"type":"transaction","id":"stable","title":"خرید","amount":123,"income":false}"""
    private fun accepted(raw: String): BackupImport.Accepted =
        inspectBackupImport(raw) as? BackupImport.Accepted ?: error("expected valid fixture")
    private fun rejected(raw: String, issue: BackupImportIssue? = null) {
        val result = inspectBackupImport(raw)
        assertTrue("expected rejection, got $result", result is BackupImport.Rejected)
        if (issue != null) assertEquals(issue, (result as BackupImport.Rejected).issue)
        assertNull(parseBackup(raw))
    }

    @Test
    fun genuineUnversionedLegacyIsStableAndKeepsDefaults() {
        val input = "[$tx]"
        val first = accepted(input)
        val second = accepted(input)
        assertEquals(BackupFormat.LEGACY, first.format)
        assertEquals(first, second)
        assertEquals(MoneyTransaction("stable", "خرید", 123L, false, "سایر", 0L), first.data.transactions.single())
        assertEquals(1, first.recordCount)
        assertEquals(first, accepted("\uFEFF  $input\r\n"))
        // The older migration parser still accepts ID-less rows, but file import cannot.
        rejected("""[{"title":"خرید","amount":123,"income":false}]""", BackupImportIssue.NO_STABLE_ID)
        rejected("""[$tx,{"title":"خرید","amount":123,"income":false}]""", BackupImportIssue.NO_STABLE_ID)
        assertEquals(1, parseLegacyTransactions("""[{"title":"خرید","amount":123,"income":false}]""").size)
    }

    @Test
    fun currentV2RoundTripsEverySupportedSectionAndHistoricalDefaults() {
        val data = BackupData(
            transactions = listOf(MoneyTransaction("t1", "خرید \"الف\" 😀", 123L, false, "خوراک", 1762300000000L, "a1", "یادداشت", "فروشگاه")),
            budgets = listOf(BudgetEntity("1405-08", "خوراک", 200L)),
            categories = listOf(CategoryEntity("خوراک", false, false, null, "bag", 0xFFE53935L)),
            accounts = listOf(AccountEntity("a1", "حساب", "بانک")),
            recurring = listOf(RecurringEntity("r1", "حقوق", 1000L, true, "حقوق", "a1", 1, "1405-08", null)),
            goals = listOf(GoalEntity("g1", "سفر", 500L, "a1", 50L, null)),
            accountSmsSenders = listOf(AccountSmsSenderEntity("a1", "fixture-sender")),
            installments = listOf(InstallmentEntity("i1", "وام", 300L, 3, 1, installmentAmount = 100L, accountId = "a1")),
            plans = listOf(PlanEntity("p1", "برنامه")),
            notes = listOf(NoteEntity("n1", "یادداشت", "متن", 0L, 0L))
        )
        val parsed = accepted(fullBackupToJson(data))
        assertEquals(BackupFormat.V2, parsed.format)
        assertEquals(10, parsed.recordCount)
        assertEquals(data, parsed.data)
        assertEquals(data, parseBackup(fullBackupToJson(data)))
        val old = accepted("""[{"backupVersion":2},{"type":"category","name":"کرایه","isIncome":false},{"type":"installment","id":"old","title":"وام","totalAmount":100,"monthCount":2,"accountId":"main"}]""")
        assertEquals(CategoryEntity("کرایه", false), old.data.categories.single())
        assertEquals(50L, old.data.installments.single().installmentAmount)
        assertEquals(0, old.data.installments.single().paidCount)
    }

    @Test
    fun unsupportedMalformedOrMixedRowsCannotFallBackToLegacy() {
        rejected("""[{"backupVersion":3},$v2Tx]""", BackupImportIssue.UNSUPPORTED_VERSION)
        rejected("""[{"backupVersion":1},$v2Tx]""", BackupImportIssue.UNSUPPORTED_VERSION)
        rejected("""[$v2Tx]""", BackupImportIssue.INVALID_MARKER)
        rejected("""[$tx,{"backupVersion":2}]""", BackupImportIssue.INVALID_MARKER)
        rejected("""[{"backupVersion":2},{"backupVersion":2},$v2Tx]""", BackupImportIssue.INVALID_MARKER)
        rejected("""[{"backupVersion":2,"type":"transaction"},$v2Tx]""", BackupImportIssue.INVALID_MARKER)
        rejected("""[{"backupVersion":"2"},$v2Tx]""", BackupImportIssue.INVALID_MARKER)
        rejected("""[{"backupVersion":2},{"type":"future","id":"x"}]""", BackupImportIssue.UNKNOWN_TYPE)
        rejected("""[{"backupVersion":2},$tx]""", BackupImportIssue.REQUIRED_FIELD)
        rejected("[$tx] trailing")
        rejected("[$tx,]")
        rejected("{\"backupVersion\":2}")
        rejected("""[{"id":"x","title":"x","amount":01,"income":false}]""")
        rejected("""[{"id":"x","title":"x","amount":1.0,"income":false}]""")
        rejected("""[{"id":"x","title":"x","amount":1e3,"income":false}]""")
        rejected("""[{"id":"x","title":"x","amount":+1,"income":false}]""")
        rejected("""[{"id":"x","title":"x\q","amount":1,"income":false}]""")
        rejected("""[{"id":"x","title":"x\uZZZZ","amount":1,"income":false}]""")
        rejected("""[{"id":"x","title":"x\uD800","amount":1,"income":false}]""")
        rejected("""[{"id":"x","title":"x","amount":1,"income":false,"nested":{}}]""")
        rejected("""[{"id":"x","title":"x","amount":1,"income":false,"unknown":"ignored before"}]""", BackupImportIssue.UNKNOWN_FIELD)
        rejected("""[$tx,{"id":"bad","amount":1,"income":false}]""", BackupImportIssue.REQUIRED_FIELD)
        rejected("""[{"backupVersion":2},$v2Tx,{"type":"budget","yearMonth":"1405-08","category":"خوراک"}]""", BackupImportIssue.REQUIRED_FIELD)
    }

    @Test
    fun duplicateIdentityKeysAndNonIntegralOrOutOfRangeFieldsAreRejected() {
        rejected("[$tx,$tx]", BackupImportIssue.DUPLICATE)
        rejected("""[{"id":"x","id":"y","title":"x","amount":1,"income":true}]""", BackupImportIssue.DUPLICATE)
        rejected("""[{"backupVersion":2,"backupVersion":2},$v2Tx]""", BackupImportIssue.DUPLICATE)
        rejected("""[{"backupVersion":2},$v2Tx,$v2Tx]""", BackupImportIssue.DUPLICATE)
        rejected("""[{"backupVersion":2},{"type":"budget","yearMonth":"1405-08","category":"خوراک","limitAmount":1},{"type":"budget","yearMonth":"1405-08","category":"خوراک","limitAmount":2}]""", BackupImportIssue.DUPLICATE)
        rejected("""[{"backupVersion":2},{"type":"accountSmsSender","accountId":"a","sender":"BANK"},{"type":"accountSmsSender","accountId":"b","sender":" bank "}]""", BackupImportIssue.DUPLICATE)
        rejected("""[{"id":"x","title":"x","amount":9223372036854775808,"income":true}]""", BackupImportIssue.INVALID_VALUE)
        rejected("""[{"id":"x","title":"x","amount":-1,"income":true}]""", BackupImportIssue.INVALID_VALUE)
        rejected("""[{"id":"x","title":"x","amount":"1","income":true}]""", BackupImportIssue.INVALID_VALUE)
        rejected("""[{"id":"x","title":"x","amount":1,"income":"true"}]""", BackupImportIssue.INVALID_VALUE)
        rejected("""[{"id":"x","title":"x","amount":1,"income":true,"dateMillis":9223372036854775807}]""", BackupImportIssue.INVALID_VALUE)
        rejected("""[{"backupVersion":2},{"type":"installment","id":"x","title":"وام","totalAmount":10,"monthCount":4294967297,"accountId":"main"}]""", BackupImportIssue.INVALID_VALUE)
        rejected("""[{"backupVersion":2},{"type":"installment","id":"x","title":"وام","totalAmount":10,"monthCount":2,"paidCount":3,"accountId":"main"}]""", BackupImportIssue.INVALID_VALUE)
        rejected("""[{"backupVersion":2},{"type":"recurring","id":"x","title":"حقوق","amount":10,"income":true,"category":"حقوق","accountId":"main","dayOfMonth":4294967297,"startYearMonth":"1405-08"}]""", BackupImportIssue.INVALID_VALUE)
        rejected("""[{"backupVersion":2},{"type":"budget","yearMonth":"1405-13","category":"خوراک","limitAmount":1}]""", BackupImportIssue.INVALID_VALUE)
        assertTrue(runCatching { readBackupImportText(ByteArrayInputStream(byteArrayOf(0xC3.toByte(), 0x28))) }.isFailure)
        assertEquals("[$tx]", readBackupImportText(ByteArrayInputStream("[$tx]".toByteArray(Charsets.UTF_8))))
    }
}
