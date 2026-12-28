package com.polino.app.data

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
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
import kotlinx.coroutines.runBlocking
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
            db.accountDao().upsert(sourceAccount);db.accountDao().upsert(reserve)
            db.categoryDao().upsert(category)
            listOf(source,other,sentinel).forEach{db.transactionDao().insertPayment(it)}
        }
        val config=ctx().resources.configuration
        marker("actual fixture viewport ${device().displayWidth}x${device().displayHeight} px; dp ${config.screenWidthDp}x${config.screenHeightDp}; dpi ${config.densityDpi}")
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
    private fun awaitTerminal(action:String) {
        try {
            composeRule.waitUntil(20_000){
                composeRule.onAllNodes(hasText("ویرایش تراکنش")).fetchSemanticsNodes().isEmpty() ||
                    composeRule.onAllNodes(hasText("ذخیره اطلاعات ناموفق بود. دوباره تلاش کنید.") or hasText("تکثیر ناموفق بود. دوباره تلاش کنید.")).fetchSemanticsNodes().isNotEmpty()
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
                val actual=row(after,source.id)
                marker("actual Home stale same-ID edit: authoritative amount=${newer.amount}, observed amount=${actual?.amount}, newer raw note/store kept=${actual?.note==newer.note&&actual?.store==newer.store}; physical exact=${after==before}")
                if(after!=before)failures.add("Actual stale edit overwrote the newer row or other raw V4 records")
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                openHome(other)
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
            ActivityScenario.launch(MainActivity::class.java).use {
                openHome(source)
                val before=repository.captureManualBackupV4(budgets);assertValid(before)
                setTitle(edited.title)
                tap("ذخیره");awaitTerminal("normal Home edit")
                val after=repository.captureManualBackupV4(budgets)
                checkOnlyRow(before,after,edited)
                marker("normal actual Home edit exact one row and all unrelated V4 unchanged")
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                openHistory(edited)
                val before=repository.captureManualBackupV4(budgets);assertValid(before)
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
            }
        }finally{db.clearAllTables();db.close()}
    }
}