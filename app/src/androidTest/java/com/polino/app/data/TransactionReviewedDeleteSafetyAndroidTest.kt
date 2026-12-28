package com.polino.app.data

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
import java.io.ByteArrayOutputStream

/** Diagnostic only: real Home/History reviewed transaction deletion and independent
 * disposable synthetic Room writes; no actual user records or settings. */
@OptIn(ExperimentalTestApi::class)
abstract class TransactionReviewedDeleteSafetyFixture {
    @get:Rule val composeRule=createEmptyComposeRule()
    private val sourceAccount=AccountEntity("fixture-edit-account","Fixture Source Account")
    private val reserve=AccountEntity("fixture-edit-reserve","Fixture Reserve Account")
    private val fresh=AccountEntity("fixture-edit-fresh","Fixture Fresh Account")
    private val category=CategoryEntity("Fixture edit expense",false)
    private val stamp=System.currentTimeMillis()
    private val source=TransactionEntity("fixture-edit-source","Fixture editable source",1234567L,false,category.name,stamp,sourceAccount.id,"original note","original store")
    private val other=TransactionEntity("fixture-edit-other","Fixture other editable",777L,false,category.name,stamp-1000L,sourceAccount.id,"other note","other store")
    private val normal=TransactionEntity("fixture-delete-normal","Fixture normal deletable",456L,false,category.name,stamp-2000L,sourceAccount.id,"normal note","normal store")
    private val missing=TransactionEntity("fixture-delete-missing","Fixture missing deletable",321L,false,category.name,stamp-3000L,sourceAccount.id,"missing note","missing store")
    private val sentinel=TransactionEntity("fixture-edit-sentinel","Fixture untouched ledger",88L,false,category.name,stamp-4000L,sourceAccount.id,"keep note","keep store")
    private fun ctx():Context {
        assertTrue("Disposable debug emulator required",BuildConfig.DEBUG&&android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        return ApplicationProvider.getApplicationContext()
    }
    private fun openDb(context:Context)=Room.databaseBuilder(context,PolinoDatabase::class.java,"polino_db").build()
    private fun device()=UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private fun marker(s:String){android.util.Log.i("PolinoTransactionDeleteFixture",s)}
    private suspend fun requireFresh(db:PolinoDatabase,budgets:BudgetRepository) {
        assertTrue("Fresh synthetic primary required",CompleteBackupV3(snapshotPrimaryV3(db),emptyList()).tableCounts().values.all{it==0})
        assertTrue(db.smsProvenanceDao().all().isEmpty())
        assertTrue(budgets.getAllBudgets().isEmpty())
    }
    private suspend fun seed(db:PolinoDatabase) {
        db.withTransaction {
            db.accountDao().upsert(sourceAccount);db.accountDao().upsert(reserve);db.accountDao().upsert(fresh)
            db.categoryDao().upsert(category)
            listOf(source,other,normal,missing,sentinel).forEach{db.transactionDao().insertPayment(it)}
            db.smsProvenanceDao().insert(listOf(
                SmsProvenanceEntity("fixture_tx_delete",1L,stamp,stamp,"a".repeat(64),"RECORDED",sentinel.id),
                SmsProvenanceEntity("fixture_tx_delete",2L,stamp+1000L,null,"b".repeat(64),"DISMISSED",null)
            ))
        }
        val config=ctx().resources.configuration
        marker("actual fixture viewport ${device().displayWidth}x${device().displayHeight} px; dp ${config.screenWidthDp}x${config.screenHeightDp}; dpi ${config.densityDpi}")
        assertTrue("Actual normal narrow viewport required",config.screenWidthDp<=360)
    }
    private fun assertValid(data:CompleteBackupV4) {
        val validation=validateStandaloneV4(data)
        assertTrue("V4 synthetic baseline valid: ${validation.legacyIssues.map{it.table+":"+it.field}}",validation.valid)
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
    private fun locate(matcher:SemanticsMatcher,label:String):SemanticsNodeInteraction {
        try {
            composeRule.waitForIdle()
            if(composeRule.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()) {
                try{composeRule.waitUntil(4000){composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()}}catch(_:ComposeTimeoutException){}
                if(composeRule.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()) {
                    val n=composeRule.onAllNodes(hasScrollAction()).fetchSemanticsNodes().size
                    for(i in n-1 downTo 0) {
                        try{composeRule.onAllNodes(hasScrollAction())[i].performScrollToNode(matcher)}
                        catch(_:AssertionError){}catch(_:IllegalStateException){}
                        if(composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty())break
                    }
                }
            }
            composeRule.waitUntil(15000){composeRule.onAllNodes(matcher).fetchSemanticsNodes().size==1}
            val node=composeRule.onNode(matcher).assertExists()
            if(runCatching{node.assertIsDisplayed()}.isFailure) {
                try{node.performScrollTo()}catch(_:AssertionError){}catch(_:IllegalStateException){}
            }
            return node.assertIsDisplayed()
        }catch(e:Throwable){throw AssertionError(diagnostics(label),e)}
    }
    private fun requireText(label:String)=locate(hasText(label),label)
    private fun tap(label:String) {
        val node=locate(hasText(label) and hasClickAction(),label).assertIsEnabled()
        marker("actual displayed tap: $label")
        node.performClick();composeRule.waitForIdle()
    }
    private fun denyFixturePermissions() {
        listOf("com.android.permissioncontroller","com.google.android.permissioncontroller","com.android.packageinstaller").forEach{pkg->
            device().findObject(By.res(pkg,"permission_deny_button"))?.click()
        }
    }
    private fun openHome(row:TransactionEntity) {
        denyFixturePermissions()
        locate(hasContentDescription("لوگوی پولینو"),"لوگوی پولینو")
        marker("actual unique visible Home logo ready")
        tap(row.title)
        requireText("ویرایش تراکنش")
    }
    private fun openHistory(row:TransactionEntity) {
        denyFixturePermissions()
        locate(hasContentDescription("لوگوی پولینو"),"لوگوی پولینو")
        marker("actual unique visible Home logo ready")
        tap("مشاهده همه ›")
        requireText("تراکنش‌ها")
        tap(row.title)
        requireText("ویرایش تراکنش")
    }

    private fun modalFor(title:String)=hasAnyAncestor(isDialog() and hasAnyDescendant(hasText(title)))
    private fun observeRaw(row:TransactionEntity) {
        for((label,value) in listOf("عنوان" to row.title,"مبلغ به تومان" to row.amount.toString(),
            "یادداشت (اختیاری)" to row.note.orEmpty(),"فروشگاه/مبدأ (اختیاری)" to row.store.orEmpty())) {
            val m=hasText(label) and SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText)
            val actual=locate(m,"actual reviewed raw $label").fetchSemanticsNode()
            assertEquals("Exact actual reviewed $label",value,actual.config.getOrNull(SemanticsProperties.EditableText)?.text)
        }
        marker("actual reviewed raw title/amount/note/store exact id=${row.id} amount=${row.amount}")
    }
    private fun revealEditorAction(label:String,clickRequired:Boolean):SemanticsNodeInteraction {
        requireText("ویرایش تراکنش")
        val m=if(clickRequired)hasText(label) and hasClickAction() else hasText(label)
        val current=composeRule.onAllNodes(m).fetchSemanticsNodes()
        assertTrue("Actual editor control cannot be ambiguous: $label",current.size<=1)
        if(current.size==0||runCatching{composeRule.onNode(m).assertIsDisplayed()}.isFailure) {
            val scroll=SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and hasAnyAncestor(isDialog())
            val containers=composeRule.onAllNodes(scroll,useUnmergedTree=true).fetchSemanticsNodes()
            assertEquals("Unique live actual editor vertical scroll",1,containers.size)
            val live=containers.single()
            val axis=live.config[SemanticsProperties.VerticalScrollAxisRange]
            val before=axis.value();val max=axis.maxValue();val remaining=max-before
            assertTrue("Bounded positive actual dialog scroll",!axis.reverseScrolling&&remaining.isFinite()&&remaining>0f&&remaining<=2000f)
            marker("actual $label scoped reveal id=${live.id} range=$before/$max priorComposed=${current.size}")
            composeRule.onNode(scroll,useUnmergedTree=true).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.ScrollBy){action->assertTrue("Actual editor scroll",action(0f,remaining))}
            composeRule.waitUntil(15000){
                composeRule.onAllNodes(m).fetchSemanticsNodes().size==1&&
                    runCatching{composeRule.onNode(m).assertIsDisplayed()}.isSuccess
            }
        }
        return composeRule.onNode(m).assertIsDisplayed()
    }
    private fun openDelete(row:TransactionEntity) {
        revealEditorAction("حذف این تراکنش",true).assertIsEnabled().performClick();composeRule.waitForIdle()
        verifyConfirm(row)
    }
    private fun verifyStaleEditor(row:TransactionEntity) {
        requireText(ReviewedTransactionStatus.SOURCE_STALE.message)
        observeRaw(row)
        locate(hasText("ذخیره"),"actual stale Save").assertIsNotEnabled()
        revealEditorAction("حذف این تراکنش",false).assertIsNotEnabled()
        revealEditorAction("تکثیر این تراکنش",false).assertIsNotEnabled()
        marker("actual stale editor raw preserved and Save/Copy/Delete disabled; no automatic retry")
    }
    private fun verifyConfirm(row:TransactionEntity) {
        locate(hasText("حذف تراکنش"),"actual separate delete confirmation")
        locate(hasText("«${row.title}» حذف شود؟ این کار قابل بازگشت نیست.") and modalFor("حذف تراکنش"),
            "actual immutable old reviewed confirmation title")
        locate(hasText("مبلغ ثبت‌شده: ${money(row.amount)}") and modalFor("حذف تراکنش"),"actual immutable old reviewed confirmation amount")
        locate(hasText("حذف") and hasClickAction() and modalFor("حذف تراکنش"),"actual separate confirm").assertIsEnabled()
        marker("actual separate confirmation still shows reviewed old title id=${row.id} title=${row.title}")
    }
    private fun confirmDelete():Boolean {
        locate(hasText("حذف") and hasClickAction() and modalFor("حذف تراکنش"),"actual separate confirm").assertIsEnabled().performClick()
        composeRule.waitUntil(20000) {
            composeRule.onAllNodes(hasText("حذف تراکنش")).fetchSemanticsNodes().isEmpty()&&(
              composeRule.onAllNodes(hasText("ویرایش تراکنش")).fetchSemanticsNodes().isEmpty()||
              composeRule.onAllNodes(hasText(ReviewedTransactionStatus.SOURCE_STALE.message)).fetchSemanticsNodes().isNotEmpty())
        }
        val dismissed=composeRule.onAllNodes(hasText("ویرایش تراکنش")).fetchSemanticsNodes().isEmpty()
        if(!dismissed)locate(hasText(ReviewedTransactionStatus.SOURCE_STALE.message),"actual explicit stale source warning")
        marker("actual delete reaches terminal editor dismissed=$dismissed")
        return dismissed
    }
    private fun cancelDelete() {
        locate(hasText("انصراف") and hasClickAction() and modalFor("حذف تراکنش"),"actual confirmation cancel").assertIsEnabled().performClick()
        composeRule.waitUntil(15000){composeRule.onAllNodes(hasText("حذف تراکنش")).fetchSemanticsNodes().isEmpty()}
        requireText("ویرایش تراکنش")
        marker("actual separate confirmation canceled, editor retained")
    }
    private fun row(data:CompleteBackupV4,id:String)=data.legacy.primary.transactions.singleOrNull{it.id==id}
    private fun replace(data:CompleteBackupV4,expected:TransactionEntity)=data.copy(legacy=data.legacy.copy(
        primary=data.legacy.primary.copy(transactions=data.legacy.primary.transactions.map{if(it.id==expected.id)expected else it})))
    private fun without(data:CompleteBackupV4,id:String)=data.copy(legacy=data.legacy.copy(
        primary=data.legacy.primary.copy(transactions=data.legacy.primary.transactions.filterNot{it.id==id})))
    private fun openRoute(history:Boolean,row:TransactionEntity) {
        if(history)openHistory(row)else openHome(row)
        observeRaw(row)
    }
    protected suspend fun audit(history:Boolean) {
        val context=ctx();val db=openDb(context);val repository=TransactionRepository(context);val budgets=BudgetRepository(context)
        val fixtureMonth=JalaliDate.currentJalaliYearMonth()
        val defects=mutableListOf<String>()
        val route=if(history)"History" else "Home"
        try {
            requireFresh(db,budgets)
            seed(db)
            budgets.setBudget(fixtureMonth,category.name,4321L)
            val baseline=repository.captureManualBackupV4(budgets);assertValid(baseline)
            assertEquals(2,db.smsProvenanceDao().all().size)
            for((old,afterConfirmOpened) in listOf(source to false, other to true)) {
                ActivityScenario.launch(MainActivity::class.java).use {
                    openRoute(history,old)
                    val before=repository.captureManualBackupV4(budgets)
                    assertValid(before);assertEquals(old,row(before,old.id))
                    if(afterConfirmOpened) {
                        openDelete(old)
                        assertEquals(before,repository.captureManualBackupV4(budgets))
                    }
                    val newer=old.copy(title="Fixture authoritative newer ${old.id}",amount=9001L,
                        note="independent newer raw note",store="independent newer raw store")
                    db.transactionDao().upsert(newer)
                    val authoritative=repository.captureManualBackupV4(budgets)
                    assertEquals(replace(before,newer),authoritative);assertValid(authoritative)
                    if(!afterConfirmOpened) {
                        observeRaw(old)
                        openDelete(old)
                    }else verifyConfirm(old)
                    assertEquals(authoritative,repository.captureManualBackupV4(budgets))
                    marker("actual $route independent same-ID update ${old.amount}→9001 while ${if(afterConfirmOpened)"confirmation" else "editor"} mounted; exact raw authoritative")
                    val dismissed=confirmDelete()
                    val after=repository.captureManualBackupV4(budgets);assertValid(after)
                    val current=row(after,old.id)
                    assertEquals("All unrelated primary, budget and provenance unchanged",
                        without(authoritative,old.id),without(after,old.id))
                    marker("actual $route stale reviewed deletion authoritative9001 durable=${current?.amount}; newer raw exact=${current==newer}; V4 exact=${after==authoritative}; dismissed=$dismissed")
                    if(after!=authoritative||dismissed)defects.add("Stale reviewed ${if(afterConfirmOpened)"confirmation" else "editor"} removed newer row or silently dismissed")
                    else {
                        verifyStaleEditor(old)
                        assertEquals(authoritative,repository.captureManualBackupV4(budgets))
                    }
                }
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                openRoute(history,normal)
                val before=repository.captureManualBackupV4(budgets);assertValid(before)
                openDelete(normal);assertEquals(before,repository.captureManualBackupV4(budgets))
                cancelDelete();assertEquals(before,repository.captureManualBackupV4(budgets))
                openDelete(normal);assertEquals(before,repository.captureManualBackupV4(budgets))
                assertTrue("Normal actual delete dismisses only on committed success",confirmDelete())
                val after=repository.captureManualBackupV4(budgets);assertValid(after)
                assertEquals(without(before,normal.id),after)
                marker("actual $route normal cancel no write; distinct confirm removes only normal456; exact unrelated primary/budget/provenance unchanged")
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                openRoute(history,missing)
                val before=repository.captureManualBackupV4(budgets);assertValid(before)
                openDelete(missing);assertEquals(before,repository.captureManualBackupV4(budgets))
                db.transactionDao().deleteById(missing.id)
                val authoritative=repository.captureManualBackupV4(budgets)
                assertEquals(without(before,missing.id),authoritative);assertValid(authoritative)
                verifyConfirm(missing)
                val dismissed=confirmDelete()
                val after=repository.captureManualBackupV4(budgets);assertValid(after)
                assertEquals(authoritative,after)
                marker("actual $route independently missing source remains absent; V4 unchanged; editor silently dismissed=$dismissed")
                if(dismissed)defects.add("Independently missing source silently treated as successful delete")
                else {
                    verifyStaleEditor(missing)
                    assertEquals(authoritative,repository.captureManualBackupV4(budgets))
                }
            }
            assertTrue("$route actual reviewed transaction deletion safety: ${defects.joinToString("; ")}",defects.isEmpty())
        }finally{db.close()}
    }
    protected suspend fun physical() {
        val context=ctx();val first=openDb(context);val second=openDb(context)
        val repository=TransactionRepository(context);val budgets=BudgetRepository(context)
        val trigger="fixture_reviewed_transaction_delete_abort"
        try {
            requireFresh(first,budgets)
            seed(first)
            budgets.setBudget(JalaliDate.currentJalaliYearMonth(),category.name,4321L)
            val baseline=repository.captureManualBackupV4(budgets);assertValid(baseline)
            assertEquals(2,first.smsProvenanceDao().all().size)
            val expected=source.toDomain()
            // Full immutable row comparison including raw optional fields.
            val newer=source.copy(title="Fixture newer physical title",amount=9001L,note="raw newer note",store="raw newer store")
            first.transactionDao().upsert(newer)
            val updated=repository.captureManualBackupV4(budgets);assertEquals(replace(baseline,newer),updated)
            assertEquals(ReviewedTransactionDeleteStatus.SOURCE_STALE,applyReviewedTransactionDelete(second,expected))
            assertEquals(updated,repository.captureManualBackupV4(budgets))
            first.transactionDao().deleteById(source.id)
            val missingState=repository.captureManualBackupV4(budgets)
            assertEquals(without(baseline,source.id),missingState);assertValid(missingState)
            assertEquals(ReviewedTransactionDeleteStatus.SOURCE_STALE,applyReviewedTransactionDelete(second,expected))
            assertEquals(missingState,repository.captureManualBackupV4(budgets))
            first.transactionDao().insertPayment(source)
            assertEquals(baseline,repository.captureManualBackupV4(budgets))
            // A late failure after the delete and a dependent synthetic update
            // must roll both changes back, through a different real handle.
            first.openHelper.writableDatabase.execSQL("CREATE TRIGGER $trigger AFTER DELETE ON transactions WHEN OLD.id='${source.id}' BEGIN UPDATE transactions SET note='late synthetic mutation' WHERE id='${sentinel.id}'; SELECT RAISE(ABORT,'synthetic reviewed delete late failure'); END")
            try {
                assertEquals(ReviewedTransactionDeleteStatus.FAILED,applyReviewedTransactionDelete(second,expected))
                assertEquals(baseline,repository.captureManualBackupV4(budgets))
            }finally{first.openHelper.writableDatabase.execSQL("DROP TRIGGER $trigger")}
            assertEquals(ReviewedTransactionDeleteStatus.APPLIED,applyReviewedTransactionDelete(first,expected))
            assertEquals(missingState,repository.captureManualBackupV4(budgets))
            assertEquals(ReviewedTransactionDeleteStatus.SOURCE_STALE,applyReviewedTransactionDelete(second,expected))
            assertEquals(missingState,repository.captureManualBackupV4(budgets))
            first.transactionDao().insertPayment(source)
            marker("physical changed/absent/duplicate reviewed delete and late-trigger rollback exact V4")
            var deletesWon=0;var editsWon=0
            repeat(8){attempt->
                val edit=ReviewedTransactionWrite(ReviewedTransactionKind.EDIT,expected,
                    expected.copy(title="Fixture concurrent edit $attempt",amount=6789L,note="race raw note",store="race raw store"),sourceAccount,category)
                val start=CompletableDeferred<Unit>()
                val outcomes=coroutineScope {
                    val deletion=async(Dispatchers.IO){start.await();applyReviewedTransactionDelete(first,expected)}
                    val modification=async(Dispatchers.IO){start.await();applyReviewedTransactionWrite(second,edit)}
                    start.complete(Unit);deletion.await() to modification.await()
                }
                val after=repository.captureManualBackupV4(budgets);assertValid(after)
                if(outcomes.first==ReviewedTransactionDeleteStatus.APPLIED){
                    assertEquals(ReviewedTransactionStatus.SOURCE_STALE,outcomes.second)
                    assertEquals(without(baseline,source.id),after);deletesWon++
                    first.transactionDao().insertPayment(source)
                }else {
                    assertEquals(ReviewedTransactionDeleteStatus.SOURCE_STALE,outcomes.first)
                    assertEquals(ReviewedTransactionStatus.APPLIED,outcomes.second)
                    assertEquals(replace(baseline,edit.proposed.toEntity()),after);editsWon++
                    first.transactionDao().upsert(source)
                }
                assertEquals(baseline,repository.captureManualBackupV4(budgets))
            }
            assertEquals(8,deletesWon+editsWon)
            marker("physical eight independent delete-vs-reviewed-edit races deleteWins=$deletesWon editWins=$editsWon; exact one winner, unrelated budget/provenance unchanged")
        }finally{
            first.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS $trigger")
            first.close();second.close()
        }
    }
}

// One method per truly fresh disposable matrix AVD. The previous same-class
// instrumentation methods shared disk state; no generic database cleanup.
@RunWith(AndroidJUnit4::class)
class HomeReviewedTransactionDeleteAndroidTest:TransactionReviewedDeleteSafetyFixture() {
    @Test fun actualHomeReviewedTransactionDeletePreservesIndependentNewerRow()=runBlocking{audit(false)}
}

@RunWith(AndroidJUnit4::class)
class HistoryReviewedTransactionDeleteAndroidTest:TransactionReviewedDeleteSafetyFixture() {
    @Test fun actualHistoryReviewedTransactionDeletePreservesIndependentNewerRow()=runBlocking{audit(true)}
}

@RunWith(AndroidJUnit4::class)
class PhysicalReviewedTransactionDeleteAndroidTest:TransactionReviewedDeleteSafetyFixture() {
    @Test fun physicalReviewedTransactionDeleteRejectsStaleRollbackAndConcurrentEdit()=runBlocking{physical()}
}
