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

/** Diagnostic only: real Goal card and confirmation with independent synthetic goal changes. */
@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalTestApi::class)
class GoalReviewedDeleteAndroidTest {
    @get:Rule val composeRule=createEmptyComposeRule()
    private val sourceAccount=AccountEntity("fixture-goal-delete-account","Fixture Goal Delete Account")
    private val category=CategoryEntity("Fixture goal expense",false)
    private val stamp=System.currentTimeMillis()
    private val oldCard=GoalEntity("fixture-goal-stale-card","Fixture A stale goal",789L,sourceAccount.id,27L,null,"متوسط","", "old card raw note")
    private val oldConfirm=GoalEntity("fixture-goal-stale-confirm","Fixture B stale goal",789L,sourceAccount.id,27L,null,"متوسط","", "old confirmation raw note")
    private val normal=GoalEntity("fixture-goal-normal","Fixture C normal goal",456L,sourceAccount.id,12L)
    private val missing=GoalEntity("fixture-goal-missing","Fixture D missing goal",321L,sourceAccount.id,8L)
    private val sentinel=TransactionEntity("fixture-goal-delete-ledger","Fixture untouched ledger",88L,false,category.name,stamp,sourceAccount.id,"keep raw note","keep raw store")
    private fun ctx():Context {
        assertTrue("Disposable debug emulator required",BuildConfig.DEBUG&&android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        return ApplicationProvider.getApplicationContext()
    }
    private fun openDb(context:Context)=Room.databaseBuilder(context,PolinoDatabase::class.java,"polino_db").build()
    private fun device()=UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private fun marker(s:String){android.util.Log.i("PolinoGoalDeleteFixture",s)}
    private suspend fun requireFresh(db:PolinoDatabase,budgets:BudgetRepository) {
        assertTrue("Fresh synthetic primary required",CompleteBackupV3(snapshotPrimaryV3(db),emptyList()).tableCounts().values.all{it==0})
        assertTrue(db.smsProvenanceDao().all().isEmpty())
        assertTrue(budgets.getAllBudgets().isEmpty())
    }
    private suspend fun seed(db:PolinoDatabase) {
        db.withTransaction {
            db.accountDao().upsert(sourceAccount);db.categoryDao().upsert(category)
            listOf(oldCard,oldConfirm,normal,missing).forEach{db.goalDao().upsert(it)}
            db.transactionDao().insertPayment(sentinel)
            db.smsProvenanceDao().insert(listOf(
                SmsProvenanceEntity("fixture_goal_delete",1L,stamp,stamp,"a".repeat(64),"RECORDED",sentinel.id),
                SmsProvenanceEntity("fixture_goal_delete",2L,stamp+1000L,null,"b".repeat(64),"DISMISSED",null)
            ))
        }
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
    private fun openGoals() {
        denyFixturePermissions()
        locate(hasContentDescription("لوگوی پولینو"),"actual unique Home logo")
        tap("مدیریت");requireText("مدیریت مالی")
        tap("اهداف و برنامه‌ریزی");requireText("اهداف و برنامه‌ریزی")
    }
    private data class CardReview(val titleId:Int,val stateId:Int,val deleteId:Int)
    private fun exactId(id:Int)=SemanticsMatcher("exact live actual node id=$id"){it.id==id}
    private fun displayedLive(id:Int):SemanticsNodeInteraction=
        composeRule.onNode(exactId(id),useUnmergedTree=true).assertExists().assertIsDisplayed()
    private fun state(row:GoalEntity)="${money(row.savedAmount)} از ${money(row.target)}"
    private fun observeCard(row:GoalEntity,rows:List<GoalEntity>):CardReview {
        val listMatcher=SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        val index=6+rows.sortedBy{it.name}.indexOf(row)
        assertTrue("Exact source goal position exists",row in rows&&index in 6 until 6+rows.size)
        composeRule.waitUntil(15000){
            composeRule.onAllNodes(listMatcher,useUnmergedTree=true).fetchSemanticsNodes()
                .singleOrNull()?.config?.getOrNull(SemanticsProperties.CollectionInfo)?.rowCount==6+rows.size
        }
        val list=composeRule.onAllNodes(listMatcher,useUnmergedTree=true).fetchSemanticsNodes().single()
        marker("actual unique Goals scroll list=${list.id} viewport=${list.boundsInRoot} rowCount=${6+rows.size} index=$index")
        composeRule.onNode(listMatcher,useUnmergedTree=true).assertIsDisplayed().performScrollToIndex(index)
        composeRule.waitUntil(15000){
            composeRule.onAllNodes(hasText(row.name),useUnmergedTree=true).fetchSemanticsNodes().size==1
        }
        val t=composeRule.onAllNodes(hasText(row.name),useUnmergedTree=true).fetchSemanticsNodes().single()
        val states=composeRule.onAllNodes(hasText(state(row)),useUnmergedTree=true).fetchSemanticsNodes()
        val deletes=composeRule.onAllNodes(hasContentDescription("حذف هدف"),useUnmergedTree=true).fetchSemanticsNodes()
        fun within(node:androidx.compose.ui.semantics.SemanticsNode,id:Int)=generateSequence(node.parent){it.parent}.any{it.id==id}
        val card=generateSequence(t.parent){it.parent}.firstOrNull{node->
            states.count{within(it,node.id)}==1&&deletes.count{within(it,node.id)}==1
        }?:throw AssertionError(diagnostics("actual exact Goal owning card"))
        assertTrue("Exact Goal card belongs to actual list",within(card,list.id))
        val s=states.single{within(it,card.id)}
        val label=deletes.single{within(it,card.id)}
        val d=generateSequence(label){it.parent}.firstOrNull{node->
            within(node,card.id)&&node.config.getOrNull(SemanticsActions.OnClick)!=null
        }?:throw AssertionError(diagnostics("actual associated Goal delete"))
        displayedLive(t.id);displayedLive(s.id);displayedLive(d.id).assertIsEnabled()
        marker("actual displayed Goal card title=${row.name} state=${state(row)} card=${card.id} bounds=${card.boundsInRoot} title=${t.boundsInRoot} state=${s.boundsInRoot} delete=${d.boundsInRoot}")
        return CardReview(t.id,s.id,d.id)
    }
    private fun modalFor(title:String)=hasAnyAncestor(isDialog() and hasAnyDescendant(hasText(title)))
    private fun verifyConfirm(row:GoalEntity) {
        locate(hasText("حذف هدف"),"actual separate Goal delete confirmation")
        locate(hasText("هدف «${row.name}» حذف شود؟") and modalFor("حذف هدف"),"actual original Goal confirmation title")
        locate(hasText("حذف") and hasClickAction() and modalFor("حذف هدف"),"actual Goal confirm").assertIsEnabled()
        marker("actual reviewed Goal confirmation original title=${row.name}")
    }
    private fun openDelete(review:CardReview,row:GoalEntity) {
        val title=displayedLive(review.titleId).fetchSemanticsNode()
        val saved=displayedLive(review.stateId).fetchSemanticsNode()
        assertTrue(title.config.getOrNull(SemanticsProperties.Text)?.any{it.text==row.name}==true)
        assertTrue(saved.config.getOrNull(SemanticsProperties.Text)?.any{it.text==state(row)}==true)
        assertTrue("No modal before exact actual Goal card action",composeRule.onAllNodes(isDialog(),useUnmergedTree=true).fetchSemanticsNodes().isEmpty())
        displayedLive(review.deleteId).assertIsEnabled().performClick();composeRule.waitForIdle()
        verifyConfirm(row)
    }
    private fun confirmDelete(row:GoalEntity):Boolean {
        locate(hasText("حذف") and hasClickAction() and modalFor("حذف هدف"),"actual distinct confirm").assertIsEnabled().performClick()
        composeRule.waitUntil(20000){
            composeRule.onAllNodes(hasText("حذف هدف")).fetchSemanticsNodes().isEmpty()&&
              composeRule.onAllNodes(hasText(row.name),useUnmergedTree=true).fetchSemanticsNodes().isEmpty()
        }
        val dismissed=composeRule.onAllNodes(hasText("حذف هدف")).fetchSemanticsNodes().isEmpty()
        marker("actual baseline Goal confirm modal dismissed=$dismissed old card no longer composed")
        return dismissed
    }
    private fun cancelDelete(row:GoalEntity) {
        locate(hasText("انصراف") and hasClickAction() and modalFor("حذف هدف"),"actual Goal cancel").assertIsEnabled().performClick()
        composeRule.waitUntil(15000){composeRule.onAllNodes(hasText("حذف هدف")).fetchSemanticsNodes().isEmpty()}
        marker("actual Goal confirmation canceled for ${row.name}")
    }
    private fun row(data:CompleteBackupV4,id:String)=data.legacy.primary.goals.singleOrNull{it.id==id}
    private fun replace(data:CompleteBackupV4,expected:GoalEntity)=data.copy(legacy=data.legacy.copy(
        primary=data.legacy.primary.copy(goals=data.legacy.primary.goals.map{if(it.id==expected.id)expected else it})))
    private fun without(data:CompleteBackupV4,id:String)=data.copy(legacy=data.legacy.copy(
        primary=data.legacy.primary.copy(goals=data.legacy.primary.goals.filterNot{it.id==id})))

    @Test fun actualGoalReviewedDeletePreservesIndependentNewerRow()=runBlocking {
        val context=ctx();val db=openDb(context);val repository=TransactionRepository(context);val budgets=BudgetRepository(context)
        val defects=mutableListOf<String>()
        try {
            requireFresh(db,budgets);seed(db)
            budgets.setBudget(JalaliDate.currentJalaliYearMonth(),category.name,4321L)
            val baseline=repository.captureManualBackupV4(budgets);assertValid(baseline)
            assertEquals(2,db.smsProvenanceDao().all().size)
            for((old,afterConfirmOpened) in listOf(oldCard to false,oldConfirm to true)) {
                ActivityScenario.launch(MainActivity::class.java).use {
                    openGoals()
                    val before=repository.captureManualBackupV4(budgets);assertValid(before);assertEquals(old,row(before,old.id))
                    val reviewed=observeCard(old,before.legacy.primary.goals)
                    if(afterConfirmOpened){openDelete(reviewed,old);assertEquals(before,repository.captureManualBackupV4(budgets))}
                    val newer=old.copy(name="Fixture authoritative newer ${old.id}",target=10000L,savedAmount=9001L,priority="زیاد",note="independent newer raw note")
                    db.goalDao().upsert(newer)
                    val authoritative=repository.captureManualBackupV4(budgets)
                    assertEquals(replace(before,newer),authoritative);assertValid(authoritative)
                    if(!afterConfirmOpened)openDelete(reviewed,old)else verifyConfirm(old)
                    assertEquals(authoritative,repository.captureManualBackupV4(budgets))
                    marker("actual Goal independent same-ID update saved27→9001 target789→10000 while ${if(afterConfirmOpened)"confirmation" else "old card"} mounted; exact raw authoritative")
                    val dismissed=confirmDelete(old)
                    val after=repository.captureManualBackupV4(budgets);assertValid(after)
                    val current=row(after,old.id)
                    assertEquals("All unrelated primary, ledger, provenance and budget exact",without(authoritative,old.id),without(after,old.id))
                    marker("actual Goal stale reviewed deletion authoritative9001 durable=${current?.savedAmount}; newer raw exact=${current==newer}; V4 exact=${after==authoritative}; dismissed=$dismissed")
                    if(after!=authoritative)defects.add("Stale reviewed ${if(afterConfirmOpened)"confirmation" else "card"} removed newer Goal")
                }
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                openGoals()
                val before=repository.captureManualBackupV4(budgets);assertValid(before)
                openDelete(observeCard(normal,before.legacy.primary.goals),normal)
                assertEquals(before,repository.captureManualBackupV4(budgets))
                cancelDelete(normal);assertEquals(before,repository.captureManualBackupV4(budgets))
                openDelete(observeCard(normal,before.legacy.primary.goals),normal)
                assertEquals(before,repository.captureManualBackupV4(budgets))
                assertTrue(confirmDelete(normal))
                val after=repository.captureManualBackupV4(budgets);assertValid(after)
                assertEquals(without(before,normal.id),after)
                marker("actual Goal normal456 cancel no write; distinct confirm removes only target; exact unrelated primary/ledger/provenance/budget")
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                openGoals()
                val before=repository.captureManualBackupV4(budgets);assertValid(before)
                openDelete(observeCard(missing,before.legacy.primary.goals),missing)
                assertEquals(before,repository.captureManualBackupV4(budgets))
                db.goalDao().deleteById(missing.id)
                val authoritative=repository.captureManualBackupV4(budgets)
                assertEquals(without(before,missing.id),authoritative);assertValid(authoritative)
                verifyConfirm(missing)
                val dismissed=confirmDelete(missing)
                val after=repository.captureManualBackupV4(budgets);assertValid(after);assertEquals(authoritative,after)
                marker("actual independently missing Goal stays absent and V4 exact; confirmation silently dismissed=$dismissed")
                if(dismissed)defects.add("Independently missing Goal silently treated as success")
            }
            assertTrue("Actual reviewed Goal deletion safety: ${defects.joinToString("; ")}",defects.isEmpty())
        }finally{db.close()}
    }
}
