package com.polino.app.data

import org.junit.Assert.*
import org.junit.Test

class CompleteBackupV3Test {
    private fun encoded(data: CompleteBackupV3): String =
        (encodeCompleteBackupV3(data) as? CompleteV3Result.Accepted<String>)?.value
            ?: error("valid fixture rejected")
    private fun decoded(text: String): CompleteBackupV3 =
        (decodeCompleteBackupV3(text) as? CompleteV3Result.Accepted<CompleteBackupV3>)?.value
            ?: error("valid V3 fixture rejected")
    private fun reject(text: String) {
        assertTrue("expected V3 rejection", decodeCompleteBackupV3(text) is CompleteV3Result.Rejected)
    }

    @Test
    fun fullRoundTripPreservesAllSixteenTablesAndHistoricalNulls() {
        val fixture = completeFixtureV3()
        val raw = encoded(fixture)
        assertEquals(16, fixture.tableCounts().size)
        assertTrue(fixture.tableCounts().values.all { it > 0 })
        assertEquals(fixture, decoded(raw))
        assertEquals(raw, encoded(decoded(raw)))
        assertNull(decoded(raw).primary.accounts.first().bankName)
        assertEquals("", decoded(raw).primary.accounts.last().bankName)
        assertEquals("asset", decoded(raw).primary.categories[1].parentId)
        assertTrue(decoded(raw).primary.categories[1].isInvestment)
        assertEquals(0xFF112233L, decoded(raw).primary.categories[1].colorArgb)
        assertEquals(0.125, decoded(raw).primary.assets.first().quantity, 0.0)
        assertNull(decoded(raw).primary.assets.first().currentPrice)
        assertEquals(2.375, decoded(raw).primary.assets[1].currentPrice!!, 0.0)
        assertTrue(decoded(raw).primary.debts.first().settled)
        assertTrue(decoded(raw).primary.chequeReminders.first().settled)
        assertEquals(2, decoded(raw).primary.transactions.size)
    }

    @Test
    fun completeHeaderRequiresEveryTableIncludingZeroAndExactCounts() {
        val empty = CompleteBackupV3(
            PrimaryBackupSnapshotV3(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
                emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
                emptyList(), emptyList(), emptyList(), emptyList()), emptyList()
        )
        val emptyRaw = encoded(empty)
        assertEquals(empty, decoded(emptyRaw))
        assertEquals(16, decoded(emptyRaw).tableCounts().count { it.value == 0 })
        reject(emptyRaw.replace(",\"assets\":0", ""))
        reject(emptyRaw.replace("\"assets\":0", "\"assets\":1"))
        reject(emptyRaw.replace("\"budgets\":0", "\"budgets\":1"))
        reject(emptyRaw.replace("\"backupVersion\":3", "\"backupVersion\":4"))
        reject(emptyRaw.replace("\"backupVersion\":3", "\"backupVersion\":3.0"))
        reject(emptyRaw.replace("\"accounts\":0", "\"accounts\":4294967297"))
        val raw = encoded(completeFixtureV3())
        reject(raw.replace("\"assets\":3", "\"assets\":2"))
        // Total row count remains the same, but coverage declarations are false.
        reject(raw.replace("\"assets\":3", "\"assets\":2").replace("\"accounts\":3", "\"accounts\":4"))
        reject(raw + " trailing")
    }

