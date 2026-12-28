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

/** Diagnostic only: actual visible reviewed budget card, independent
 * same-key update, then actual user trash action and exact V4. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class BudgetReviewedDeleteSafetyAndroidTest {
    @get:Rule val composeRule=createEmptyComposeRule()
    private val account=AccountEntity("fixture-budget-account","Fixture Budget Account")
    private val existing=CategoryEntity("Fixture Budget Existing",false)
    private val normalCategory=CategoryEntity("Fixture Budget Normal Delete",false)
    private val sentinelCategory=CategoryEntity("Fixture Budget Sentinel",false)
    private val categories=listOf(existing,normalCategory,sentinelCategory)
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
    private fun marker(s:String){android.util.Log.i("PolinoBudgetDeleteFixture",s)}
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
        budgets.setBudget(ym,normalCategory.name,456L)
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

    private fun openRoute(smart:Boolean){
        startup()
        if(smart){tap("مدیریت");requireText("مدیریت مالی");tap("بودجه‌بندی هوشمند");requireText("بودجه‌بندی هوشمند")}
        else {tap("گزارش‌ها");requireText("گزارش و بودجه")}
    }
    private data class ObservedCard(val expected:BudgetEntity,val amountText:String,val amountId:Int,val deleteId:Int)
    private fun revealRefreshedReportsCardIfClipped(amountText:String) {
        val amount=hasText(amountText)
        val current=composeRule.onAllNodes(amount,useUnmergedTree=true).fetchSemanticsNodes()
        if(current.size==1&&runCatching{composeRule.onNode(amount,useUnmergedTree=true).assertIsDisplayed()}.isSuccess)return
        assertTrue("Exact refreshed Reports amount cannot be ambiguous",current.size<=1)
        assertTrue("Explicit latest modal really closed before Reports list reveal",
            composeRule.onAllNodes(isDialog(),useUnmergedTree=true).fetchSemanticsNodes().isEmpty())
        requireText("گزارش و بودجه").assertIsDisplayed()
        val list=SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and !modal()
        val nodes=composeRule.onAllNodes(list,useUnmergedTree=true).fetchSemanticsNodes()
        assertEquals("Unique actual Reports vertical list",1,nodes.size)
        val rows=nodes.single().config.getOrNull(SemanticsProperties.CollectionInfo)?.rowCount
            ?:throw AssertionError(diagnostics("actual Reports list item count"))
        // Explicit latest review appends the current row last; actual Reports
        // has the budget button and six following items after that card.
        val index=rows-8
        assertTrue("Actual bounded refreshed Reports card index",index>=0&&index<rows)
        marker("actual absent/clipped latest Reports card one list reveal id=${nodes.single().id} rowCount=$rows index=$index priorComposed=${current.size}")
        composeRule.onNode(list,useUnmergedTree=true).assertIsDisplayed().performScrollToIndex(index)
        composeRule.waitUntil(15000){composeRule.onAllNodes(amount,useUnmergedTree=true).fetchSemanticsNodes().size==1}
        composeRule.onNode(amount,useUnmergedTree=true).assertIsDisplayed()
    }
    private fun observeCard(row:BudgetEntity,refreshedReports:Boolean=false):ObservedCard {
        val spent=if(row.category==existing.name)source.amount else 0L
        val amountText="خرج شده: ${money(spent)} از ${money(row.limitAmount)}"
        if(refreshedReports)revealRefreshedReportsCardIfClipped(amountText)
        val amount=locate(hasText(amountText),"actual reviewed budget amount",true).fetchSemanticsNode()
        val categoryNodes=composeRule.onAllNodes(hasText(row.category),useUnmergedTree=true).fetchSemanticsNodes()
        val iconNodes=composeRule.onAllNodes(hasContentDescription("حذف بودجه"),useUnmergedTree=true).fetchSemanticsNodes()
        fun within(n:SemanticsNode,id:Int)=generateSequence(n.parent){it.parent}.any{it.id==id}
        val ancestors=generateSequence(amount.parent){it.parent}.toList()
        val card=ancestors.firstOrNull{node->
            categoryNodes.count{within(it,node.id)}==1&&iconNodes.count{within(it,node.id)}==1
        }?:throw AssertionError(diagnostics("actual unique budget card with category and trash"))
        val label=categoryNodes.single{within(it,card.id)}
        val icon=iconNodes.single{within(it,card.id)}
        val delete=generateSequence(icon){it.parent}.firstOrNull{node->
            within(node,card.id)&&node.config.getOrNull(SemanticsActions.OnClick)!=null
        }?:throw AssertionError(diagnostics("actual associated budget trash button"))
        // Observe actual label and actual reviewed amount, then actual button
        // inside the same card; never click another row or hidden semantics.
        composeRule.onNode(SemanticsMatcher("actual budget category id=${label.id}"){it.id==label.id},useUnmergedTree=true).assertIsDisplayed()
        val captured=SemanticsMatcher("actual budget delete id=${delete.id}"){it.id==delete.id}
        locate(captured,"actual associated budget trash",true).assertIsEnabled()
        marker("actual reviewed budget card month=${row.yearMonth} category='${row.category}' limit=${row.limitAmount}; cardId=${card.id} amountId=${amount.id} deleteId=${delete.id}")
        return ObservedCard(row,amountText,amount.id,delete.id)
    }
    private fun confirmStillObserved(card:ObservedCard) {
        val observed=composeRule.onNode(SemanticsMatcher("actual reviewed budget amount id=${card.amountId}"){it.id==card.amountId},useUnmergedTree=true).assertExists().fetchSemanticsNode()
        assertTrue("Actual source still shows reviewed old amount; no new review",
            observed.config.getOrNull(SemanticsProperties.Text)?.any{it.text==card.amountText}==true)
        composeRule.onNode(SemanticsMatcher("actual reviewed trash id=${card.deleteId}"){it.id==card.deleteId},useUnmergedTree=true).assertIsDisplayed().assertIsEnabled()
    }
    private fun actualTrash(card:ObservedCard) {
        confirmStillObserved(card)
        marker("actual displayed trash tap for reviewed month=${card.expected.yearMonth} category='${card.expected.category}' oldLimit=${card.expected.limitAmount}")
        composeRule.onNode(SemanticsMatcher("actual reviewed trash id=${card.deleteId}"){it.id==card.deleteId},useUnmergedTree=true).assertIsDisplayed().assertIsEnabled().performClick()
        composeRule.waitForIdle()
    }
    private fun modal()=hasAnyAncestor(isDialog())
    private fun verifyConfirmation(row:BudgetEntity){
        locate(hasText("حذف بودجه") and modal(),"actual reviewed delete title").assertIsDisplayed()
        locate(hasText("دسته: ${row.category}") and modal(),"actual reviewed delete category").assertIsDisplayed()
        locate(hasText("ماه: ${JalaliDate.jalaliMonthDisplay(row.yearMonth)}") and modal(),"actual reviewed delete month").assertIsDisplayed()
        locate(hasText("سقف بودجه: ${money(row.limitAmount)}") and modal(),"actual reviewed delete amount").assertIsDisplayed()
        marker("actual separate confirmation exact month=${row.yearMonth} category='${row.category}' limit=${row.limitAmount}")
    }
    private fun modalTap(text:String){
        locate(hasText(text) and hasClickAction() and modal(),"actual delete modal $text").assertIsEnabled().performClick()
        composeRule.waitForIdle()
    }
    private fun awaitModalClosed(){
        composeRule.waitUntil(15000){composeRule.onAllNodes(isDialog(),useUnmergedTree=true).fetchSemanticsNodes().isEmpty()}
        composeRule.waitForIdle()
    }
    private fun awaitDeleteOutcome(card:ObservedCard) {
        try {
            composeRule.waitUntil(20000){
                composeRule.onAllNodes(hasText(card.amountText),useUnmergedTree=true).fetchSemanticsNodes().isEmpty() ||
                    composeRule.onAllNodes(hasText("بودجه تغییر کرده است؛ دوباره بررسی کنید.")).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            marker("actual budget delete terminal old card composed=${composeRule.onAllNodes(hasText(card.amountText),useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty()}")
        }catch(e:Throwable){throw AssertionError(diagnostics("actual budget delete terminal"),e)}
    }
    private fun sameKey(a:BudgetEntity,b:BudgetEntity)=a.yearMonth==b.yearMonth&&a.category==b.category
    private fun withBudgets(snapshot:CompleteBackupV4,rows:List<BudgetEntity>)=
        snapshot.copy(legacy=snapshot.legacy.copy(budgets=rows.sortedWith(compareBy({it.yearMonth},{it.category}))))
    private suspend fun auditActualRoute(smart:Boolean){
        val ctx=context();val db=openDb(ctx);val repository=TransactionRepository(ctx)
        val independent=BudgetRepository(ctx)
        requireFresh(db,independent)
        val problems=mutableListOf<String>()
        try {
            seed(db,independent)
            ActivityScenario.launch(MainActivity::class.java).use {
                openRoute(smart)
                val before=repository.captureManualBackupV4(independent);assertValid(before)
                val old=before.legacy.budgets.single{it.yearMonth==ym&&it.category==existing.name}
                assertEquals(789L,old.limitAmount)
                val reviewed=observeCard(old)
                // Physical independent update while the displayed old card
                // remains mounted, then tap only that actual reviewed trash.
                independent.setBudget(ym,existing.name,9001L)
                val authoritative=repository.captureManualBackupV4(independent)
                assertEquals(withBudgets(before,before.legacy.budgets.map{if(sameKey(it,old))old.copy(limitAmount=9001) else it}),authoritative)
                assertValid(authoritative)
                composeRule.waitForIdle()
                marker("independent same-key physical update789→9001 while actual old card remains mounted")
                actualTrash(reviewed)
                verifyConfirmation(old)
                assertEquals(authoritative,repository.captureManualBackupV4(independent))
                marker("actual old confirmation opened, no write before explicit confirm")
                modalTap("تأیید حذف بودجه")
                awaitDeleteOutcome(reviewed)
                val after=repository.captureManualBackupV4(independent);assertValid(after)
                val current=after.legacy.budgets.singleOrNull{sameKey(it,old)}
                val restored=after.legacy.budgets.filterNot{sameKey(it,old)}+old.copy(limitAmount=9001)
                assertEquals("All unrelated primary, budgets and provenance unchanged",authoritative,withBudgets(after,restored))
                marker("actual ${if(smart)"SmartBudget" else "Reports"} stale reviewed trash789 authoritative9001 durable=${current?.limitAmount}; exact authoritative unchanged=${after==authoritative}")
                if(after!=authoritative)problems.add("stale reviewed trash deleted/changed authoritative newer same-key budget9001")
                else {
                    locate(hasText("بودجه تغییر کرده است؛ دوباره بررسی کنید.") and modal(),"actual stale delete conflict").assertIsDisplayed()
                    locate(hasText("تأیید حذف بودجه") and hasClickAction() and modal(),"actual stale confirm disabled").assertIsNotEnabled()
                    assertEquals(authoritative,repository.captureManualBackupV4(independent))
                    modalTap("نمایش بودجه جدید");awaitModalClosed()
                    val latest=old.copy(limitAmount=9001)
                    val reviewedLatest=observeCard(latest,refreshedReports=!smart)
                    assertEquals(authoritative,repository.captureManualBackupV4(independent))
                    marker("actual explicit latest budget card9001 displayed, read-only no deletion")
                    actualTrash(reviewedLatest);verifyConfirmation(latest)
                    assertEquals(authoritative,repository.captureManualBackupV4(independent))
                    // Separate race while the NEW explicit confirmation itself
                    // remains mounted. Never infer freshness from opening it.
                    independent.setBudget(ym,existing.name,9100L)
                    val latestAuthoritative=repository.captureManualBackupV4(independent)
                    assertEquals(withBudgets(authoritative,authoritative.legacy.budgets.map{
                        if(sameKey(it,latest))latest.copy(limitAmount=9100) else it
                    }),latestAuthoritative)
                    verifyConfirmation(latest)
                    modalTap("تأیید حذف بودجه");awaitDeleteOutcome(reviewedLatest)
                    locate(hasText("بودجه تغییر کرده است؛ دوباره بررسی کنید.") and modal(),"actual stale after confirmation opened").assertIsDisplayed()
                    assertEquals(latestAuthoritative,repository.captureManualBackupV4(independent))
                    marker("actual second independent update during mounted confirmation9001→9100 preserved")
                    modalTap("نمایش بودجه جدید");awaitModalClosed()
                    val newest=latest.copy(limitAmount=9100)
                    val newlyReviewed=observeCard(newest,refreshedReports=!smart)
                    actualTrash(newlyReviewed);verifyConfirmation(newest)
                    assertEquals(latestAuthoritative,repository.captureManualBackupV4(independent))
                    modalTap("انصراف");awaitModalClosed()
                    assertEquals(latestAuthoritative,repository.captureManualBackupV4(independent))
                    marker("actual newer card requires new separate deliberate confirmation; cancel preserved exact9100")
                }
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                openRoute(smart)
                val before=repository.captureManualBackupV4(independent);assertValid(before)
                val current=before.legacy.budgets.single{it.yearMonth==ym&&it.category==normalCategory.name}
                assertEquals(456L,current.limitAmount)
                val reviewed=observeCard(current)
                actualTrash(reviewed);verifyConfirmation(current)
                assertEquals(before,repository.captureManualBackupV4(independent))
                modalTap("انصراف");awaitModalClosed()
                assertEquals(before,repository.captureManualBackupV4(independent))
                marker("actual ordinary budget456 confirmation cancel unchanged")
                val deliberate=observeCard(current)
                actualTrash(deliberate);verifyConfirmation(current)
                assertEquals(before,repository.captureManualBackupV4(independent))
                modalTap("تأیید حذف بودجه")
                awaitDeleteOutcome(deliberate)
                val after=repository.captureManualBackupV4(independent)
                assertEquals(withBudgets(before,before.legacy.budgets.filterNot{sameKey(it,current)}),after)
                assertValid(after)
                marker("actual ordinary current-row budget456 delete removed only reviewed key; unrelated exact V4")
            }
            assertTrue(problems.joinToString("\n"),problems.isEmpty())
        }finally{
            independent.getAllBudgets().forEach{independent.deleteBudget(it.yearMonth,it.category)}
            db.clearAllTables();db.close()
        }
    }

    @Test fun actualReportsBudgetDeletePreservesIndependentNewerSameKey()=runBlocking {auditActualRoute(false)}
    @Test fun actualSmartBudgetDeletePreservesIndependentNewerSameKey()=runBlocking {auditActualRoute(true)}
    @Test fun physicalReviewedBudgetDeleteRejectsStaleRollbackAndConcurrentSave()=runBlocking {
        val ctx=context()
        val name="fixture-budget-reviewed-delete-${UUID.randomUUID()}"
        val first=Room.databaseBuilder(ctx,BudgetDatabase::class.java,name).build()
        val second=Room.databaseBuilder(ctx,BudgetDatabase::class.java,name).build()
        try {
            val dao=first.budgetDao()
            val old=BudgetEntity("1405-10","Fixture physical delete",789L)
            val unrelated=BudgetEntity("1405-09","Fixture physical delete sentinel",4321L)
            dao.upsert(old);dao.upsert(unrelated)
            assertEquals(BudgetWriteResult.INVALID,deleteReviewedBudget(first,old.copy(category="")))
            second.budgetDao().upsert(old.copy(limitAmount=9001))
            val authoritative=snapshotBudgetsV3(second)
            assertEquals(BudgetWriteResult.STALE,deleteReviewedBudget(first,old))
            assertEquals(authoritative,snapshotBudgetsV3(first))
            // A disappeared/reinserted same composite key with another limit
            // must not be deleted using a previously reviewed value.
            val current=old.copy(limitAmount=9001)
            assertEquals(BudgetWriteResult.APPLIED,deleteReviewedBudget(first,current))
            val absent=snapshotBudgetsV3(first)
            assertEquals(BudgetWriteResult.STALE,deleteReviewedBudget(second,current))
            assertEquals(absent,snapshotBudgetsV3(second))
            second.budgetDao().upsert(old.copy(limitAmount=9100))
            val reinserted=snapshotBudgetsV3(second)
            assertEquals(BudgetWriteResult.STALE,deleteReviewedBudget(first,current))
            assertEquals(reinserted,snapshotBudgetsV3(first))

            val exact=old.copy(limitAmount=9100)
            first.openHelper.writableDatabase.execSQL("""
                CREATE TRIGGER fixture_budget_late_delete AFTER DELETE ON budgets
                WHEN OLD.category = 'Fixture physical delete'
                BEGIN
                    UPDATE budgets SET limitAmount = 1 WHERE category = 'Fixture physical delete sentinel';
                    SELECT RAISE(ABORT,'fixture late budget delete failure');
                END
            """.trimIndent())
            try {
                assertEquals(BudgetWriteResult.FAILED,deleteReviewedBudget(first,exact))
                assertEquals(reinserted,snapshotBudgetsV3(second))
            }finally{first.openHelper.writableDatabase.execSQL("DROP TRIGGER fixture_budget_late_delete")}
            assertEquals(BudgetWriteResult.APPLIED,deleteReviewedBudget(second,exact))
            assertEquals(reinserted.filterNot{sameKey(it,exact)},snapshotBudgetsV3(first))

            repeat(8){i->
                val key=BudgetEntity("1405-10","Fixture delete-versus-save $i",10L)
                dao.upsert(key)
                val before=snapshotBudgetsV3(first)
                val gate=CompletableDeferred<Unit>()
                val results=coroutineScope {
                    val a=async(Dispatchers.IO){gate.await();deleteReviewedBudget(first,key)}
                    val b=async(Dispatchers.IO){gate.await();saveReviewedBudget(second,ReviewedBudgetWrite(key,key.copy(limitAmount=12L)))}
                    gate.complete(Unit);listOf(a.await(),b.await())
                }
                assertEquals(1,results.count{it==BudgetWriteResult.APPLIED})
                assertEquals(1,results.count{it==BudgetWriteResult.STALE})
                val after=snapshotBudgetsV3(second)
                val winner=after.singleOrNull{sameKey(it,key)}
                if(results.first()==BudgetWriteResult.APPLIED)assertNull(winner)
                else assertEquals(key.copy(limitAmount=12L),winner)
                assertEquals(before.filterNot{sameKey(it,key)},after.filterNot{sameKey(it,key)})
                marker("physical concurrent delete-vs-reviewed-save $i results=$results winner=${winner?.limitAmount}")
            }
            assertEquals(unrelated,dao.getByKey(unrelated.yearMonth,unrelated.category))
            marker("physical exact stale/absent/reinserted key, late delete rollback and eight races preserved unrelated")
        }finally{
            first.close();second.close();ctx.deleteDatabase(name)
        }
    }

}
