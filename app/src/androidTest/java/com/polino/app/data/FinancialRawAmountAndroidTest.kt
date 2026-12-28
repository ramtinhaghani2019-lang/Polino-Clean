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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/** Diagnostic only. Attempt exact raw pasted text using actual displayed
 * transaction/goal editors. Observe UI normalization and durable outcomes
 * independently; no actual user records, settings or account changes. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class FinancialRawAmountAndroidTest {
    @get:Rule val composeRule=createEmptyComposeRule()
    private val account=AccountEntity("fixture-amount-account","Fixture Amount Account")
    private val category=CategoryEntity("Fixture amount expense",false)
    private val stamp=System.currentTimeMillis()
    private val source=TransactionEntity("fixture-amount-source","Fixture raw amount ledger",789L,false,category.name,stamp,account.id,"keep raw note","keep raw store")
    private val sentinel=TransactionEntity("fixture-amount-sentinel","Fixture untouched amount ledger",88L,false,category.name,stamp-1000L,account.id,"untouched note","untouched store")
    private val targetLabel="مبلغ کل هدف (تومان)"
    private val savedLabel="مبلغ پس‌انداز شده تا کنون (تومان)"
    private fun context():Context {
        assertTrue("Disposable debug emulator required",BuildConfig.DEBUG&&android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        return ApplicationProvider.getApplicationContext()
    }
    private fun openDb(ctx:Context)=Room.databaseBuilder(ctx,PolinoDatabase::class.java,"polino_db").build()
    private fun device()=UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private fun marker(s:String){android.util.Log.i("PolinoRawAmountFixture",s)}
    private suspend fun requireFresh(db:PolinoDatabase,budgets:BudgetRepository) {
        assertTrue("Fresh physical synthetic primary required",CompleteBackupV3(snapshotPrimaryV3(db),emptyList()).tableCounts().values.all{it==0})
        assertTrue(db.smsProvenanceDao().all().isEmpty())
        assertTrue(budgets.getAllBudgets().isEmpty())
    }
    private suspend fun seed(db:PolinoDatabase) {
        db.withTransaction {
            db.accountDao().upsert(account);db.categoryDao().upsert(category)
            db.transactionDao().insertPayment(source);db.transactionDao().insertPayment(sentinel)
        }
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
    private fun openTransaction() {startup();tap(source.title);requireText("ویرایش تراکنش")}
    private fun openGoals() {
        startup();tap("مدیریت");requireText("مدیریت مالی")
        tap("اهداف و برنامه‌ریزی");requireText("اهداف و برنامه‌ریزی")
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
    private fun revealGoalFieldLabelIfNeeded(label:String) {
        val index=when(label){"عنوان هدف مالی"->2;targetLabel->3;savedLabel->4;else->return}
        composeRule.waitForIdle()
        val match=hasText(label)
        val current=composeRule.onAllNodes(match,useUnmergedTree=true).fetchSemanticsNodes()
        if(current.size==1&&runCatching{composeRule.onNode(match,useUnmergedTree=true).assertIsDisplayed()}.isSuccess)return
        // Actual Goal ModalBottomSheet's LazyColumn; never scroll the background
        // Home/management list or invoke an unmounted/hidden control.
        val list=SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and hasAnyAncestor(isDialog())
        val lists=composeRule.onAllNodes(list,useUnmergedTree=true).fetchSemanticsNodes()
        assertEquals("Unique actual visible modal vertical list for $label",1,lists.size)
        val live=composeRule.onNode(list,useUnmergedTree=true).assertIsDisplayed()
        marker("actual goal sheet bounded reveal '$label' index=$index listId=${lists.single().id}")
        live.performScrollToIndex(index)
        composeRule.waitUntil(15000){composeRule.onAllNodes(match,useUnmergedTree=true).fetchSemanticsNodes().size==1}
        composeRule.onNode(match,useUnmergedTree=true).assertIsDisplayed()
    }
    private fun externalLabelMatcher(label:String):SemanticsMatcher {
        revealGoalFieldLabelIfNeeded(label)
        val labelNode=locate(hasText(label),label,true).fetchSemanticsNode()
        fun rootId(n:SemanticsNode):Int=generateSequence(n){it.parent}.last().id
        val top=labelNode.boundsInRoot.bottom-2f
        val allFields=composeRule.onAllNodes(hasSetTextAction(),useUnmergedTree=true).fetchSemanticsNodes()
        val ancestors=generateSequence(labelNode.parent){it.parent}.toList()
        val scoped=ancestors.firstNotNullOfOrNull { ancestor ->
            allFields.filter{field->generateSequence(field.parent){it.parent}.any{it.id==ancestor.id}}
                .singleOrNull()?.takeIf{it.boundsInRoot.top>=top&&it.boundsInRoot.width>0f&&it.boundsInRoot.top-top<150f}
        }
        val fields=allFields.filter{rootId(it)==rootId(labelNode)&&it.boundsInRoot.top>=top&&it.boundsInRoot.width>0f}
            .sortedBy{it.boundsInRoot.top}
        val field=scoped?:run {
            assertTrue("Actual editable below displayed sheet label $label",fields.isNotEmpty())
            val nearest=fields.first()
            assertTrue("Nearest visible same-root field must be uniquely associated with $label",
                nearest.boundsInRoot.top-top<150f && (fields.size==1 || fields[1].boundsInRoot.top>nearest.boundsInRoot.top))
            nearest
        }
        marker("actual external association label='$label' labelId=${labelNode.id} bounds=${labelNode.boundsInRoot} root=${rootId(labelNode)} fieldId=${field.id} fieldBounds=${field.boundsInRoot} ancestorScoped=${scoped!=null}")
        return SemanticsMatcher("actual observed editable below $label id=${field.id}"){it.id==field.id}
    }
    private fun matcher(label:String,external:Boolean)=if(external)externalLabelMatcher(label)else hasText(label) and hasSetTextAction()
    private fun readRaw(label:String,external:Boolean):String {
        val node=locate(matcher(label,external),label,external).fetchSemanticsNode()
        return node.config.getOrNull(SemanticsProperties.EditableText)?.text?:throw AssertionError(diagnostics(label))
    }
    private fun attemptRaw(label:String,value:String,external:Boolean):String {
        val captured=matcher(label,external)
        val node=locate(captured,label,external)
        val original=node.fetchSemanticsNode()
        val before=original.config.getOrNull(SemanticsProperties.EditableText)?.text
        // One actual visible editable accessibility action; never substitute a model write.
        node.performTextReplacement(value)
        if(external && label=="عنوان هدف مالی"){
            try{composeRule.waitUntil(15000){
                val fields=composeRule.onAllNodes(captured,useUnmergedTree=true).fetchSemanticsNodes()
                fields.size==1&&fields.single().config.getOrNull(SemanticsProperties.EditableText)?.text==value
            }}catch(e:Throwable){throw AssertionError(diagnostics("actual title exact before Back"),e)}
        }
        composeRule.waitForIdle()
        val preBack=node.fetchSemanticsNode()
        val preRaw=preBack.config.getOrNull(SemanticsProperties.EditableText)?.text
        marker("actual pre-Back field '$label' id=${preBack.id} attempted='$value' displayed='$preRaw'")
        if(external)assertEquals("Captured actual field identity before Back",original.id,preBack.id)
        hideImeAfterEdit()
        val postNode=locate(captured,label,external).fetchSemanticsNode()
        if(external)assertEquals("Captured actual field identity after Back",original.id,postNode.id)
        val actual=postNode.config.getOrNull(SemanticsProperties.EditableText)?.text?:throw AssertionError(diagnostics(label))
        marker("actual raw field '$label': before='$before'; attempted='$value'; displayed='$actual'")
        return actual
    }
    private fun awaitTerminal(sheetTitle:String,errors:List<String>):Boolean {
        try {
            composeRule.waitUntil(20_000) {
                composeRule.onAllNodes(hasText(sheetTitle)).fetchSemanticsNodes().isEmpty() ||
                    errors.any{composeRule.onAllNodes(hasText(it)).fetchSemanticsNodes().isNotEmpty()}
            }
            composeRule.waitForIdle()
            val dismissed=composeRule.onAllNodes(hasText(sheetTitle)).fetchSemanticsNodes().isEmpty()
            marker("actual Save terminal $sheetTitle dismissed=$dismissed")
            return dismissed
        }catch(e:Throwable){throw AssertionError(diagnostics(sheetTitle),e)}
    }
    private fun checkLedger(before:CompleteBackupV4,after:CompleteBackupV4,expected:TransactionEntity) {
        val p=after.legacy.primary
        assertEquals(expected,p.transactions.single{it.id==expected.id})
        assertEquals(before,after.copy(legacy=after.legacy.copy(primary=p.copy(transactions=p.transactions.map{row->
            if(row.id==expected.id)before.legacy.primary.transactions.single{it.id==expected.id}else row
        }))))
        assertValid(after)
    }
    private fun checkGoal(before:CompleteBackupV4,after:CompleteBackupV4,expected:GoalEntity,created:Boolean) {
        val p=after.legacy.primary
        assertEquals(expected,p.goals.single{it.id==expected.id})
        val restored=if(created)p.goals.filterNot{it.id==expected.id}else p.goals.map{row->
            if(row.id==expected.id)before.legacy.primary.goals.single{it.id==expected.id}else row
        }
        assertEquals(before,after.copy(legacy=after.legacy.copy(primary=p.copy(goals=restored))))
        assertValid(after)
    }
    private fun goalErrors()=listOf("مبلغ معتبر وارد کنید.","مبلغ پس‌اندازشده معتبر نیست.","عنوان هدف را وارد کنید.","حساب مرتبط را انتخاب کنید.")
    private fun ledgerErrors()=listOf("عنوان و مبلغ معتبر وارد کنید.",ReviewedTransactionStatus.INVALID.message)
    private fun requireInvalidRaw(label:String,attempt:String,external:Boolean,error:String) {
        // A lazy sheet header can be clipped while still mounted. Observe the
        // actual validation and then reveal/read the same form's actual draft.
        requireText(error).assertIsDisplayed()
        assertEquals("Invalid raw draft must be retained",attempt,readRaw(label,external))
        marker("actual displayed validation '$error'; unchanged raw draft '$attempt'")
    }
    private fun openGoalCreate(name:String) {
        tapDesc("هدف مالی جدید");requireText("تعریف هدف مالی جدید")
        assertEquals(name,attemptRaw("عنوان هدف مالی",name,true))
    }
    private fun selectGoalAccount() {
        tap(account.name);locate(hasText(account.name) and hasClickAction(),account.name).assertIsSelected()
    }
    private fun openGoalEdit() {tapDesc("ویرایش هدف");requireText("ویرایش هدف مالی")}
    private fun recordInvalid(problems:MutableList<String>,label:String,attempted:String,displayed:String,exact:Boolean) {
        if(displayed!=attempted)problems.add("$label attempted raw '$attempted' changed to '$displayed'")
        if(!exact)problems.add("$label invalid value committed a physical change")
    }

    @Test fun actualTransactionEditRejectsMalformedRawAmountsAndPreservesLedger()=runBlocking {
        val ctx=context();val db=openDb(ctx);val repository=TransactionRepository(ctx);val budgets=BudgetRepository(ctx)
        requireFresh(db,budgets)
        val problems=mutableListOf<String>()
        val cases=listOf("-100" to null,"1.5" to null,"+2" to null,"0" to null,"1,000" to null,
            "۱۲۳۴۵" to 12345L,"٢٣٤٥٦" to 23456L,"9223372036854775808" to null,
            "9223372036854775807" to Long.MAX_VALUE)
        try {
            seed(db)
            for((attempt,validAmount) in cases) {
                ActivityScenario.launch(MainActivity::class.java).use {
                    openTransaction()
                    val before=repository.captureManualBackupV4(budgets);assertValid(before)
                    val old=before.legacy.primary.transactions.single{it.id==source.id}
                    val raw=attemptRaw("مبلغ به تومان",attempt,false)
                    tap("ذخیره")
                    val dismissed=awaitTerminal("ویرایش تراکنش",ledgerErrors())
                    val after=repository.captureManualBackupV4(budgets)
                    val actual=after.legacy.primary.transactions.single{it.id==source.id}
                    marker("actual transaction attempted='$attempt' displayed='$raw'; durable before=${old.amount} after=${actual.amount}; exact V4 unchanged=${after==before}")
                    if(validAmount==null) {
                        recordInvalid(problems,"transaction",attempt,raw,after==before)
                        assertFalse("Invalid transaction editor remains mounted",dismissed)
                        requireInvalidRaw("مبلغ به تومان",attempt,false,"عنوان و مبلغ معتبر وارد کنید.")
                        assertEquals(before,after)
                        if(attempt=="-100"){
                            tap("تکثیر این تراکنش")
                            requireInvalidRaw("مبلغ به تومان",attempt,false,"تکثیر از تراکنش اصلی انجام می‌شود؛ ابتدا تغییرات را ذخیره یا لغو کنید.")
                            assertEquals(before,repository.captureManualBackupV4(budgets))
                            marker("actual malformed raw unsaved Copy blocked; no physical change")
                            assertEquals("321",attemptRaw("مبلغ به تومان","321",false))
                            tap("ذخیره");assertTrue(awaitTerminal("ویرایش تراکنش",ledgerErrors()))
                            checkLedger(before,repository.captureManualBackupV4(budgets),old.copy(amount=321))
                            marker("actual same mounted transaction corrected and persisted exactly 321")
                        }else tap("انصراف")
                    } else {
                        assertEquals(attempt,raw);assertTrue(dismissed)
                        checkLedger(before,after,old.copy(amount=validAmount))
                        marker("actual exact valid Persian/Arabic transaction amount persisted: $validAmount")
                    }
                    assertValid(after)
                }
            }
            assertTrue(problems.joinToString("\n"),problems.isEmpty())
        }finally{db.clearAllTables();db.close()}
    }

    @Test fun actualGoalCreateRejectsNegativeDecimalAndPreservesOptionalBlankControl()=runBlocking {
        val ctx=context();val db=openDb(ctx);val repository=TransactionRepository(ctx);val budgets=BudgetRepository(ctx)
        requireFresh(db,budgets)
        val problems=mutableListOf<String>()
        try {
            seed(db)
            for((index,attempt) in listOf("-100","1.5","0","1,000","9223372036854775808","۱۲۳۴۵","9223372036854775807").withIndex()) {
                val name="Fixture raw create goal $index"
                ActivityScenario.launch(MainActivity::class.java).use {
                    openGoals()
                    val before=repository.captureManualBackupV4(budgets);assertValid(before)
                    openGoalCreate(name)
                    val raw=attemptRaw(targetLabel,attempt,true)
                    assertEquals("",readRaw(savedLabel,true))
                    selectGoalAccount()
                    tap("ساخت هدف مالی")
                    val dismissed=awaitTerminal("تعریف هدف مالی جدید",goalErrors())
                    val after=repository.captureManualBackupV4(budgets)
                    val added=after.legacy.primary.goals.filter{g->before.legacy.primary.goals.none{it.id==g.id}}
                    marker("actual goal create attempted target='$attempt' displayed='$raw'; physical new rows=${added.size}, targets=${added.map{it.target}}; exact=${after==before}")
                    val validAmount=when(attempt){"۱۲۳۴۵"->12345L;"9223372036854775807"->Long.MAX_VALUE;else->null}
                    if(validAmount==null){
                        recordInvalid(problems,"goal create target",attempt,raw,after==before)
                        requireInvalidRaw(targetLabel,attempt,true,"مبلغ معتبر وارد کنید.")
                        assertEquals(before,after)
                        assertEquals(name,readRaw("عنوان هدف مالی",true));assertEquals("",readRaw(savedLabel,true))
                        if(attempt=="-100"){
                            assertEquals("321",attemptRaw(targetLabel,"321",true))
                            tap("ساخت هدف مالی");assertTrue(awaitTerminal("تعریف هدف مالی جدید",goalErrors()))
                            val corrected=repository.captureManualBackupV4(budgets)
                            val row=corrected.legacy.primary.goals.single{g->before.legacy.primary.goals.none{it.id==g.id}}
                            assertEquals(name,row.name);assertEquals(321L,row.target);assertEquals(0L,row.savedAmount);assertEquals(account.id,row.accountId)
                            checkGoal(before,corrected,row,true)
                            marker("actual same mounted goal create corrected and persisted exactly 321, blank saved=0")
                        }else tapDesc("بستن")
                    } else {
                        assertEquals(attempt,raw);assertTrue(dismissed);assertEquals(1,added.size)
                        val row=added.single()
                        assertEquals(name,row.name);assertEquals(validAmount,row.target);assertEquals(0L,row.savedAmount);assertEquals(account.id,row.accountId)
                        checkGoal(before,after,row,true)
                        marker("actual valid goal target $validAmount and deliberate optional blank saved=0")
                    }
                    assertValid(after)
                }
            }
            assertTrue(problems.joinToString("\n"),problems.isEmpty())
        }finally{db.clearAllTables();db.close()}
    }

    @Test fun actualGoalEditRejectsMalformedSavedAndTargetAmountsWithoutClearingOrRounding()=runBlocking {
        val ctx=context();val db=openDb(ctx);val repository=TransactionRepository(ctx);val budgets=BudgetRepository(ctx)
        requireFresh(db,budgets)
        val problems=mutableListOf<String>()
        try {
            seed(db)
            ActivityScenario.launch(MainActivity::class.java).use {
                openGoals()
                val before=repository.captureManualBackupV4(budgets);assertValid(before)
                openGoalCreate("Fixture raw edit goal")
                assertEquals("٢٣٤٥٦",attemptRaw(targetLabel,"٢٣٤٥٦",true))
                assertEquals("٢٧",attemptRaw(savedLabel,"٢٧",true))
                selectGoalAccount();tap("ساخت هدف مالی")
                assertTrue(awaitTerminal("تعریف هدف مالی جدید",goalErrors()))
                val after=repository.captureManualBackupV4(budgets)
                val row=after.legacy.primary.goals.single()
                assertEquals(23456L,row.target);assertEquals(27L,row.savedAmount);assertEquals(account.id,row.accountId)
                checkGoal(before,after,row,true)
                marker("actual valid Arabic goal target/saved integer control")
            }
            val cases=listOf(savedLabel to "-10",savedLabel to "1.5",savedLabel to "x",savedLabel to " ",
                targetLabel to "1.5",targetLabel to "0",savedLabel to "1,000",
                savedLabel to "9223372036854775808",targetLabel to "9223372036854775808",
                savedLabel to "",targetLabel to "۳۰۰۰۰",savedLabel to "١٢",savedLabel to "۰",
                targetLabel to "9223372036854775807",savedLabel to "9223372036854775807")
            for((label,attempt) in cases) {
                ActivityScenario.launch(MainActivity::class.java).use {
                    openGoals();openGoalEdit()
                    val before=repository.captureManualBackupV4(budgets);assertValid(before)
                    val old=before.legacy.primary.goals.single()
                    val raw=attemptRaw(label,attempt,true)
                    tap("ذخیره تغییرات")
                    val dismissed=awaitTerminal("ویرایش هدف مالی",goalErrors())
                    val after=repository.captureManualBackupV4(budgets)
                    val actual=after.legacy.primary.goals.single()
                    marker("actual goal edit '$label' attempted='$attempt' displayed='$raw'; durable target ${old.target}->${actual.target}, saved ${old.savedAmount}->${actual.savedAmount}; exact=${after==before}")
                    val validAmount=when(attempt){"","۰"->0L;"۳۰۰۰۰"->30000L;"١٢"->12L;"9223372036854775807"->Long.MAX_VALUE;else->null}
                    if(validAmount==null){
                        recordInvalid(problems,"goal edit $label",attempt,raw,after==before)
                        requireInvalidRaw(label,attempt,true,if(label==targetLabel)"مبلغ معتبر وارد کنید." else "مبلغ پس‌اندازشده معتبر نیست.")
                        assertEquals(before,after)
                        assertEquals(old.name,readRaw("عنوان هدف مالی",true))
                        assertEquals(if(label==targetLabel)old.savedAmount.toString() else old.target.toString(),
                            readRaw(if(label==targetLabel)savedLabel else targetLabel,true))
                        if(attempt=="-10"){
                            assertEquals("42",attemptRaw(savedLabel,"42",true))
                            tap("ذخیره تغییرات");assertTrue(awaitTerminal("ویرایش هدف مالی",goalErrors()))
                            checkGoal(before,repository.captureManualBackupV4(budgets),old.copy(savedAmount=42),false)
                            marker("actual same mounted goal edit corrected and persisted exactly 42")
                        }else tapDesc("بستن")
                    } else {
                        assertEquals(attempt,raw);assertTrue(dismissed)
                        checkGoal(before,after,if(label==targetLabel)old.copy(target=validAmount) else old.copy(savedAmount=validAmount),false)
                        marker("actual valid goal edit exact value=$validAmount; deliberate blank allowed only saved")
                    }
                    assertValid(after)
                }
            }
            assertTrue(problems.joinToString("\n"),problems.isEmpty())
        }finally{db.clearAllTables();db.close()}
    }
}
