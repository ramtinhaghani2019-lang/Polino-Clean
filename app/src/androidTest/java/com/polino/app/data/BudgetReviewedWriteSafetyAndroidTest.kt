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
import com.polino.app.dashboard.money
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/** Diagnostic only: actual budget review followed by independent same-key
 * insert/update while the real form remains mounted, exact Room/V4 evidence. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class BudgetReviewedWriteSafetyAndroidTest {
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
    private fun marker(s:String){android.util.Log.i("PolinoBudgetReviewedFixture",s)}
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

    private fun observeReviewedBudget(category:String,reviewedLimit:Long?) {
        if(reviewedLimit==null)return
        // Actual visible current budget card before the user opens a new form.
        val spent=if(category==existing.name)source.amount else 0L
        val amountText="خرج شده: ${money(spent)} از ${money(reviewedLimit)}"
        val amount=locate(hasText(amountText),"actual reviewed budget limit",true).fetchSemanticsNode()
        fun rootId(n:SemanticsNode)=generateSequence(n){it.parent}.last().id
        val labels=composeRule.onAllNodes(hasText(category),useUnmergedTree=true).fetchSemanticsNodes()
            .filter{rootId(it)==rootId(amount)&&it.boundsInRoot.bottom<=amount.boundsInRoot.top+2f&&
                amount.boundsInRoot.top-it.boundsInRoot.bottom<100f}
        assertEquals("Exact category label in actual visible reviewed budget card",1,labels.size)
        val label=labels.single()
        composeRule.onNode(SemanticsMatcher("actual reviewed category id=${label.id}"){it.id==label.id},useUnmergedTree=true).assertIsDisplayed()
        marker("actual reviewed budget card '$category' current displayed limit=$reviewedLimit")
    }
    private fun modal()=hasAnyAncestor(isDialog())
    private fun modalTap(text:String) {
        marker("actual modal tap: $text")
        locate(hasText(text) and hasClickAction() and modal(),text).assertIsEnabled().performClick()
        composeRule.waitForIdle()
    }
    private fun revealActualReportsBudgetButtonIfNeeded() {
        val button=hasText("تعیین بودجه") and hasClickAction()
        val current=composeRule.onAllNodes(button).fetchSemanticsNodes()
        if(current.size==1&&runCatching{composeRule.onNode(button).assertIsDisplayed()}.isSuccess)return
        requireText("گزارش و بودجه").assertIsDisplayed()
        val list=SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and !modal()
        val nodes=composeRule.onAllNodes(list,useUnmergedTree=true).fetchSemanticsNodes()
        assertEquals("Unique actual Reports vertical list",1,nodes.size)
        val rows=nodes.single().config.getOrNull(SemanticsProperties.CollectionInfo)?.rowCount
            ?:throw AssertionError(diagnostics("actual Reports list item count"))
        // Actual Reports source has exactly six items after this budget button.
        val index=rows-7
        assertTrue("Actual bounded Reports budget index",index>=0&&index<rows)
        marker("actual clipped Reports budget one list reveal id=${nodes.single().id} rowCount=$rows index=$index")
        composeRule.onNode(list,useUnmergedTree=true).assertIsDisplayed().performScrollToIndex(index)
        composeRule.waitUntil(15000){composeRule.onAllNodes(button).fetchSemanticsNodes().size==1}
        composeRule.onNode(button).assertIsDisplayed()
    }
    private fun openReportsBudget(category:String,reviewedLimit:Long?) {
        startup();tap("گزارش‌ها");requireText("گزارش و بودجه")
        observeReviewedBudget(category,reviewedLimit)
        revealActualReportsBudgetButtonIfNeeded()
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
    private fun openSmartBudget(category:String,reviewedLimit:Long?) {
        startup();tap("مدیریت");requireText("مدیریت مالی")
        tap("بودجه‌بندی هوشمند");requireText("بودجه‌بندی هوشمند")
        observeReviewedBudget(category,reviewedLimit)
        tap("+ بودجه جدید برای ${JalaliDate.jalaliMonthDisplay(ym)}")
        modalTap("انتخاب دسته‌بندی")
        modalTap(category)
        locate(hasText(category) and hasClickAction() and modal(),"actual selected SmartBudget $category")
    }
    private fun verifyPriorLabel(limit:Long?) {
        val expected=if(limit==null)"برای این دسته بودجه‌ای ثبت نشده است." else "سقف ثبت‌شده: ${money(limit)}"
        locate(hasText(expected) and modal(),"actual exact reviewed budget prior").assertIsDisplayed()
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
    private val staleError="بودجه تغییر کرده است؛ دوباره بررسی کنید."
    private fun awaitOutcome():Boolean {
        try {
            composeRule.waitUntil(20000) {
                composeRule.onAllNodes(isDialog(),useUnmergedTree=true).fetchSemanticsNodes().isEmpty() ||
                    composeRule.onAllNodes((hasText("مبلغ معتبر وارد کنید.") or hasText(staleError)) and modal()).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            val dismissed=composeRule.onAllNodes(isDialog(),useUnmergedTree=true).fetchSemanticsNodes().isEmpty()
            if(!dismissed)
                locate((hasText("مبلغ معتبر وارد کنید.") or hasText(staleError)) and modal(),"actual budget validation").assertIsDisplayed()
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

    private data class Case(val category:String,val draft:Long,val independent:Long?)
    private suspend fun auditActualRoute(smart:Boolean) {
        val ctx=context();val db=openDb(ctx);val repository=TransactionRepository(ctx)
        // Separate repository instance/Room handle from the actual screen.
        val independent=BudgetRepository(ctx)
        requireFresh(db,independent)
        val problems=mutableListOf<String>()
        val cases=listOf(Case(existing.name,1234L,9001L),Case(decimalNew.name,2345L,8002L),
            Case(existing.name,3456L,null),Case(validNew.name,4567L,null))
        try {
            seed(db,independent)
            if(!smart)ActivityScenario.launch(MainActivity::class.java).use {
                startup();tap("گزارش‌ها");requireText("گزارش و بودجه")
                revealActualReportsBudgetButtonIfNeeded();tap("تعیین بودجه")
                locate(hasText("انتخاب دسته‌بندی") and hasClickAction() and modal(),"actual unselected Reports category")
                assertEquals("99",attemptRaw(false,"99"))
                val before=repository.captureManualBackupV4(independent);assertValid(before)
                modalTap("ذخیره")
                locate(hasText("دسته را انتخاب کنید.") and modal(),"actual no-category budget error").assertIsDisplayed()
                assertEquals("99",readRaw(false));assertEquals(before,repository.captureManualBackupV4(independent))
                marker("actual Reports explicit no-category Save blocked; raw retained and V4 unchanged")
                modalTap("انصراف")
            }
            for(case in cases){
                ActivityScenario.launch(MainActivity::class.java).use {
                    val initial=repository.captureManualBackupV4(independent);assertValid(initial)
                    val old=initial.legacy.budgets.singleOrNull{sameKey(it,case.category)}
                    if(case.independent==9001L)assertEquals(789L,old?.limitAmount)
                    if(case.category==decimalNew.name||case.category==validNew.name)assertNull(old)
                    if(smart)openSmartBudget(case.category,old?.limitAmount)
                    else openReportsBudget(case.category,old?.limitAmount)
                    assertEquals(case.draft.toString(),attemptRaw(smart,case.draft.toString()))
                    verifySameSelectedCategory(smart,case.category)
                    verifyPriorLabel(old?.limitAmount)
                    val reviewed=repository.captureManualBackupV4(independent);assertValid(reviewed)
                    assertEquals(old,reviewed.legacy.budgets.singleOrNull{sameKey(it,case.category)})
                    // No fixture mutation before real visible review/draft.
                    // Another independent real Room handle updates/inserts the
                    // same exact composite key while the user's editor stays open.
                    if(case.independent!=null){
                        independent.setBudget(ym,case.category,case.independent)
                        marker("independent physical same-key ${if(old==null)"insert" else "update"} '${case.category}' month=$ym ${old?.limitAmount}->${case.independent}, actual form still mounted")
                    }
                    val authoritative=repository.captureManualBackupV4(independent)
                    val expectedAuthoritative=if(case.independent==null)reviewed else
                        withBudgets(reviewed,reviewed.legacy.budgets.filterNot{sameKey(it,case.category)}+
                            BudgetEntity(ym,case.category,case.independent))
                    assertEquals(expectedAuthoritative,authoritative);assertValid(authoritative)
                    // Reacquire actual mounted selected category and exact raw;
                    // no retyping, reopening or explicit latest-row review.
                    verifySameSelectedCategory(smart,case.category)
                    assertEquals(case.draft.toString(),readRaw(smart))
                    modalTap("ذخیره")
                    val dismissed=awaitOutcome()
                    val after=repository.captureManualBackupV4(independent)
                    val persisted=after.legacy.budgets.singleOrNull{sameKey(it,case.category)}
                    marker("actual ${if(smart)"SmartBudget" else "Reports"} reviewed=${old?.limitAmount}, authoritative=${case.independent?:old?.limitAmount}, draft=${case.draft}, durable=${persisted?.limitAmount}; exact authoritative unchanged=${after==authoritative}; dismissed=$dismissed")
                    assertOnlyReviewedBudgetMayChange(authoritative,after,case.category)
                    if(case.independent!=null){
                        if(after!=authoritative)problems.add("stale reviewed key '${case.category}' overwrote authoritative ${case.independent} with ${persisted?.limitAmount}")
                        if(dismissed)problems.add("stale reviewed key '${case.category}' dismissed editor without explicit latest review")
                        else {
                            locate(hasText(staleError) and modal(),"actual stale budget validation").assertIsDisplayed()
                            assertEquals(authoritative,after)
                            assertEquals(case.draft.toString(),readRaw(smart))
                            verifySameSelectedCategory(smart,case.category)
                            locate(hasText("ذخیره") and hasClickAction() and modal(),"actual stale Save").assertIsNotEnabled()
                            assertEquals(authoritative,repository.captureManualBackupV4(independent))
                            marker("actual stale repeated Save unavailable; authoritative unchanged")
                            modalTap("بررسی دوباره")
                            verifyPriorLabel(case.independent)
                            assertEquals(case.draft.toString(),readRaw(smart))
                            verifySameSelectedCategory(smart,case.category)
                            locate(hasText("ذخیره") and hasClickAction() and modal(),"actual re-reviewed Save").assertIsEnabled()
                            assertEquals(authoritative,repository.captureManualBackupV4(independent))
                            marker("actual explicit latest review displayed ${case.independent}; no write until separate Save")
                            modalTap("ذخیره");assertTrue(awaitOutcome())
                            val corrected=repository.captureManualBackupV4(independent)
                            val expectedRows=authoritative.legacy.budgets.filterNot{sameKey(it,case.category)}+
                                BudgetEntity(ym,case.category,case.draft)
                            assertEquals(withBudgets(authoritative,expectedRows),corrected)
                            assertValid(corrected)
                            marker("actual separate reviewed budget Save persisted ${case.draft} exactly")
                        }
                    } else {
                        assertTrue("Ordinary explicitly reviewed save closes real form",dismissed)
                        val expectedRows=authoritative.legacy.budgets.filterNot{sameKey(it,case.category)}+
                            BudgetEntity(ym,case.category,case.draft)
                        assertEquals(withBudgets(authoritative,expectedRows),after)
                        marker("actual ordinary reviewed budget ${if(old==null)"new" else "existing"} key persisted exact ${case.draft}; all unrelated V4 preserved")
                    }
                }
            }
            assertTrue(problems.joinToString("\n"),problems.isEmpty())
        }finally{
            independent.getAllBudgets().forEach{independent.deleteBudget(it.yearMonth,it.category)}
            db.clearAllTables();db.close()
        }
    }

    @Test fun actualReportsBudgetRejectsIndependentSameKeyUpdateOrInsert()=runBlocking {auditActualRoute(false)}
    @Test fun actualSmartBudgetRejectsIndependentSameKeyUpdateOrInsert()=runBlocking {auditActualRoute(true)}
    @Test fun physicalReviewedBudgetWriteRejectsStaleRollbackAndConcurrentClaims()=runBlocking {
        val ctx=context()
        val name="fixture-budget-reviewed-${UUID.randomUUID()}"
        val first=Room.databaseBuilder(ctx,BudgetDatabase::class.java,name).build()
        val second=Room.databaseBuilder(ctx,BudgetDatabase::class.java,name).build()
        try {
            val dao=first.budgetDao()
            val old=BudgetEntity("1405-10","Fixture physical existing",789L)
            val unrelated=BudgetEntity("1405-09","Fixture physical sentinel",4321L)
            val missing=BudgetEntity("1405-10","Fixture physical absent",8002L)
            dao.upsert(old);dao.upsert(unrelated)
            assertEquals(BudgetWriteResult.INVALID,saveReviewedBudget(first,ReviewedBudgetWrite(old,old.copy(limitAmount=0))))
            assertEquals(BudgetWriteResult.INVALID,saveReviewedBudget(first,ReviewedBudgetWrite(old,missing)))
            second.budgetDao().upsert(old.copy(limitAmount=9001))
            val authoritative=snapshotBudgetsV3(second)
            assertEquals(BudgetWriteResult.STALE,saveReviewedBudget(first,ReviewedBudgetWrite(old,old.copy(limitAmount=1234))))
            assertEquals(authoritative,snapshotBudgetsV3(first))
            second.budgetDao().upsert(missing)
            val inserted=snapshotBudgetsV3(first)
            assertEquals(BudgetWriteResult.STALE,saveReviewedBudget(second,ReviewedBudgetWrite(null,missing.copy(limitAmount=2345))))
            assertEquals(inserted,snapshotBudgetsV3(second))

            // A late SQLite failure after attempted dependent synthetic update
            // must roll back both rows, with no silent replacement or residue.
            val current=dao.getByKey(old.yearMonth,old.category)!!
            val beforeLate=snapshotBudgetsV3(first)
            first.openHelper.writableDatabase.execSQL("""
                CREATE TRIGGER fixture_budget_late_update AFTER UPDATE ON budgets
                WHEN NEW.category = 'Fixture physical existing' AND NEW.limitAmount = 9999
                BEGIN
                    UPDATE budgets SET limitAmount = 1 WHERE category = 'Fixture physical sentinel';
                    SELECT RAISE(ABORT,'fixture late budget update failure');
                END
            """.trimIndent())
            try {
                assertEquals(BudgetWriteResult.FAILED,saveReviewedBudget(first,ReviewedBudgetWrite(current,current.copy(limitAmount=9999))))
                assertEquals(beforeLate,snapshotBudgetsV3(second))
            }finally{first.openHelper.writableDatabase.execSQL("DROP TRIGGER fixture_budget_late_update")}
            val newRow=BudgetEntity("1405-10","Fixture physical late insert",7777L)
            first.openHelper.writableDatabase.execSQL("""
                CREATE TRIGGER fixture_budget_late_insert AFTER INSERT ON budgets
                WHEN NEW.category = 'Fixture physical late insert'
                BEGIN
                    UPDATE budgets SET limitAmount = 2 WHERE category = 'Fixture physical sentinel';
                    SELECT RAISE(ABORT,'fixture late budget insert failure');
                END
            """.trimIndent())
            try {
                assertEquals(BudgetWriteResult.FAILED,saveReviewedBudget(first,ReviewedBudgetWrite(null,newRow)))
                assertEquals(beforeLate,snapshotBudgetsV3(second))
            }finally{first.openHelper.writableDatabase.execSQL("DROP TRIGGER fixture_budget_late_insert")}

            repeat(4){i->
                val key=BudgetEntity("1405-10","Fixture concurrent existing $i",10L)
                dao.upsert(key)
                val before=snapshotBudgetsV3(first)
                val gate=CompletableDeferred<Unit>()
                val results=coroutineScope {
                    val a=async(Dispatchers.IO){gate.await();saveReviewedBudget(first,ReviewedBudgetWrite(key,key.copy(limitAmount=11)))}
                    val b=async(Dispatchers.IO){gate.await();saveReviewedBudget(second,ReviewedBudgetWrite(key,key.copy(limitAmount=12)))}
                    gate.complete(Unit);listOf(a.await(),b.await())
                }
                assertEquals(1,results.count{it==BudgetWriteResult.APPLIED})
                assertEquals(1,results.count{it==BudgetWriteResult.STALE})
                val after=snapshotBudgetsV3(second)
                val winner=after.single{it.category==key.category&&it.yearMonth==key.yearMonth}
                assertTrue(winner.limitAmount in 11L..12L)
                assertEquals(before,after.map{if(it.category==key.category&&it.yearMonth==key.yearMonth)key else it})
                marker("physical concurrent existing budget $i results=$results winner=${winner.limitAmount}")

                val absent=BudgetEntity("1405-10","Fixture concurrent absent $i",21L)
                val beforeAbsent=snapshotBudgetsV3(first)
                val start=CompletableDeferred<Unit>()
                val creates=coroutineScope {
                    val a=async(Dispatchers.IO){start.await();saveReviewedBudget(first,ReviewedBudgetWrite(null,absent))}
                    val b=async(Dispatchers.IO){start.await();saveReviewedBudget(second,ReviewedBudgetWrite(null,absent.copy(limitAmount=22)))}
                    start.complete(Unit);listOf(a.await(),b.await())
                }
                assertEquals(1,creates.count{it==BudgetWriteResult.APPLIED})
                assertEquals(1,creates.count{it==BudgetWriteResult.STALE})
                val created=snapshotBudgetsV3(second)
                val insertedWinner=created.single{it.category==absent.category&&it.yearMonth==absent.yearMonth}
                assertTrue(insertedWinner.limitAmount in 21L..22L)
                assertEquals(beforeAbsent,created.filterNot{it.category==absent.category&&it.yearMonth==absent.yearMonth})
                marker("physical concurrent absent budget $i results=$creates winner=${insertedWinner.limitAmount}")
            }
            assertEquals(unrelated,dao.getByKey(unrelated.yearMonth,unrelated.category))
            marker("physical reviewed budget stale, late update/insert rollback, 8 races and unrelated rows exact")
        }finally{
            first.close();second.close();ctx.deleteDatabase(name)
        }
    }

}
