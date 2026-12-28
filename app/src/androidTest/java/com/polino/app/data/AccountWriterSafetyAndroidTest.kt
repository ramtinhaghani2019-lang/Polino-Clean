package com.polino.app.data

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Diagnostic only; exact UI and physical snapshots from initially empty disposable debug emulators. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class AccountWriterSafetyAndroidTest {
    @get:Rule val composeRule = createEmptyComposeRule()
    private val now = 1762300000000L
    private val reserve = AccountEntity("fixture-writer-reserve","Reserve")
    private val stale = AccountEntity("fixture-writer-stale","Stale")
    private val category = CategoryEntity("Fixture writer expense",false)
    private fun context():Context {
        assertTrue(BuildConfig.DEBUG && android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        return ApplicationProvider.getApplicationContext()
    }
    private fun device()=UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private fun marker(s:String){android.util.Log.i("PolinoAccountWriterFixture",s)}
    private fun openDb(ctx:Context)=Room.databaseBuilder(ctx,PolinoDatabase::class.java,"polino_db").build()
    private suspend fun seed(db:PolinoDatabase,budgets:BudgetRepository) {
        val p=snapshotPrimaryV3(db)
        assertTrue("Fresh physical synthetic primary required",CompleteBackupV3(p,emptyList()).tableCounts().values.all{it==0})
        assertTrue(db.smsProvenanceDao().all().isEmpty())
        assertTrue(budgets.getAllBudgets().isEmpty())
        db.withTransaction {
            db.accountDao().upsert(reserve);db.accountDao().upsert(stale)
            db.categoryDao().upsert(category)
            db.transactionDao().insertPayment(TransactionEntity("fixture-writer-ledger","Fixture preserved ledger",98765L,false,category.name,now,reserve.id,"keep note","keep store"))
            db.smsProvenanceDao().insert(listOf(
                SmsProvenanceEntity("fixture_writer_source",1L,now,now,"a".repeat(64),"RECORDED","fixture-writer-ledger"),
                SmsProvenanceEntity("fixture_writer_source",2L,now+1000L,null,"b".repeat(64),"DISMISSED",null)
            ))
        }
        budgets.setBudget("1405-08",category.name,99999L)
    }
    private suspend fun clear(db:PolinoDatabase,budgets:BudgetRepository){
        // Initially empty disposable synthetic DB proven by seed before any mutation.
        budgets.deleteBudget("1405-08",category.name);db.clearAllTables()
    }
    private fun valid(data:CompleteBackupV4) {
        assertFalse("Fixture deliberately has no main account",data.legacy.primary.accounts.any{it.id=="main"})
        assertTrue("Independent valid V4 baseline",validateStandaloneV4(data).valid)
        val encoded=encodeCompleteBackupV4(data) as CompleteV3Result.Accepted<String>
        assertEquals(CompleteV3Result.Accepted(data),decodeCompleteBackupV4(encoded.value))
    }
    private fun diagnostics(label:String):String {
        val tree=runCatching {
            val roots=composeRule.onAllNodes(isRoot(),useUnmergedTree=true)
            (0 until roots.fetchSemanticsNodes().size).joinToString("\n"){roots[it].printToString(20)}
        }.getOrDefault("Compose roots unavailable")
        val hierarchy=runCatching {
            val out=java.io.ByteArrayOutputStream();device().dumpWindowHierarchy(out);out.toString("UTF-8")
        }.getOrDefault("Device hierarchy unavailable")
        return "Actual control inaccessible: $label\n"+tree.take(18000)+"\n"+hierarchy.take(10000)
    }
    private fun locate(m:SemanticsMatcher,label:String,unmerged:Boolean=false):SemanticsNodeInteraction {
        try {
            composeRule.waitForIdle()
            if(composeRule.onAllNodes(m,useUnmergedTree=unmerged).fetchSemanticsNodes().isEmpty()) {
                val n=composeRule.onAllNodes(hasScrollAction(),useUnmergedTree=unmerged).fetchSemanticsNodes().size
                for(i in n-1 downTo 0) {
                    try { composeRule.onAllNodes(hasScrollAction(),useUnmergedTree=unmerged)[i].performScrollToNode(m) }
                    catch(_:AssertionError){}catch(_:IllegalStateException){}
                    if(composeRule.onAllNodes(m,useUnmergedTree=unmerged).fetchSemanticsNodes().isNotEmpty()) break
                }
            }
            composeRule.waitUntil(15000){composeRule.onAllNodes(m,useUnmergedTree=unmerged).fetchSemanticsNodes().size==1}
            val node=composeRule.onNode(m,useUnmergedTree=unmerged).assertExists()
            try { node.performScrollTo() } catch(_:AssertionError){}catch(_:IllegalStateException){}
            return node.assertIsDisplayed()
        }catch(e:Throwable){throw AssertionError(diagnostics(label),e)}
    }
    private fun tapText(label:String){
        marker("tap actual $label")
        locate(hasText(label) and hasClickAction(),label).assertIsEnabled().performClick();composeRule.waitForIdle()
    }
    private fun tapIdenticalVisibleDebtAdd() {
        val matcher=hasText("+ ثبت طلب") and hasClickAction()
        composeRule.waitUntil(15000){composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()}
        val nodes=composeRule.onAllNodes(matcher)
        val count=nodes.fetchSemanticsNodes().size
        // Both existing add controls in the actual empty Debt screen have
        // identical text/action. Pick an actually displayed one, not a model.
        val displayed=(0 until count).firstOrNull{runCatching{nodes[it].assertIsDisplayed()}.isSuccess}
            ?: throw AssertionError(diagnostics("+ ثبت طلب"))
        nodes[displayed].assertIsEnabled().performClick();composeRule.waitForIdle()
    }
    private fun tapDesc(label:String){
        locate(hasContentDescription(label) and hasClickAction(),label).assertIsEnabled().performClick();composeRule.waitForIdle()
    }
    private fun requireText(label:String) {
        try {
            composeRule.waitUntil(15000){composeRule.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty()}
        }catch(e:Throwable){throw AssertionError(diagnostics(label),e)}
    }
    private enum class ImeObservation { VISIBLE, ABSENT, UNKNOWN }
    private fun observeIme():ImeObservation {
        var unknown=false
        for(pkg in listOf("com.google.android.inputmethod.latin","com.android.inputmethod.latin")){
            try {
                for(node in device().findObjects(By.pkg(pkg))) {
                    try {
                        val b=node.visibleBounds
                        if(b.width()>0&&b.height()>0)return ImeObservation.VISIBLE
                    }catch(_:StaleObjectException){unknown=true}
                }
            }catch(_:StaleObjectException){unknown=true}
        }
        // A stale hierarchy never means the keyboard is absent.
        return if(unknown)ImeObservation.UNKNOWN else ImeObservation.ABSENT
    }
    private fun hideImeAfterEdit() {
        if(observeIme()!=ImeObservation.VISIBLE) {
            try { composeRule.waitUntil(5000){observeIme()==ImeObservation.VISIBLE} }catch(_:ComposeTimeoutException){}
        }
        var observed=observeIme()
        if(observed==ImeObservation.UNKNOWN) {
            composeRule.waitUntil(5000){
                observed=observeIme()
                observed!=ImeObservation.UNKNOWN
            }
        }
        if(observed==ImeObservation.VISIBLE) {
            marker("actual IME visible; one observed Back")
            val injected=device().pressKeyCode(android.view.KeyEvent.KEYCODE_BACK)
            composeRule.waitUntil(10000){observeIme()==ImeObservation.ABSENT}
            assertTrue("One actual IME Back injection",injected)
            marker("actual IME independently observed absent")
        }else assertEquals(ImeObservation.ABSENT,observed)
        composeRule.waitForIdle()
    }
    private suspend fun awaitGoalPhysical(repository:TransactionRepository,budgets:BudgetRepository):CompleteBackupV4 {
        // The real sheet closes before its asynchronous reload. Re-read only
        // physical Room state after actual Save, while driving Compose v2.
        composeRule.waitUntil(15000){composeRule.onAllNodes(hasText("تعریف هدف مالی جدید")).fetchSemanticsNodes().isEmpty()}
        repeat(60) {
            composeRule.waitForIdle()
            val actual=repository.captureManualBackupV4(budgets)
            if(actual.legacy.primary.goals.size==1)return actual
            delay(250)
        }
        throw AssertionError(diagnostics("actual Save closed but physical goal row never appeared"))
    }
    private fun replaceExact(m:SemanticsMatcher,label:String,value:String,unmerged:Boolean=false) {
        locate(m,label,unmerged).performTextReplacement(value)
        composeRule.waitUntil(15000) {
            val nodes=composeRule.onAllNodes(m,useUnmergedTree=unmerged).fetchSemanticsNodes()
            nodes.size==1&&nodes.single().config.getOrNull(SemanticsProperties.EditableText)?.text==value
        }
        hideImeAfterEdit()
        val post=composeRule.onAllNodes(m,useUnmergedTree=unmerged).fetchSemanticsNodes()
        assertEquals(1,post.size);assertEquals(value,post.single().config.getOrNull(SemanticsProperties.EditableText)?.text)
        marker("actual raw field $label verified")
    }
    private fun input(label:String,value:String)=replaceExact(hasText(label) and hasSetTextAction(),label,value)
    private fun inputDesc(label:String,value:String)=replaceExact(hasContentDescription(label) and hasSetTextAction(),label,value)

    /** Old sheets put the label in a separate actual sibling, not on the text field.
     * Identify the nearest editable below the displayed label in that same real semantics root. */
    private fun externalLabelMatcher(label:String):SemanticsMatcher {
        val labelNode=locate(hasText(label),label,true).fetchSemanticsNode()
        fun rootId(n:SemanticsNode):Int=generateSequence(n){it.parent}.last().id
        val top=labelNode.boundsInRoot.bottom-2f
        val fields=composeRule.onAllNodes(hasSetTextAction(),useUnmergedTree=true).fetchSemanticsNodes()
            .filter{rootId(it)==rootId(labelNode)&&it.boundsInRoot.top>=top&&it.boundsInRoot.width>0f}
            .sortedBy{it.boundsInRoot.top}
        assertTrue("Actual editable below displayed sheet label $label",fields.isNotEmpty())
        val field=fields.first()
        assertTrue("Nearest field must be vertically associated with $label",field.boundsInRoot.top-top<150f)
        return SemanticsMatcher("actual observed editable below $label"){it.id==field.id}
    }
    private fun externalLabelInput(label:String,value:String)=replaceExact(externalLabelMatcher(label),label,value,true)
    private fun verifyExternalRaw(label:String,value:String) {
        val node=locate(externalLabelMatcher(label),label,true).fetchSemanticsNode()
        assertEquals(value,node.config.getOrNull(SemanticsProperties.EditableText)?.text)
    }
    private fun verifyRaw(label:String,value:String) {
        val node=locate(hasText(label) and hasSetTextAction(),label).fetchSemanticsNode()
        assertEquals(value,node.config.getOrNull(SemanticsProperties.EditableText)?.text)
    }
    private fun assertNotSelected(label:String) {
        locate(hasText(label) and hasClickAction(),label).assertIsNotSelected()
    }
    private fun startup(ctx:Context) {
        val config=ctx.resources.configuration
        marker("actual disposable viewport px=${device().displayWidth}x${device().displayHeight}; dp=${config.screenWidthDp}x${config.screenHeightDp}; densityDpi=${config.densityDpi}")
        composeRule.waitUntil(20_000){ctx.getSharedPreferences("polino_finance_v1",Context.MODE_PRIVATE).getBoolean("sms_pattern_seeds_v1",false)}
        listOf("com.android.permissioncontroller","com.google.android.permissioncontroller","com.android.packageinstaller").forEach{pkg->
            device().findObject(By.res(pkg,"permission_deny_button"))?.click()
        }
        tapText("مدیریت");requireText("مدیریت مالی")
    }
    private suspend fun reviewedDeleteStale(repository:TransactionRepository,budgets:BudgetRepository):CompleteBackupV4 {
        val before=repository.captureManualBackupV4(budgets)
        valid(before)
        val review=repository.reviewAccountDeletion(stale)
        assertEquals(AccountDeletionStatus.READY,review.status)
        assertEquals(AccountDeletionStatus.DELETED,repository.deleteReviewedAccount(review).status)
        val after=repository.captureManualBackupV4(budgets)
        assertEquals(before.copy(legacy=before.legacy.copy(primary=before.legacy.primary.copy(
            accounts=before.legacy.primary.accounts.filterNot{it.id==stale.id}))),after)
        valid(after);marker("independent reviewed empty account deletion exact; old UI selection now stale")
        return after
    }
    private fun assertSelected(label:String) {
        val chip=locate(hasText(label) and hasClickAction(),label)
        chip.assertIsSelected()
    }

    @Test fun actualNoMainDebtAndGoalNeverCreateOrphanRecords()=runBlocking {
        val ctx=context();val db=openDb(ctx);val repository=TransactionRepository(ctx);val budgets=BudgetRepository(ctx)
        for(kind in listOf("debt","goal")){
            seed(db,budgets)
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    startup(ctx)
                    val before=repository.captureManualBackupV4(budgets);valid(before)
                    if(kind=="debt"){
                        tapText("طلب و بدهی");requireText("طلب و بدهی")
                        tapIdenticalVisibleDebtAdd();requireText("ثبت طلب / بدهی")
                        externalLabelInput("نام شخص","Fixture writer debt")
                        externalLabelInput("مبلغ (تومان)","12345")
                        assertEquals(before,repository.captureManualBackupV4(budgets))
                        tapText("ذخیره")
                        locate(hasText("حساب مرتبط را انتخاب کنید."),"actual missing account rejection")
                        assertEquals(before,repository.captureManualBackupV4(budgets))
                        marker("actual debt without selected account: zero writes, no main creation")
                        verifyExternalRaw("نام شخص","Fixture writer debt")
                        verifyExternalRaw("مبلغ (تومان)","12345")
                        tapText(stale.name);assertSelected(stale.name)
                        val renamed=stale.copy(name="Renamed")
                        db.accountDao().upsert(renamed)
                        val afterRename=repository.captureManualBackupV4(budgets)
                        assertEquals(before.copy(legacy=before.legacy.copy(primary=before.legacy.primary.copy(
                            accounts=before.legacy.primary.accounts.map{if(it.id==stale.id)renamed else it}))),afterRename)
                        tapText("ذخیره")
                        locate(hasText("حساب تغییر کرده یا حذف شده است؛ دوباره حساب را انتخاب کنید."),"actual renamed debt account rejected")
                        assertEquals(afterRename,repository.captureManualBackupV4(budgets))
                        verifyExternalRaw("نام شخص","Fixture writer debt")
                        verifyExternalRaw("مبلغ (تومان)","12345")
                        assertNotSelected(renamed.name);assertNotSelected(reserve.name)
                        marker("actual debt same-ID rename rejected, exact raw retained and fresh account required")
                        tapText(reserve.name);assertSelected(reserve.name)
                        tapText("ذخیره")
                        requireText("Fixture writer debt")
                        val after=repository.captureManualBackupV4(budgets)
                        val row=after.legacy.primary.debts.single()
                        assertEquals("Fixture writer debt",row.personName);assertEquals(12345L,row.amount)
                        assertTrue(row.isReceivable);assertEquals(reserve.id,row.accountId)
                        assertEquals(afterRename.copy(legacy=afterRename.legacy.copy(primary=afterRename.legacy.primary.copy(debts=listOf(row)))),after)
                        valid(after)
                        marker("actual debt explicitly selected valid account, exact single row and V4 valid")
                        tapText("ویرایش");requireText("ویرایش طلب / بدهی")
                        locate(hasText("حساب قبلی: Reserve"),"actual prior account in debt edit")
                        assertSelected(reserve.name)
                        tapText("انصراف")
                        assertEquals(after,repository.captureManualBackupV4(budgets))
                    } else {
                        tapText("اهداف و برنامه‌ریزی");requireText("اهداف و برنامه‌ریزی")
                        tapDesc("هدف مالی جدید");requireText("تعریف هدف مالی جدید")
                        externalLabelInput("عنوان هدف مالی","Fixture writer goal")
                        externalLabelInput("مبلغ کل هدف (تومان)","23456")
                        assertEquals(before,repository.captureManualBackupV4(budgets))
                        tapText("ساخت هدف مالی")
                        locate(hasText("حساب مرتبط را انتخاب کنید."),"actual missing goal account rejected")
                        assertEquals(before,repository.captureManualBackupV4(budgets))
                        verifyExternalRaw("عنوان هدف مالی","Fixture writer goal")
                        verifyExternalRaw("مبلغ کل هدف (تومان)","23456")
                        marker("actual goal without selected account: zero writes, raw retained")
                        tapText(reserve.name);assertSelected(reserve.name)
                        tapText("ساخت هدف مالی")
                        val after=awaitGoalPhysical(repository,budgets)
                        val row=after.legacy.primary.goals.single()
                        assertEquals("Fixture writer goal",row.name);assertEquals(23456L,row.target);assertEquals(0L,row.savedAmount)
                        assertEquals(reserve.id,row.accountId)
                        assertEquals(before.copy(legacy=before.legacy.copy(primary=before.legacy.primary.copy(goals=listOf(row)))),after)
                        valid(after)
                        locate(hasText("Fixture writer goal"),"actual saved goal card")
                        marker("actual goal explicitly selected valid account, exact single row and V4 valid")
                        tapDesc("ویرایش هدف");requireText("ویرایش هدف مالی")
                        locate(hasText("حساب قبلی: Reserve"),"actual prior goal edit account")
                        assertSelected(reserve.name)
                        tapDesc("بستن")
                        assertEquals(after,repository.captureManualBackupV4(budgets))
                    }
                }
            } finally {clear(db,budgets)}
        }
        db.close()
    }

    @Test fun actualStaleAssetAndGuardedInstallmentKeepPhysicalV4Valid()=runBlocking {
        val ctx=context();val db=openDb(ctx);val repository=TransactionRepository(ctx);val budgets=BudgetRepository(ctx)
        for(kind in listOf("installment","asset")) {
            seed(db,budgets)
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    startup(ctx)
                    if(kind=="asset"){
                        val initial=repository.captureManualBackupV4(budgets);valid(initial)
                        val config=ctx.resources.configuration
                        assertTrue("Actual asset UI tested on narrow default AVD, not only tall profile", config.screenWidthDp<=360)
                        tapText("سرمایه‌گذاری و دارایی‌ها");requireText("سرمایه‌گذاری و دارایی‌ها")
                        tapText("+ افزودن دارایی جدید");requireText("افزودن دارایی جدید")
                        tapText("سایر")
                        input("نام دارایی","Fixture writer asset")
                        input("مقدار","1")
                        input("قیمت خرید هر واحد (تومان)","2300")
                        input("یادداشت (اختیاری)","Fixture asset note")
                        tapText("ذخیره")
                        locate(hasText("حساب مرتبط را انتخاب کنید."),"actual unselected asset rejected")
                        assertEquals(initial,repository.captureManualBackupV4(budgets))
                        marker("actual asset no choice rejected; narrow viewport controls genuinely reachable")
                        tapText(stale.name);assertSelected(stale.name)
                        val before=reviewedDeleteStale(repository,budgets)
                        assertSelected(stale.name)
                        tapText("ذخیره")
                        locate(hasText("حساب تغییر کرده یا حذف شده است؛ دوباره حساب را انتخاب کنید."),"actual stale asset rejected")
                        assertEquals(before,repository.captureManualBackupV4(budgets))
                        verifyRaw("نام دارایی","Fixture writer asset")
                        verifyRaw("مقدار","1")
                        verifyRaw("قیمت خرید هر واحد (تومان)","2300")
                        verifyRaw("یادداشت (اختیاری)","Fixture asset note")
                        assertNotSelected(reserve.name)
                        composeRule.onAllNodes(hasText(stale.name) and hasClickAction()).assertCountEquals(0)
                        marker("actual stale deleted asset account rejected; raw fields exact, explicit new account required")
                        tapText(reserve.name);assertSelected(reserve.name)
                        tapText("ذخیره")
                        requireText("Fixture writer asset")
                        val after=repository.captureManualBackupV4(budgets)
                        val row=after.legacy.primary.assets.single()
                        assertEquals("Fixture writer asset",row.name);assertEquals(1.0,row.quantity,0.0);assertEquals(2300.0,row.buyPrice,0.0)
                        assertEquals("Fixture asset note",row.note);assertEquals(reserve.id,row.accountId)
                        assertEquals(before.copy(legacy=before.legacy.copy(primary=before.legacy.primary.copy(assets=listOf(row)))),after)
                        valid(after)
                        marker("actual asset fresh selected account single row; narrow UI and exact V4 valid")
                        tapDesc("ویرایش");requireText("ویرایش دارایی")
                        locate(hasText("حساب قبلی: Reserve"),"actual prior asset edit account")
                        assertSelected(reserve.name)
                        tapText("لغو")
                        assertEquals(after,repository.captureManualBackupV4(budgets))
                    } else {
                        tapText("اقساط");tapText("قسط جدید")
                        inputDesc("عنوان قسط","Fixture guarded installment")
                        inputDesc("تعداد کل اقساط","2")
                        inputDesc("مبلغ هر قسط (تومان)","1000")
                        tapText(stale.name);assertSelected(stale.name)
                        val before=reviewedDeleteStale(repository,budgets)
                        assertSelected(stale.name)
                        tapText("ذخیره قسط")
                        requireText("اطلاعات قسط یا حساب دیگر معتبر نیست؛ قسط ثبت نشد.")
                        assertEquals(before,repository.captureManualBackupV4(budgets))
                        valid(before)
                        val titleMatcher=hasContentDescription("عنوان قسط") and hasSetTextAction()
                        val node=locate(titleMatcher,"عنوان قسط").fetchSemanticsNode()
                        assertEquals("Fixture guarded installment",node.config.getOrNull(SemanticsProperties.EditableText)?.text)
                        marker("existing guarded installment negative control rejected stale account; exact raw retained, V4 unchanged")
                    }
                }
            } finally {clear(db,budgets)}
        }
        db.close()
    }

    @Test fun physicalReviewedAccountWritersRejectStaleRowsAndSerializeAgainstDeletion()=runBlocking {
        val ctx=context();val db=openDb(ctx);val peer=openDb(ctx);val repository=TransactionRepository(ctx);val budgets=BudgetRepository(ctx)
        seed(db,budgets)
        fun proposed(kind:String,id:String,account:AccountEntity,v:Long):Any=when(kind){
            "debt"->DebtEntity(id,"Fixture debt $v",v,false,false,account.id,now)
            "goal"->GoalEntity(id,"Fixture goal $v",v,account.id,1,now,"متوسط","پس‌انداز","fixture note")
            "asset"->AssetEntity(id,"Fixture asset $v","طلا","گرم",1.25,v.toDouble(),v.toDouble()+1,account.id,"fixture note")
            else->error("unexpected fixture kind")
        }
        suspend fun write(handle:PolinoDatabase,kind:String,account:AccountEntity,row:Any,expected:Any?=null):AccountWriterResult=when(kind){
            "debt"->writeReviewedDebt(handle,ReviewedDebtWrite(expected as DebtEntity?,row as DebtEntity,account))
            "goal"->writeReviewedGoal(handle,ReviewedGoalWrite(expected as GoalEntity?,row as GoalEntity,account))
            "asset"->writeReviewedAsset(handle,ReviewedAssetWrite(expected as AssetEntity?,row as AssetEntity,account))
            else->error("unexpected fixture kind")
        }
        suspend fun rawUpdate(kind:String,row:Any) {
            when(kind){
                "debt"->peer.debtDao().upsert(row as DebtEntity)
                "goal"->peer.goalDao().upsert(row as GoalEntity)
                "asset"->peer.assetDao().upsert(row as AssetEntity)
            }
        }
        fun withRow(base:CompleteBackupV4,kind:String,row:Any):CompleteBackupV4 {
            val p=base.legacy.primary
            val next=when(kind){
                "debt"->{ val item=row as DebtEntity;p.copy(debts=(p.debts.filterNot{it.id==item.id}+item).sortedBy{it.id}) }
                "goal"->{ val item=row as GoalEntity;p.copy(goals=(p.goals.filterNot{it.id==item.id}+item).sortedBy{it.id}) }
                "asset"->{ val item=row as AssetEntity;p.copy(assets=(p.assets.filterNot{it.id==item.id}+item).sortedBy{it.id}) }
                else->error("unexpected fixture kind")
            }
            return base.copy(legacy=base.legacy.copy(primary=next))
        }
        try {
            for(kind in listOf("debt","goal","asset")){
                val ghost=AccountEntity("fixture-ghost-$kind","Missing")
                val baseline=repository.captureManualBackupV4(budgets);valid(baseline)
                assertEquals(AccountWriterResult.ACCOUNT_STALE,write(db,kind,ghost,proposed(kind,"fixture-ghost-write-$kind",ghost,100)))
                assertEquals(baseline,repository.captureManualBackupV4(budgets))
                val originalAccount=AccountEntity("fixture-rename-$kind","Old $kind")
                db.accountDao().upsert(originalAccount)
                val renamed=originalAccount.copy(name="Fresh $kind")
                peer.accountDao().upsert(renamed)
                val afterRename=repository.captureManualBackupV4(budgets)
                assertEquals(AccountWriterResult.ACCOUNT_STALE,
                    write(db,kind,originalAccount,proposed(kind,"fixture-rename-write-$kind",originalAccount,100)))
                assertEquals(afterRename,repository.captureManualBackupV4(budgets))
                val id="fixture-guarded-$kind"
                val item=proposed(kind,id,renamed,100)
                // Competing identical new draft IDs: one ABORT-safe write, one conflict.
                val start=CompletableDeferred<Unit>()
                val duplicate=coroutineScope {
                    val a=async(Dispatchers.IO){start.await();write(db,kind,renamed,item)}
                    val b=async(Dispatchers.IO){start.await();write(peer,kind,renamed,item)}
                    start.complete(Unit);listOf(a.await(),b.await())
                }
                assertEquals(1,duplicate.count{it==AccountWriterResult.APPLIED})
                assertEquals(1,duplicate.count{it==AccountWriterResult.ID_CONFLICT})
                val inserted=repository.captureManualBackupV4(budgets)
                assertEquals(withRow(afterRename,kind,item),inserted);valid(inserted)
                val changed=proposed(kind,id,renamed,200)
                rawUpdate(kind,changed)
                val changedSnapshot=repository.captureManualBackupV4(budgets)
                assertEquals(withRow(inserted,kind,changed),changedSnapshot)
                val intended=proposed(kind,id,renamed,300)
                assertEquals(AccountWriterResult.ROW_STALE,write(db,kind,renamed,intended,item))
                assertEquals(changedSnapshot,repository.captureManualBackupV4(budgets))
                assertEquals(AccountWriterResult.APPLIED,write(db,kind,renamed,intended,changed))
                val edited=repository.captureManualBackupV4(budgets)
                assertEquals(withRow(changedSnapshot,kind,intended),edited);valid(edited)
                marker("physical $kind missing and renamed account rejected; concurrent duplicate one row; stale edit blocked; fresh exact edit applied")

                repeat(4){i->
                    val account=AccountEntity("fixture-race-$kind-$i","Race $kind $i")
                    db.accountDao().upsert(account)
                    val review=repository.reviewAccountDeletion(account)
                    assertEquals(AccountDeletionStatus.READY,review.status)
                    val before=repository.captureManualBackupV4(budgets)
                    val row=proposed(kind,"fixture-race-row-$kind-$i",account,400L+i)
                    val ready=CompletableDeferred<Unit>()
                    val result=coroutineScope {
                        val saver=async(Dispatchers.IO){ready.await();write(peer,kind,account,row)}
                        val deleter=async(Dispatchers.IO){ready.await();repository.deleteReviewedAccount(review)}
                        ready.complete(Unit);saver.await() to deleter.await()
                    }
                    val actual=repository.captureManualBackupV4(budgets)
                    when(result.first){
                        AccountWriterResult.APPLIED -> {
                            assertEquals(AccountDeletionStatus.BLOCKED_DEPENDENCIES,result.second.status)
                            assertEquals(withRow(before,kind,row),actual)
                        }
                        AccountWriterResult.ACCOUNT_STALE -> {
                            assertEquals(AccountDeletionStatus.DELETED,result.second.status)
                            assertEquals(before.copy(legacy=before.legacy.copy(primary=before.legacy.primary.copy(
                                accounts=before.legacy.primary.accounts.filterNot{it.id==account.id}))),actual)
                        }
                        else -> fail("Unexpected guarded $kind write ${result.first}")
                    }
                    valid(actual)
                    marker("physical $kind race=$i save=${result.first} delete=${result.second.status}; exact V4 valid")
                }
            }
        }finally{clear(db,budgets);peer.close();db.close()}
    }
}
