package com.polino.app.data

import android.content.Context
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.polino.app.BuildConfig
import com.polino.app.dashboard.SmsReviewActions
import com.polino.app.dashboard.SmsPendingListController
import com.polino.app.sms.*
import java.util.UUID
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class StrictSmsFinancialAndroidTest {
    @get:Rule val composeRule=createComposeRule()
    private fun context():Context {
        assertTrue(BuildConfig.DEBUG && android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        return ApplicationProvider.getApplicationContext()
    }
    private fun uri()=Uri.parse("content://com.polino.app.test.fixture_sms/strict-financial")
    private class FixtureAccess:SmsIdentityAccess {
        private val vault=DisposableSmsIdentityVault("stage133a_fixture_"+UUID.randomUUID())
        private fun map(result:DisposableIdentityOpen)=when(result){
            is DisposableIdentityOpen.Ready->SmsIdentityAccessResult.Available(result.signer)
            DisposableIdentityOpen.Missing->SmsIdentityAccessResult.Missing
            else->SmsIdentityAccessResult.Failed
        }
        override suspend fun openExisting()=map(vault.open(false,false))
        override suspend fun createIfAbsent()=map(vault.open(false,true))
        fun remove(){vault.removeFixtureAlias();assertFalse(vault.exists())}
    }
    private suspend fun seed(db:PolinoDatabase)=db.withTransaction{
        db.accountDao().upsert(AccountEntity("main","Fixture"))
        db.categoryDao().upsert(CategoryEntity("سایر",false))
        db.transactionDao().insertPayment(TransactionEntity("fixture-unrelated","Keep",777,false,"سایر",
            FixtureSmsProvider.RECEIVED-1000000,"main","keep"))
        db.smsPatternDao().upsert(SmsPatternEntity("fixture-info","FIXTURE-INFO","",false,false))
        db.smsPatternDao().upsert(SmsPatternEntity("fixture-rule","FIXTURE-RULE","خاص",true,true))
    }
    private suspend fun snapshot(db:PolinoDatabase)=db.withTransaction {
        CompleteBackupV4(CompleteBackupV3(readPrimaryRowsInTransactionV3(db),emptyList()),readProvenanceInTransaction(db))
    }
    private fun tap(text:String) {
        val matcher=hasText(text,substring=true) and hasClickAction()
        composeRule.waitUntil(10000){composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()}
        composeRule.onAllNodes(matcher)[0].performClick()
        composeRule.waitForIdle()
    }
    private fun requireText(text:String) {
        composeRule.waitUntil(10000){composeRule.onAllNodes(hasText(text,substring=true)).fetchSemanticsNodes().isNotEmpty()}
    }

    @Test fun realProviderScanExactAmountsAndAmbiguousPendingNoWrongLedgerThenV4RoundTrip()=runBlocking{
        val ctx=context();val name="stage134_fixture_"+UUID.randomUUID()
        val db=Room.databaseBuilder(ctx,PolinoDatabase::class.java,name).build()
        val targetName=name+"_target";val target=Room.databaseBuilder(ctx,PolinoDatabase::class.java,targetName).build()
        val access=FixtureAccess()
        try {
            seed(db)
            val coordinator=SmsIngestionCoordinator(db,access,ContentResolverSmsSource(ctx.contentResolver,uri()))
            val workflow=SmsWorkflow(db,coordinator,{true}){SmsAddressDiscovery.Complete(emptyList(),0)}
            val statesBefore=snapshot(db)
            val report=coordinator.scan(true,SmsScanBudget(pageSize=5,maxRows=40))
            assertEquals(SmsScanEnd.Complete,report.end)
            assertEquals(SmsScanCounts(recorded=4,pending=9,nonFinancial=13),report.counts)
            assertEquals(126L,report.afterRowId)
            val records=db.smsProvenanceDao().all()
            val expected=mapOf(101L to (2500000L to true),102L to (100L to true),
                113L to (100L to true),125L to (350000L to false))
            assertEquals(expected.keys,records.filter{it.status==SmsBindingStatus.RECORDED.name}.map{it.providerRowId}.toSet())
            val pendingReasons=mapOf(103L to SmsReviewReason.AMOUNT_NOT_REPRESENTABLE,
                104L to SmsReviewReason.AMOUNT_NOT_REPRESENTABLE,105L to SmsReviewReason.DIRECTION_AMBIGUOUS,
                106L to SmsReviewReason.AMOUNT_AMBIGUOUS,112L to SmsReviewReason.FINANCIAL_STATUS_UNCLEAR,
                115L to SmsReviewReason.DIRECTION_AMBIGUOUS,119L to SmsReviewReason.AMOUNT_NOT_REPRESENTABLE,
                121L to SmsReviewReason.DIRECTION_AMBIGUOUS,122L to SmsReviewReason.AMOUNT_AMBIGUOUS)
            assertEquals(pendingReasons.keys,records.filter{it.status==SmsBindingStatus.PENDING_REVIEW.name}.map{it.providerRowId}.toSet())
            assertEquals(13,records.size)
            val ledger=db.transactionDao().getAll()
            assertEquals(5,ledger.size)
            assertEquals(statesBefore.legacy.primary.transactions.single(),ledger.single{it.id=="fixture-unrelated"})
            expected.forEach{(id,want)->
                val link=records.single{it.providerRowId==id}.transactionId!!
                val tx=ledger.single{it.id==link}
                assertEquals(want.first,tx.amount);assertEquals(want.second,tx.income)
                assertEquals("تراکنش بانکی",tx.title);assertEquals("",tx.note);assertEquals("",tx.store)
            }
            val beforeReview=snapshot(db)
            assertEquals(statesBefore.legacy.primary.smsPatterns,beforeReview.legacy.primary.smsPatterns)
            pendingReasons.forEach{(id,reason)->
                val metadata=records.single{it.providerRowId==id}
                assertNull(metadata.transactionId)
                val review=(workflow.review(metadata.record().source) as SmsCoordinatorReview.Ready).plan
                assertEquals(reason,review.reason);assertFalse(review.canRecordSeparately);assertNull(review.financial)
                assertEquals(SmsCoordinatorResult.Blocked(SmsCoordinatorBlock.Atomic(SmsAtomicRejection.ACTION_NOT_AVAILABLE)),
                    workflow.apply(review,SmsPendingAction.RECORD_SEPARATELY))
                assertEquals(beforeReview,snapshot(db))
            }

            // Only a genuinely corrected configured direction plus fresh exact source
            // can now become an exact separate candidate; synthetic rule change only.
            db.smsPatternDao().upsert(SmsPatternEntity("fixture-rule","FIXTURE-RULE","خاص",true,false))
            val configured=records.single{it.providerRowId==115L}.record().source
            val corrected=(workflow.review(configured) as SmsCoordinatorReview.Ready).plan
            assertTrue(corrected.canRecordSeparately);assertEquals(100L,corrected.financial?.amount)
            assertEquals(false,corrected.financial?.income)
            assertEquals(SmsCoordinatorResult.Applied(SmsAtomicResult.Recorded),
                workflow.apply(corrected,SmsPendingAction.RECORD_SEPARATELY))
            val remainder=records.single{it.providerRowId==103L}.record().source
            val dismiss=(workflow.review(remainder) as SmsCoordinatorReview.Ready).plan
            assertFalse(dismiss.canRecordSeparately)
            assertEquals(SmsCoordinatorResult.Applied(SmsAtomicResult.Dismissed),workflow.apply(dismiss,SmsPendingAction.DISMISS))
            val after=snapshot(db)
            assertEquals(6,after.legacy.primary.transactions.size)
            assertEquals(SmsScanCounts(pending=7,handled=6,nonFinancial=13),coordinator.scan(false,SmsScanBudget(pageSize=5,maxRows=40)).counts)
            assertEquals(after,snapshot(db))
            val encoded=(encodeCompleteBackupV4(after) as CompleteV3Result.Accepted<String>).value
            val decoded=(inspectBackupDocument(encoded) as BackupDocument.V4).data
            assertEquals(after,decoded)
            val merge=(V3PrimaryMergePlan.review(target,decoded.legacy.primary,decoded.provenance) as V3MergePreview.Ready).plan
            assertTrue(merge.apply(target) is V3MergeApply.Applied)
            assertEquals(after,snapshot(target))
        } finally {db.close();target.close();access.remove();ctx.deleteDatabase(name);ctx.deleteDatabase(targetName)}
    }

    @Test fun establishedControllerImmediateReturnAndRepeatedRealFirstOpens()=runBlocking {
        val ctx=context()
        // Deterministic immediate return before any dialog composition: the
        // already-established controller must retain the result, not lose it
        // when a child is subsequently mounted. Real UI/thread, no fake ledger.
        val mainScope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        try {
            composeRule.runOnUiThread {
                val expected=SmsPendingList.Available(emptyList(),false)
                var reads=0
                val controller=SmsPendingListController(mainScope) { reads++; expected }
                controller.open()
                assertTrue(controller.visible)
                assertSame(expected,controller.listing)
                assertEquals(1,reads)
                controller.open() // duplicate open must not launch again
                assertEquals(1,reads)
                controller.close()
                assertFalse(controller.visible)
                assertNull(controller.listing)
                controller.open()
                assertSame(expected,controller.listing)
                assertEquals(2,reads)
                controller.close()
                controller.dispose()
                controller.open()
                assertFalse(controller.visible)
                assertEquals(2,reads)
            }
        } finally { mainScope.cancel() }

        // Real shared entry/Room/provider, five independent first opens. No
        // refresh substitute is accepted, and every review is abandoned with
        // the exact original ledger/provenance unchanged.
        val name="stage136_fixture_"+UUID.randomUUID()
        val db=Room.databaseBuilder(ctx,PolinoDatabase::class.java,name).build();val access=FixtureAccess()
        try {
            seed(db)
            val coordinator=SmsIngestionCoordinator(db,access,ContentResolverSmsSource(ctx.contentResolver,uri()))
            val pendingTrace=FixturePendingReadTrace(db)
            val workflow=SmsWorkflow(db,coordinator,{true},pendingTrace.reader()){SmsAddressDiscovery.Complete(emptyList(),0)}
            val report=coordinator.scan(true,SmsScanBudget(pageSize=1,maxRows=1),startAfterRowId=102L)
            assertEquals(SmsScanCounts(pending=1),report.counts)
            assertEquals(103L,report.afterRowId)
            val initial=snapshot(db)
            composeRule.setContent {
                MaterialTheme {SmsReviewActions(workflow,null,false,onContinue={},onLedgerChanged={fail("No commit in first-open test")})}
            }
            repeat(5) { cycle ->
                tap("بررسی موارد معلق پیامک")
                try {
                    tap("بررسی مورد ۱")
                } catch(original:Throwable) {
                    throw AssertionError("First control missing in independent open ${cycle+1}; "+
                        pendingTrace.summary()+"\n"+fixturePendingUiSnapshot(composeRule),original)
                }
                requireText("مبلغ دقیق در دفتر کلِ تومان صحیح قابل نمایش نیست")
                composeRule.onNodeWithText("ثبت جداگانه",substring=false).assertIsNotEnabled()
                assertEquals((cycle+1) to (cycle+1),pendingTrace.counts())
                assertEquals(initial,snapshot(db))
                tap("بازگشت")
                tap("بستن")
                composeRule.onAllNodes(hasText("تازه‌سازی",substring=false)).assertCountEquals(0)
            }
            assertEquals(5 to 5,pendingTrace.counts())
            assertEquals(initial,snapshot(db))
        } finally {db.close();access.remove();ctx.deleteDatabase(name)}
    }

    @Test fun actualSharedDialogNonrepresentableAmountDisablesRecordAndRequiresDismissConfirm()=runBlocking{
        val ctx=context();val name="stage134_fixture_"+UUID.randomUUID()
        val db=Room.databaseBuilder(ctx,PolinoDatabase::class.java,name).build();val access=FixtureAccess()
        try {
            seed(db)
            val coordinator=SmsIngestionCoordinator(db,access,ContentResolverSmsSource(ctx.contentResolver,uri()))
            val pendingTrace=FixturePendingReadTrace(db)
            val workflow=SmsWorkflow(db,coordinator,{true},pendingTrace.reader()){SmsAddressDiscovery.Complete(emptyList(),0)}
            val report=coordinator.scan(true,SmsScanBudget(pageSize=1,maxRows=1),startAfterRowId=102L)
            assertEquals(SmsScanCounts(pending=1),report.counts)
            assertEquals(103L,report.afterRowId)
            val initial=snapshot(db)
            composeRule.setContent{
                MaterialTheme {SmsReviewActions(workflow,null,false,onContinue={},onLedgerChanged={})}
            }
            tap("بررسی موارد معلق پیامک")
            try {
                tap("بررسی مورد ۱")
            } catch(original:Throwable) {
                val traceBeforeRetry=pendingTrace.summary()
                val initialUi=fixturePendingUiSnapshot(composeRule)
                val retryDiagnostic=fixturePendingDiagnosticRetry(composeRule,pendingTrace)
                throw AssertionError("First pending-row control missing; initial trace=$traceBeforeRetry\n"+
                    "initialUi:\n$initialUi\nexplicit diagnostic retry:\n$retryDiagnostic",original)
            }
            requireText("مبلغ دقیق در دفتر کلِ تومان صحیح قابل نمایش نیست")
            requireText("ثبت جداگانه غیرفعال است")
            composeRule.onNodeWithText("ثبت جداگانه",substring=false).assertIsNotEnabled()
            composeRule.onAllNodes(hasText("واریز ۱۰۱ ریال",substring=true)).assertCountEquals(0)
            composeRule.onAllNodes(hasText("FIXTURE-BANK",substring=true)).assertCountEquals(0)
            assertEquals(initial,snapshot(db))
            tap("رد این مورد")
            requireText("هیچ تراکنشی ساخته یا حذف نمی‌شود")
            assertEquals(initial,snapshot(db))
            tap("تأیید رد")
            repeat(80){if(db.smsProvenanceDao().all().single().status!=SmsBindingStatus.DISMISSED.name) delay(150)}
            requireText("مورد رد شد")
            assertEquals(initial.legacy.primary.transactions,db.transactionDao().getAll())
            assertEquals(SmsBindingStatus.DISMISSED.name,db.smsProvenanceDao().all().single().status)
            assertNull(db.smsProvenanceDao().all().single().transactionId)
        } finally {db.close();access.remove();ctx.deleteDatabase(name)}
    }
}