    @Test
    fun strictExactFieldsAndDuplicateKeysRejectAmbiguousRows() {
        val raw = encoded(completeFixtureV3())
        fun change(from: String, to: String): String {
            assertTrue(raw.contains(from))
            return raw.replaceFirst(from, to)
        }
        reject(change("\"parentId\":\"asset\",", ""))
        reject(change("\"bankName\":null", "\"bankName\":null,\"unknown\":1"))
        reject(change("\"id\":\"d-02\"", "\"id\":\"d-01\""))
        reject(change("\"id\":\"as-02\"", "\"id\":\"as-01\""))
        reject(change("\"id\":\"s-02\"", "\"id\":\"s-01\""))
        reject(change("\"name\":\"asset.child\"", "\"name\":\"asset\""))
        reject(change("\"sender\":\"BANK-B\"", "\"sender\":\" bank-a \""))
        reject(change("\"paidCount\":1", "\"paidCount\":4294967297"))
        reject(change("\"dueMillis\":1762300000000", "\"dueMillis\":9223372036854775807"))
        reject(change("\"isReceivable\":true", "\"isReceivable\":true,\"isReceivable\":false"))
        reject(change("\"type\":\"debt\"", "\"type\":\"futureDebt\""))
        reject(change("\"type\":\"debt\"", "\"type\":\"debt\",\"backupVersion\":3"))
        reject(change("\"totalAmount\":1200", "\"totalAmount\":1.2e3"))
    }

    @Test
    fun finiteAssetValuesRejectOverflowUnderflowAndPreserveFractionalValues() {
        val fixture = completeFixtureV3()
        val raw = encoded(fixture)
        assertTrue(raw.contains("\"quantity\":0.125"))
        assertTrue(raw.contains("\"quantity\":1.0E-9"))
        for (invalid in listOf("1e309", "1e-9999", "NaN", "Infinity", "-1.0", "0.0", "\"0.125\"", "1.0e")) {
            reject(raw.replaceFirst("\"quantity\":0.125", "\"quantity\":$invalid"))
        }
        reject(raw.replaceFirst("\"buyPrice\":123.456", "\"buyPrice\":1e-9999"))
        reject(raw.replaceFirst("\"buyPrice\":123.456", "\"buyPrice\":-1.0"))
        reject(raw.replaceFirst("\"quantity\":0.125", "\"quantity\":1e308")
            .replaceFirst("\"buyPrice\":123.456", "\"buyPrice\":1e308"))
        fun invalid(asset: AssetEntity) {
            val value = fixture.copy(primary = fixture.primary.copy(assets = listOf(asset)))
            assertTrue(encodeCompleteBackupV3(value) is CompleteV3Result.Rejected)
        }
        val a = fixture.primary.assets.first()
        invalid(a.copy(quantity = Double.NaN))
        invalid(a.copy(currentPrice = Double.POSITIVE_INFINITY))
        invalid(a.copy(quantity = Double.MAX_VALUE, buyPrice = 2.0))
        invalid(a.copy(quantity = Double.MIN_VALUE, buyPrice = Double.MIN_VALUE))
        val overflow = fixture.copy(primary = fixture.primary.copy(assets = listOf(
            a.copy(id = "a", quantity = 1.0, buyPrice = 1e308, currentPrice = null),
            a.copy(id = "b", quantity = 1.0, buyPrice = 1e308, currentPrice = null)
        )))
        assertTrue(encodeCompleteBackupV3(overflow) is CompleteV3Result.Rejected)
    }

    @Test
    fun actualImportGateStillRefusesV3AndAcceptsHistoricalV1V2() {
        val raw = encoded(completeFixtureV3())
        assertTrue(inspectBackupImport(raw) is BackupImport.Rejected)
        assertNull(parseBackup(raw))
        val historical = """[{"id":"stable","title":"خرید","amount":123,"income":false}]"""
        assertEquals(BackupFormat.LEGACY, (inspectBackupImport(historical) as BackupImport.Accepted).format)
        val v2 = """[{"backupVersion":2},{"type":"category","name":"کرایه","isIncome":false}]"""
        assertEquals(BackupFormat.V2, (inspectBackupImport(v2) as BackupImport.Accepted).format)
        assertTrue(inspectBackupImport(historical.replace("123", "123.0")) is BackupImport.Rejected)
        assertTrue(inspectBackupImport("""[{"backupVersion":3}]""") is BackupImport.Rejected)
    }
}

