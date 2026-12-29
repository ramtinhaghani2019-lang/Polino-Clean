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
    private fun observeCard(title:String,state:String):CardReview {
        requireText(title)
        requireText(state)
        val t=composeRule.onAllNodes(hasText(title),useUnmergedTree=true).fetchSemanticsNodes()
        val states=composeRule.onAllNodes(hasText(state),useUnmergedTree=true).fetchSemanticsNodes()
        val deletes=composeRule.onAllNodes(hasText("حذف"),useUnmergedTree=true).fetchSemanticsNodes()
        assertEquals("Unique actual title",1,t.size)
        fun within(node:SemanticsNode,id:Int)=generateSequence(node.parent){it.parent}.any{it.id==id}
        val card=generateSequence(t.single().parent){it.parent}.firstOrNull{node->
            states.count{within(it,node.id)}==1&&deletes.count{within(it,node.id)}==1
        }?:throw AssertionError(diagnostics("actual unique obligation card with exact state and delete"))
        val stateNode=states.single{within(it,card.id)}
        val deleteLabel=deletes.single{within(it,card.id)}
        val delete=generateSequence(deleteLabel){it.parent}.firstOrNull{node->
            within(node,card.id)&&node.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick)!=null
        }?:throw AssertionError(diagnostics("actual associated obligation delete"))
        displayedLive(t.single().id);displayedLive(stateNode.id);displayedLive(delete.id).assertIsEnabled()
        marker("actual reviewed card title='$title' state='$state' cardId=${card.id} deleteId=${delete.id}")
        return CardReview(title,state,t.single().id,stateNode.id,delete.id)
    }
    private fun dialogNodes()=composeRule.onAllNodes(isDialog(),useUnmergedTree=true).fetchSemanticsNodes()
    private fun inDialog(node:SemanticsNode,id:Int)=generateSequence(node){it.parent}.any{it.id==id}
    private fun actualDirectDelete(card:CardReview,debtRoute:Boolean) {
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
            assertTrue("All three old-card nodes belong to the exact management sheet",
                listOf(title,state,delete).all{inDialog(it,sheetId)})
            val header=composeRule.onAllNodes(hasText("قسط جدید"),useUnmergedTree=true).fetchSemanticsNodes()
            assertEquals("Unique actual installment sheet new-control",1,header.size)
            assertTrue("New installment control belongs to same baseline sheet",inDialog(header.single(),sheetId))
        }
        marker("actual baseline route dialog IDs=$baselineIds; same old-card displayed direct Delete title='${card.title}' state='${card.state}'")
        displayedLive(card.deleteId).assertIsEnabled().performClick()
        composeRule.waitUntil(20000){
            composeRule.onAllNodes(hasText(card.title)).fetchSemanticsNodes().isEmpty()||
                dialogNodes().any{it.id !in baselineIds}
        }
        val current=dialogNodes()
        val newIds=current.map{it.id}.toSet()-baselineIds
        marker("actual baseline direct Delete outcome originalDialogIds=$baselineIds currentDialogIds=${current.map{it.id}.toSet()} newConfirmationIds=$newIds oldCardPresent=${composeRule.onAllNodes(hasText(card.title)).fetchSemanticsNodes().isNotEmpty()}")
        assertTrue("Baseline route has no new separate confirmation; do not simulate confirm or cancel",newIds.isEmpty())
        assertEquals("Exactly the original route modal identities remain",baselineIds,current.map{it.id}.toSet())
        if(!debtRoute) {
            val header=composeRule.onAllNodes(hasText("قسط جدید"),useUnmergedTree=true).fetchSemanticsNodes()
            assertEquals("Actual same installment sheet remains",1,header.size)
            assertTrue(inDialog(header.single(),baselineIds.single()))
        }
    }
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
        val defects=mutableListOf<String>()
        try {
            requireFresh(independent,budgets);seed(independent,budgets)
            val seeded=repository.captureManualBackupV4(budgets);assertValid(seeded)
            assertEquals(2,independent.smsProvenanceDao().all().size)
            ActivityScenario.launch(MainActivity::class.java).use {
                openRoute(debtRoute)
                val oldId=if(debtRoute)debt.id else installment.id
                val oldTitle=if(debtRoute)debt.personName else installment.title
                val oldState=if(debtRoute)debtState(debt) else installmentState(installment)
                val reviewed=observeCard(oldTitle,oldState)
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
                actualDirectDelete(reviewed,debtRoute)
                val after=repository.captureManualBackupV4(budgets);assertValid(after)
                assertEquals("All unrelated primary/ledger/SMS provenance/budget exact",without(authoritative,debtRoute,oldId),without(after,debtRoute,oldId))
                val durable=if(debtRoute)after.legacy.primary.debts.singleOrNull{it.id==oldId} else after.legacy.primary.installments.singleOrNull{it.id==oldId}
                marker("actual $route stale direct Delete authoritative newer durable=$durable; exact raw V4=${after==authoritative}; unrelated ledger and provenance/budget exact")
                if(after!=authoritative)defects.add("Stale actual $route old card removed newer authoritative financial obligation")

                val normalId=if(debtRoute)normalDebt.id else normalInstallment.id
                val normalTitle=if(debtRoute)normalDebt.personName else normalInstallment.title
                val normalState=if(debtRoute)debtState(normalDebt) else installmentState(normalInstallment)
                val current=observeCard(normalTitle,normalState)
                val normalBefore=repository.captureManualBackupV4(budgets);assertValid(normalBefore)
                actualDirectDelete(current,debtRoute)
                val normalAfter=repository.captureManualBackupV4(budgets);assertValid(normalAfter)
                assertEquals(without(normalBefore,debtRoute,normalId),normalAfter)
                marker("actual $route normal current direct Delete removes only exact target; no separate confirmation; unrelated ledger/provenance/budget exact")
            }
            assertTrue("$route actual reviewed deletion safety: ${defects.joinToString("; ")}",defects.isEmpty())
        }finally{independent.close()}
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
