package com.polino.app.data

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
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
import com.polino.app.dashboard.money
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.util.UUID

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ExactFinanceWriteAndroidTest {
    @get:Rule val composeRule = createEmptyComposeRule()
    private fun context(): Context {
        assertTrue(BuildConfig.DEBUG && android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        return ApplicationProvider.getApplicationContext()
    }
    private val stamp = 1762300000000L
    private val accountId = "fixture-other"
    private val exactShare = 6148914691236517208L
    private fun group() = listOf(DongiMember("A",Long.MAX_VALUE),DongiMember("B",Long.MAX_VALUE),DongiMember("C",11L))
    private fun request(id: String, members: List<DongiMember> = group(), index: Int = 2,
        total: BigInteger = BigInteger("18446744073709551625"), share: Long = exactShare,
        account: String = accountId) = ReviewedDongiShare(id,members,index,total,share,account,stamp)

    @Test fun physicalExactWritesRejectOverflowStaleDuplicateAndPreserveUnrelatedRows() = runBlocking {
        val ctx=context()
        val name="stage135a_exact_"+UUID.randomUUID()
        val db=Room.databaseBuilder(ctx,PolinoDatabase::class.java,name).build()
        val other=Room.databaseBuilder(ctx,PolinoDatabase::class.java,name).build()
        try {
            val sentinel=TransactionEntity("fixture-existing","existing",42,false,"سایر",stamp,accountId,"keep")
            db.withTransaction {
                db.accountDao().upsert(AccountEntity(accountId,"Fixture Other"))
                db.categoryDao().upsert(CategoryEntity("سایر",false))
                db.transactionDao().insertPayment(sentinel)
            }
            val valid=InstallmentEntity("fixture-installment","valid",2000L,2,1,null,1000L,stamp,accountId)
            val bad = listOf(
                valid.copy(totalAmount=Long.MIN_VALUE,installmentAmount=Long.MAX_VALUE/2+1),
                valid.copy(totalAmount=1999L),valid.copy(paidCount=3),valid.copy(startMillis=null),
                valid.copy(accountId="main"),valid.copy(monthCount=0)
            )
            for(item in bad) {
                assertEquals(NewFinanceWriteResult.INVALID,writeNewInstallment(db,item))
                assertTrue(db.installmentDao().getAll().isEmpty())
                assertEquals(listOf(sentinel),db.transactionDao().getAll())
            }
            // Two independent real handles cannot replace or double-create the exact ID.
            val results=coroutineScope{listOf(async(Dispatchers.IO){writeNewInstallment(db,valid)},
                async(Dispatchers.IO){writeNewInstallment(other,valid)}).awaitAll()}
            assertEquals(setOf(NewFinanceWriteResult.APPLIED,NewFinanceWriteResult.STALE),results.toSet())
            assertEquals(listOf(valid),db.installmentDao().getAll())
            assertEquals(listOf(sentinel),db.transactionDao().getAll())
            assertEquals(NewFinanceWriteResult.STALE,writeNewInstallment(db,valid.copy(title="changed")))
            assertEquals(listOf(valid),db.installmentDao().getAll())

            val badShares=listOf(
                request("wrong-total",total=BigInteger("18446744073709551624")),
                request("wrong-share",share=exactShare+1),
                request("no-own",index=-1),
                request("missing-account",account="main"),
                request("duplicate-names",members=listOf(DongiMember("A",1),DongiMember(" A ",1))),
                request("zero",members=listOf(DongiMember("A",0)),index=0,total=BigInteger.ZERO,share=0L)
            )
            for(candidate in badShares) {
                assertEquals(NewFinanceWriteResult.INVALID,writeReviewedDongi(db,candidate))
                assertEquals(listOf(sentinel),db.transactionDao().getAll())
            }

            withContext(Dispatchers.IO) {
                db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fixture_dongi_abort BEFORE INSERT ON transactions WHEN NEW.id='fixture-abort' BEGIN SELECT RAISE(ABORT, 'fixture'); END")
            }
            assertEquals(NewFinanceWriteResult.FAILED,writeReviewedDongi(db,request("fixture-abort")))
            assertEquals(listOf(sentinel),db.transactionDao().getAll())
            withContext(Dispatchers.IO) { db.openHelper.writableDatabase.execSQL("DROP TRIGGER fixture_dongi_abort") }

            val reviewed=request("fixture-share")
            val shares=coroutineScope{listOf(async(Dispatchers.IO){writeReviewedDongi(db,reviewed)},
                async(Dispatchers.IO){writeReviewedDongi(other,reviewed)}).awaitAll()}
            assertEquals(setOf(NewFinanceWriteResult.APPLIED,NewFinanceWriteResult.STALE),shares.toSet())
            val recorded=db.transactionDao().getById("fixture-share")!!
            assertEquals(exactShare,recorded.amount)
            assertFalse(recorded.income)
            assertEquals(accountId,recorded.accountId)
            assertTrue(recorded.note.contains("18446744073709551625"))
            assertEquals(2,db.transactionDao().getAll().size)
            assertEquals(sentinel,db.transactionDao().getById(sentinel.id))
            assertEquals(listOf(valid),db.installmentDao().getAll())
        } finally {
            db.close(); other.close()
            assertTrue(name.startsWith("stage135a_exact_")); ctx.deleteDatabase(name)
        }
    }

    @Test fun actualInstallmentAndDongiInputsReviewAndSingleLedgerSave() = runBlocking {
        val ctx=context()
        val repository=TransactionRepository(ctx)
        assertTrue("Fresh disposable emulator required",repository.getAll().isEmpty())
        assertTrue(repository.getInstallments().isEmpty())
        repository.upsertAccount(AccountEntity(accountId,"Fixture Other")) // main deliberately absent
        repository.getCategories()
        val sentinel=MoneyTransaction("fixture-existing","existing",42,false,"سایر",stamp,accountId,"keep")
        repository.upsert(sentinel)
        val device=UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

        // Synthetic fixture stage markers identify a stalled actual UI action
        // without logging real user content or bypassing the UI.
        fun marker(stage:String) { android.util.Log.i("PolinoExactWriteFixture",stage) }

        fun diagnostics(label: String): String {
            val tree=runCatching {
                val roots=composeRule.onAllNodes(isRoot(),useUnmergedTree=true)
                (0 until roots.fetchSemanticsNodes().size).joinToString("\n"){roots[it].printToString(20)}
            }.getOrDefault("Compose roots unavailable")
            val hierarchy=runCatching {
                val out=ByteArrayOutputStream()
                device.dumpWindowHierarchy(out)
                out.toString("UTF-8").take(24000)
            }.getOrDefault("Device hierarchy unavailable")
            return "Missing or inaccessible actual control: $label\n$tree\n$hierarchy"
        }
        fun locate(matcher: SemanticsMatcher, label: String): SemanticsNodeInteraction {
            try {
                composeRule.waitForIdle()
                if(composeRule.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()) {
                    val n=composeRule.onAllNodes(hasScrollAction()).fetchSemanticsNodes().size
                    for(i in n-1 downTo 0) {
                        try{composeRule.onAllNodes(hasScrollAction())[i].performScrollToNode(matcher)}
                        catch(_:AssertionError){}catch(_:IllegalStateException){}
                        if(composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty())break
                    }
                }
                composeRule.waitUntil(15000){composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()}
                val node=composeRule.onNode(matcher).assertExists()
                try{node.performScrollTo()}catch(_:AssertionError){}catch(_:IllegalStateException){}
                return node.assertIsDisplayed()
            } catch(e:Throwable){throw AssertionError(diagnostics(label),e)}
        }
        fun requireText(label:String,substring:Boolean=false) {
            locate(hasText(label,substring=substring),label)
        }
        fun button(label:String)=locate(hasText(label) and hasClickAction(),label)
        fun tap(label:String){
            marker("tap locate: $label")
            val control=button(label)
            marker("tap click: $label")
            control.performClick()
            marker("tap wait idle: $label")
            composeRule.waitForIdle()
            marker("tap complete: $label")
        }
        fun assertDisabled(label:String){locate(hasText(label),label).assertIsNotEnabled()}
        fun tapDesc(label:String){
            marker("tap description locate: $label")
            locate(hasContentDescription(label) and hasClickAction(),label).performClick()
            marker("tap description wait idle: $label")
            composeRule.waitForIdle()
            marker("tap description complete: $label")
        }
        fun observeIme(): String {
            var unknown=false
            for(pkg in listOf("com.google.android.inputmethod.latin","com.android.inputmethod.latin")) {
                try {
                    for(node in device.findObjects(By.pkg(pkg))) {
                        try {
                            val bounds=node.visibleBounds
                            if(bounds.width()>0 && bounds.height()>0) return "VISIBLE"
                        } catch(_:StaleObjectException) { unknown=true }
                    }
                } catch(_:StaleObjectException) { unknown=true }
            }
            return if(unknown) "UNKNOWN" else "ABSENT"
        }
        fun awaitExactEditable(label:String,value:String,allowImeRecovery:Boolean=false) {
            val matcher=hasContentDescription(label) and hasSetTextAction()
            var lastCount=-1
            var lastEditable:String?=null
            var lastInput:String?=null
            var lastVisible=false
            marker("editable await exact snapshot: $label")
            try {
                // Capture one actual semantics snapshot per poll. Compare the
                // exact plain characters, without normalization; AnnotatedString
                // style/span metadata is not the financial text contract.
                // No SetText or model access occurs during observation.
                fun captureExact():Boolean {
                    val nodes=composeRule.onAllNodes(matcher).fetchSemanticsNodes()
                    lastCount=nodes.size
                    val node=nodes.singleOrNull()
                    return if(node==null) {
                        lastEditable=null;lastInput=null;lastVisible=false
                        false
                    } else {
                        val config=node.config
                        lastEditable=config.getOrNull(SemanticsProperties.EditableText)?.text
                        lastInput=config.getOrNull(SemanticsProperties.InputText)?.text
                        val bounds=node.boundsInWindow
                        lastVisible=bounds.width>0f && bounds.height>0f
                        lastEditable==value && (lastInput==null || lastInput==value)
                    }
                }
                // R01b observed a real accepted SetText followed by Gboard
                // resizing the installment editor until that lazy field was
                // no longer composed. Do not retry SetText; dismiss only a
                // positively observed keyboard, then observe the same raw field.
                val installmentFields=setOf("عنوان قسط","تعداد کل اقساط","مبلغ هر قسط (تومان)","پرداخت شده")
                var missingWithIme=false
                composeRule.waitUntil(12000) {
                    if(captureExact()) true
                    else {
                        missingWithIme=allowImeRecovery && label in installmentFields &&
                            lastCount==0 && observeIme()=="VISIBLE"
                        missingWithIme
                    }
                }
                if(missingWithIme) {
                    var ime=observeIme()
                    if(ime=="UNKNOWN") composeRule.waitUntil(5000) {
                        ime=observeIme()
                        ime!="UNKNOWN"
                    }
                    if(ime=="VISIBLE") {
                        marker("actual edited field absent while IME visible; one observed Back: $label")
                        val injected=device.pressKeyCode(android.view.KeyEvent.KEYCODE_BACK)
                        composeRule.waitUntil(10000){observeIme()=="ABSENT"}
                        assertTrue("Actual IME Back injection failed: $label",injected)
                        marker("actual IME absent after one Back: $label")
                    } else assertEquals("IME observation must be definite", "ABSENT",ime)
                    composeRule.waitForIdle()
                    // Scope recovery to the unique original installment editor,
                    // not the underlying installment list or Management scroller.
                    val editorMatcher=hasScrollAction() and hasAnyDescendant(hasText("قسط جدید")) and
                        hasAnyDescendant(hasContentDescription("عنوان قسط") and hasSetTextAction())
                    composeRule.waitUntil(12000) {
                        composeRule.onAllNodes(editorMatcher).fetchSemanticsNodes().size==1
                    }
                    val editor=composeRule.onNode(editorMatcher).assertExists().assertIsDisplayed()
                    if(composeRule.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()) {
                        marker("actual unique installment editor; reveal same edited field: $label")
                        editor.performScrollToNode(matcher)
                    }
                    composeRule.waitUntil(12000){captureExact()}
                    var afterIme=observeIme()
                    if(afterIme=="UNKNOWN") composeRule.waitUntil(5000) {
                        afterIme=observeIme()
                        afterIme!="UNKNOWN"
                    }
                    assertEquals("No IME reappearance without another edit","ABSENT",afterIme)
                }
                // R04 on both APIs observed exact edited text while the same
                // field was clipped after the viewport scrolled. Only in that
                // proven condition, reveal that exact real node once, without
                // repeating SetText or focusing/editing a different field.
                if(!lastVisible) {
                    marker("editable exact but clipped; reveal once: $label")
                    val exactValue=SemanticsMatcher("exact edited field") { node ->
                        val config=node.config
                        val editable=config.getOrNull(SemanticsProperties.EditableText)?.text
                        val input=config.getOrNull(SemanticsProperties.InputText)?.text
                        editable==value && (input==null || input==value)
                    }
                    composeRule.onNode(matcher and exactValue).assertExists().performScrollTo()
                    marker("editable actual reveal requested: $label")
                    composeRule.waitUntil(12000){captureExact() && lastVisible}
                }
                assertEquals(1,lastCount)
                assertEquals(value,lastEditable)
                if(lastInput!=null) assertEquals(value,lastInput)
                assertTrue("Actual editable field is not visible: $label",lastVisible)
                marker("editable exact visible snapshot observed: $label")
            } catch(original:Throwable) {
                // All values here belong to the disposable synthetic fixture.
                throw AssertionError("Exact editable observation timed out: $label; expected='$value'; "+
                    "lastCount=$lastCount lastVisible=$lastVisible lastEditable='$lastEditable' lastInput='$lastInput'\n"+
                    diagnostics(label),original)
            }
        }

        fun input(label:String,value:String) {
            val matcher=hasContentDescription(label) and hasSetTextAction()
            // Actual editable accessibility action on the displayed field.
            // Reacquire only if the stale-node error was BEFORE invocation.
            // Once SetText is invoked, never repeat it to rescue an assertion.
            var invoked=false
            var accepted=false
            repeat(3) { attempt ->
                if(!accepted) try {
                    marker("input locate attempt ${attempt+1}: $label")
                    val field=locate(matcher,label)
                    marker("input invoke actual SetText: $label")
                    field.performSemanticsAction(SemanticsActions.SetText) { action ->
                        assertFalse("SetText invoked more than once: $label",invoked)
                        invoked=true
                        assertTrue("Actual field rejected SetText: $label",action(AnnotatedString(value)))
                        accepted=true
                    }
                    marker("input actual SetText accepted: $label")
                } catch (e: AssertionError) {
                    if (invoked || attempt==2 || e.message?.contains("no longer in the tree",ignoreCase=true)!=true)
                        throw e
                }
            }
            assertTrue("Actual displayed field was not edited: $label",invoked && accepted)
            // Synchronize on the actual observed text. One explicit reveal is
            // permitted only after exact content is already proven but clipped.
            awaitExactEditable(label,value,allowImeRecovery=true)
        }
        fun rawVisible(label:String,value:String) {
            marker("raw field locate: $label")
            locate(hasContentDescription(label) and hasSetTextAction(),label).assertIsDisplayed()
            awaitExactEditable(label,value)
        }
        suspend fun awaitState(label:String,check:suspend ()->Boolean) {
            marker("physical state await: $label")
            repeat(80){if(check()){marker("physical state observed: $label");return};delay(250)}
            fail("Actual state timeout: $label")
        }

        marker("actual UI scenario launch")
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitState("startup"){
                ctx.getSharedPreferences("polino_finance_v1",Context.MODE_PRIVATE).getBoolean("sms_pattern_seeds_v1",false)
            }
            listOf("com.android.permissioncontroller","com.google.android.permissioncontroller","com.android.packageinstaller").forEach{pkg->
                device.findObject(By.res(pkg,"permission_deny_button"))?.click()
            }
            marker("actual Management entry")
            tap("مدیریت");requireText("مدیریت مالی")
            marker("actual installment editor")
            tap("اقساط");tap("قسط جدید")
            input("عنوان قسط","synthetic loan")
            input("تعداد کل اقساط","٢")
            input("مبلغ هر قسط (تومان)","-100")
            tap("ذخیره قسط");requireText("مبلغ هر قسط معتبر نیست.")
            rawVisible("مبلغ هر قسط (تومان)","-100")
            assertTrue(repository.getInstallments().isEmpty())
            input("مبلغ هر قسط (تومان)","1.5")
            tap("ذخیره قسط");requireText("مبلغ هر قسط معتبر نیست.")
            rawVisible("مبلغ هر قسط (تومان)","1.5")
            assertTrue(repository.getInstallments().isEmpty())
            input("مبلغ هر قسط (تومان)","4611686018427387904")
            tap("ذخیره قسط");requireText("جمع کل اقساط از محدوده مبلغ معتبر خارج است.")
            assertTrue(repository.getInstallments().isEmpty())
            input("مبلغ هر قسط (تومان)","۱۰۰۰")
            input("تعداد کل اقساط","+2")
            tap("ذخیره قسط");requireText("تعداد کل اقساط معتبر نیست.")
            assertTrue(repository.getInstallments().isEmpty())
            input("تعداد کل اقساط","٢")
            input("پرداخت شده","۱")
            requireText("جمع کل اقساط: ${money(2000L)}")
            tap("ذخیره قسط")
            awaitState("new installment"){repository.getInstallments().size==1}
            val installment=repository.getInstallments().single()
            assertEquals(2000L,installment.totalAmount)
            assertEquals(1,installment.paidCount)
            assertEquals(2,installment.monthCount)
            assertEquals(accountId,installment.accountId)
            assertEquals(listOf(sentinel),repository.getAll()) // no historical ledger
            marker("first exact installment physical assertions complete")
            // The creation uses a nested sheet. Durable Room insertion
            // can precede its asynchronous refresh/dismissal; wait for its
            // actual save form to disappear and the saved row to be shown.
            val creationSave = hasText("ذخیره قسط") and hasClickAction()
            val closeSheet = hasContentDescription("Close sheet") and hasClickAction()
            val actualBack = hasText("بازگشت") and hasClickAction()
            try {
                composeRule.waitUntil(20000) {
                    composeRule.onAllNodes(creationSave).fetchSemanticsNodes().isEmpty() &&
                    composeRule.onAllNodes(hasText("synthetic loan")).fetchSemanticsNodes().isNotEmpty()
                }
                requireText("synthetic loan")
                if (composeRule.onAllNodes(closeSheet).fetchSemanticsNodes().isNotEmpty()) {
                    // Scrim covers the full screen; a center touch may hit the
                    // overlapping sheet content. Use its actual accessible
                    // OnClick action rather than a guessed coordinate.
                    locate(closeSheet,"Close installment sheet").performSemanticsAction(SemanticsActions.OnClick) { close ->
                        assertTrue("Actual Close sheet action did not report success", close())
                    }
                    composeRule.waitUntil(20000) { composeRule.onAllNodes(closeSheet).fetchSemanticsNodes().isEmpty() }
                } else {
                    locate(actualBack,"Actual installment back").performClick()
                    composeRule.waitUntil(20000) { composeRule.onAllNodes(actualBack).fetchSemanticsNodes().isEmpty() }
                }
            } catch (e: Throwable) {
                throw AssertionError(diagnostics("Saved installment form/section dismissal"),e)
            }
            requireText("مدیریت مالی")
            tap("محاسبه دنگی");requireText("جمع کل هزینه‌ها")
            assertDisabled("ثبت سهم من به‌عنوان هزینه")
            tap("+ افزودن شخص")
            input("مبلغ پرداختی شخص 1",Long.MAX_VALUE.toString())
            input("مبلغ پرداختی شخص 2",Long.MAX_VALUE.toString())
            input("مبلغ پرداختی شخص 3","10")
            requireText(money(BigInteger("18446744073709551624")))
            tapDesc("افزایش 50000 شخص 1")
            requireText("افزایش مبلغ ممکن نیست",substring=true)
            rawVisible("مبلغ پرداختی شخص 1",Long.MAX_VALUE.toString())
            input("مبلغ پرداختی شخص 3","1.5")
            requireText("مبلغ پرداختی معتبر نیست.")
            assertDisabled("ثبت سهم من به‌عنوان هزینه")
            rawVisible("مبلغ پرداختی شخص 3","1.5")
            input("مبلغ پرداختی شخص 3","10")
            input("نام شخص 2","من")
            requireText("نام اعضا باید مشخص و متفاوت باشد.")
            assertDisabled("ثبت سهم من به‌عنوان هزینه")
            input("نام شخص 2","نفر ۲")

            // Settled member partial semantics: open credit remains unresolved.
            input("مبلغ پرداختی شخص 1","100000")
            input("مبلغ پرداختی شخص 2","0")
            input("مبلغ پرداختی شخص 3","0")
            tapDesc("تسویه شده شخص 3")
            requireText("ماندهٔ حل‌نشده اعضای باز: بدهی ${money(BigInteger.ZERO)}، طلب ${money(BigInteger("33333"))}",substring=true)
            tapDesc("تسویه شده شخص 3")
            input("مبلغ پرداختی شخص 1",Long.MAX_VALUE.toString())
            input("مبلغ پرداختی شخص 2",Long.MAX_VALUE.toString())
            input("مبلغ پرداختی شخص 3","11")
            tapDesc("انتخاب سهم من شخص 3")
            // No main account: explicitly select; deleting the own member must
            // disable even with an account selected, never infer another row.
            assertDisabled("ثبت سهم من به‌عنوان هزینه")
            tap("Fixture Other")
            tapDesc("حذف شخص 3")
            assertDisabled("ثبت سهم من به‌عنوان هزینه")
            tap("+ افزودن شخص")
            input("نام شخص 3","نفر سوم")
            input("مبلغ پرداختی شخص 3","11")
            assertDisabled("ثبت سهم من به‌عنوان هزینه")
            tapDesc("انتخاب سهم من شخص 3")
            tap("ثبت سهم من به‌عنوان هزینه")
            requireText("بررسی ثبت سهم")
            requireText("عضو انتخابی: نفر سوم")
            requireText("مبلغ سهم: ${money(exactShare)}")
            assertEquals(listOf(sentinel),repository.getAll())
            tap("تأیید ثبت سهم")
            awaitState("one exact Dongi expense"){repository.getAll().size==2}
            requireText("سهم شما ثبت شد.")
            assertDisabled("ثبت سهم من به‌عنوان هزینه")
            val recorded=repository.getAll().single{it.title=="سهم دنگی"}
            assertEquals(exactShare,recorded.amount)
            assertEquals(accountId,recorded.accountId)
            assertFalse(recorded.income)
            assertTrue(recorded.note.contains("18446744073709551625"))
            assertEquals(sentinel,repository.getAll().single{it.id==sentinel.id})
            assertEquals(installment,repository.getInstallments().single())
        }
    }
}