internal fun completeFixtureV3(): CompleteBackupV3 {
    val now = 1762300000000L
    return CompleteBackupV3(
        PrimaryBackupSnapshotV3(
            transactions = listOf(
                TransactionEntity("tx-01", "خرید \"الف\" 😀", 345L, false, "expense", now, "a-main", "متن\nبعد", "فروشگاه"),
                TransactionEntity("tx-02", "تسویهٔ تاریخی", 600L, true, "income", now + 1, "b-bank", "", "")
            ),
            accounts = listOf(
                AccountEntity("a-main", "اصلی", null),
                AccountEntity("b-bank", "پس‌انداز", "بانک"),
                AccountEntity("c-empty", "آزمایشی", "")
            ),
            categories = listOf(
                CategoryEntity("asset", false, true, null, "bag", 0xFFE53935L),
                CategoryEntity("asset.child", false, true, "asset", "car", 0xFF112233L),
                CategoryEntity("expense", false, false, null, "", -16711936L),
                CategoryEntity("income", true, false, null, "wallet", 0L)
            ),
            recurring = listOf(
                RecurringEntity("r-01", "حقوق", 1000L, true, "income", "b-bank", 1, "1405-07", null, true),
                RecurringEntity("r-02", "اجاره", 500L, false, "expense", "a-main", 31, "1405-01", "1405-08", false)
            ),
            goals = listOf(
                GoalEntity("g-01", "سفر", 5000L, "b-bank", 50L, null, "متوسط", "", ""),
                GoalEntity("g-02", "خانه", 7000L, "a-main", 123L, now, "زیاد", "پس‌انداز", "یادداشت")
            ),
            installments = listOf(
                InstallmentEntity("i-01", "وام", 1200L, 3, 1, null, 400L, now, "a-main"),
                InstallmentEntity("i-02", "خرید", 600L, 2, 2, "", 300L, null, "b-bank")
            ),
            debts = listOf(
                DebtEntity("d-01", "شخص الف", 600L, true, true, "b-bank", null),
                DebtEntity("d-02", "شخص ب", 450L, false, false, "a-main", now)
            ),
            tasks = listOf(TaskEntity("t-01", "کار باز", now, false), TaskEntity("t-02", "کار بسته", now + 1, true)),
            events = listOf(EventEntity("e-01", "رویداد", now, "متن تقویم"), EventEntity("e-02", "رویداد دوم", now + 1, "")),
            assets = listOf(
                AssetEntity("as-01", "طلا", "طلا", "گرم", 0.125, 123.456, null, "a-main", "جزئیات"),
                AssetEntity("as-02", "ارز", "ارز", "واحد", 1.75, 0.5, 2.375, "b-bank", ""),
                AssetEntity("as-03", "واحد کوچک", "سایر", "", 1.0E-9, 1.2E9, 1.3E9, "a-main", "توان")
            ),
            smsPatterns = listOf(
                SmsPatternEntity("s-01", "BANK", "برداشت، خرید", true, false),
                SmsPatternEntity("s-02", "BANK", "واریز", true, true),
                SmsPatternEntity("s-03", "INFO", "", false, false)
            ),
            chequeReminders = listOf(
                ChequeReminderEntity("c-01", "چک پرداخت شده", 900L, now, true, "سوابق"),
                ChequeReminderEntity("c-02", "قبض", 200L, now + 1, false, "")
            ),
            accountSmsSenders = listOf(AccountSmsSenderEntity("a-main", "BANK-A"), AccountSmsSenderEntity("b-bank", "BANK-B")),
            plans = listOf(PlanEntity("p-01", "برنامهٔ باز", "یادداشت", null, false), PlanEntity("p-02", "تمام شده", "", now, true)),
            notes = listOf(NoteEntity("n-01", "یادداشت", "متن\nخط دوم 😀", now, now + 1), NoteEntity("n-02", "خالی", "", 0L, 0L))
        ),
        budgets = listOf(BudgetEntity("1405-07", "expense", 200L), BudgetEntity("1405-08", "asset", 500L), BudgetEntity("1405-08", "expense", 0L))
    )
}
