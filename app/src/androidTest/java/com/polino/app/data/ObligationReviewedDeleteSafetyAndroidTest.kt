package com.polino.app.data

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.semantics.SemanticsNode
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

/** Diagnostic only: true actual old debt/installment card then independently
 * changed synthetic authoritative obligation, no real payments or records. */
@OptIn(ExperimentalTestApi::class)
abstract class ObligationReviewedDeleteFixture {
    @get:Rule val composeRule=createEmptyComposeRule()
    private val account=AccountEntity("fixture-obligation-delete-account","Fixture Obligation Account")
    private val income=CategoryEntity("Fixture synthetic income",true)
    private val expense=CategoryEntity("Fixture synthetic expense",false)
    private val stamp=System.currentTimeMillis()
    private val debt=DebtEntity("fixture-obl-debt","Fixture A stale debt",600L,true,false,account.id,null)
    private val normalDebt=DebtEntity("fixture-obl-normal-debt","Fixture B normal debt",456L,true,false,account.id,null)
    private val installment=InstallmentEntity("fixture-obl-installment","Fixture A stale installment",3000L,3,0,"Fixture old bank",1000L,null,account.id)
    private val normalInstallment=InstallmentEntity("fixture-obl-normal-installment","Fixture B normal installment",912L,2,0,null,456L,null,account.id)
    private val sentinel=TransactionEntity("fixture-obl-ledger","Fixture untouched ledger",88L,false,expense.name,stamp,account.id,"keep raw note","keep raw store")
    private fun ctx():Context {
        assertTrue("Disposable debug emulator required",BuildConfig.DEBUG&&android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        return ApplicationProvider.getApplicationContext()
    }
    private fun openDb(context:Context)=Room.databaseBuilder(context,PolinoDatabase::class.java,"polino_db").build()
    private fun device()=UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private fun marker(s:String){android.util.Log.i("PolinoObligationDeleteFixture",s)}
    private suspend fun requireFresh(db:PolinoDatabase,budgets:BudgetRepository) {
        assertTrue("Fresh synthetic primary required",CompleteBackupV3(snapshotPrimaryV3(db),emptyList()).tableCounts().values.all{it==0})
        assertTrue(db.smsProvenanceDao().all().isEmpty())
        assertTrue(budgets.getAllBudgets().isEmpty())
    }
    private suspend fun seed(db:PolinoDatabase,budgets:BudgetRepository) {
        db.withTransaction {
            db.accountDao().upsert(account);db.categoryDao().upsert(income);db.categoryDao().upsert(expense)
            db.debtDao().upsert(debt);db.debtDao().upsert(normalDebt)
            db.installmentDao().upsert(installment);db.installmentDao().upsert(normalInstallment)
            db.transactionDao().insertPayment(sentinel)
            db.smsProvenanceDao().insert(listOf(
                SmsProvenanceEntity("fixture_obligation_delete",1L,stamp,stamp,"a".repeat(64),"RECORDED",sentinel.id),
                SmsProvenanceEntity("fixture_obligation_delete",2L,stamp+1000L,null,"b".repeat(64),"DISMISSED",null)
            ))
        }
        budgets.setBudget(JalaliDate.currentJalaliYearMonth(),expense.name,4321L)
        val config=ctx().resources.configuration
        marker("actual disposable narrow viewport ${device().displayWidth}x${device().displayHeight} px; dp ${config.screenWidthDp}x${config.screenHeightDp}; dpi ${config.densityDpi}")
        assertTrue(config.screenWidthDp<=360)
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

    private fun openRoute(debtRoute:Boolean) {
        denyFixturePermissions()
        locate(hasContentDescription("لوگوی پولینو"),"actual unique Home logo")
        tap("مدیریت");requireText("مدیریت مالی")
        if(debtRoute){tap("طلب و بدهی");requireText("طلب از دیگران")}
        else {tap("اقساط");requireText("قسط جدید")}
    }
    private data class CardReview(val title:String,val state:String,val titleId:Int,val stateId:Int,val deleteId:Int)
    private fun exactId(id:Int)=SemanticsMatcher("exact live actual node id=$id"){it.id==id}
    private fun displayedLive(id:Int):SemanticsNodeInteraction=
        composeRule.onNode(exactId(id),useUnmergedTree=true).assertExists().assertIsDisplayed()
    private data class AssociatedCard(val card:SemanticsNode,val title:SemanticsNode,val state:SemanticsNode,val delete:SemanticsNode)
    private fun associateCard(title:String,state:String):AssociatedCard? {
        val t=composeRule.onAllNodes(hasText(title),useUnmergedTree=true).fetchSemanticsNodes()
        val states=composeRule.onAllNodes(hasText(state),useUnmergedTree=true).fetchSemanticsNodes()
        val deletes=composeRule.onAllNodes(hasText("حذف"),useUnmergedTree=true).fetchSemanticsNodes()
        if(t.size!=1)return null
        fun within(node:SemanticsNode,id:Int)=generateSequence(node.parent){it.parent}.any{it.id==id}
        val card=generateSequence(t.single().parent){it.parent}.firstOrNull{node->
            states.count{within(it,node.id)}==1&&deletes.count{within(it,node.id)}==1
        }?:return null
        val stateNode=states.single{within(it,card.id)}
        val deleteLabel=deletes.single{within(it,card.id)}
        val delete=generateSequence(deleteLabel){it.parent}.firstOrNull{node->
            within(node,card.id)&&node.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick)!=null
        }?:return null
        return AssociatedCard(card,t.single(),stateNode,delete)
    }
    private fun allCardNodesDisplayed(a:AssociatedCard):Boolean =
        listOf(a.title,a.state,a.delete).all{node->runCatching{displayedLive(node.id)}.isSuccess}
    private fun describeNode(node:SemanticsNode):String =
        "id=${node.id} role=${node.config.getOrNull(SemanticsProperties.Role)} text=${node.config.getOrNull(SemanticsProperties.Text)} bounds=${node.boundsInRoot}"
    private fun observeCard(title:String,state:String,debtRoute:Boolean):CardReview {
        requireText(title)
        requireText(state)
        var a=associateCard(title,state)?:throw AssertionError(diagnostics("actual unique obligation card with exact state and delete"))
        if(!allCardNodesDisplayed(a)&&debtRoute){
            val listMatcher=SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsActions.ScrollToIndex) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
            val lists=composeRule.onAllNodes(listMatcher,useUnmergedTree=true).fetchSemanticsNodes()
            assertEquals("Unique actual Debt owning vertical LazyColumn",1,lists.size)
            val list=lists.single()
            assertTrue("Exact associated Debt card belongs to actual list",
                generateSequence(a.card.parent){it.parent}.any{it.id==list.id})
            val rows=list.config.getOrNull(SemanticsProperties.CollectionInfo)?.rowCount
                ?:throw AssertionError(diagnostics("actual Debt collection row count"))
            // Existing actual Debt source has four fixed list header items.
            // These exact synthetic reviewed titles have known sorted positions.
            val index=when(title){
                debt.personName,normalDebt.personName->4
                "Fixture authoritative settled debt","Fixture newest settled debt"->5
                else->throw AssertionError(diagnostics("unreviewed Debt fixture row position"))
            }
            assertTrue("Actual Debt bounded exact source index",rows in 5..6&&index<rows)
            marker("actual clipped Debt card before one scoped reveal title=$title rows=$rows index=$index viewport=${describeNode(list)} card=${describeNode(a.card)} titleNode=${describeNode(a.title)} stateNode=${describeNode(a.state)} deleteNode=${describeNode(a.delete)}")
            composeRule.onNode(listMatcher,useUnmergedTree=true).assertIsDisplayed().performScrollToIndex(index)
            composeRule.waitUntil(15000){
                associateCard(title,state)?.let{allCardNodesDisplayed(it)}==true
            }
            a=associateCard(title,state)?:throw AssertionError(diagnostics("actual exact Debt card after one reveal"))
            marker("actual Debt card after scoped reveal card=${describeNode(a.card)} titleNode=${describeNode(a.title)} stateNode=${describeNode(a.state)} deleteNode=${describeNode(a.delete)}")
        }
        displayedLive(a.title.id);displayedLive(a.state.id);displayedLive(a.delete.id).assertIsEnabled()
        marker("actual reviewed card title='$title' state='$state' cardId=${a.card.id} deleteId=${a.delete.id}")
        return CardReview(title,state,a.title.id,a.state.id,a.delete.id)
    }
    private fun dialogNodes()=composeRule.onAllNodes(isDialog(),useUnmergedTree=true).fetchSemanticsNodes()
    private fun inDialog(node:SemanticsNode,id:Int)=generateSequence(node){it.parent}.any{it.id==id}

