package com.polino.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.polino.app.BuildConfig
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V3MergeRoomTest {
    @Test
    fun fullMergeAllTablesConcurrentStalePlanAndIdempotentRepeat() = runBlocking {
        withDatabases { primary, budget, fixture ->
            val first = ready(V3PrimaryMergePlan.review(primary, fixture.primary))
            val rival = ready(V3PrimaryMergePlan.review(primary, fixture.primary))
            assertEquals(35, first.summary.newRows)
            assertEquals(0, first.summary.identical)
            assertEquals(15, first.summary.tables.size)
            val outcomes = coroutineScope {
                val a = async(Dispatchers.IO) { first.apply(primary) }
                val b = async(Dispatchers.IO) { rival.apply(primary) }
                listOf(a.await(), b.await())
            }
            val primaryResult = outcomes.filterIsInstance<V3MergeApply.Applied>().single()
            assertRejected(outcomes.filterIsInstance<V3MergeApply.Rejected>().single(), V3MergeIssueCode.STALE_BASELINE)
            assertEquals(fixture.primary, snapshotPrimaryV3(primary))
            assertTrue(snapshotBudgetsV3(budget).isEmpty())
            assertEquals(2, snapshotPrimaryV3(primary).transactions.size)
            val primaryOnly = V3RestoreProgress(primaryResult)
            assertTrue(primaryOnly.primaryCommitted)
            assertFalse(primaryOnly.complete)
            assertTrue(primaryOnly.needsSeparateBudgetReview)

            assertRejected(first.apply(primary), V3MergeIssueCode.PLAN_ALREADY_USED)
            assertRejected(rival.apply(primary), V3MergeIssueCode.PLAN_ALREADY_USED)

            val budgetPlan = ready(V3BudgetMergePlan.review(primary, budget, fixture.budgets))
            assertEquals(3, budgetPlan.summary.newRows)
            val budgetResult = applied(budgetPlan.apply(primary, budget))
            assertTrue(V3RestoreProgress(primaryResult, budgetResult).complete)
            val restored = captureCompleteBackupV3(primary, budget)
            assertEquals(fixture, restored)
            assertEquals(16, restored.tableCounts().size)
            assertEquals(2, restored.primary.transactions.size)
            assertTrue(restored.primary.debts.first().settled)
            assertTrue(restored.primary.chequeReminders.first().settled)
            assertEquals(2, restored.primary.installments.last().paidCount)

            // Re-review is an explicit no-op, not an upsert or a new ledger transaction.
            val noChange = ready(V3PrimaryMergePlan.review(primary, fixture.primary))
            assertEquals(35, noChange.summary.identical)
            assertEquals(0, noChange.summary.newRows)
            val againPrimary = applied(noChange.apply(primary))
            val againBudgetPlan = ready(V3BudgetMergePlan.review(primary, budget, fixture.budgets))
            assertEquals(3, againBudgetPlan.summary.identical)
            assertEquals(0, againBudgetPlan.summary.newRows)
            val againBudget = applied(againBudgetPlan.apply(primary, budget))
            assertTrue(V3RestoreProgress(againPrimary, againBudget).complete)
            assertEquals(restored, captureCompleteBackupV3(primary, budget))

            val unrelated = TransactionEntity("unrelated", "new local row", 10L, false, "expense", 1762300000000L, "a-main", "", "")
            primary.transactionDao().upsert(unrelated)
            val retained = ready(V3PrimaryMergePlan.review(primary, fixture.primary))
            assertEquals(1, retained.summary.tables.getValue("transactions").retained)
            assertEquals(0, retained.summary.newRows)
            applied(retained.apply(primary))
            assertEquals(restored.primary.transactions.toSet() + unrelated, snapshotPrimaryV3(primary).transactions.toSet())
        }
    }

    @Test
    fun primaryConflictReferenceStaleAndDeterministicRollbackNeverPartiallyWrite() = runBlocking {
        withDatabases { primary, budget, fixture ->
            val base = emptyFixturePrimary().copy(
                accounts = fixture.primary.accounts,
                categories = fixture.primary.categories,
                transactions = fixture.primary.transactions.take(1)
            )
            applied(ready(V3PrimaryMergePlan.review(primary, base)).apply(primary))
            val before = captureCompleteBackupV3(primary, budget)

            val conflict = fixture.primary.copy(transactions =
                listOf(fixture.primary.transactions.first().copy(amount = 9999L)) + fixture.primary.transactions.drop(1))
            assertPreviewRejected(V3PrimaryMergePlan.review(primary, conflict), V3MergeIssueCode.CONFLICT)
            assertEquals(before, captureCompleteBackupV3(primary, budget))

            val orphanAccount = fixture.primary.transactions.first().copy(id = "bad-account", accountId = "missing")
            val orphanCategory = fixture.primary.transactions.first().copy(id = "bad-category", category = "missing")
            val invalidRefs = listOf(
                emptyFixturePrimary().copy(transactions = listOf(orphanAccount)),
                emptyFixturePrimary().copy(transactions = listOf(orphanCategory)),
                emptyFixturePrimary().copy(categories = listOf(CategoryEntity("orphan", false, parentId = "missing"))),
                emptyFixturePrimary().copy(categories = listOf(CategoryEntity("wrong-child", true, parentId = "expense"))),
                emptyFixturePrimary().copy(categories = listOf(CategoryEntity("nested", false, true, "asset.child"))),
                emptyFixturePrimary().copy(accountSmsSenders = listOf(
                    AccountSmsSenderEntity("a-main", "BANK"), AccountSmsSenderEntity("b-bank", "BANK-OTHER")
                ))
            )
            for (incoming in invalidRefs) {
                assertPreviewRejected(V3PrimaryMergePlan.review(primary, incoming), V3MergeIssueCode.INVALID_REFERENCE)
                assertEquals(before, captureCompleteBackupV3(primary, budget))
            }

            val stale = ready(V3PrimaryMergePlan.review(primary, fixture.primary))
            val existingCategory = before.primary.categories.single { it.name == "expense" }
            primary.categoryDao().upsert(existingCategory.copy(iconKey = "edited elsewhere"))
            val changed = captureCompleteBackupV3(primary, budget)
            assertRejected(stale.apply(primary), V3MergeIssueCode.STALE_BASELINE)
            assertEquals(changed, captureCompleteBackupV3(primary, budget))
            primary.categoryDao().upsert(existingCategory)
            assertEquals(before, captureCompleteBackupV3(primary, budget))
            assertRejected(stale.apply(primary), V3MergeIssueCode.PLAN_ALREADY_USED)

            // Trigger a real SQLite failure near the end, after earlier table inserts.
            val rollbackPlan = ready(V3PrimaryMergePlan.review(primary, fixture.primary))
            withContext(Dispatchers.IO) {
                primary.openHelper.writableDatabase.execSQL("""
                    CREATE TRIGGER stage127_fixture_primary_fail BEFORE INSERT ON notes
                    WHEN NEW.id = 'n-02' BEGIN SELECT RAISE(ABORT, 'fixture_primary_abort'); END
                """.trimIndent())
            }
            try {
                assertFailed(rollbackPlan.apply(primary))
                assertEquals(before, captureCompleteBackupV3(primary, budget))
                assertEquals(1, snapshotPrimaryV3(primary).transactions.size)
            } finally {
                withContext(Dispatchers.IO) {
                    primary.openHelper.writableDatabase.execSQL("DROP TRIGGER stage127_fixture_primary_fail")
                }
            }
            assertRejected(rollbackPlan.apply(primary), V3MergeIssueCode.PLAN_ALREADY_USED)
            applied(ready(V3PrimaryMergePlan.review(primary, fixture.primary)).apply(primary))
            assertEquals(fixture.primary, snapshotPrimaryV3(primary))
            assertTrue(snapshotBudgetsV3(budget).isEmpty())
            assertEquals(2, snapshotPrimaryV3(primary).transactions.size)
        }
    }

    @Test
    fun budgetScopeConflictStaleAtomicRollbackAndSeparateReviewedRetry() = runBlocking {
        withDatabases { primary, budget, fixture ->
            val primaryResult = applied(ready(V3PrimaryMergePlan.review(primary, fixture.primary)).apply(primary))
            val primaryCommitted = snapshotPrimaryV3(primary)
            assertPreviewRejected(
                V3BudgetMergePlan.review(primary, budget, listOf(BudgetEntity("1405-08", "missing", 1L))),
                V3MergeIssueCode.INVALID_REFERENCE
            )
            assertTrue(snapshotBudgetsV3(budget).isEmpty())
            assertTrue(V3RestoreProgress(primaryResult).needsSeparateBudgetReview)

            val existing = fixture.budgets.first()
            applied(ready(V3BudgetMergePlan.review(primary, budget, listOf(existing))).apply(primary, budget))
            val before = captureCompleteBackupV3(primary, budget)
            val conflict = listOf(existing.copy(limitAmount = existing.limitAmount + 1)) + fixture.budgets.drop(1)
            assertPreviewRejected(V3BudgetMergePlan.review(primary, budget, conflict), V3MergeIssueCode.CONFLICT)
            assertEquals(before, captureCompleteBackupV3(primary, budget))

            val staleBudget = ready(V3BudgetMergePlan.review(primary, budget, fixture.budgets))
            val externallyChanged = existing.copy(limitAmount = existing.limitAmount + 10)
            budget.budgetDao().upsert(externallyChanged)
            assertRejected(staleBudget.apply(primary, budget), V3MergeIssueCode.STALE_BASELINE)
            assertEquals(listOf(externallyChanged), snapshotBudgetsV3(budget))
            budget.budgetDao().upsert(existing)

            val staleCategory = ready(V3BudgetMergePlan.review(primary, budget, fixture.budgets))
            val category = primaryCommitted.categories.single { it.name == "expense" }
            primary.categoryDao().upsert(category.copy(iconKey = "changed elsewhere"))
            assertRejected(staleCategory.apply(primary, budget), V3MergeIssueCode.STALE_BASELINE)
            assertEquals(listOf(existing), snapshotBudgetsV3(budget))
            primary.categoryDao().upsert(category)
            assertEquals(before, captureCompleteBackupV3(primary, budget))

            val rollbackPlan = ready(V3BudgetMergePlan.review(primary, budget, fixture.budgets))
            assertEquals(2, rollbackPlan.summary.newRows)
            withContext(Dispatchers.IO) {
                budget.openHelper.writableDatabase.execSQL("""
                    CREATE TRIGGER stage127_fixture_budget_fail BEFORE INSERT ON budgets
                    WHEN NEW.yearMonth = '1405-08' AND NEW.category = 'expense'
                    BEGIN SELECT RAISE(ABORT, 'fixture_budget_abort'); END
                """.trimIndent())
            }
            try {
                val failure = rollbackPlan.apply(primary, budget)
                assertFailed(failure)
                assertEquals(before, captureCompleteBackupV3(primary, budget))
                val partial = V3RestoreProgress(primaryResult, failure)
                assertTrue(partial.primaryCommitted)
                assertFalse(partial.budgetsCommitted)
                assertFalse(partial.complete)
                assertTrue(partial.needsSeparateBudgetReview)
            } finally {
                withContext(Dispatchers.IO) {
                    budget.openHelper.writableDatabase.execSQL("DROP TRIGGER stage127_fixture_budget_fail")
                }
            }
            assertRejected(rollbackPlan.apply(primary, budget), V3MergeIssueCode.PLAN_ALREADY_USED)
            // Separately re-review ONLY the budget scope; do not invoke primary again.
            val retry = ready(V3BudgetMergePlan.review(primary, budget, fixture.budgets))
            val budgetResult = applied(retry.apply(primary, budget))
            assertTrue(V3RestoreProgress(primaryResult, budgetResult).complete)
            assertEquals(fixture, captureCompleteBackupV3(primary, budget))
            assertEquals(primaryCommitted, snapshotPrimaryV3(primary))
        }
    }

    private fun <T> ready(result: V3MergePreview<T>): T {
        assertTrue("expected reviewed plan, got $result", result is V3MergePreview.Ready<*>)
        return (result as V3MergePreview.Ready<T>).plan
    }

    private fun applied(result: V3MergeApply): V3MergeApply.Applied {
        assertTrue("expected committed scope, got $result", result is V3MergeApply.Applied)
        return (result as V3MergeApply.Applied).also { assertNull(it.warning) }
    }

    private fun assertPreviewRejected(result: V3MergePreview<*>, code: V3MergeIssueCode) {
        assertTrue("expected rejected review, got $result", result is V3MergePreview.Rejected)
        assertTrue((result as V3MergePreview.Rejected).issues.any { it.code == code })
    }

    private fun assertRejected(result: V3MergeApply, code: V3MergeIssueCode) {
        assertTrue("expected rejected apply, got $result", result is V3MergeApply.Rejected)
        assertTrue((result as V3MergeApply.Rejected).issues.any { it.code == code })
    }

    private fun assertFailed(result: V3MergeApply) {
        assertTrue("expected write failure, got $result", result is V3MergeApply.Failed)
        assertEquals(V3MergeIssueCode.WRITE_FAILED, (result as V3MergeApply.Failed).issue.code)
    }

    private suspend fun withDatabases(block: suspend (PolinoDatabase, BudgetDatabase, CompleteBackupV3) -> Unit) {
        assertTrue(BuildConfig.DEBUG)
        assertTrue("Disposable Android emulator only", android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefix = "stage127_fixture_" + UUID.randomUUID().toString()
        val primaryName = prefix + "_primary"
        val budgetName = prefix + "_budgets"
        val primary = Room.databaseBuilder(context, PolinoDatabase::class.java, primaryName).build()
        val budget = Room.databaseBuilder(context, BudgetDatabase::class.java, budgetName).build()
        try {
            assertTrue(captureCompleteBackupV3(primary, budget).tableCounts().values.all { it == 0 })
            val encoded = encodeCompleteBackupV3(completeFixtureV3()) as? CompleteV3Result.Accepted<String>
                ?: error("valid fixture encode")
            val decoded = decodeCompleteBackupV3(encoded.value) as? CompleteV3Result.Accepted<CompleteBackupV3>
                ?: error("valid fixture decode")
            assertTrue(inspectBackupImport(encoded.value) is BackupImport.Rejected)
            block(primary, budget, decoded.value)
        } finally {
            primary.close()
            budget.close()
            listOf(primaryName, budgetName).forEach {
                assertTrue(it.startsWith("stage127_fixture_"))
                context.deleteDatabase(it)
            }
        }
    }
}

private fun emptyFixturePrimary() = PrimaryBackupSnapshotV3(
    emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
    emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList()
)

private fun completeFixtureV3(): CompleteBackupV3 {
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
