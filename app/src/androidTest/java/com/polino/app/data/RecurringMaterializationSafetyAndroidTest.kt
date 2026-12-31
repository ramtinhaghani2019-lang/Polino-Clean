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
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
import java.time.ZoneId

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
    // Always due when testing real wall-clock Home startup, even on day one.
    private val day=1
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
    private fun asOf(ym:String,dayOfMonth:Int=day)=RecurringAsOf(ym,dayOfMonth,ZoneId.systemDefault())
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
    @Test fun physicalRecurringBatchRollbackConcurrentClaimsBoundedCalendarAndStaleReferences()=runBlocking {
        val ctx=context();val db=openDb(ctx);val repository=TransactionRepository(ctx);val budgets=BudgetRepository(ctx)
        requireFresh(db,budgets)
        val current=JalaliDate.currentJalaliYearMonth()
        val lateLedger="fixture_recurring_second_month_abort"
        try {
            val rule=seed(db,budgets,current)
            val baseline=repository.captureManualBackupV4(budgets)
            assertValid(baseline)
            installMarkerFailure(db,current)
            assertEquals(RecurringMaterializationResult.Failed,repository.materializeDueRecurring(asOf(current)))
            assertEquals("Late marker trigger must roll back all actual rows",baseline,repository.captureManualBackupV4(budgets))
            removeMarkerFailure(db)
            marker("physical late marker rollback exact all raw V4")
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER $lateLedger BEFORE INSERT ON transactions WHEN NEW.title='$ruleTitle' AND NEW.dateMillis=${date(current)} BEGIN SELECT RAISE(ABORT,'synthetic second month insert'); END")
            assertEquals(RecurringMaterializationResult.Failed,repository.materializeDueRecurring(asOf(current)))
            assertEquals("Second monthly insert failure rolls back first",baseline,repository.captureManualBackupV4(budgets))
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER $lateLedger")
            marker("physical second monthly insert rollback exact all raw V4")
            assertEquals(RecurringMaterializationResult.Failed,materializeRecurringStartup(db,asOf(current)){"fixture-recurring-sentinel"})
            assertEquals("A generated ledger id conflict must never replace old ledger",baseline,repository.captureManualBackupV4(budgets))
            marker("physical deterministic UUID conflict ABORT leaves exact old ledger")
            
            // Independent real Room instances, same rule/current month, simultaneous start.
            val other=TransactionRepository(ctx)
            val start=CompletableDeferred<Unit>()
            val results=coroutineScope {
                val one=async(Dispatchers.IO){start.await();repository.materializeDueRecurring(asOf(current))}
                val two=async(Dispatchers.IO){start.await();other.materializeDueRecurring(asOf(current))}
                start.complete(Unit)
                listOf(one.await(),two.await())
            }
            assertTrue("Both concurrent claims must report a precise outcome: $results",results.all{it is RecurringMaterializationResult.Applied})
            assertEquals(listOf(0,2),results.map{(it as RecurringMaterializationResult.Applied).count}.sorted())
            val applied=repository.captureManualBackupV4(budgets)
            assertValid(applied)
            val problems=mutableListOf<String>()
            verifyApplied(baseline,applied,rule,current,problems,"physical concurrent startup batch")
            assertTrue(problems.joinToString("\n"),problems.isEmpty())
            assertEquals(RecurringMaterializationResult.Applied(0),other.materializeDueRecurring(asOf(current)))
            assertEquals(applied,repository.captureManualBackupV4(budgets))
            
            // A valid rule is still pending when each defective due row is encountered.
            // No silent partial success, no marker movement, no guessed account/category.
            val validPending=rule.copy(id="fixture-valid-pending",title="Fixture A valid pending")
            val invalid=rule.copy(id="fixture-invalid-due",title="Fixture Z invalid due")
            db.recurringDao().upsert(validPending)
            val cases=listOf(
                invalid.copy(startYearMonth="bad") to RecurringMaterializationBlock.INVALID_CALENDAR,
                invalid.copy(startYearMonth="1405-13") to RecurringMaterializationBlock.INVALID_CALENDAR,
                invalid.copy(lastAppliedYearMonth=previous(previous(current))) to RecurringMaterializationBlock.INVALID_CALENDAR,
                invalid.copy(startYearMonth="0001-01") to RecurringMaterializationBlock.TOO_MANY_MONTHS,
                invalid.copy(dayOfMonth=0) to RecurringMaterializationBlock.INVALID_RULE,
                invalid.copy(amount=0L) to RecurringMaterializationBlock.INVALID_RULE,
                invalid.copy(title=" ") to RecurringMaterializationBlock.INVALID_RULE,
                invalid.copy(accountId="fixture-no-such-account") to RecurringMaterializationBlock.ACCOUNT_MISSING,
                invalid.copy(category="fixture-no-such-category") to RecurringMaterializationBlock.CATEGORY_INVALID,
                invalid.copy(income=true) to RecurringMaterializationBlock.CATEGORY_INVALID
            )
            for((bad,reason) in cases) {
                db.recurringDao().upsert(bad)
                val beforeBad=repository.captureManualBackupV4(budgets)
                assertEquals(RecurringMaterializationResult.Blocked(reason),repository.materializeDueRecurring(asOf(current)))
                assertEquals("Blocked due rule must preserve all raw rows: $reason",beforeBad,repository.captureManualBackupV4(budgets))
                marker("physical blocked due rule $reason; entire batch untouched")
                db.recurringDao().deleteById(bad.id)
            }
            db.recurringDao().deleteById(validPending.id)
            assertEquals(applied,repository.captureManualBackupV4(budgets))
            assertEquals(RecurringMaterializationResult.Blocked(RecurringMaterializationBlock.INVALID_CALENDAR),
                repository.materializeDueRecurring(asOf("1405-00")))
            assertEquals(applied,repository.captureManualBackupV4(budgets))

            // A valid future month, completed current marker and disabled rule do not advance.
            val future=rule.copy(id="fixture-future-rule",startYearMonth=nextJalaliYearMonth(current))
            val disabled=rule.copy(id="fixture-disabled-rule",active=false,startYearMonth="bad")
            db.recurringDao().upsert(future);db.recurringDao().upsert(disabled)
            val noDue=repository.captureManualBackupV4(budgets)
            assertEquals(RecurringMaterializationResult.Applied(0),repository.materializeDueRecurring(asOf(current)))
            assertEquals(noDue,repository.captureManualBackupV4(budgets))
            db.recurringDao().deleteById(future.id);db.recurringDao().deleteById(disabled.id)
            assertEquals(applied,repository.captureManualBackupV4(budgets))

            // Exact Esfand leap-month and Farvardin clamp, no device date mutation.
            val clamp=rule.copy(id="fixture-clamp-rule",title="Fixture calendar clamp",dayOfMonth=31,startYearMonth="1403-12")
            db.recurringDao().upsert(clamp)
            val beforeClamp=repository.captureManualBackupV4(budgets)
            assertEquals(30,JalaliDate.daysInJalaliMonth(1403,12))
            assertEquals(RecurringMaterializationResult.Applied(2),repository.materializeDueRecurring(asOf("1404-01",31)))
            val afterClamp=repository.captureManualBackupV4(budgets)
            assertValid(afterClamp)
            val clampRows=newRows(beforeClamp,afterClamp)
            assertEquals(listOf(date("1403-12",30),date("1404-01",31)).sorted(),clampRows.map{it.dateMillis}.sorted())
            assertTrue(clampRows.all{it.title==clamp.title&&it.amount==clamp.amount&&it.accountId==clamp.accountId&&it.category==clamp.category&&!it.income})
            val clampPrimary=afterClamp.legacy.primary
            val origIds=beforeClamp.legacy.primary.transactions.map{it.id}.toSet()
            assertEquals(beforeClamp,afterClamp.copy(legacy=afterClamp.legacy.copy(primary=clampPrimary.copy(
                transactions=clampPrimary.transactions.filter{it.id in origIds},
                recurring=clampPrimary.recurring.map{if(it.id==clamp.id)clamp else it}))))
            assertEquals(clamp.copy(lastAppliedYearMonth="1404-01"),clampPrimary.recurring.single{it.id==clamp.id})
            marker("physical Esfand30/Farvardin31 exact rows, marker and unrelated raw V4")
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS $lateLedger")
            cleanup(db,budgets,current);db.close()
        }
    }


    @Test fun physicalExplicitDueDayKeepsEarlyLedgerAndMarkerExact()=runBlocking {
        val ctx=context(); val db=openDb(ctx); val repository=TransactionRepository(ctx); val budgets=BudgetRepository(ctx)
        requireFresh(db,budgets)
        val current="1404-01"
        try {
            val rule=seed(db,budgets,current).copy(dayOfMonth=31,startYearMonth=current)
            db.recurringDao().upsert(rule)
            val before=repository.captureManualBackupV4(budgets)
            assertValid(before)
            for (d in listOf(1,15,30)) {
                assertEquals(RecurringMaterializationResult.Applied(0),repository.materializeDueRecurring(asOf(current,d)))
                assertEquals("Early due date must not write ledger or marker",before,repository.captureManualBackupV4(budgets))
            }
            installMarkerFailure(db,current)
            assertEquals(RecurringMaterializationResult.Failed,repository.materializeDueRecurring(asOf(current,31)))
            assertEquals(before,repository.captureManualBackupV4(budgets))
            removeMarkerFailure(db)
            assertEquals(RecurringMaterializationResult.Applied(1),repository.materializeDueRecurring(asOf(current,31)))
            val after=repository.captureManualBackupV4(budgets)
            assertValid(after)
            val row=newRows(before,after).single()
            assertEquals(date(current,31),row.dateMillis)
            assertTrue(row.title==rule.title&&row.amount==rule.amount&&row.accountId==rule.accountId&&
                row.category==rule.category&&row.income==rule.income&&row.note==""&&row.store=="")
            val p=after.legacy.primary
            assertEquals(rule.copy(lastAppliedYearMonth=current),p.recurring.single{it.id==rule.id})
            val originalIds=before.legacy.primary.transactions.map{it.id}.toSet()
            assertEquals(before,after.copy(legacy=after.legacy.copy(primary=p.copy(
                transactions=p.transactions.filter{it.id in originalIds},
                recurring=p.recurring.map{if(it.id==rule.id)rule else it}))))
            val other=TransactionRepository(ctx)
            assertEquals(RecurringMaterializationResult.Applied(0),other.materializeDueRecurring(asOf(current,31)))
            assertEquals(after,other.captureManualBackupV4(budgets))
            marker("physical explicit recurring due day: early raw exact, late rollback exact, one due row, second repository idempotent")
        } finally { cleanup(db,budgets,current);db.close() }
    }

    @Test fun actualHomeAndManagementExcludeNotYetDueRuleFromBalance()=runBlocking {
        val ctx=context(); val db=openDb(ctx); val repository=TransactionRepository(ctx); val budgets=BudgetRepository(ctx)
        requireFresh(db,budgets)
        val observation=RecurringAsOf.capture()
        val current=observation.yearMonth
        val month=parseRecurringMonth(current)!!
        val lastDay=JalaliDate.daysInJalaliMonth(month.year,month.month)
        val sameMonthFuture=observation.dayOfMonth<lastDay
        try {
            warmHome(ctx,db)
            val due=seed(db,budgets,current).copy(startYearMonth=current,dayOfMonth=observation.dayOfMonth)
            val future=due.copy(id="fixture-later-day",title="Fixture not due yet",amount=7300L,
                startYearMonth=if(sameMonthFuture)current else nextJalaliYearMonth(current),
                dayOfMonth=if(sameMonthFuture)observation.dayOfMonth+1 else 1)
            db.recurringDao().upsert(due);db.recurringDao().upsert(future)
            val before=repository.captureManualBackupV4(budgets)
            assertValid(before)
            // Test the real app without changing the emulator date or any setting.
            // On the last day only next-month exclusion is possible in the actual UI;
            // explicit fixed-date physical test above always covers within-month exclusion.
            assertEquals(observation,RecurringAsOf.capture())
            ActivityScenario.launch(MainActivity::class.java).use {
                denyFixturePermissions()
                requireActualText("⚠ هشدار بودجه ماه جاری")
                requireActualText("${unrelatedCat.name}: ${money(123L)} از ${money(1L)} تومان")
                requireActualText(money(-1323L).removeSuffix(" تومان"))
                val mid=repository.captureManualBackupV4(budgets)
                assertValid(mid)
                val row=newRows(before,mid).single()
                assertTrue(row.title==due.title&&row.amount==due.amount&&row.dateMillis==date(current,due.dayOfMonth))
                val primary=mid.legacy.primary
                assertEquals(due.copy(lastAppliedYearMonth=current),primary.recurring.single{it.id==due.id})
                assertEquals(future,primary.recurring.single{it.id==future.id})
                val originalIds=before.legacy.primary.transactions.map{it.id}.toSet()
                assertEquals(before,mid.copy(legacy=mid.legacy.copy(primary=primary.copy(
                    transactions=primary.transactions.filter{it.id in originalIds},
                    recurring=primary.recurring.map{if(it.id==due.id)due else it}))))
                marker("actual Home displayed exact balance -1323 and raw future rule untouched; sameMonthFuture=$sameMonthFuture")
                // Both R02 native runs stayed on Home after the quick-tile tap.
                // Use the actual persistent Management bottom navigation tab:
                // exact matching label + click action; visible, enabled, unique.
                val managementTab=hasText("مدیریت") and hasClickAction()
                composeRule.waitUntil(8000){composeRule.onAllNodes(managementTab).fetchSemanticsNodes().size==1}
                val tab=composeRule.onNode(managementTab)
                tab.assertIsDisplayed().assertIsEnabled().assertIsNotSelected().performClick()
                composeRule.waitForIdle()
                composeRule.onNode(managementTab).assertIsSelected()
                requireActualText("مدیریت مالی")
                requireActualText("مجموع مانده نقدی")
                requireActualText(money(-1323L))
                assertEquals(mid,repository.captureManualBackupV4(budgets))
                assertEquals(observation,RecurringAsOf.capture())
                marker("actual Home and management exact balance -1323; future untouched; sameMonthFuture=$sameMonthFuture")
            }
        } finally { cleanup(db,budgets,current);db.close() }
    }

    @Test fun physicalMultipleDueDaysSeparateAccountsAndRunCap()=runBlocking {
        val ctx=context(); val db=openDb(ctx); val repository=TransactionRepository(ctx); val budgets=BudgetRepository(ctx)
        requireFresh(db,budgets)
        val current="1404-01"
        try {
            val first=seed(db,budgets,current).copy(dayOfMonth=10,startYearMonth=current)
            val secondAccount=AccountEntity("fixture-recurring-account-two","Fixture second recurring account")
            db.accountDao().upsert(secondAccount)
            val second=first.copy(id="fixture-recurring-late-two",title="Fixture second due",
                amount=2300L,accountId=secondAccount.id,dayOfMonth=20)
            db.recurringDao().upsert(first); db.recurringDao().upsert(second)
            val before=repository.captureManualBackupV4(budgets)
            assertValid(before)
            assertEquals(RecurringMaterializationResult.Applied(0),repository.materializeDueRecurring(asOf(current,9)))
            assertEquals(before,repository.captureManualBackupV4(budgets))
            assertEquals(RecurringMaterializationResult.Applied(1),repository.materializeDueRecurring(asOf(current,10)))
            val middle=repository.captureManualBackupV4(budgets)
            assertValid(middle)
            val one=newRows(before,middle).single()
            assertTrue(one.title==first.title&&one.accountId==first.accountId&&one.amount==first.amount&&one.dateMillis==date(current,10))
            assertEquals(first.copy(lastAppliedYearMonth=current),middle.legacy.primary.recurring.single{it.id==first.id})
            assertEquals(second,middle.legacy.primary.recurring.single{it.id==second.id})
            val other=TransactionRepository(ctx)
            val start=CompletableDeferred<Unit>()
            val results=coroutineScope {
                val early=async(Dispatchers.IO){start.await(); repository.materializeDueRecurring(asOf(current,19))}
                val due=async(Dispatchers.IO){start.await(); other.materializeDueRecurring(asOf(current,20))}
                start.complete(Unit); listOf(early.await(),due.await())
            }
            assertEquals(listOf(RecurringMaterializationResult.Applied(0),RecurringMaterializationResult.Applied(1)),results)
            val after=repository.captureManualBackupV4(budgets)
            assertValid(after)
            val two=newRows(middle,after).single()
            assertTrue(two.title==second.title&&two.accountId==second.accountId&&two.amount==second.amount&&two.dateMillis==date(current,20))
            val primary=after.legacy.primary
            assertEquals(first.copy(lastAppliedYearMonth=current),primary.recurring.single{it.id==first.id})
            assertEquals(second.copy(lastAppliedYearMonth=current),primary.recurring.single{it.id==second.id})
            val originalIds=before.legacy.primary.transactions.map{it.id}.toSet()
            assertEquals(before,after.copy(legacy=after.legacy.copy(primary=primary.copy(
                transactions=primary.transactions.filter{it.id in originalIds},
                recurring=primary.recurring.map{when(it.id){first.id->first;second.id->second;else->it}}))))
            for(i in 0 until 9) db.recurringDao().upsert(first.copy(id="fixture-cap-$i",
                title="Fixture cap $i",startYearMonth="1304-01",dayOfMonth=31))
            val capped=repository.captureManualBackupV4(budgets)
            // Every individual rule has exactly 1200 due months; the aggregate 10800
            // must block before any physical write, including marker updates.
            assertEquals(RecurringMaterializationResult.Blocked(RecurringMaterializationBlock.TOO_MANY_MONTHS),
                repository.materializeDueRecurring(asOf(current,30)))
            assertEquals(capped,repository.captureManualBackupV4(budgets))
            marker("physical multi-rule day separation, concurrent early/due claim, aggregate cap and raw snapshots exact")
        } finally { cleanup(db,budgets,current);db.close() }
    }

    @Test fun actualMissingRecurringReferencesNeverBootstrapAndBlockBatch()=runBlocking {
        val ctx=context();val db=openDb(ctx);val repository=TransactionRepository(ctx);val budgets=BudgetRepository(ctx)
        requireFresh(db,budgets)
        val current=JalaliDate.currentJalaliYearMonth()
        try {
            warmHome(ctx,db)
            // Default choices on the actual fresh Home are still available.
            assertTrue(db.accountDao().getAll().any{it.id=="main"})
            assertTrue(db.categoryDao().getAll().any{it.name==FALLBACK_CATEGORY})
            db.categoryDao().upsert(cat)
            val missingMain=RecurringEntity(ruleId,ruleTitle,1200L,false,cat.name,"main",day,previous(current),null,true)
            db.recurringDao().upsert(missingMain)
            db.accountDao().getAll().forEach{db.accountDao().deleteById(it.id)}
            assertTrue(db.accountDao().getAll().isEmpty())
            val beforeAccount=repository.captureManualBackupV4(budgets)
            // This intentionally malformed synthetic fixture is not a valid V4;
            // it must remain exact instead of being silently "repaired".
            ActivityScenario.launch(MainActivity::class.java).use {
                denyFixturePermissions()
                requireActualText(RecurringMaterializationBlock.ACCOUNT_MISSING.message)
                assertTrue(db.accountDao().getAll().isEmpty())
                assertEquals(beforeAccount,repository.captureManualBackupV4(budgets))
                marker("actual stale main due rule visibly blocked; empty account table and raw V4 unchanged")
            }
            db.recurringDao().deleteById(missingMain.id)
            db.accountDao().upsert(acct)
            db.categoryDao().getAll().forEach{db.categoryDao().deleteByName(it.name)}
            assertTrue(db.categoryDao().getAll().isEmpty())
            val missingCategory=missingMain.copy(accountId=acct.id,category=FALLBACK_CATEGORY)
            db.recurringDao().upsert(missingCategory)
            val beforeCategory=repository.captureManualBackupV4(budgets)
            ActivityScenario.launch(MainActivity::class.java).use {
                denyFixturePermissions()
                requireActualText(RecurringMaterializationBlock.CATEGORY_INVALID.message)
                assertTrue(db.categoryDao().getAll().isEmpty())
                assertEquals(beforeCategory,repository.captureManualBackupV4(budgets))
                marker("actual stale fallback category due rule visibly blocked; no default categories seeded")
            }
            db.recurringDao().deleteById(missingCategory.id)
            db.accountDao().deleteById(acct.id)
            db.recurringDao().upsert(missingMain.copy(id="fixture-future-no-seed",startYearMonth=nextJalaliYearMonth(current)))
            db.recurringDao().upsert(missingMain.copy(id="fixture-inactive-no-seed",active=false,startYearMonth="bad"))
            // An unrelated synthetic historical orphan and budget make the actual
            // post-recurring budget marker visible without populating empty
            // account/category tables. None of these damaged records may be edited.
            db.transactionDao().insertPayment(TransactionEntity("fixture-recurring-sentinel","Fixture untouched ledger",
                123L,false,unrelatedCat.name,date(current),"main","untouched note","untouched store"))
            budgets.setBudget(current,unrelatedCat.name,1L)
            val beforeNoDue=repository.captureManualBackupV4(budgets)
            ActivityScenario.launch(MainActivity::class.java).use {
                denyFixturePermissions()
                requireActualText("⚠ هشدار بودجه ماه جاری")
                requireActualText("${unrelatedCat.name}: ${money(123L)} از ${money(1L)} تومان")
                assertTrue(db.accountDao().getAll().isEmpty())
                assertTrue(db.categoryDao().getAll().isEmpty())
                assertEquals(beforeNoDue,repository.captureManualBackupV4(budgets))
                marker("actual future/inactive rules complete no-due startup; empty choices, marker, historical orphan and raw V4 unchanged")
            }
        } finally { cleanup(db,budgets,current);db.close() }
    }

}