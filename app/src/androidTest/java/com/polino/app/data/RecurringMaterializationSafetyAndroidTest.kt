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
import com.polino.app.dashboard.JalaliDate
import com.polino.app.dashboard.money
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/** Actual Home startup, late-marker rollback and durable recurring rows.
 * All records, budgets and triggers are disposable synthetic emulator fixtures. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class RecurringMaterializationSafetyAndroidTest {
    @get:Rule val composeRule = createEmptyComposeRule()
    private val acct=AccountEntity("fixture-recurring-account","Fixture recurring account")
    private val cat=CategoryEntity("Fixture recurring expense",false)
    private val unrelatedCat=CategoryEntity("Fixture untouched budget",false)
    private val ruleId="fixture-recurring-late-rule"
    private val ruleTitle="Fixture monthly recurring"
    private val day=13
    private val markerInsert="fixture_recurring_marker_insert_abort"
    private val markerUpdate="fixture_recurring_marker_update_abort"
    private fun marker(s:String) { android.util.Log.i("PolinoRecurringFixture",s) }
    private fun context():Context {
        assertTrue("Disposable debug emulator required",BuildConfig.DEBUG &&
            android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        return ApplicationProvider.getApplicationContext()
    }
    private fun openDb(ctx:Context)=Room.databaseBuilder(ctx,PolinoDatabase::class.java,"polino_db").build()
    private fun device()=UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private fun denyFixturePermissions() {
        listOf("com.android.permissioncontroller","com.google.android.permissioncontroller","com.android.packageinstaller").forEach { pkg ->
            device().findObject(By.res(pkg,"permission_deny_button"))?.click()
        }
    }
    private fun diagnostics():String=runCatching {
        val roots=composeRule.onAllNodes(isRoot(),useUnmergedTree=true)
        (0 until roots.fetchSemanticsNodes().size).joinToString("\n"){roots[it].printToString(20)}
    }.getOrDefault("Compose roots unavailable")
    private fun requireActualText(label:String) {
        try {
            val matcher=hasText(label)
            composeRule.waitForIdle()
            // Home has a lazy list. Reveal a real node, never an internal state.
            // Actual startup performs asynchronous Room reads. Bounded reveal
            // attempts continue only while the real marker is not composed.
            repeat(3) {
                if(composeRule.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()) {
                    try { composeRule.waitUntil(4000){composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()} }
                    catch(_:ComposeTimeoutException){}
                    if(composeRule.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()) {
                        val scrolls=composeRule.onAllNodes(hasScrollAction()).fetchSemanticsNodes().size
                        for(i in scrolls-1 downTo 0) {
                            try { composeRule.onAllNodes(hasScrollAction())[i].performScrollToNode(matcher) }
                            catch(_:AssertionError){}catch(_:IllegalStateException){}
                            if(composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty())break
                        }
                    }
                }
            }
            composeRule.waitUntil(8000){composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()}
            val node=composeRule.onAllNodes(matcher)[0].assertExists()
            try { node.performScrollTo() }catch(_:AssertionError){}catch(_:IllegalStateException){}
            node.assertIsDisplayed()
        }catch(e:Throwable){throw AssertionError("Actual Home marker unavailable: $label\n"+diagnostics(),e)}
    }
    private suspend fun requireFresh(db:PolinoDatabase,budgets:BudgetRepository) {
        val primary=snapshotPrimaryV3(db)
        assertTrue("Fresh physical synthetic primary required",CompleteBackupV3(primary,emptyList()).tableCounts().values.all{it==0})
        assertTrue(db.smsProvenanceDao().all().isEmpty())
        assertTrue(budgets.getAllBudgets().isEmpty())
    }
    private fun assertValid(data:CompleteBackupV4) {
        val checked=validateStandaloneV4(data)
        assertTrue("Synthetic V4 valid: ${checked.legacyIssues.map{it.table+":"+it.field}}",checked.valid)
        val encoded=encodeCompleteBackupV4(data)
        assertTrue(encoded is CompleteV3Result.Accepted)
        assertEquals(CompleteV3Result.Accepted(data),decodeCompleteBackupV4((encoded as CompleteV3Result.Accepted<String>).value))
    }
    private fun previous(ym:String):String {
        val parts=ym.split("-")
        val y=parts[0].toInt();val m=parts[1].toInt()
        return if(m==1) "%04d-12".format(Locale.US,y-1) else "%04d-%02d".format(Locale.US,y,m-1)
    }
    private fun date(ym:String,dayOfMonth:Int=day):Long {
        val parts=ym.split("-");return JalaliDate.jalaliToMillis(parts[0].toInt(),parts[1].toInt(),dayOfMonth)
    }
    private fun warmHome(ctx:Context,db:PolinoDatabase) {
        ActivityScenario.launch(MainActivity::class.java).use {
            denyFixturePermissions()
            requireActualText("پولینو")
            composeRule.waitUntil(20_000) {
                ctx.getSharedPreferences("polino_finance_v1",Context.MODE_PRIVATE).getBoolean("sms_pattern_seeds_v1",false) &&
                    runBlocking { db.accountDao().getAll().isNotEmpty() && db.categoryDao().getAll().isNotEmpty() }
            }
            composeRule.waitForIdle()
            marker("actual warm Home completed migration/default choices before synthetic seed")
        }
    }
    private suspend fun seed(db:PolinoDatabase,budgets:BudgetRepository,current:String):RecurringEntity {
        val rule=RecurringEntity(ruleId,ruleTitle,1200L,false,cat.name,acct.id,day,previous(current),null,true)
        db.withTransaction {
            db.accountDao().upsert(acct)
            db.categoryDao().upsert(cat)
            db.categoryDao().upsert(unrelatedCat)
            db.transactionDao().insertPayment(TransactionEntity("fixture-recurring-sentinel","Fixture untouched ledger",
                123L,false,unrelatedCat.name,date(current),acct.id,"untouched note","untouched store"))
            db.recurringDao().upsert(rule)
        }
        budgets.setBudget(current,unrelatedCat.name,1L)
        return rule
    }
    private fun installMarkerFailure(db:PolinoDatabase,current:String) {
        assertTrue(current.matches(Regex("[0-9]{4}-[0-9]{2}")))
        val sql=db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER $markerInsert BEFORE INSERT ON recurring WHEN NEW.id='$ruleId' AND NEW.lastAppliedYearMonth='$current' BEGIN SELECT RAISE(ABORT,'synthetic late recurring marker insert'); END")
        sql.execSQL("CREATE TRIGGER $markerUpdate BEFORE UPDATE OF lastAppliedYearMonth ON recurring WHEN NEW.id='$ruleId' AND NEW.lastAppliedYearMonth='$current' BEGIN SELECT RAISE(ABORT,'synthetic late recurring marker update'); END")
        marker("physical synthetic late recurring marker INSERT/UPDATE triggers installed")
    }
    private fun removeMarkerFailure(db:PolinoDatabase) {
        val sql=db.openHelper.writableDatabase
        sql.execSQL("DROP TRIGGER IF EXISTS $markerInsert")
        sql.execSQL("DROP TRIGGER IF EXISTS $markerUpdate")
    }
    private suspend fun cleanup(db:PolinoDatabase,budgets:BudgetRepository,current:String) {
        removeMarkerFailure(db)
        budgets.deleteBudget(current,unrelatedCat.name)
        // Only this test's verified initially empty disposable emulator.
        db.clearAllTables()
    }
    private suspend fun actualHomeSnapshot(repository:TransactionRepository,budgets:BudgetRepository,current:String,lateFailure:Boolean):CompleteBackupV4 {
        assertEquals("Fixture must not cross a calendar month during the test",current,JalaliDate.currentJalaliYearMonth())
        return ActivityScenario.launch(MainActivity::class.java).use {
            denyFixturePermissions()
            if(lateFailure) {
                requireActualText("بارگذاری اطلاعات ناموفق بود. دوباره تلاش کنید.")
                marker("actual Home reports late recurring marker failure")
            } else {
                // Budget state is read AFTER recurring processing in the actual
                // FinanceDashboard startup effect. This post-processing UI marker
                // proves completion even when the rule was already applied.
                requireActualText("⚠ هشدار بودجه ماه جاری")
                requireActualText("${unrelatedCat.name}: ${money(123L)} از ${money(1L)} تومان")
                marker("actual Home post-recurring budget marker visible")
                requireActualText(ruleTitle)
            }
            composeRule.waitForIdle()
            val snapshot=repository.captureManualBackupV4(budgets)
            assertValid(snapshot)
            snapshot
        }
    }
    private fun newRows(before:CompleteBackupV4,after:CompleteBackupV4):List<TransactionEntity> {
        val ids=before.legacy.primary.transactions.map{it.id}.toSet()
        return after.legacy.primary.transactions.filter{it.id !in ids}
    }
    private fun verifyApplied(before:CompleteBackupV4,after:CompleteBackupV4,rule:RecurringEntity,current:String,problems:MutableList<String>,stage:String) {
        val p=after.legacy.primary
        val rows=newRows(before,after)
        val expectedDates=listOf(date(previous(current)),date(current)).sorted()
        val actualDates=rows.map{it.dateMillis}.sorted()
        val markerRow=p.recurring.singleOrNull{it.id==rule.id}
        if(actualDates!=expectedDates) problems.add("$stage expected exactly 2 month rows dates=$expectedDates actual=$actualDates")
        if(rows.any{it.title!=rule.title || it.amount!=rule.amount || it.income!=rule.income ||
                it.category!=rule.category || it.accountId!=rule.accountId || it.note!="" || it.store!=""})
            problems.add("$stage mismatched generated financial fields")
        if(rows.map{it.id}.toSet().size!=rows.size || rows.any{it.id.isBlank()})problems.add("$stage ledger identity invalid")
        if(markerRow!=rule.copy(lastAppliedYearMonth=current))problems.add("$stage marker or rule changed unexpectedly")
        val beforeIds=before.legacy.primary.transactions.map{it.id}.toSet()
        val unchanged=after.copy(legacy=after.legacy.copy(primary=p.copy(
            transactions=p.transactions.filter{it.id in beforeIds},
            recurring=p.recurring.map{if(it.id==rule.id)rule else it})))
        if(unchanged!=before) problems.add("$stage unrelated ledger, V4 tables, provenance or budgets changed")
        marker("$stage physical new rows=${rows.size}; each month counts=${rows.groupingBy{it.dateMillis}.eachCount()}; marker=${markerRow?.lastAppliedYearMonth}; other raw snapshots equal=${unchanged==before}")
    }
    @Test fun actualLateMarkerFailureRollsBackThenFreshHomeDoesNotDuplicate()=runBlocking {
        val ctx=context();val db=openDb(ctx);val repository=TransactionRepository(ctx);val budgets=BudgetRepository(ctx)
        requireFresh(db,budgets)
        val current=JalaliDate.currentJalaliYearMonth()
        val problems=mutableListOf<String>()
        try {
            warmHome(ctx,db)
            val rule=seed(db,budgets,current)
            val before=repository.captureManualBackupV4(budgets)
            assertValid(before)
            installMarkerFailure(db,current)
            val failed=actualHomeSnapshot(repository,budgets,current,true)
            val failedRows=newRows(before,failed)
            marker("late failure physical new rows=${failedRows.size}; marker=${failed.legacy.primary.recurring.single{it.id==rule.id}.lastAppliedYearMonth}; exact baseline preserved=${failed==before}")
            if(failed!=before)problems.add("Late marker failure must roll back every month and preserve all raw V4 rows; new rows=${failedRows.size}")
            removeMarkerFailure(db)
            val retried=actualHomeSnapshot(repository,budgets,current,false)
            verifyApplied(before,retried,rule,current,problems,"fresh Home after removing synthetic trigger")
            val reopened=actualHomeSnapshot(repository,budgets,current,false)
            if(reopened!=retried)problems.add("Completed recurring rule must remain exactly unchanged on third actual Home")
            marker("third actual Home idempotent=${reopened==retried}; new physical rows from initial baseline=${newRows(before,reopened).size}")
            assertTrue(problems.joinToString("\n"),problems.isEmpty())
        } finally { cleanup(db,budgets,current);db.close() }
    }
    @Test fun actualNormalRecurringHomeAppliesEachDueMonthExactlyOnce()=runBlocking {
        val ctx=context();val db=openDb(ctx);val repository=TransactionRepository(ctx);val budgets=BudgetRepository(ctx)
        requireFresh(db,budgets)
        val current=JalaliDate.currentJalaliYearMonth()
        val problems=mutableListOf<String>()
        try {
            warmHome(ctx,db)
            val rule=seed(db,budgets,current)
            val before=repository.captureManualBackupV4(budgets)
            assertValid(before)
            val first=actualHomeSnapshot(repository,budgets,current,false)
            verifyApplied(before,first,rule,current,problems,"normal actual Home")
            val second=actualHomeSnapshot(repository,budgets,current,false)
            if(second!=first)problems.add("Normal recurring rule changed on second actual Home")
            marker("normal actual second Home idempotent=${second==first}; rows=${newRows(before,second).size}")
            assertTrue(problems.joinToString("\n"),problems.isEmpty())
        } finally { cleanup(db,budgets,current);db.close() }
    }
}