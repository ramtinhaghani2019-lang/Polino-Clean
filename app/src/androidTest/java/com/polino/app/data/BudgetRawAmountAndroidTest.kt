package com.polino.app.data

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.SemanticsNode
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
import androidx.test.uiautomator.StaleObjectException
import com.polino.app.BuildConfig
import com.polino.app.MainActivity
import com.polino.app.dashboard.JalaliDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/** Diagnostic only: two real budget forms, exact visible raw input and
 * durable independent Room/V4 comparison. Synthetic disposable emulator. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class BudgetRawAmountAndroidTest {
    @get:Rule val composeRule=createEmptyComposeRule()
    private val account=AccountEntity("fixture-budget-account","Fixture Budget Account")
    private val existing=CategoryEntity("Fixture Budget Existing",false)
    private val decimalNew=CategoryEntity("Fixture Budget New Decimal",false)
    private val validNew=CategoryEntity("Fixture Budget New Valid",false)
    private val sentinelCategory=CategoryEntity("Fixture Budget Sentinel",false)
    private val categories=listOf(existing,decimalNew,validNew,sentinelCategory)
    private val stamp=System.currentTimeMillis()
    private val ym=JalaliDate.currentJalaliYearMonth()
    private val previousMonth=JalaliDate.previousJalaliYearMonth(ym)
    private val source=TransactionEntity("fixture-budget-source","Fixture budget untouched ledger",88L,false,existing.name,stamp,account.id,"keep raw note","keep raw store")
    private val sentinel=TransactionEntity("fixture-budget-sentinel","Fixture budget other ledger",17L,false,sentinelCategory.name,stamp-1000L,account.id,"untouched note","untouched store")
    private fun context():Context {
        assertTrue("Disposable debug emulator required",BuildConfig.DEBUG&&android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        return ApplicationProvider.getApplicationContext()
    }
    private fun openDb(ctx:Context)=Room.databaseBuilder(ctx,PolinoDatabase::class.java,"polino_db").build()
    private fun device()=UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private fun marker(s:String){android.util.Log.i("PolinoBudgetRawFixture",s)}
    private suspend fun requireFresh(db:PolinoDatabase,budgets:BudgetRepository) {
        assertTrue("Fresh physical synthetic primary required",CompleteBackupV3(snapshotPrimaryV3(db),emptyList()).tableCounts().values.all{it==0})
        assertTrue(db.smsProvenanceDao().all().isEmpty())
        assertTrue(budgets.getAllBudgets().isEmpty())
    }
    private suspend fun seed(db:PolinoDatabase,budgets:BudgetRepository) {
        db.withTransaction {
            db.accountDao().upsert(account);categories.forEach{db.categoryDao().upsert(it)}
            db.transactionDao().insertPayment(source);db.transactionDao().insertPayment(sentinel)
        }
        budgets.setBudget(ym,existing.name,789L)
        budgets.setBudget(ym,sentinelCategory.name,4321L)
        budgets.setBudget(previousMonth,existing.name,9876L)
        val config=context().resources.configuration
        marker("actual narrow disposable viewport ${device().displayWidth}x${device().displayHeight} px; dp ${config.screenWidthDp}x${config.screenHeightDp}; dpi ${config.densityDpi}")
        assertTrue(config.screenWidthDp<=360)
    }
    private fun assertValid(data:CompleteBackupV4) {
        val checked=validateStandaloneV4(data)
        assertTrue("Synthetic V4 valid: ${checked.legacyIssues.map{it.table+":"+it.field}}",checked.valid)
        val encoded=encodeCompleteBackupV4(data)
        assertTrue(encoded is CompleteV3Result.Accepted)
        assertEquals(CompleteV3Result.Accepted(data),decodeCompleteBackupV4((encoded as CompleteV3Result.Accepted<String>).value))
    }
    private fun diagnostics(label:String):String {
        val tree=runCatching {
            val roots=composeRule.onAllNodes(isRoot(),useUnmergedTree=true)
            (0 until roots.fetchSemanticsNodes().size).joinToString("\n"){roots[it].printToString(20)}
        }.getOrDefault("Compose roots unavailable")
        val hierarchy=runCatching {
            val out=ByteArrayOutputStream();device().dumpWindowHierarchy(out);out.toString("UTF-8").take(26000)
        }.getOrDefault("Device hierarchy unavailable")
        return "Actual control unavailable: $label\n$tree\n$hierarchy"
    }
    private fun locate(matcher:SemanticsMatcher,label:String,unmerged:Boolean=false):SemanticsNodeInteraction {
        try {
            composeRule.waitForIdle()
            if(composeRule.onAllNodes(matcher,useUnmergedTree=unmerged).fetchSemanticsNodes().isEmpty()) {
                try{composeRule.waitUntil(4000){composeRule.onAllNodes(matcher,useUnmergedTree=unmerged).fetchSemanticsNodes().isNotEmpty()}}catch(_:ComposeTimeoutException){}
                if(composeRule.onAllNodes(matcher,useUnmergedTree=unmerged).fetchSemanticsNodes().isEmpty()) {
                    val n=composeRule.onAllNodes(hasScrollAction(),useUnmergedTree=unmerged).fetchSemanticsNodes().size
                    for(i in n-1 downTo 0) {
                        try{composeRule.onAllNodes(hasScrollAction(),useUnmergedTree=unmerged)[i].performScrollToNode(matcher)}
                        catch(_:AssertionError){}catch(_:IllegalStateException){}
                        if(composeRule.onAllNodes(matcher,useUnmergedTree=unmerged).fetchSemanticsNodes().isNotEmpty())break
                    }
                }
            }
            composeRule.waitUntil(15000){composeRule.onAllNodes(matcher,useUnmergedTree=unmerged).fetchSemanticsNodes().size==1}
            val node=composeRule.onNode(matcher,useUnmergedTree=unmerged).assertExists()
            if(runCatching{node.assertIsDisplayed()}.isFailure) {
                try{node.performScrollTo()}catch(_:AssertionError){}catch(_:IllegalStateException){}
            }
            return node.assertIsDisplayed()
        }catch(e:Throwable){throw AssertionError(diagnostics(label),e)}
    }
    private fun tap(label:String) {
        marker("actual displayed tap: $label")
        locate(hasText(label) and hasClickAction(),label).assertIsEnabled().performClick();composeRule.waitForIdle()
    }
    private fun tapDesc(label:String) {
        marker("actual displayed tap description: $label")
        locate(hasContentDescription(label) and hasClickAction(),label).assertIsEnabled().performClick();composeRule.waitForIdle()
    }
    private fun requireText(label:String)=locate(hasText(label),label)
    private fun startup() {
        listOf("com.android.permissioncontroller","com.google.android.permissioncontroller","com.android.packageinstaller").forEach{pkg->
            device().findObject(By.res(pkg,"permission_deny_button"))?.click()
        }
        locate(hasContentDescription("لوگوی پولینو"),"actual unique Home logo")
    }
    private fun observeIme():String {
        var unknown=false
        for(pkg in listOf("com.google.android.inputmethod.latin","com.android.inputmethod.latin")){
            try {
                for(node in device().findObjects(By.pkg(pkg))){
                    try{val b=node.visibleBounds;if(b.width()>0&&b.height()>0)return "VISIBLE"}catch(_:StaleObjectException){unknown=true}
                }
            }catch(_:StaleObjectException){unknown=true}
        }
        return if(unknown)"UNKNOWN" else "ABSENT"
    }
    private fun hideImeAfterEdit() {
        if(observeIme()!="VISIBLE")try{composeRule.waitUntil(5000){observeIme()=="VISIBLE"}}catch(_:ComposeTimeoutException){}
        var ime=observeIme()
        if(ime=="UNKNOWN")composeRule.waitUntil(5000){ime=observeIme();ime!="UNKNOWN"}
        if(ime=="VISIBLE"){
            marker("actual IME visible; one observed Back")
            val injected=device().pressKeyCode(android.view.KeyEvent.KEYCODE_BACK)
            composeRule.waitUntil(10000){observeIme()=="ABSENT"}
            assertTrue(injected)
        }else assertEquals("ABSENT",ime)
        composeRule.waitForIdle()
    }

    private fun modal()=hasAnyAncestor(isDialog())
    private fun modalTap(text:String) {
        marker("actual modal tap: $text")
        locate(hasText(text) and hasClickAction() and modal(),text).assertIsEnabled().performClick()
        composeRule.waitForIdle()
    }
    private fun openReportsBudget(category:String) {
        startup();tap("گزارش‌ها");requireText("گزارش و بودجه")
        tap("تعیین بودجه")
        // The real current dropdown initially displays one actual category;
        // explicitly open and select the reviewed fixture category each time.
        val possible=categories.map{it.name}+"انتخاب دسته‌بندی"
        val current=possible.map{hasText(it)}.reduce{a,b->a or b} and hasClickAction() and modal()
        val currentButton=locate(current,"actual Reports category dropdown")
        marker("actual Reports dropdown opened")
        currentButton.assertIsEnabled().performClick();composeRule.waitForIdle()
        locate(hasText(category) and hasClickAction() and hasAnyAncestor(isPopup()),"actual popup $category")
            .assertIsEnabled().performClick()
        composeRule.waitForIdle()
        locate(hasText(category) and hasClickAction() and modal(),"actual selected Reports $category")
    }
    private fun openSmartBudget(category:String) {
        startup();tap("مدیریت");requireText("مدیریت مالی")
        tap("بودجه‌بندی هوشمند");requireText("بودجه‌بندی هوشمند")
        tap("+ بودجه جدید برای ${JalaliDate.jalaliMonthDisplay(ym)}")
        modalTap("انتخاب دسته‌بندی")
        modalTap(category)
        locate(hasText(category) and hasClickAction() and modal(),"actual selected SmartBudget $category")
    }
    private fun verifySameSelectedCategory(smart:Boolean,category:String) {
        val match=hasText(category) and hasClickAction() and modal()
        val current=composeRule.onAllNodes(match).fetchSemanticsNodes()
        if(smart&&(current.size!=1||runCatching{composeRule.onNode(match).assertIsDisplayed()}.isFailure)){
            val list=SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and modal()
            val nodes=composeRule.onAllNodes(list,useUnmergedTree=true).fetchSemanticsNodes()
            assertEquals("Unique actual live SmartBudget category list",1,nodes.size)
            marker("actual SmartBudget bounded reveal selected category index=2 listId=${nodes.single().id}")
            composeRule.onNode(list,useUnmergedTree=true).assertIsDisplayed().performScrollToIndex(2)
        }
        locate(match,"actual same reviewed budget category $category").assertIsDisplayed()
        marker("actual same mounted selected category verified: $category")
    }
    private fun amountMatcher():SemanticsMatcher=hasSetTextAction() and modal()
    private fun requireAmountLabel(smart:Boolean) {
        val label=if(smart)"سقف بودجه ماهانه (تومان)" else "سقف بودجه به تومان"
        locate(hasText(label) and modal(),"actual budget label $label",true)
    }

    private fun revealSmartAmountIfNeeded() {
        val matcher=amountMatcher()
        val current=composeRule.onAllNodes(matcher,useUnmergedTree=true).fetchSemanticsNodes()
        if(current.size==1&&runCatching{composeRule.onNode(matcher,useUnmergedTree=true).assertIsDisplayed()}.isSuccess)return
        val list=SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and modal()
        val nodes=composeRule.onAllNodes(list,useUnmergedTree=true).fetchSemanticsNodes()
        assertEquals("Unique actual live SmartBudget modal list",1,nodes.size)
        marker("actual SmartBudget bounded reveal amount index=4 listId=${nodes.single().id}")
        composeRule.onNode(list,useUnmergedTree=true).assertIsDisplayed().performScrollToIndex(4)
        composeRule.waitUntil(15000){composeRule.onAllNodes(matcher,useUnmergedTree=true).fetchSemanticsNodes().size==1}
        composeRule.onNode(matcher,useUnmergedTree=true).assertIsDisplayed()
    }
    private fun readRaw(smart:Boolean):String {
        if(smart)revealSmartAmountIfNeeded()
        val node=locate(amountMatcher(),"actual budget raw amount",true).fetchSemanticsNode()
        return node.config.getOrNull(SemanticsProperties.EditableText)?.text ?: throw AssertionError(diagnostics("actual raw budget value"))
    }
    private fun attemptRaw(smart:Boolean,value:String):String {
        if(smart)revealSmartAmountIfNeeded()
        requireAmountLabel(smart)
        val initial=locate(amountMatcher(),"actual budget editable",true).fetchSemanticsNode()
        val captured=SemanticsMatcher("actual budget editable id=${initial.id}"){it.id==initial.id}
        val live=composeRule.onNode(captured,useUnmergedTree=true).assertIsDisplayed()
        val before=initial.config.getOrNull(SemanticsProperties.EditableText)?.text
        // One exact actual SetText, never pre-normalize or write through Room.
        live.performTextReplacement(value);composeRule.waitForIdle()
        val pre=live.fetchSemanticsNode()
        assertEquals(initial.id,pre.id)
        marker("actual pre-Back budget id=${pre.id} attempted='$value' displayed='${pre.config.getOrNull(SemanticsProperties.EditableText)?.text}'")
        hideImeAfterEdit()
        val after=locate(captured,"same actual budget editable after Back",true).fetchSemanticsNode()
        assertEquals(initial.id,after.id)
        val raw=after.config.getOrNull(SemanticsProperties.EditableText)?.text?:throw AssertionError(diagnostics("actual edited budget"))
        marker("actual budget raw before='$before'; attempted='$value'; displayed='$raw'; id=${after.id}")
        return raw
    }
    private fun awaitOutcome():Boolean {
        try {
            composeRule.waitUntil(20000) {
                composeRule.onAllNodes(isDialog(),useUnmergedTree=true).fetchSemanticsNodes().isEmpty() ||
                    composeRule.onAllNodes(hasText("مبلغ معتبر وارد کنید.") and modal()).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            val dismissed=composeRule.onAllNodes(isDialog(),useUnmergedTree=true).fetchSemanticsNodes().isEmpty()
            if(!dismissed)
                locate(hasText("مبلغ معتبر وارد کنید.") and modal(),"actual budget validation").assertIsDisplayed()
            marker("actual budget Save terminal dismissed=$dismissed")
            return dismissed
        }catch(e:Throwable){throw AssertionError(diagnostics("actual budget Save result"),e)}
    }
    private fun sameKey(row:BudgetEntity,category:String)=row.yearMonth==ym && row.category==category
    private fun withBudgets(snapshot:CompleteBackupV4,rows:List<BudgetEntity>)=
        snapshot.copy(legacy=snapshot.legacy.copy(budgets=rows.sortedWith(compareBy({it.yearMonth},{it.category}))))
    private fun assertOnlyReviewedBudgetMayChange(before:CompleteBackupV4,after:CompleteBackupV4,category:String) {
        val restored=after.legacy.budgets.filterNot{sameKey(it,category)}+
            before.legacy.budgets.filter{sameKey(it,category)}
        assertEquals("Every unrelated ledger, budget, table and provenance record preserved",before,withBudgets(after,restored))
        assertValid(after)
    }
    private data class Attempt(val category:String,val raw:String,val expected:Long?)
    private suspend fun auditActualRoute(smart:Boolean) {
        val ctx=context();val db=openDb(ctx);val repository=TransactionRepository(ctx);val budgets=BudgetRepository(ctx)
        requireFresh(db,budgets)
        val problems=mutableListOf<String>()
        val cases=listOf(
            Attempt(existing.name,"-100",null),Attempt(decimalNew.name,"1.5",null),
            Attempt(existing.name,"+2",null),Attempt(existing.name,"1,000",null),
            Attempt(existing.name," ",null),Attempt(existing.name,"x",null),
            Attempt(existing.name,"0",null),Attempt(existing.name,"9223372036854775808",null),
            Attempt(existing.name,"۱۲۳۴۵",12345L),Attempt(validNew.name,"٢٣٤٥٦",23456L),
            Attempt(existing.name,"9223372036854775807",Long.MAX_VALUE))
        try {
            seed(db,budgets)
            for(case in cases){
                ActivityScenario.launch(MainActivity::class.java).use {
                    if(smart)openSmartBudget(case.category) else openReportsBudget(case.category)
                    val before=repository.captureManualBackupV4(budgets);assertValid(before)
                    val old=before.legacy.budgets.singleOrNull{sameKey(it,case.category)}
                    // First invalid overwrite and distinct new budget controls
                    // start in truly different physical states.
                    if(case.raw=="-100")assertEquals(789L,old?.limitAmount)
                    if(case.category==decimalNew.name||case.category==validNew.name)assertNull(old)
                    val raw=attemptRaw(smart,case.raw)
                    modalTap("ذخیره")
                    val dismissed=awaitOutcome()
                    val after=repository.captureManualBackupV4(budgets)
                    val actual=after.legacy.budgets.singleOrNull{sameKey(it,case.category)}
                    marker("actual ${if(smart)"SmartBudget" else "Reports"} reviewed category='${case.category}' month=$ym attempted='${case.raw}' displayed='$raw'; physical before=${old?.limitAmount} after=${actual?.limitAmount}; exact V4 unchanged=${after==before}")
                    assertOnlyReviewedBudgetMayChange(before,after,case.category)
                    if(case.expected==null){
                        if(raw!=case.raw)problems.add("attempted '${case.raw}' became '$raw'")
                        if(after!=before)problems.add("invalid '${case.raw}' committed reviewed key from ${old?.limitAmount} to ${actual?.limitAmount}")
                        if(dismissed)problems.add("invalid '${case.raw}' dismissed form")
                        else {
                            val retained=readRaw(smart)
                            if(retained!=case.raw)problems.add("invalid retained raw '${case.raw}' became '$retained'")
                            if(case.raw=="-100"){
                                // Validation did not close or replace the actual form.
                                // Verify its reviewed category, correct only the raw
                                // value in this same mounted UI, and compare exact V4.
                                assertEquals(before,after)
                                verifySameSelectedCategory(smart,case.category)
                                assertEquals("321",attemptRaw(smart,"321"))
                                modalTap("ذخیره");assertTrue(awaitOutcome())
                                val corrected=repository.captureManualBackupV4(budgets)
                                val expectedRows=before.legacy.budgets.filterNot{sameKey(it,case.category)}+
                                    BudgetEntity(ym,case.category,321L)
                                assertEquals(withBudgets(before,expectedRows),corrected)
                                assertValid(corrected)
                                marker("actual same mounted budget corrected to exactly 321, reviewed category/month unchanged")
                            }else modalTap("انصراف")
                        }
                    } else {
                        assertEquals(case.raw,raw);assertTrue(dismissed)
                        val expectedRows=before.legacy.budgets.filterNot{sameKey(it,case.category)}+
                            BudgetEntity(ym,case.category,case.expected)
                        assertEquals(withBudgets(before,expectedRows),after)
                        marker("actual valid exact budget ${case.expected} persisted only reviewed key")
                    }
                }
            }
            assertTrue(problems.joinToString("\n"),problems.isEmpty())
        }finally{
            // The test verified a wholly fresh synthetic fixture; discard only
            // this isolated emulator's fixture rows, never real owner data.
            budgets.getAllBudgets().forEach{budgets.deleteBudget(it.yearMonth,it.category)}
            db.clearAllTables();db.close()
        }
    }

    @Test fun actualReportsBudgetRejectsMalformedRawAndPreservesExistingOrNewRows()=runBlocking {auditActualRoute(false)}
    @Test fun actualSmartBudgetRejectsMalformedRawAndPreservesExistingOrNewRows()=runBlocking {auditActualRoute(true)}
}
