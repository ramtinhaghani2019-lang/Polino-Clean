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
import androidx.test.uiautomator.StaleObjectException
import com.polino.app.BuildConfig
import com.polino.app.MainActivity
import com.polino.app.dashboard.JalaliDate
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/** Diagnostic only: real Home/History transaction dialog and independent
 * disposable synthetic Room writes; no actual user records or settings. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class TransactionEditCopySafetyAndroidTest {
    @get:Rule val composeRule=createEmptyComposeRule()
    private val sourceAccount=AccountEntity("fixture-edit-account","Fixture Source Account")
    private val reserve=AccountEntity("fixture-edit-reserve","Fixture Reserve Account")
    private val fresh=AccountEntity("fixture-edit-fresh","Fixture Fresh Account")
    private val category=CategoryEntity("Fixture edit expense",false)
    private val stamp=System.currentTimeMillis()
    private val source=TransactionEntity("fixture-edit-source","Fixture editable source",1234567L,false,category.name,stamp,sourceAccount.id,"original note","original store")
    private val other=TransactionEntity("fixture-edit-other","Fixture other editable",777L,false,category.name,stamp-1000L,sourceAccount.id,"other note","other store")
    private val sentinel=TransactionEntity("fixture-edit-sentinel","Fixture untouched ledger",88L,false,category.name,stamp-2000L,sourceAccount.id,"keep note","keep store")
    private fun ctx():Context {
        assertTrue("Disposable debug emulator required",BuildConfig.DEBUG&&android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        return ApplicationProvider.getApplicationContext()
    }
    private fun openDb(context:Context)=Room.databaseBuilder(context,PolinoDatabase::class.java,"polino_db").build()
    private fun device()=UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private fun marker(s:String){android.util.Log.i("PolinoEditCopyFixture",s)}
    private suspend fun requireFresh(db:PolinoDatabase,budgets:BudgetRepository) {
        assertTrue("Fresh synthetic primary required",CompleteBackupV3(snapshotPrimaryV3(db),emptyList()).tableCounts().values.all{it==0})
        assertTrue(db.smsProvenanceDao().all().isEmpty())
        assertTrue(budgets.getAllBudgets().isEmpty())
    }
    private suspend fun seed(db:PolinoDatabase) {
        db.withTransaction {
            db.accountDao().upsert(sourceAccount);db.accountDao().upsert(reserve);db.accountDao().upsert(fresh)
            db.categoryDao().upsert(category)
            listOf(source,other,sentinel).forEach{db.transactionDao().insertPayment(it)}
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
    private fun revealActualCopyOnceIfClipped(node:SemanticsNodeInteraction) {
        val copy=node.fetchSemanticsNode()
        assertTrue("Actual clipped control must be exact Copy",
            copy.config.getOrNull(SemanticsProperties.Text)?.any{it.text=="تکثیر این تراکنش"}==true)
        val scroll=SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy) and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and hasAnyAncestor(isDialog())
        val containers=composeRule.onAllNodes(scroll,useUnmergedTree=true).fetchSemanticsNodes()
        assertEquals("Unique live transaction dialog vertical scroll container",1,containers.size)
        val live=containers.single()
        val axis=live.config[SemanticsProperties.VerticalScrollAxisRange]
        val before=axis.value()
        val max=axis.maxValue()
        val remaining=max-before
        assertTrue("Actual bounded positive remaining dialog scroll",!axis.reverseScrolling&&remaining.isFinite()&&remaining>0f&&remaining<=2000f)
        // The first action can stop short on API 26 (observed 25/198).
        // Allow at most one more real scroll only after measured positive progress
        // in the very same dialog, to the very same still-clipped control.
        val targetId=copy.id
        var previous=before
        repeat(2) { attempt ->
            val active=composeRule.onAllNodes(scroll,useUnmergedTree=true).fetchSemanticsNodes()
            assertEquals("Unique unchanged live transaction dialog scroll",1,active.size)
            assertEquals("Actual Copy dialog identity unchanged",live.id,active.single().id)
            val current=active.single().config[SemanticsProperties.VerticalScrollAxisRange]
            val start=current.value()
            val end=current.maxValue()
            assertTrue("Actual Copy range unchanged and bounded",
                start.isFinite()&&end.isFinite()&&!current.reverseScrolling&&end==max&&start>=previous&&start<end)
            assertEquals("Actual Copy target identity unchanged",targetId,node.fetchSemanticsNode().id)
            marker("actual clipped Copy scoped scroll attempt=${attempt+1} id=${live.id} range=$start/$end bounds=${node.fetchSemanticsNode().boundsInRoot}")
            composeRule.onNode(scroll,useUnmergedTree=true).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.ScrollBy){action->assertTrue("Actual dialog scroll action",action(0f,end-start))}
            composeRule.waitForIdle()
            var lastObserved=""
            var observed=start
            var displayed=false
            try {
                composeRule.waitUntil(2500) {
                    val observedContainers=composeRule.onAllNodes(scroll,useUnmergedTree=true).fetchSemanticsNodes()
                    if(observedContainers.size!=1||observedContainers.single().id!=live.id)
                        throw AssertionError("Actual Copy scroll dialog replaced or ambiguous")
                    val observedAxis=observedContainers.single().config[SemanticsProperties.VerticalScrollAxisRange]
                    observed=observedAxis.value()
                    if(!observed.isFinite()||observedAxis.maxValue()!=max||observedAxis.reverseScrolling||observed<start||observed>max)
                        throw AssertionError("Actual Copy scroll range invalid or changed")
                    val target=node.fetchSemanticsNode()
                    if(target.id!=targetId)throw AssertionError("Actual Copy target replaced during scroll")
                    displayed=runCatching{node.assertIsDisplayed()}.isSuccess
                    lastObserved="range=$observed/$max bounds=${target.boundsInRoot} displayed=$displayed"
                    displayed
                }
            } catch(_:ComposeTimeoutException) {
                // A measured partial scroll is not a pass and never authorizes a click.
            } finally {
                marker("actual Copy post-scroll observation attempt=${attempt+1}: $lastObserved")
            }
            if(displayed) {
                node.assertIsDisplayed()
                marker("actual Copy displayed after ${attempt+1} scoped dialog scroll(s)")
                return
            }
            assertTrue("Actual Copy partial progress, still within original range",observed>start&&observed<max)
            previous=observed
        }
        node.assertIsDisplayed()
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
                val exactCopy=node.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.any{it.text=="تکثیر این تراکنش"}==true
                if(exactCopy)revealActualCopyOnceIfClipped(node)
                else try{node.performScrollTo()}catch(_:AssertionError){}catch(_:IllegalStateException){}
            }
            return node.assertIsDisplayed()
        }catch(e:Throwable){throw AssertionError(diagnostics(label),e)}
    }
    // Date labels also occur in the Home chart. Only the actual edit dialog
    // may satisfy the date assertion or receive an edit-calendar click.
    private fun actualEditDateControl(label:String,clickable:Boolean):SemanticsNodeInteraction {
        val dialogScope=hasAnyAncestor(isDialog())
        val matcher=dialogScope and hasText(label) and
            (if(clickable)hasClickAction() else SemanticsMatcher.keyIsDefined(SemanticsProperties.Text))
        try {
            composeRule.waitForIdle()
            composeRule.waitUntil(15000){composeRule.onAllNodes(matcher).fetchSemanticsNodes().size==1}
            val node=composeRule.onNode(matcher).assertExists()
            if(runCatching{node.assertIsDisplayed()}.isFailure) {
                val scroll=SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy) and
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and dialogScope
                val containers=composeRule.onAllNodes(scroll,useUnmergedTree=true).fetchSemanticsNodes()
                assertEquals("Unique actual edit dialog vertical scroller",1,containers.size)
                val scrollerId=containers.single().id
                val targetId=node.fetchSemanticsNode().id
                val initialAxis=containers.single().config[SemanticsProperties.VerticalScrollAxisRange]
                val max=initialAxis.maxValue()
                var previous=initialAxis.value()
                repeat(2) { attempt ->
                    val live=composeRule.onAllNodes(scroll,useUnmergedTree=true).fetchSemanticsNodes()
                    assertEquals(1,live.size);assertEquals(scrollerId,live.single().id)
                    assertEquals(targetId,node.fetchSemanticsNode().id)
                    val axis=live.single().config[SemanticsProperties.VerticalScrollAxisRange]
                    val start=axis.value()
                    assertTrue("Measured bounded forward edit-date scroll",
                        start.isFinite()&&max.isFinite()&&!axis.reverseScrolling&&axis.maxValue()==max&&
                        start>=previous&&max-start>0f&&max-start<=2000f)
                    marker("actual edit date clipped $label; scroll attempt=${attempt+1} range=$start/$max")
                    composeRule.onNode(scroll,useUnmergedTree=true).assertIsDisplayed()
                        .performSemanticsAction(SemanticsActions.ScrollBy){action->assertTrue(action(0f,max-start))}
                    composeRule.waitForIdle()
                    var observed=start
                    var displayed=false
                    try {
                        composeRule.waitUntil(2500) {
                            val now=composeRule.onAllNodes(scroll,useUnmergedTree=true).fetchSemanticsNodes()
                            assertEquals(1,now.size);assertEquals(scrollerId,now.single().id)
                            val a=now.single().config[SemanticsProperties.VerticalScrollAxisRange]
                            observed=a.value()
                            assertTrue(observed.isFinite()&&a.maxValue()==max&&!a.reverseScrolling&&observed>=start&&observed<=max)
                            assertEquals(targetId,node.fetchSemanticsNode().id)
                            displayed=runCatching{node.assertIsDisplayed()}.isSuccess
                            displayed
                        }
                    }catch(_:ComposeTimeoutException){}
                    marker("actual edit date post-scroll label=$label range=$observed/$max displayed=$displayed")
                    if(displayed)return node.assertIsDisplayed()
                    assertTrue("Measured partial positive progress only",observed>start&&observed<max)
                    previous=observed
                }
            }
            return node.assertIsDisplayed()
        }catch(e:Throwable){throw AssertionError(diagnostics("actual edit dialog $label"),e)}
    }
    private fun requireEditDate(label:String) {
        actualEditDateControl(label,false)
    }
    private fun openEditCalendar() {
        actualEditDateControl("تغییر تاریخ",true).assertIsEnabled().performClick()
        composeRule.waitForIdle()
        marker("actual scoped edit calendar click")
    }
    private fun dismissObservedDateStageIme(waitForAppearance:Boolean=false) {
        if(waitForAppearance&&observeIme()!="VISIBLE") {
            try{composeRule.waitUntil(5000){observeIme()=="VISIBLE"}}catch(_:ComposeTimeoutException){}
        }
        var ime=observeIme()
        if(ime=="UNKNOWN")composeRule.waitUntil(5000){ime=observeIme();ime!="UNKNOWN"}
        if(ime=="VISIBLE") {
            marker("actual visible IME; single Back before date stage")
            assertTrue(device().pressKeyCode(android.view.KeyEvent.KEYCODE_BACK))
            composeRule.waitUntil(10000){observeIme()=="ABSENT"}
        }else assertEquals("ABSENT",ime)
        composeRule.waitForIdle()
    }
    private fun openHistoryDateThroughSearch(row:TransactionEntity) {
        denyFixturePermissions()
        locate(hasContentDescription("لوگوی پولینو"),"لوگوی پولینو")
        tap("مشاهده همه ›")
        requireText("تراکنش‌ها")
        val label="جستجو در عنوان، یادداشت و فروشگاه"
        val field=hasText(label) and hasSetTextAction()
        locate(field,label).performTextReplacement(row.title)
        composeRule.waitUntil(12000){
            val matches=composeRule.onAllNodes(field).fetchSemanticsNodes()
            matches.size==1&&matches.single().config.getOrNull(SemanticsProperties.EditableText)?.text==row.title
        }
        dismissObservedDateStageIme(true)
        requireText("تراکنش‌ها")
        assertEquals(row.title,locate(field,label).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text)
        // Search gives a visible unique actual row; do not ask an arbitrary
        // lazy scroller to discover a currently uncomposed fifth row.
        val rowMatcher=hasText(row.title) and hasClickAction() and !hasSetTextAction()
        composeRule.waitUntil(12000){composeRule.onAllNodes(rowMatcher).fetchSemanticsNodes().size==1}
        composeRule.onNode(rowMatcher).assertIsDisplayed().assertIsEnabled().performClick()
        composeRule.waitForIdle()
        requireText("ویرایش تراکنش")
        marker("actual History search found exact visible row; opened edit")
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
    private fun observeIme():String {
        var unknown=false
        for(pkg in listOf("com.google.android.inputmethod.latin","com.android.inputmethod.latin")) {
            try {
                for(node in device().findObjects(By.pkg(pkg))) {
                    try {
                        val b=node.visibleBounds
                        if(b.width()>0&&b.height()>0)return "VISIBLE"
                    }catch(_:StaleObjectException){unknown=true}
                }
            }catch(_:StaleObjectException){unknown=true}
        }
        return if(unknown)"UNKNOWN" else "ABSENT"
    }
    private fun setTitle(value:String) {
        val matcher=hasText("عنوان") and hasSetTextAction()
        locate(matcher,"عنوان").performTextReplacement(value)
        composeRule.waitUntil(12000) {
            val nodes=composeRule.onAllNodes(matcher).fetchSemanticsNodes()
            nodes.size==1&&nodes.single().config.getOrNull(SemanticsProperties.EditableText)?.text==value
        }
        if(observeIme()!="VISIBLE")try{composeRule.waitUntil(5000){observeIme()=="VISIBLE"}}catch(_:ComposeTimeoutException){}
        var ime=observeIme()
        if(ime=="UNKNOWN")composeRule.waitUntil(5000){ime=observeIme();ime!="UNKNOWN"}
        if(ime=="VISIBLE") {
            marker("actual IME visible; one observed Back after exact title edit")
            val injected=device().pressKeyCode(android.view.KeyEvent.KEYCODE_BACK)
            composeRule.waitUntil(10000){observeIme()=="ABSENT"}
            assertTrue(injected)
        }else assertEquals("ABSENT",ime)
        composeRule.waitForIdle()
        val field=locate(matcher,"عنوان")
        assertEquals(value,field.fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text)
        requireText("ویرایش تراکنش")
        marker("actual exact displayed title verified after IME absence")
    }
    private fun requireRawTitle(value:String) {
        val matcher=hasText("عنوان") and SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText)
        val node=locate(matcher,"عنوان exact retained")
        assertEquals(value,node.fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text)
    }
    private fun chooseAccount(label:String) {tap("انتخاب حساب");tap(label);locate(hasText(label) and hasClickAction(),label)}
    private fun chooseCategory(label:String) {tap("انتخاب دسته");tap(label);locate(hasText(label) and hasClickAction(),label)}
    private fun awaitTerminal(action:String) {
        try {
            composeRule.waitUntil(20_000){
                composeRule.onAllNodes(hasText("ویرایش تراکنش")).fetchSemanticsNodes().isEmpty() ||
                    ReviewedTransactionStatus.entries.filter{it!=ReviewedTransactionStatus.APPLIED}.any{status->
                        composeRule.onAllNodes(hasText(status.message)).fetchSemanticsNodes().isNotEmpty()
                    }
            }
            marker("actual $action reached terminal dialog state; dismissed=${composeRule.onAllNodes(hasText("ویرایش تراکنش")).fetchSemanticsNodes().isEmpty()}")
        }catch(e:Throwable){throw AssertionError(diagnostics(action),e)}
    }
    private fun row(data:CompleteBackupV4,id:String)=data.legacy.primary.transactions.singleOrNull{it.id==id}
    private fun rowsAdded(before:CompleteBackupV4,after:CompleteBackupV4):List<TransactionEntity> {
        val old=before.legacy.primary.transactions.map{it.id}.toSet()
        return after.legacy.primary.transactions.filter{it.id !in old}
    }
    private fun checkOnlyRow(before:CompleteBackupV4,after:CompleteBackupV4,expected:TransactionEntity) {
        val p=after.legacy.primary
        assertEquals(expected,row(after,expected.id))
        assertEquals(before,after.copy(legacy=after.legacy.copy(primary=p.copy(
            transactions=p.transactions.map{if(it.id==expected.id)row(before,expected.id)!! else it}))))
        assertValid(after)
    }
    @Test fun actualHomeStaleEditKeepsAuthoritativeRowAndNoOrphan()=runBlocking {
        val context=ctx();val db=openDb(context);val repository=TransactionRepository(context);val budgets=BudgetRepository(context)
        requireFresh(db,budgets)
        val failures=mutableListOf<String>()
        try {
            seed(db)
            ActivityScenario.launch(MainActivity::class.java).use {
                openHome(source)
                setTitle("Fixture reviewed stale title")
                val newer=source.copy(amount=9001L,note="newer physical note",store="newer physical store")
                db.transactionDao().upsert(newer)
                val before=repository.captureManualBackupV4(budgets)
                assertValid(before);assertEquals(newer,row(before,source.id))
                tap("ذخیره");awaitTerminal("stale edit")
                val after=repository.captureManualBackupV4(budgets)
                requireText(ReviewedTransactionStatus.SOURCE_STALE.message)
                requireRawTitle("Fixture reviewed stale title")
                locate(hasText("ذخیره"),"stale source Save").assertIsNotEnabled()
                val actual=row(after,source.id)
                marker("actual Home stale same-ID edit: authoritative amount=${newer.amount}, observed amount=${actual?.amount}, newer raw note/store kept=${actual?.note==newer.note&&actual?.store==newer.store}; physical exact=${after==before}")
                if(after!=before)failures.add("Actual stale edit overwrote the newer row or other raw V4 records")
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                openHome(other)
                setTitle("Fixture reviewed reserve title")
                tap(sourceAccount.name)
                tap(reserve.name)
                locate(hasText(reserve.name) and hasClickAction(),reserve.name)
                val review=repository.reviewAccountDeletion(reserve)
                assertEquals(AccountDeletionStatus.READY,review.status)
                assertEquals(AccountDeletionStatus.DELETED,repository.deleteReviewedAccount(review).status)
                val before=repository.captureManualBackupV4(budgets)
                assertValid(before);assertFalse(before.legacy.primary.accounts.any{it.id==reserve.id})
                tap("ذخیره");awaitTerminal("stale-account edit")
                val after=repository.captureManualBackupV4(budgets)
                val actual=row(after,other.id);val v4=validateStandaloneV4(after)
                marker("actual Home selected then independently reviewed-deleted account: stored account=${actual?.accountId}; accountExists=${after.legacy.primary.accounts.any{it.id==reserve.id}}; V4 valid=${v4.valid}; issues=${v4.legacyIssues.map{it.table+":"+it.field}}; exact=${after==before}")
                if(after!=before||!v4.valid)failures.add("Actual edit accepted stale deleted account or changed raw V4")
                requireText(ReviewedTransactionStatus.ACCOUNT_STALE.message)
                requireRawTitle("Fixture reviewed reserve title")
                locate(hasText("انتخاب حساب") and hasClickAction(),"cleared stale account")
                tap("ذخیره")
                requireText("حساب را انتخاب کنید.")
                assertEquals(before,repository.captureManualBackupV4(budgets))
                chooseAccount(fresh.name)
                tap("ذخیره");awaitTerminal("explicit fresh account after stale selection")
                checkOnlyRow(before,repository.captureManualBackupV4(budgets),
                    other.copy(title="Fixture reviewed reserve title",accountId=fresh.id))
                marker("actual stale account retry requires fresh explicit selection; preserved raw title and exact one reviewed edit")
            }
            assertTrue(failures.joinToString("\n"),failures.isEmpty())
        }finally{db.clearAllTables();db.close()}
    }
    @Test fun actualHistoryDuplicateRejectsIndependentlyDeletedSource()=runBlocking {
        val context=ctx();val db=openDb(context);val repository=TransactionRepository(context);val budgets=BudgetRepository(context)
        requireFresh(db,budgets)
        try {
            seed(db)
            ActivityScenario.launch(MainActivity::class.java).use {
                openHistory(source)
                db.transactionDao().deleteById(source.id)
                val before=repository.captureManualBackupV4(budgets)
                assertValid(before);assertNull(row(before,source.id))
                tap("تکثیر این تراکنش");awaitTerminal("stale source duplicate")
                val after=repository.captureManualBackupV4(budgets)
                requireText(ReviewedTransactionStatus.SOURCE_STALE.message)
                requireRawTitle(source.title)
                locate(hasText("تکثیر این تراکنش"),"stale source copy").assertIsNotEnabled()
                val added=rowsAdded(before,after)
                marker("actual History stale deleted source duplicate: new rows=${added.size}; sourceStillAbsent=${row(after,source.id)==null}; copiedOldFields=${added.any{it.copy(id=source.id)==source}}; exact=${after==before}")
                assertEquals("Copy of independently deleted source must not write any row",before,after)
            }
        }finally{db.clearAllTables();db.close()}
    }
    @Test fun actualNormalHomeEditAndHistoryCopyPreserveExactLedger()=runBlocking {
        val context=ctx();val db=openDb(context);val repository=TransactionRepository(context);val budgets=BudgetRepository(context)
        requireFresh(db,budgets)
        try {
            seed(db)
            val edited=source.copy(title="Fixture normal reviewed title")
            val calendarZone=ZoneId.systemDefault()
            val initialDay=Instant.ofEpochMilli(source.dateMillis).atZone(calendarZone).toLocalDate()
            val calendar=ManualCalendarActualControls(context.resources.configuration.locales[0],::locate) { composeRule.waitForIdle() }
            ActivityScenario.launch(MainActivity::class.java).use {
                openHome(source)
                val before=repository.captureManualBackupV4(budgets);assertValid(before)
                val initialDateLabel="تاریخ: ${JalaliDate.formatJalali(source.dateMillis)}"
                dismissObservedDateStageIme()
                requireText("ویرایش تراکنش")
                requireEditDate(initialDateLabel)
                assertEquals(before,repository.captureManualBackupV4(budgets))
                openEditCalendar()
                calendar.assertSelected(initialDay)
                calendar.selectOther(ManualCalendarActualControls.otherDayInMonth(initialDay))
                calendar.finish(false)
                requireEditDate(initialDateLabel)
                assertEquals(before,repository.captureManualBackupV4(budgets))
                openEditCalendar()
                calendar.assertSelected(initialDay)
                calendar.finish(true)
                requireEditDate(initialDateLabel)
                assertEquals(before,repository.captureManualBackupV4(budgets))
                assertEquals(calendarZone,ZoneId.systemDefault())
                setTitle(edited.title)
                tap("ذخیره");awaitTerminal("normal Home edit")
                val after=repository.captureManualBackupV4(budgets)
                checkOnlyRow(before,after,edited)
                assertEquals("Actual same-date Home edit retains exact legacy timestamp",source.dateMillis,row(after,source.id)!!.dateMillis)
                marker("actual Home calendar cancel/reopen/same day retained exact legacy timestamp")
                marker("normal actual Home edit exact one row and all unrelated V4 unchanged")
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                openHistory(edited)
                val before=repository.captureManualBackupV4(budgets);assertValid(before)
                setTitle("Fixture unsaved copy draft")
                tap("تکثیر این تراکنش")
                requireText("تکثیر از تراکنش اصلی انجام می‌شود؛ ابتدا تغییرات را ذخیره یا لغو کنید.")
                requireRawTitle("Fixture unsaved copy draft")
                assertEquals(before,repository.captureManualBackupV4(budgets))
                marker("actual copy with unsaved raw draft blocked, raw title preserved")
                tap("انصراف")
                tap(edited.title);requireText("ویرایش تراکنش")
                tap("تکثیر این تراکنش");awaitTerminal("normal History copy")
                val after=repository.captureManualBackupV4(budgets)
                val added=rowsAdded(before,after)
                assertEquals(1,added.size)
                assertEquals(edited,added.single().copy(id=edited.id))
                assertTrue(added.single().id.isNotBlank()&&added.single().id!=edited.id)
                val p=after.legacy.primary
                assertEquals(before,after.copy(legacy=after.legacy.copy(primary=p.copy(
                    transactions=p.transactions.filterNot{it.id==added.single().id}))))
                assertValid(after)
                marker("normal actual History copy exactly one fresh id, old source/unrelated raw V4 unchanged")
                tap(other.title);requireText("ویرایش تراکنش")
                val beforeRapid=repository.captureManualBackupV4(budgets)
                val control=locate(hasText("تکثیر این تراکنش") and hasClickAction(),"actual rapid copy").assertIsEnabled()
                val click=control.fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
                composeRule.runOnIdle { assertTrue(click());assertTrue(click()) }
                awaitTerminal("rapid two actual copy events")
                val rapid=repository.captureManualBackupV4(budgets)
                val newRapid=rowsAdded(beforeRapid,rapid)
                assertEquals(1,newRapid.size);assertEquals(other,newRapid.single().copy(id=other.id))
                val rapidPrimary=rapid.legacy.primary
                assertEquals(beforeRapid,rapid.copy(legacy=rapid.legacy.copy(primary=rapidPrimary.copy(
                    transactions=rapidPrimary.transactions.filterNot{it.id==newRapid.single().id}))))
                assertValid(rapid)
                marker("rapid two actual copy events produce exactly one fresh row; prior ledger unchanged")
            }
            // Reopen the actual History page in a fresh activity after every
            // original copy/rapid assertion. Actual search selects the row;
            // the ledger itself is untouched between stages.
            ActivityScenario.launch(MainActivity::class.java).use {
                val historyBefore=repository.captureManualBackupV4(budgets)
                assertValid(historyBefore)
                assertEquals(sentinel,row(historyBefore,sentinel.id))
                openHistoryDateThroughSearch(sentinel)
                assertEquals(historyBefore,repository.captureManualBackupV4(budgets))
                val storedDay=Instant.ofEpochMilli(sentinel.dateMillis).atZone(calendarZone).toLocalDate()
                val chosenDay=ManualCalendarActualControls.otherDayInMonth(storedDay)
                val chosenMillis=chosenDay.atStartOfDay(calendarZone).toInstant().toEpochMilli()
                dismissObservedDateStageIme()
                requireText("ویرایش تراکنش")
                requireEditDate("تاریخ: ${JalaliDate.formatJalali(sentinel.dateMillis)}")
                assertEquals(historyBefore,repository.captureManualBackupV4(budgets))
                openEditCalendar()
                calendar.assertSelected(storedDay)
                calendar.selectOther(chosenDay)
                calendar.finish(true)
                requireEditDate("تاریخ: ${JalaliDate.formatJalali(chosenMillis)}")
                assertEquals(historyBefore,repository.captureManualBackupV4(budgets))
                assertEquals(calendarZone,ZoneId.systemDefault())
                tap("ذخیره");awaitTerminal("actual History calendar change")
                val historyAfter=repository.captureManualBackupV4(budgets)
                checkOnlyRow(historyBefore,historyAfter,sentinel.copy(dateMillis=chosenMillis))
                marker("actual History date change exact local start, all unrelated V4 unchanged")
            }
        }finally{db.clearAllTables();db.close()}
    }
    @Test fun actualHomeChangedAccountAndCategoryRequireExplicitReselection()=runBlocking {
        val context=ctx();val db=openDb(context);val repository=TransactionRepository(context);val budgets=BudgetRepository(context)
        requireFresh(db,budgets)
        try {
            seed(db)
            val renamed=sourceAccount.copy(name="Fixture Renamed Account")
            ActivityScenario.launch(MainActivity::class.java).use {
                openHome(source)
                setTitle("Fixture reviewed after account rename")
                db.accountDao().upsert(renamed)
                val before=repository.captureManualBackupV4(budgets);assertValid(before)
                tap("ذخیره");awaitTerminal("same-ID stale account")
                requireText(ReviewedTransactionStatus.ACCOUNT_STALE.message)
                requireRawTitle("Fixture reviewed after account rename")
                locate(hasText("انتخاب حساب") and hasClickAction(),"cleared renamed account")
                assertEquals(before,repository.captureManualBackupV4(budgets))
                tap("ذخیره");requireText("حساب را انتخاب کنید.")
                assertEquals(before,repository.captureManualBackupV4(budgets))
                chooseAccount(renamed.name)
                tap("ذخیره");awaitTerminal("explicit renamed account review")
                checkOnlyRow(before,repository.captureManualBackupV4(budgets),source.copy(title="Fixture reviewed after account rename"))
                marker("actual same-ID account rename requires fresh choice; exact raw and old ledger preserved until review")
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                openHome(other)
                setTitle("Fixture reviewed after category parent")
                val parent=CategoryEntity("Fixture edit parent expense",false)
                db.categoryDao().upsert(parent)
                db.categoryDao().upsert(category.copy(parentId=parent.name))
                val before=repository.captureManualBackupV4(budgets);assertValid(before)
                tap("ذخیره");awaitTerminal("same-key stale category")
                requireText(ReviewedTransactionStatus.CATEGORY_STALE.message)
                requireRawTitle("Fixture reviewed after category parent")
                locate(hasText("انتخاب دسته") and hasClickAction(),"cleared reparented category")
                assertEquals(before,repository.captureManualBackupV4(budgets))
                tap("ذخیره");requireText("دسته را انتخاب کنید.")
                assertEquals(before,repository.captureManualBackupV4(budgets))
                chooseCategory(category.name)
                tap("ذخیره");awaitTerminal("explicit reparented category review")
                checkOnlyRow(before,repository.captureManualBackupV4(budgets),other.copy(title="Fixture reviewed after category parent"))
                marker("actual same-key category parent change requires fresh choice; independent reviewed account and raw fields preserved")
            }
        }finally{db.clearAllTables();db.close()}
    }

    @Test fun actualHistoricalOrphanChoicesNeverBootstrapInHomeOrHistory()=runBlocking {
        val context=ctx();val db=openDb(context);val repository=TransactionRepository(context);val budgets=BudgetRepository(context)
        requireFresh(db,budgets)
        try {
            // Warm actual empty Home: normal default bootstrap remains available.
            ActivityScenario.launch(MainActivity::class.java).use {
                denyFixturePermissions();locate(hasContentDescription("لوگوی پولینو"),"لوگوی پولینو")
                composeRule.waitUntil(20_000){runBlocking{db.accountDao().getAll().any{it.id=="main"}&&
                    db.categoryDao().getAll().any{it.name==FALLBACK_CATEGORY}}}
                marker("actual genuine fresh empty ledger defaults established")
            }
            db.accountDao().getAll().forEach{db.accountDao().deleteById(it.id)}
            db.categoryDao().getAll().forEach{db.categoryDao().deleteByName(it.name)}
            val historical=source.copy(id="fixture-historical-orphan",title="Fixture historical orphan",accountId="main",category=FALLBACK_CATEGORY)
            db.transactionDao().insertPayment(historical)
            val before=repository.captureManualBackupV4(budgets)
            assertFalse(validateStandaloneV4(before).valid)
            ActivityScenario.launch(MainActivity::class.java).use {
                openHome(historical)
                locate(hasText("انتخاب حساب") and hasClickAction(),"no implicit main")
                locate(hasText("انتخاب دسته") and hasClickAction(),"no implicit fallback")
                tap("ذخیره");requireText("حساب را انتخاب کنید.")
                assertTrue(db.accountDao().getAll().isEmpty());assertTrue(db.categoryDao().getAll().isEmpty())
                assertEquals(before,repository.captureManualBackupV4(budgets))
                marker("actual Home historical orphan shows explicit missing choices; no default seeds or row mutation")
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                openHistory(historical)
                locate(hasText("انتخاب حساب") and hasClickAction(),"no History implicit main")
                locate(hasText("انتخاب دسته") and hasClickAction(),"no History implicit fallback")
                tap("تکثیر این تراکنش");requireText("حساب را انتخاب کنید.")
                assertTrue(db.accountDao().getAll().isEmpty());assertTrue(db.categoryDao().getAll().isEmpty())
                assertEquals(before,repository.captureManualBackupV4(budgets))
                marker("actual History historical orphan remains exact; missing-account copy rejected with no seeds")
            }
        }finally{db.clearAllTables();db.close()}
    }

    @Test fun physicalReviewedTransactionEditCopyRejectStaleConflictRollbackAndConcurrentWrites()=runBlocking {
        val context=ctx();val db=openDb(context);val repository=TransactionRepository(context);val budgets=BudgetRepository(context)
        requireFresh(db,budgets)
        val triggerEdit="fixture_reviewed_transaction_edit_abort"
        val triggerCopy="fixture_reviewed_transaction_copy_abort"
        try {
            seed(db)
            val expected=source.toDomain()
            val edit=ReviewedTransactionWrite(ReviewedTransactionKind.EDIT,expected,expected.copy(title="Fixture physical edit"),sourceAccount,category)
            val copy=ReviewedTransactionWrite(ReviewedTransactionKind.COPY,expected,expected.copy(id="fixture-reviewed-copy"),sourceAccount,category)
            val baseline=repository.captureManualBackupV4(budgets);assertValid(baseline)
            // Exact source is compared, not merely its ID.
            db.transactionDao().upsert(source.copy(amount=9001L,note="newer",store="newer store"))
            val updated=repository.captureManualBackupV4(budgets)
            assertEquals(ReviewedTransactionStatus.SOURCE_STALE,repository.saveReviewedTransaction(edit))
            assertEquals(ReviewedTransactionStatus.SOURCE_STALE,repository.saveReviewedTransaction(copy))
            assertEquals(updated,repository.captureManualBackupV4(budgets))
            db.transactionDao().upsert(source)
            db.transactionDao().deleteById(source.id)
            val deleted=repository.captureManualBackupV4(budgets)
            assertEquals(ReviewedTransactionStatus.SOURCE_STALE,repository.saveReviewedTransaction(edit))
            assertEquals(ReviewedTransactionStatus.SOURCE_STALE,repository.saveReviewedTransaction(copy))
            assertEquals(deleted,repository.captureManualBackupV4(budgets))
            db.transactionDao().insertPayment(source)
            assertEquals(baseline,repository.captureManualBackupV4(budgets))
            marker("physical changed/deleted sources reject edit/copy with no resurrection or overwrite")

            db.accountDao().upsert(sourceAccount.copy(name="Fixture renamed physical account"))
            val renamedAccount=repository.captureManualBackupV4(budgets)
            assertEquals(ReviewedTransactionStatus.ACCOUNT_STALE,repository.saveReviewedTransaction(edit))
            assertEquals(ReviewedTransactionStatus.ACCOUNT_STALE,repository.saveReviewedTransaction(copy))
            assertEquals(renamedAccount,repository.captureManualBackupV4(budgets))
            db.accountDao().upsert(sourceAccount)
            val toReserve=edit.copy(proposed=edit.proposed.copy(accountId=reserve.id),account=reserve)
            assertEquals(AccountDeletionStatus.DELETED,repository.deleteReviewedAccount(repository.reviewAccountDeletion(reserve)).status)
            val noReserve=repository.captureManualBackupV4(budgets)
            assertEquals(ReviewedTransactionStatus.ACCOUNT_STALE,repository.saveReviewedTransaction(toReserve))
            assertEquals(noReserve,repository.captureManualBackupV4(budgets))
            db.accountDao().upsert(reserve)

            val parent=CategoryEntity("Fixture physical parent",false)
            db.categoryDao().upsert(parent);db.categoryDao().upsert(category.copy(parentId=parent.name))
            val reparented=repository.captureManualBackupV4(budgets)
            assertEquals(ReviewedTransactionStatus.CATEGORY_STALE,repository.saveReviewedTransaction(edit))
            assertEquals(ReviewedTransactionStatus.CATEGORY_STALE,repository.saveReviewedTransaction(copy))
            assertEquals(reparented,repository.captureManualBackupV4(budgets))
            db.categoryDao().upsert(category);db.categoryDao().deleteByName(parent.name)
            val unused=CategoryEntity("Fixture unused category",false)
            db.categoryDao().upsert(unused)
            val toUnused=edit.copy(proposed=edit.proposed.copy(category=unused.name),category=unused)
            db.categoryDao().deleteByName(unused.name)
            val noCategory=repository.captureManualBackupV4(budgets)
            assertEquals(ReviewedTransactionStatus.CATEGORY_STALE,repository.saveReviewedTransaction(toUnused))
            assertEquals(noCategory,repository.captureManualBackupV4(budgets))
            assertEquals(baseline,repository.captureManualBackupV4(budgets))
            marker("physical renamed/deleted account and reparented/deleted category reject independently; exact raw V4")

            // No possible pre-existing ID is a successful copy, even identical.
            db.transactionDao().insertPayment(copy.proposed.toEntity())
            val identicalCollision=repository.captureManualBackupV4(budgets)
            assertEquals(ReviewedTransactionStatus.ID_CONFLICT,repository.saveReviewedTransaction(copy))
            assertEquals(identicalCollision,repository.captureManualBackupV4(budgets))
            db.transactionDao().deleteById(copy.proposed.id)
            val wrongCollision=copy.copy(proposed=expected.copy(id=sentinel.id))
            assertEquals(ReviewedTransactionStatus.ID_CONFLICT,repository.saveReviewedTransaction(wrongCollision))
            assertEquals(baseline,repository.captureManualBackupV4(budgets))

            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER $triggerEdit BEFORE UPDATE ON transactions WHEN NEW.id='${source.id}' AND NEW.title='Fixture physical edit' BEGIN SELECT RAISE(ABORT,'synthetic reviewed edit update'); END")
            assertEquals(ReviewedTransactionStatus.FAILED,repository.saveReviewedTransaction(edit))
            assertEquals(baseline,repository.captureManualBackupV4(budgets))
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER $triggerEdit")
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER $triggerCopy BEFORE INSERT ON transactions WHEN NEW.id='${copy.proposed.id}' BEGIN SELECT RAISE(ABORT,'synthetic reviewed copy insert'); END")
            assertEquals(ReviewedTransactionStatus.FAILED,repository.saveReviewedTransaction(copy))
            assertEquals(baseline,repository.captureManualBackupV4(budgets))
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER $triggerCopy")
            marker("physical identical/different ID conflicts and late edit/copy triggers preserve exact raw V4")

            val independent=TransactionRepository(context)
            val start=CompletableDeferred<Unit>()
            val copyResults=coroutineScope {
                val one=async(Dispatchers.IO){start.await();repository.saveReviewedTransaction(copy)}
                val two=async(Dispatchers.IO){start.await();independent.saveReviewedTransaction(copy)}
                start.complete(Unit);listOf(one.await(),two.await())
            }
            assertEquals(setOf(ReviewedTransactionStatus.APPLIED,ReviewedTransactionStatus.ID_CONFLICT),copyResults.toSet())
            val copied=repository.captureManualBackupV4(budgets)
            assertEquals(listOf(copy.proposed.toEntity()),rowsAdded(baseline,copied))
            assertEquals(baseline,copied.copy(legacy=copied.legacy.copy(primary=copied.legacy.primary.copy(
                transactions=copied.legacy.primary.transactions.filterNot{it.id==copy.proposed.id}))))
            assertValid(copied)
            val edit2=edit.copy(proposed=edit.proposed.copy(title="Fixture independent edit"))
            val startEdit=CompletableDeferred<Unit>()
            val editResults=coroutineScope {
                val one=async(Dispatchers.IO){startEdit.await();repository.saveReviewedTransaction(edit)}
                val two=async(Dispatchers.IO){startEdit.await();independent.saveReviewedTransaction(edit2)}
                startEdit.complete(Unit);listOf(one.await(),two.await())
            }
            assertEquals(setOf(ReviewedTransactionStatus.APPLIED,ReviewedTransactionStatus.SOURCE_STALE),editResults.toSet())
            val afterRace=repository.captureManualBackupV4(budgets)
            val winner=row(afterRace,source.id)
            assertTrue(winner==edit.proposed.toEntity()||winner==edit2.proposed.toEntity())
            checkOnlyRow(copied,afterRace,winner!!)
            marker("physical independent concurrent copy one APPLIED one ID_CONFLICT; edit one APPLIED one SOURCE_STALE; exact ledger")

            // Preserve all unusual historical raw fields on a current reviewed copy.
            val unusual=other.copy(id="fixture-unusual-raw",title="  Fixture raw title  ",note=" raw note ",store=" raw store ",dateMillis=0L)
            db.transactionDao().insertPayment(unusual)
            val beforeRaw=repository.captureManualBackupV4(budgets)
            val rawEdit=ReviewedTransactionWrite(ReviewedTransactionKind.EDIT,unusual.toDomain(),unusual.copy(title="Fixture explicit new title").toDomain(),sourceAccount,category)
            assertEquals(ReviewedTransactionStatus.APPLIED,repository.saveReviewedTransaction(rawEdit))
            val afterRaw=repository.captureManualBackupV4(budgets)
            checkOnlyRow(beforeRaw,afterRaw,rawEdit.proposed.toEntity())
            val rawCopy=ReviewedTransactionWrite(ReviewedTransactionKind.COPY,rawEdit.proposed,rawEdit.proposed.copy(id="fixture-unusual-copy"),sourceAccount,category)
            assertEquals(ReviewedTransactionStatus.APPLIED,repository.saveReviewedTransaction(rawCopy))
            val final=repository.captureManualBackupV4(budgets)
            assertEquals(listOf(rawCopy.proposed.toEntity()),rowsAdded(afterRaw,final))
            assertEquals(afterRaw,final.copy(legacy=final.legacy.copy(primary=final.legacy.primary.copy(
                transactions=final.legacy.primary.transactions.filterNot{it.id==rawCopy.proposed.id}))))
            marker("physical explicit edit/copy preserve zero historical date and untouched raw whitespace")
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS $triggerEdit")
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS $triggerCopy")
            db.clearAllTables();db.close()
        }
    }

}