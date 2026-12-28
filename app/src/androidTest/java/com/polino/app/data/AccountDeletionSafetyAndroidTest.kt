package com.polino.app.data

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import com.polino.app.BuildConfig
import com.polino.app.MainActivity
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real account deletion route and independent physical Room evidence.
 * All rows are synthetic and the test fails closed outside a fresh debug emulator. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class AccountDeletionSafetyAndroidTest {
    @get:Rule val composeRule = createEmptyComposeRule()
    private val now = 1762300000000L
    private val source = AccountEntity("fixture-delete", "Fixture Delete Account", "Fixture bank")
    private val reserve = AccountEntity("fixture-reserve", "Fixture Reserve Account")
    private val empty = AccountEntity("fixture-empty", "Fixture Empty Account")
    private val main = AccountEntity("main", "Fixture Main Account")
    private val category = CategoryEntity("Fixture deletion expense", false)
    private fun context(): Context {
        assertTrue(BuildConfig.DEBUG && android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        return ApplicationProvider.getApplicationContext()
    }
    private fun marker(s:String) { android.util.Log.i("PolinoAccountDeleteFixture",s) }
    private fun openDb(ctx:Context) = Room.databaseBuilder(ctx,PolinoDatabase::class.java,"polino_db").build()
    private suspend fun requireFresh(db:PolinoDatabase, budgets:BudgetRepository) {
        val p=snapshotPrimaryV3(db)
        assertTrue("Fresh physical synthetic primary required",CompleteBackupV3(p, emptyList()).tableCounts().values.all { it==0 })
        assertTrue(db.smsProvenanceDao().all().isEmpty())
        assertTrue(budgets.getAllBudgets().isEmpty())
    }
    private suspend fun seed(db:PolinoDatabase,budgets:BudgetRepository,withMain:Boolean) {
        db.withTransaction {
            db.accountDao().upsert(source)
            db.accountDao().upsert(reserve)
            db.accountDao().upsert(empty)
            if(withMain) db.accountDao().upsert(main)
            db.categoryDao().upsert(category)
            db.transactionDao().insertPayment(TransactionEntity("fixture-delete-tx","Fixture source ledger",1234567L,false,category.name,now,source.id,"keep note","keep store"))
            db.transactionDao().insertPayment(TransactionEntity("fixture-reserve-tx","Fixture reserve ledger",987L,false,category.name,now,reserve.id,"untouched","reserve store"))
            db.goalDao().upsert(GoalEntity("fixture-goal","Fixture savings goal",8000L,source.id,555L,now,"زیاد","","goal note"))
            db.recurringDao().upsert(RecurringEntity("fixture-recurring","Fixture recurring",1200L,false,category.name,source.id,15,"1405-01","1405-08",false))
            db.installmentDao().upsert(InstallmentEntity("fixture-installment","Fixture installment",9000L,3,1,"Fixture bank",3000L,now,source.id))
            db.debtDao().upsert(DebtEntity("fixture-debt","Fixture debt",777L,false,false,source.id,now))
            db.assetDao().upsert(AssetEntity("fixture-asset","Fixture asset","طلا","گرم",0.125,123.456,130.75,source.id,"asset note"))
            db.accountSmsSenderDao().upsert(AccountSmsSenderEntity(source.id,"FIXTURE-DELETE"))
            db.accountSmsSenderDao().upsert(AccountSmsSenderEntity(reserve.id,"FIXTURE-RESERVE"))
            db.smsProvenanceDao().insert(listOf(
                SmsProvenanceEntity("fixture_delete_source",1L,now,now,"a".repeat(64),"RECORDED","fixture-delete-tx"),
                SmsProvenanceEntity("fixture_delete_source",2L,now+1000L,null,"b".repeat(64),"DISMISSED",null)
            ))
        }
        budgets.setBudget("1405-08",category.name,99999L)
    }
    private suspend fun clearFixture(db:PolinoDatabase,budgets:BudgetRepository) {
        // Only this test's verified initially empty disposable emulator.
        budgets.deleteBudget("1405-08",category.name)
        db.clearAllTables()
    }
    private fun orphans(p:PrimaryBackupSnapshotV3):List<String> {
        val ids=p.accounts.map{it.id}.toSet()
        return buildList {
            p.transactions.filter{it.accountId !in ids}.forEach{add("transactions:"+it.id+":"+it.accountId)}
            p.goals.filter{it.accountId !in ids}.forEach{add("goals:"+it.id+":"+it.accountId)}
            p.recurring.filter{it.accountId !in ids}.forEach{add("recurring:"+it.id+":"+it.accountId)}
            p.installments.filter{it.accountId !in ids}.forEach{add("installments:"+it.id+":"+it.accountId)}
            p.debts.filter{it.accountId !in ids}.forEach{add("debts:"+it.id+":"+it.accountId)}
            p.assets.filter{it.accountId !in ids}.forEach{add("assets:"+it.id+":"+it.accountId)}
            p.accountSmsSenders.filter{it.accountId !in ids}.forEach{add("account_sms_senders:"+it.accountId)}
        }.sorted()
    }
    private fun checkExactBefore(data:CompleteBackupV4) {
        val v=validateStandaloneV4(data)
        assertTrue("Synthetic baseline V4 valid: ${v.legacyIssues.map{it.table+":"+it.field}}",v.valid)
        assertTrue(orphans(data.legacy.primary).isEmpty())
        val encoded=encodeCompleteBackupV4(data)
        assertTrue(encoded is CompleteV3Result.Accepted)
        assertEquals(CompleteV3Result.Accepted(data),decodeCompleteBackupV4((encoded as CompleteV3Result.Accepted<String>).value))
    }
    private fun requireText(label:String) {
        composeRule.waitUntil(15000){composeRule.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty()}
    }
    private fun tap(matcher:SemanticsMatcher,label:String) {
        try {
            composeRule.waitForIdle()
            if(composeRule.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()) {
                val n=composeRule.onAllNodes(hasScrollAction()).fetchSemanticsNodes().size
                for(i in n-1 downTo 0) {
                    try { composeRule.onAllNodes(hasScrollAction())[i].performScrollToNode(matcher) }
                    catch(_:AssertionError){}catch(_:IllegalStateException){}
                    if(composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()) break
                }
            }
            composeRule.waitUntil(15000){composeRule.onAllNodes(matcher).fetchSemanticsNodes().size==1}
            val node=composeRule.onNode(matcher).assertExists()
            try { node.performScrollTo() } catch(_:AssertionError){}catch(_:IllegalStateException){}
            node.assertIsDisplayed().assertIsEnabled().performClick()
            composeRule.waitForIdle()
        } catch(e:Throwable) { throw AssertionError("Actual account control unavailable: $label\n"+fixturePendingUiSnapshotForAccount(),e) }
    }
    private fun fixturePendingUiSnapshotForAccount():String=runCatching {
        val roots=composeRule.onAllNodes(isRoot(),useUnmergedTree=true)
        (0 until roots.fetchSemanticsNodes().size).joinToString("\n"){roots[it].printToString(20)}
    }.getOrDefault("Compose roots unavailable")
    private fun tapText(label:String)=tap(hasText(label) and hasClickAction(),label)

    private fun assertValid(data:CompleteBackupV4) {
        assertTrue("No account references may dangle",orphans(data.legacy.primary).isEmpty())
        checkExactBefore(data)
    }

    private fun requireDecisionCounts(count:Long) {
        listOf("تراکنش‌ها","اهداف پس‌انداز","تراکنش‌های تکرارشونده","اقساط","طلب و بدهی","دارایی‌ها","اتصال پیامک").forEach { label ->
            requireText("$label: $count")
        }
    }

    private fun openAccountReview(account:AccountEntity) {
        tapText(account.name)
        requireText("موجودی فعلی")
        tap(hasContentDescription("گزینه‌ها") and hasClickAction(),"گزینه‌ها")
        tapText("حذف")
        requireText("حذف حساب")
    }

    @Test fun actualAccountDeletionDoesNotOrphanReferencesOrSilentlyMoveWithoutReview()=runBlocking {
        val ctx=context();val db=openDb(ctx);val repository=TransactionRepository(ctx);val budgets=BudgetRepository(ctx)
        val device=UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        requireFresh(db,budgets)
        try {
            for(withMain in listOf(true,false)) {
                seed(db,budgets,withMain)
                checkExactBefore(repository.captureManualBackupV4(budgets))
                ActivityScenario.launch(MainActivity::class.java).use {
                    composeRule.waitUntil(20_000) {
                        ctx.getSharedPreferences("polino_finance_v1",Context.MODE_PRIVATE).getBoolean("sms_pattern_seeds_v1",false)
                    }
                    listOf("com.android.permissioncontroller","com.google.android.permissioncontroller","com.android.packageinstaller").forEach { pkg ->
                        device.findObject(By.res(pkg,"permission_deny_button"))?.click()
                    }
                    tapText("مدیریت")
                    requireText("مدیریت مالی")
                    tapText("حساب‌ها و کارت‌ها")
                    requireText("حساب‌ها و کارت‌های بانکی")
                    val before=repository.captureManualBackupV4(budgets)
                    assertValid(before)
                    assertEquals(withMain,before.legacy.primary.accounts.any{it.id=="main"})
                    marker("actual menu before delete withMain=$withMain, physical baseline valid")
                    openAccountReview(source)
                    requireText("این حساب وابستگی دارد؛ حذف نمی‌شود. ابتدا وابستگی‌ها را جداگانه بررسی کنید.")
                    requireDecisionCounts(1L)
                    composeRule.onAllNodes(hasText("تأیید حذف حساب") and hasClickAction()).assertCountEquals(0)
                    assertEquals("All seven dependent tables, sender links, provenance and budgets must remain exact",before,repository.captureManualBackupV4(budgets))
                    marker("actual blocked review withMain=$withMain; all seven dependency counts=1; exact V4 unchanged")
                    tapText("بستن")
                    composeRule.waitUntil(15_000){composeRule.onAllNodes(hasText("حذف حساب")).fetchSemanticsNodes().isEmpty()}
                    assertEquals(before,repository.captureManualBackupV4(budgets))
                    // Close only the actual detail sheet using the live Material3
                    // drag handle's user-facing accessibility Dismiss action.
                    // A device Back may collapse an expanded sheet before hiding it.
                    requireText("موجودی فعلی")
                    val dismissMatcher=SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsActions.Dismiss)
                    try {
                        composeRule.waitForIdle()
                        composeRule.waitUntil(15_000) {
                            composeRule.onAllNodes(dismissMatcher,useUnmergedTree=true).fetchSemanticsNodes().size==1 &&
                                runCatching { composeRule.onNode(dismissMatcher,useUnmergedTree=true).assertIsDisplayed() }.isSuccess
                        }
                        val handle=composeRule.onNode(dismissMatcher,useUnmergedTree=true).assertExists().assertIsDisplayed()
                        marker("actual live account detail accessibility dismiss; one action")
                        handle.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.Dismiss)
                        composeRule.waitUntil(15_000){composeRule.onAllNodes(hasText("موجودی فعلی")).fetchSemanticsNodes().isEmpty()}
                        requireText("حساب‌ها و کارت‌های بانکی")
                        composeRule.onNode(hasText("حساب‌ها و کارت‌های بانکی")).assertIsDisplayed()
                    } catch(e:Throwable) {
                        throw AssertionError("Actual account detail did not close via its displayed Dismiss action\n"+fixturePendingUiSnapshotForAccount(),e)
                    }
                    assertEquals("Closing account detail must preserve every physical row",before,repository.captureManualBackupV4(budgets))
                    marker("actual account detail dismissed; account list visible and exact V4 unchanged")
                    openAccountReview(empty)
                    requireText("این حساب هیچ وابستگی ثبت‌شده‌ای ندارد. فقط حساب حذف می‌شود.")
                    requireDecisionCounts(0L)
                    assertEquals(before,repository.captureManualBackupV4(budgets))
                    tapText("انصراف")
                    composeRule.waitUntil(15_000){composeRule.onAllNodes(hasText("حذف حساب")).fetchSemanticsNodes().isEmpty()}
                    assertEquals("Actual cancellation must not touch any row",before,repository.captureManualBackupV4(budgets))
                    marker("actual empty account canceled withMain=$withMain; physical exact baseline unchanged")
                    requireText("موجودی فعلی")
                    tap(hasContentDescription("گزینه‌ها") and hasClickAction(),"گزینه‌ها")
                    tapText("حذف")
                    requireText("این حساب هیچ وابستگی ثبت‌شده‌ای ندارد. فقط حساب حذف می‌شود.")
                    assertEquals(before,repository.captureManualBackupV4(budgets))
                    tapText("تأیید حذف حساب")
                    composeRule.waitUntil(15_000){
                        composeRule.onAllNodes(hasText("حذف حساب")).fetchSemanticsNodes().isEmpty() &&
                            composeRule.onAllNodes(hasText(empty.name)).fetchSemanticsNodes().isEmpty()
                    }
                    val after=repository.captureManualBackupV4(budgets)
                    val expected=before.copy(legacy=before.legacy.copy(primary=before.legacy.primary.copy(
                        accounts=before.legacy.primary.accounts.filterNot{it.id==empty.id})))
                    assertEquals("Only explicitly confirmed empty account may disappear",expected,after)
                    assertEquals(withMain,after.legacy.primary.accounts.any{it.id=="main"})
                    assertValid(after)
                    marker("actual confirmed empty deletion withMain=$withMain; exactly one account removed, all financial rows and V4 valid")
                }
                clearFixture(db,budgets)
                requireFresh(db,budgets)
            }
        } finally { clearFixture(db,budgets);db.close() }
    }

    @Test fun physicalAccountDeleteRollbackAndConcurrentReviewedSavePreserveExactRows()=runBlocking {
        val ctx=context();val db=openDb(ctx);val repository=TransactionRepository(ctx);val budgets=BudgetRepository(ctx)
        val peer=openDb(ctx)
        requireFresh(db,budgets)
        try {
            seed(db,budgets,true)
            val before=repository.captureManualBackupV4(budgets)
            assertValid(before)
            val blocked=repository.reviewAccountDeletion(source)
            assertEquals(AccountDeletionStatus.BLOCKED_DEPENDENCIES,blocked.status)
            assertEquals(AccountDeletionDependencies(1,1,1,1,1,1,1),blocked.dependencies)
            assertEquals(AccountDeletionStatus.STALE,repository.deleteReviewedAccount(blocked).status)
            assertEquals(AccountDeletionStatus.PROTECTED_MAIN,repository.reviewAccountDeletion(main).status)
            assertEquals(before,repository.captureManualBackupV4(budgets))
            val emptyReview=repository.reviewAccountDeletion(empty)
            assertEquals(AccountDeletionStatus.READY,emptyReview.status)
            assertEquals(AccountDeletionDependencies(0,0,0,0,0,0,0),emptyReview.dependencies)
            db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER fixture_abort_account_delete BEFORE DELETE ON accounts
                WHEN OLD.id = 'fixture-empty' BEGIN SELECT RAISE(ABORT,'synthetic late delete failure'); END""")
            try {
                assertEquals(AccountDeletionStatus.FAILED,repository.deleteReviewedAccount(emptyReview).status)
                val after=repository.captureManualBackupV4(budgets)
                assertEquals(before,after)
                marker("late synthetic trigger on reviewed empty account: FAILED, all 17 V4 table snapshots exact unchanged")
            } finally { db.openHelper.writableDatabase.execSQL("DROP TRIGGER fixture_abort_account_delete") }
            val freshReview=repository.reviewAccountDeletion(empty)
            assertEquals(AccountDeletionStatus.READY,freshReview.status)
            assertEquals(AccountDeletionStatus.DELETED,repository.deleteReviewedAccount(freshReview).status)
            val removed=repository.captureManualBackupV4(budgets)
            assertEquals(before.copy(legacy=before.legacy.copy(primary=before.legacy.primary.copy(
                accounts=before.legacy.primary.accounts.filterNot{it.id==empty.id}))),removed)
            assertValid(removed)
            marker("explicit fresh review after trigger removed exactly one empty account")

            val stale=AccountEntity("fixture-stale","Fixture stale account")
            db.accountDao().upsert(stale)
            val staleReview=repository.reviewAccountDeletion(stale)
            assertEquals(AccountDeletionStatus.READY,staleReview.status)
            peer.accountDao().upsert(stale.copy(name="Fixture renamed account"))
            val renamed=repository.captureManualBackupV4(budgets)
            assertEquals(AccountDeletionStatus.STALE,repository.deleteReviewedAccount(staleReview).status)
            assertEquals(renamed,repository.captureManualBackupV4(budgets))
            marker("same-ID rename after review rejected exact stale snapshot")

            // Seven independent dependency-arrival cases after a genuine READY
            // preview. Each authoritative in-transaction count must independently block.
            val kinds=listOf("transactions","goals","recurring","installments","debts","assets","smsSenders")
            for((i,kind) in kinds.withIndex()) {
                val acc=AccountEntity("fixture-arrival-$i","Fixture arrival $i")
                db.accountDao().upsert(acc)
                val review=repository.reviewAccountDeletion(acc)
                assertEquals(AccountDeletionStatus.READY,review.status)
                when(kind) {
                    "transactions" -> peer.transactionDao().insertPayment(TransactionEntity("fixture-arrival-tx","Fixture arrival",12L,false,category.name,now,acc.id,"",""))
                    "goals" -> peer.goalDao().upsert(GoalEntity("fixture-arrival-goal","Fixture arrival",22L,acc.id))
                    "recurring" -> peer.recurringDao().upsert(RecurringEntity("fixture-arrival-rec","Fixture arrival",33L,false,category.name,acc.id,1,"1405-01",null))
                    "installments" -> peer.installmentDao().upsert(InstallmentEntity("fixture-arrival-install","Fixture arrival",44L,2,0,null,22L,now,acc.id))
                    "debts" -> peer.debtDao().upsert(DebtEntity("fixture-arrival-debt","Fixture arrival",55L,false,false,acc.id))
                    "assets" -> peer.assetDao().upsert(AssetEntity("fixture-arrival-asset","Fixture arrival","طلا","گرم",1.0,12.0,13.0,acc.id))
                    "smsSenders" -> peer.accountSmsSenderDao().upsert(AccountSmsSenderEntity(acc.id,"FIXTURE-NEW-SENDER"))
                }
                val arrived=repository.captureManualBackupV4(budgets)
                val result=repository.deleteReviewedAccount(review)
                assertEquals(AccountDeletionStatus.BLOCKED_DEPENDENCIES,result.status)
                val expected=List(7){j->if(j==i)1L else 0L}
                assertEquals(AccountDeletionDependencies(expected[0],expected[1],expected[2],expected[3],expected[4],expected[5],expected[6]),result.dependencies)
                assertEquals(arrived,repository.captureManualBackupV4(budgets))
                assertValid(arrived)
                marker("late dependency=$kind blocked independently, exact raw V4 unchanged")
            }
            clearFixture(db,budgets)
            requireFresh(db,budgets)
            db.accountDao().upsert(reserve)
            val last=repository.captureManualBackupV4(budgets)
            assertEquals(AccountDeletionStatus.LAST_ACCOUNT,repository.reviewAccountDeletion(reserve).status)
            assertEquals(last,repository.captureManualBackupV4(budgets))
            assertTrue(last.legacy.primary.accounts.none{it.id=="main"})
            marker("last actual non-main account protected without creating main")
            db.withTransaction { db.accountDao().upsert(main);db.categoryDao().upsert(category) }

            repeat(8){ i ->
                val account=AccountEntity("fixture-race-$i","Fixture race $i")
                db.accountDao().upsert(account)
                val review=repository.reviewAccountDeletion(account)
                assertEquals(AccountDeletionStatus.READY,review.status)
                val row=MoneyTransaction("fixture-race-tx-$i","Fixture racing save",321L,false,category.name,now,account.id,"race note","race store")
                val ready=CompletableDeferred<Unit>()
                val outcome=coroutineScope {
                    val saver=async(Dispatchers.IO){ready.await();insertReviewedManualEntry(peer,ReviewedManualEntry(row,account,category))}
                    val deleter=async(Dispatchers.IO){ready.await();repository.deleteReviewedAccount(review)}
                    ready.complete(Unit)
                    saver.await() to deleter.await()
                }
                val current=repository.captureManualBackupV4(budgets)
                val primary=current.legacy.primary
                val saved=primary.transactions.singleOrNull{it.id==row.id}
                val kept=primary.accounts.any{it==account}
                when(outcome.first) {
                    ManualEntrySaveResult.APPLIED -> {
                        assertEquals(AccountDeletionStatus.BLOCKED_DEPENDENCIES,outcome.second.status)
                        assertTrue(kept)
                        assertEquals(row.toEntity(),saved)
                    }
                    ManualEntrySaveResult.ACCOUNT_STALE -> {
                        assertEquals(AccountDeletionStatus.DELETED,outcome.second.status)
                        assertFalse(kept)
                        assertNull(saved)
                    }
                    else -> fail("Unexpected guarded save result: ${outcome.first}")
                }
                assertValid(current)
                marker("race=$i; save=${outcome.first}; delete=${outcome.second.status}; sourceKept=$kept; physical exact V4 valid")
            }
        } finally { clearFixture(db,budgets);peer.close();db.close() }
    }
}