    private data class Confirmation(val baselineIds:Set<Int>,val id:Int,val title:String)
    private fun modalFor(title:String)=hasAnyAncestor(isDialog() and hasAnyDescendant(hasText(title)))
    private fun openReview(card:CardReview,debtRoute:Boolean,details:List<String>):Confirmation {
        val title=displayedLive(card.titleId).fetchSemanticsNode()
        val state=displayedLive(card.stateId).fetchSemanticsNode()
        val delete=displayedLive(card.deleteId).assertIsEnabled().fetchSemanticsNode()
        assertTrue(title.config.getOrNull(SemanticsProperties.Text)?.any{it.text==card.title}==true)
        assertTrue(state.config.getOrNull(SemanticsProperties.Text)?.any{it.text==card.state}==true)
        val baseline=dialogNodes()
        val baselineIds=baseline.map{it.id}.toSet()
        if(debtRoute)assertTrue("Debt route has no pre-existing modal",baseline.isEmpty())
        else {
            assertEquals("Exactly one actual installment management sheet already mounted",1,baseline.size)
            val sheetId=baseline.single().id
            assertTrue("All three old-card nodes belong to exact management sheet",listOf(title,state,delete).all{inDialog(it,sheetId)})
            val header=composeRule.onAllNodes(hasText("قسط جدید"),useUnmergedTree=true).fetchSemanticsNodes()
            assertEquals("Unique actual installment sheet new-control",1,header.size)
            assertTrue(inDialog(header.single(),sheetId))
        }
        marker("actual baseline route dialog IDs=$baselineIds; same old-card displayed Delete title='${card.title}' state='${card.state}'")
        displayedLive(card.deleteId).assertIsEnabled().performClick()
        composeRule.waitUntil(20000){dialogNodes().any{it.id !in baselineIds}}
        val current=dialogNodes().map{it.id}.toSet()
        // A foreground modal may temporarily hide the underlying sheet
        // semantics; the exact baseline must return after closing it.
        val newIds=current-baselineIds
        assertEquals("Exactly one new actual separate confirmation",1,newIds.size)
        val confirmation=Confirmation(baselineIds,newIds.single(),if(debtRoute)"حذف طلب" else "حذف قسط")
        verifyReview(confirmation,details)
        return confirmation
    }
    private fun verifyReview(c:Confirmation,details:List<String>){
        assertEquals(setOf(c.id),dialogNodes().map{it.id}.toSet()-c.baselineIds)
        requireText(c.title)
        for(detail in details)locate(hasText(detail) and modalFor(c.title),"actual immutable reviewed $detail")
        locate(hasText("فقط همین رکورد حذف می‌شود؛ تراکنش‌ها و پرداخت‌های ثبت‌شده در دفتر مالی باقی می‌مانند.") and modalFor(c.title),
            "actual recorded ledger remains disclosure")
        locate(hasText("تأیید حذف") and hasClickAction() and modalFor(c.title),"actual separate confirm").assertIsEnabled()
        marker("actual new separate confirmation id=${c.id} details=$details; recorded ledger disclosed unchanged")
    }
    private fun modalTap(c:Confirmation,label:String) {
        locate(hasText(label) and hasClickAction() and modalFor(c.title),"actual confirmation $label").assertIsEnabled().performClick()
        composeRule.waitForIdle()
    }
    private fun awaitClosed(c:Confirmation) {
        composeRule.waitUntil(20000){dialogNodes().map{it.id}.toSet()==c.baselineIds}
        assertEquals(c.baselineIds,dialogNodes().map{it.id}.toSet())
    }
    private fun staleConfirm(c:Confirmation) {
        modalTap(c,"تأیید حذف")
        locate(hasText("این رکورد تغییر کرده یا حذف شده است؛ دوباره بررسی کنید.") and modalFor(c.title),"actual explicit stale warning")
        locate(hasText("تأیید حذف") and modalFor(c.title),"actual stale confirm disabled").assertIsNotEnabled()
        assertEquals(setOf(c.id),dialogNodes().map{it.id}.toSet()-c.baselineIds)
        marker("actual stale confirmation retained and confirm disabled; no automatic retry")
    }
    private fun readLatest(c:Confirmation) {modalTap(c,"نمایش اطلاعات جدید");awaitClosed(c)}
    private fun debtDetails(row:DebtEntity)=listOf("نام: ${row.personName}","مبلغ: ${money(row.amount)}","وضعیت: ${if(row.settled)"تسویه شد" else "تسویه نشده"}")
    private fun installmentDetails(row:InstallmentEntity)=listOf("نام: ${row.title}","مبلغ هر قسط: ${money(row.installmentAmount)}","مبلغ کل: ${money(row.totalAmount)}","پرداخت‌شده: ${row.paidCount} از ${row.monthCount}")
    private fun debtState(row:DebtEntity)="طلب: ${money(row.amount)}"+if(row.settled)" — تسویه شد" else ""
    private fun installmentState(row:InstallmentEntity)="مبلغ هر قسط: ${money(row.installmentAmount)} — پرداخت‌شده: ${row.paidCount} از ${row.monthCount}"
    private fun without(data:CompleteBackupV4,debtRoute:Boolean,id:String):CompleteBackupV4 {
        val p=data.legacy.primary
        return data.copy(legacy=data.legacy.copy(primary=if(debtRoute)p.copy(debts=p.debts.filterNot{it.id==id})
            else p.copy(installments=p.installments.filterNot{it.id==id})))
    }
    protected suspend fun audit(debtRoute:Boolean) {
        val context=ctx();val independent=openDb(context);val repository=TransactionRepository(context);val budgets=BudgetRepository(context)
        val route=if(debtRoute)"Debt" else "Installment"
        try {
            requireFresh(independent,budgets);seed(independent,budgets)
            val seeded=repository.captureManualBackupV4(budgets);assertValid(seeded)
            assertEquals(2,independent.smsProvenanceDao().all().size)
            ActivityScenario.launch(MainActivity::class.java).use {
                openRoute(debtRoute)
                val oldId=if(debtRoute)debt.id else installment.id
                val oldTitle=if(debtRoute)debt.personName else installment.title
                val oldState=if(debtRoute)debtState(debt) else installmentState(installment)
                val reviewed=observeCard(oldTitle,oldState,debtRoute)
                val before=repository.captureManualBackupV4(budgets);assertValid(before)
                val p=before.legacy.primary
                assertEquals(debt,p.debts.single{it.id==debt.id})
                assertEquals(installment,p.installments.single{it.id==installment.id})
                val newDebt=debt.copy(personName="Fixture authoritative settled debt",amount=9001L,settled=true)
                val newInstallment=installment.copy(title="Fixture authoritative paid installment",paidCount=1,bankName="Fixture newer bank")
                // Synthetic independent authoritative state + corresponding fixture
                // ledger row; not a real payment, no external service or user data.
                val ledger=TransactionEntity("fixture-obl-independent-ledger","Fixture independent synthetic ledger",
                    if(debtRoute)newDebt.amount else newInstallment.installmentAmount,debtRoute,
                    if(debtRoute)income.name else expense.name,stamp+1000L,account.id,"independent raw note","independent raw store")
                independent.withTransaction {
                    if(debtRoute)independent.debtDao().upsert(newDebt) else independent.installmentDao().upsert(newInstallment)
                    independent.transactionDao().insertPayment(ledger)
                }
                val pre=if(debtRoute)p.copy(debts=p.debts.map{if(it.id==debt.id)newDebt else it})
                    else p.copy(installments=p.installments.map{if(it.id==installment.id)newInstallment else it})
                val expected=before.copy(legacy=before.legacy.copy(primary=pre.copy(
                    transactions=(pre.transactions+ledger).sortedBy{it.id})))
                val authoritative=repository.captureManualBackupV4(budgets);assertValid(authoritative)
                assertEquals(expected,authoritative)
                marker("independent exact synthetic $route same-ID change ${if(debtRoute)"settled=false→true amount600→9001" else "paidCount0→1 with newer title/bank"}; matching ledger preserved")
                val oldDetails=if(debtRoute)debtDetails(debt)else installmentDetails(installment)
                val confirm=openReview(reviewed,debtRoute,oldDetails)
                assertEquals(authoritative,repository.captureManualBackupV4(budgets))
                staleConfirm(confirm)
                val after=repository.captureManualBackupV4(budgets);assertValid(after)
                assertEquals("All unrelated primary/ledger/SMS provenance/budget exact",without(authoritative,debtRoute,oldId),without(after,debtRoute,oldId))
                val durable=if(debtRoute)after.legacy.primary.debts.singleOrNull{it.id==oldId} else after.legacy.primary.installments.singleOrNull{it.id==oldId}
                marker("actual $route stale reviewed Delete authoritative newer durable=$durable; exact raw V4=${after==authoritative}; unrelated ledger and provenance/budget exact")
                assertEquals(authoritative,after)
                readLatest(confirm)
                val newTitle=if(debtRoute)newDebt.personName else newInstallment.title
                val newState=if(debtRoute)debtState(newDebt) else installmentState(newInstallment)
                val newDetails=if(debtRoute)debtDetails(newDebt) else installmentDetails(newInstallment)
                val latest=observeCard(newTitle,newState,debtRoute)
                assertEquals(authoritative,repository.captureManualBackupV4(budgets))
                marker("actual explicit latest $route card is displayed with no writes")
                val secondConfirm=openReview(latest,debtRoute,newDetails)
                assertEquals(authoritative,repository.captureManualBackupV4(budgets))
                // Second independent change while that actual new confirmation
                // is mounted; preserve matching earlier ledger unchanged.
                val secondDebt=newDebt.copy(personName="Fixture newest settled debt")
                val secondInstallment=newInstallment.copy(title="Fixture newest paid installment",bankName="Fixture newest bank")
                independent.withTransaction {
                    if(debtRoute)independent.debtDao().upsert(secondDebt) else independent.installmentDao().upsert(secondInstallment)
                }
                val ap=authoritative.legacy.primary
                val secondExpected=authoritative.copy(legacy=authoritative.legacy.copy(primary=if(debtRoute)
                    ap.copy(debts=ap.debts.map{if(it.id==debt.id)secondDebt else it})
                    else ap.copy(installments=ap.installments.map{if(it.id==installment.id)secondInstallment else it})))
                val secondAuthoritative=repository.captureManualBackupV4(budgets);assertValid(secondAuthoritative)
                assertEquals(secondExpected,secondAuthoritative)
                verifyReview(secondConfirm,newDetails)
                staleConfirm(secondConfirm)
                assertEquals(secondAuthoritative,repository.captureManualBackupV4(budgets))
                marker("actual $route independent second change while confirmation mounted preserved exact")
                readLatest(secondConfirm)
                val newestTitle=if(debtRoute)secondDebt.personName else secondInstallment.title
                val newestState=if(debtRoute)debtState(secondDebt)else installmentState(secondInstallment)
                val newestDetails=if(debtRoute)debtDetails(secondDebt)else installmentDetails(secondInstallment)
                val newest=observeCard(newestTitle,newestState,debtRoute)
                val cancelLatest=openReview(newest,debtRoute,newestDetails)
                assertEquals(secondAuthoritative,repository.captureManualBackupV4(budgets))
                modalTap(cancelLatest,"انصراف");awaitClosed(cancelLatest)
                assertEquals(secondAuthoritative,repository.captureManualBackupV4(budgets))
                marker("actual newest card requires a separate confirmation; cancel preserved exact")
                // Independent disappearance is not success of this reviewed delete.
                val missingReview=openReview(observeCard(newestTitle,newestState,debtRoute),debtRoute,newestDetails)
                independent.withTransaction{
                    if(debtRoute)independent.debtDao().deleteById(oldId)else independent.installmentDao().deleteById(oldId)
                }
                val missing=repository.captureManualBackupV4(budgets);assertValid(missing)
                assertEquals(without(secondAuthoritative,debtRoute,oldId),missing)
                staleConfirm(missingReview);assertEquals(missing,repository.captureManualBackupV4(budgets))
                readLatest(missingReview);assertEquals(missing,repository.captureManualBackupV4(budgets))
                composeRule.onAllNodes(hasText(newestTitle)).assertCountEquals(0)
                marker("actual independently missing source explicit stale; read-only refresh absent and V4 unchanged")

                val normalId=if(debtRoute)normalDebt.id else normalInstallment.id
                val normalTitle=if(debtRoute)normalDebt.personName else normalInstallment.title
                val normalState=if(debtRoute)debtState(normalDebt) else installmentState(normalInstallment)
                val normalDetails=if(debtRoute)debtDetails(normalDebt)else installmentDetails(normalInstallment)
                val current=observeCard(normalTitle,normalState,debtRoute)
                val normalBefore=repository.captureManualBackupV4(budgets);assertValid(normalBefore)
                val normalCancel=openReview(current,debtRoute,normalDetails)
                assertEquals(normalBefore,repository.captureManualBackupV4(budgets))
                modalTap(normalCancel,"انصراف");awaitClosed(normalCancel)
                assertEquals(normalBefore,repository.captureManualBackupV4(budgets))
                val normalConfirm=openReview(observeCard(normalTitle,normalState,debtRoute),debtRoute,normalDetails)
                assertEquals(normalBefore,repository.captureManualBackupV4(budgets))
                modalTap(normalConfirm,"تأیید حذف");awaitClosed(normalConfirm)
                composeRule.waitUntil(15000){composeRule.onAllNodes(hasText(normalTitle)).fetchSemanticsNodes().isEmpty()}
                val normalAfter=repository.captureManualBackupV4(budgets);assertValid(normalAfter)
                assertEquals(without(normalBefore,debtRoute,normalId),normalAfter)
                marker("actual $route normal cancel no writes then distinct confirm deletes only exact target; unrelated ledger/provenance/budget exact")
            }
        }finally{independent.close()}
    }
    protected suspend fun physical() {
        val context=ctx();val independent=openDb(context)
        val remover=TransactionRepository(context);val payments=TransactionRepository(context);val budgets=BudgetRepository(context)
        val debtTrigger="fixture_reviewed_debt_delete_abort"
        val installmentTrigger="fixture_reviewed_installment_delete_abort"
        try{
            requireFresh(independent,budgets);seed(independent,budgets)
            // Actual payment writer uses category سایر. A payable fixture
            // keeps that category direction valid for both synthetic races.
            val payable=debt.copy(isReceivable=false)
            independent.withTransaction {
                independent.debtDao().upsert(payable)
                independent.categoryDao().upsert(CategoryEntity("سایر",false))
            }
            val baseline=remover.captureManualBackupV4(budgets);assertValid(baseline)
            assertEquals(2,independent.smsProvenanceDao().all().size)
            val changedDebt=payable.copy(personName="Fixture changed debt",amount=9001L)
            val changedInstallment=installment.copy(title="Fixture changed installment",bankName="Fixture changed bank")
            independent.withTransaction{
                independent.debtDao().upsert(changedDebt)
                independent.installmentDao().upsert(changedInstallment)
            }
            val updated=remover.captureManualBackupV4(budgets);assertValid(updated)
            assertEquals(ReviewedObligationDeleteStatus.STALE,remover.deleteReviewedDebt(payable))
            assertEquals(ReviewedObligationDeleteStatus.STALE,remover.deleteReviewedInstallment(installment))
            assertEquals(updated,remover.captureManualBackupV4(budgets))
            independent.withTransaction{
                independent.debtDao().upsert(payable)
                independent.installmentDao().upsert(installment)
            }
            assertEquals(baseline,remover.captureManualBackupV4(budgets))
            for(debtRoute in listOf(true,false)){
                val id=if(debtRoute)payable.id else installment.id
                val trigger=if(debtRoute)debtTrigger else installmentTrigger
                val table=if(debtRoute)"debts" else "installments"
                independent.openHelper.writableDatabase.execSQL("CREATE TRIGGER $trigger AFTER DELETE ON $table WHEN OLD.id='$id' BEGIN UPDATE transactions SET note='late synthetic mutation' WHERE id='${sentinel.id}'; SELECT RAISE(ABORT,'synthetic obligation delete late failure'); END")
                suspend fun delete()=if(debtRoute)remover.deleteReviewedDebt(payable)else remover.deleteReviewedInstallment(installment)
                try {
                    assertEquals(ReviewedObligationDeleteStatus.FAILED,delete())
                    assertEquals(baseline,remover.captureManualBackupV4(budgets))
                }finally{independent.openHelper.writableDatabase.execSQL("DROP TRIGGER $trigger")}
                assertEquals(ReviewedObligationDeleteStatus.APPLIED,delete())
                val absent=without(baseline,debtRoute,id)
                assertEquals(absent,remover.captureManualBackupV4(budgets));assertValid(absent)
                assertEquals(ReviewedObligationDeleteStatus.STALE,delete())
                assertEquals(absent,remover.captureManualBackupV4(budgets))
                if(debtRoute)independent.debtDao().upsert(payable)else independent.installmentDao().upsert(installment)
                assertEquals(baseline,remover.captureManualBackupV4(budgets))
            }
            marker("physical both full-row changed/missing/duplicate and late-trigger rollback exact V4")
            for(debtRoute in listOf(true,false)){
                var deleteWins=0;var paymentWins=0
                val id=if(debtRoute)payable.id else installment.id
                suspend fun delete()=if(debtRoute)remover.deleteReviewedDebt(payable)else remover.deleteReviewedInstallment(installment)
                suspend fun syntheticPayment()=if(debtRoute)payments.settleDebt(payable)else payments.payInstallment(installment)
                repeat(8){attempt->
                    val start=CompletableDeferred<Unit>()
                    val t0=System.currentTimeMillis()
                    val outcomes=coroutineScope{
                        if(attempt%2==0){
                            val d=async(Dispatchers.IO){start.await();delete()}
                            val p=async(Dispatchers.IO){start.await();syntheticPayment()}
                            start.complete(Unit);d.await() to p.await()
                        }else{
                            val p=async(Dispatchers.IO){start.await();syntheticPayment()}
                            val d=async(Dispatchers.IO){start.await();delete()}
                            start.complete(Unit);d.await() to p.await()
                        }
                    }
                    val t1=System.currentTimeMillis()
                    val after=remover.captureManualBackupV4(budgets);assertValid(after)
                    if(outcomes.first==ReviewedObligationDeleteStatus.APPLIED){
                        assertEquals(PaymentResult.MISSING,outcomes.second)
                        assertEquals(without(baseline,debtRoute,id),after)
                        deleteWins++
                        if(debtRoute)independent.debtDao().upsert(payable)else independent.installmentDao().upsert(installment)
                    }else{
                        assertEquals(ReviewedObligationDeleteStatus.STALE,outcomes.first)
                        assertEquals(PaymentResult.APPLIED,outcomes.second)
                        val bp=baseline.legacy.primary
                        val oldIds=bp.transactions.map{it.id}.toSet()
                        val added=after.legacy.primary.transactions.filter{it.id !in oldIds}.single()
                        assertEquals(if(debtRoute)"تسویه: ${payable.personName}" else "قسط: ${installment.title}",added.title)
                        assertEquals(if(debtRoute)payable.amount else installment.installmentAmount,added.amount)
                        assertEquals(false,added.income);assertEquals("سایر",added.category);assertEquals(account.id,added.accountId)
                        assertEquals("",added.note);assertEquals("",added.store);assertTrue(added.dateMillis in t0..t1)
                        val current=if(debtRoute)bp.copy(debts=bp.debts.map{if(it.id==id)payable.copy(settled=true)else it})
                            else bp.copy(installments=bp.installments.map{if(it.id==id)installment.copy(paidCount=1)else it})
                        val exact=baseline.copy(legacy=baseline.legacy.copy(primary=current.copy(transactions=(current.transactions+added).sortedBy{it.id})))
                        assertEquals(exact,after)
                        paymentWins++
                        // Restore only the exact disposable generated fixture row
                        // and obligation so the next independent race starts reviewed.
                        independent.withTransaction{
                            independent.transactionDao().deleteById(added.id)
                            if(debtRoute)independent.debtDao().upsert(payable)else independent.installmentDao().upsert(installment)
                        }
                    }
                    assertEquals(baseline,remover.captureManualBackupV4(budgets))
                }
                assertEquals(8,deleteWins+paymentWins)
                marker("physical ${if(debtRoute)"Debt" else "Installment"} eight real independent reviewed-delete vs existing guarded synthetic payment races deleteWins=$deleteWins paymentWins=$paymentWins; exactly one winner, missing no ledger or applied one exact ledger, unrelated V4 unchanged")
            }
        }finally{
            independent.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS $debtTrigger")
            independent.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS $installmentTrigger")
            independent.close()
        }
    }
}
@RunWith(AndroidJUnit4::class)
class DebtReviewedDeleteAndroidTest:ObligationReviewedDeleteFixture() {
    @Test fun actualDebtOldCardDeletePreservesIndependentSettledRow()=runBlocking{audit(true)}
}
@RunWith(AndroidJUnit4::class)
class InstallmentReviewedDeleteAndroidTest:ObligationReviewedDeleteFixture() {
    @Test fun actualInstallmentOldCardDeletePreservesIndependentPaidRow()=runBlocking{audit(false)}
}

@RunWith(AndroidJUnit4::class)
class PhysicalObligationReviewedDeleteAndroidTest:ObligationReviewedDeleteFixture() {
    @Test fun physicalReviewedObligationDeleteRejectsStaleRollbackAndSyntheticPayments()=runBlocking{physical()}
}
