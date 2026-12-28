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

    @Test fun actualAccountDeletionDoesNotOrphanReferencesOrSilentlyMoveWithoutReview()=runBlocking {
        val ctx=context();val db=openDb(ctx);val repository=TransactionRepository(ctx);val budgets=BudgetRepository(ctx)
        val device=UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val problems=mutableListOf<String>()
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
                    tapText(source.name)
                    requireText("موجودی فعلی")
                    tap(hasContentDescription("گزینه‌ها") and hasClickAction(),"گزینه‌ها")
                    val before=repository.captureManualBackupV4(budgets)
                    checkExactBefore(before)
                    assertEquals(withMain,before.legacy.primary.accounts.any{it.id=="main"})
                    marker("actual menu before delete withMain=$withMain, physical baseline valid")
                    tapText("حذف")
                    // Wait for the actual old UI to close its detail sheet; no fake
                    // repository action. This diagnostic intentionally records the
                    // existing path before proposing a new review/blocked UI.
                    composeRule.waitUntil(15_000){
                        composeRule.onAllNodes(hasText("موجودی فعلی")).fetchSemanticsNodes().isEmpty()
                    }
                    val after=repository.captureManualBackupV4(budgets)
                    val p=after.legacy.primary
                    val dangling=orphans(p)
                    val validation=validateStandaloneV4(after)
                    val removed=p.accounts.none{it.id==source.id}
                    marker("actual delete completed withMain=$withMain; removed=$removed; orphans=$dangling; V4 valid=${validation.valid}; invalid refs=${validation.legacyIssues.map{it.table+":"+it.field}}")
                    marker("actual dependent targets: tx=${p.transactions.single{it.id=="fixture-delete-tx"}.accountId}; goal=${p.goals.single().accountId}; recurring=${p.recurring.single().accountId}; installment=${p.installments.single().accountId}; debt=${p.debts.single().accountId}; asset=${p.assets.single().accountId}; sourceSenderRetained=${p.accountSmsSenders.any{it.accountId==source.id}}; reserveSenderRetained=${p.accountSmsSenders.any{it.accountId==reserve.id}}; provenanceUnchanged=${before.provenance==after.provenance}")
                    assertEquals("Account provenance must not be changed by this action",before.provenance,after.provenance)
                    assertEquals(before.legacy.budgets,after.legacy.budgets)
                    assertEquals(before.legacy.primary.transactions.single{it.id=="fixture-reserve-tx"},p.transactions.single{it.id=="fixture-reserve-tx"})
                    assertEquals(withMain,p.accounts.any{it.id=="main"})
                    if(removed && before!=after) problems += "withMain=$withMain direct delete changed dependent data without review"
                    if(dangling.isNotEmpty()) problems += "withMain=$withMain orphans=$dangling"
                    if(!validation.valid) problems += "withMain=$withMain V4 invalid=${validation.legacyIssues.map{it.table+":"+it.field}}"
                }
                clearFixture(db,budgets)
                requireFresh(db,budgets)
            }
            assertTrue("Account deletion safety violations: $problems",problems.isEmpty())
        } finally { clearFixture(db,budgets);db.close() }
    }

    @Test fun physicalAccountDeleteRollbackAndConcurrentReviewedSavePreserveExactRows()=runBlocking {
        val ctx=context();val db=openDb(ctx);val repository=TransactionRepository(ctx);val budgets=BudgetRepository(ctx)
        val peer=openDb(ctx);val problems=mutableListOf<String>()
        requireFresh(db,budgets)
        try {
            seed(db,budgets,true)
            val before=repository.captureManualBackupV4(budgets)
            checkExactBefore(before)
            db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER fixture_abort_account_delete BEFORE DELETE ON accounts
                WHEN OLD.id = 'fixture-delete' BEGIN SELECT RAISE(ABORT,'synthetic late delete failure'); END""")
            try {
                val result=runCatching{repository.deleteAccount(source.id)}
                val after=repository.captureManualBackupV4(budgets)
                marker("late synthetic trigger outcome=${result.getOrNull()} threw=${result.isFailure}; exactSnapshotUnchanged=${before==after}")
                val b=before.legacy.primary;val a=after.legacy.primary
                marker("late trigger exact table equality: accounts=${b.accounts==a.accounts}; tx=${b.transactions==a.transactions}; goal=${b.goals==a.goals}; recurring=${b.recurring==a.recurring}; installment=${b.installments==a.installments}; debt=${b.debts==a.debts}; asset=${b.assets==a.assets}; sender=${b.accountSmsSenders==a.accountSmsSenders}")
                if(before!=after) problems += "late DELETE abort left partial dependent mutations"
                assertEquals(before.provenance,after.provenance)
                assertEquals(before.legacy.budgets,after.legacy.budgets)
            } finally { db.openHelper.writableDatabase.execSQL("DROP TRIGGER fixture_abort_account_delete") }
            clearFixture(db,budgets)
            requireFresh(db,budgets)
            db.withTransaction { db.accountDao().upsert(main);db.accountDao().upsert(reserve);db.categoryDao().upsert(category) }
            repeat(8){ i ->
                val account=AccountEntity("fixture-race-$i","Fixture race $i")
                db.accountDao().upsert(account)
                val row=MoneyTransaction("fixture-race-tx-$i","Fixture racing save",321L,false,category.name,now,account.id,"race note","race store")
                val ready=CompletableDeferred<Unit>()
                val outcome=coroutineScope {
                    val saver=async(Dispatchers.IO){ready.await();insertReviewedManualEntry(peer,ReviewedManualEntry(row,account,category))}
                    val deleter=async(Dispatchers.IO){ready.await();runCatching{repository.deleteAccount(account.id)}}
                    ready.complete(Unit)
                    saver.await() to deleter.await()
                }
                val current=repository.captureManualBackupV4(budgets)
                val p=current.legacy.primary
                val saved=p.transactions.singleOrNull{it.id==row.id}
                val dangling=orphans(p)
                marker("race=$i; save=${outcome.first}; delete=${outcome.second.getOrNull()}; found=${saved!=null}; orphans=$dangling")
                if(dangling.isNotEmpty()) problems += "race=$i orphan=$dangling"
                if(outcome.first==ManualEntrySaveResult.APPLIED) {
                    assertNotNull(saved)
                    assertEquals(row.toEntity(),saved!!.copy(accountId=row.accountId))
                } else assertNull(saved)
                assertTrue(outcome.first in setOf(ManualEntrySaveResult.APPLIED,ManualEntrySaveResult.ACCOUNT_STALE))
                val v=validateStandaloneV4(current)
                if(!v.valid) problems += "race=$i invalid V4"
            }
            assertTrue("Account delete physical violations: $problems",problems.isEmpty())
        } finally { clearFixture(db,budgets);peer.close();db.close() }
    }
}
