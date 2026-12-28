package com.polino.app.data

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import java.io.ByteArrayOutputStream
import com.polino.app.dashboard.persianNumber
import com.polino.app.BuildConfig
import com.polino.app.dashboard.SmsReviewActions
import com.polino.app.dashboard.smsScanMessage
import com.polino.app.dashboard.smsDiscoveryPresentation
import com.polino.app.sms.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Passive test-only trace for the existing real metadata SELECT. SQL arguments,
 * source tokens, provider content and actual user data are never captured. */
internal class FixturePendingReadTrace(private val db: PolinoDatabase) {
    private val entered=AtomicInteger()
    private val returned=AtomicInteger()
    private val cancelled=AtomicInteger()
    private val failed=AtomicInteger()
    private val rows=AtomicInteger(-1)
    private val lastStart=java.util.concurrent.atomic.AtomicLong(-1L)
    private val lastReturn=java.util.concurrent.atomic.AtomicLong(-1L)
    fun reader()=SmsPendingReader({
        lastStart.set(android.os.SystemClock.elapsedRealtime())
        entered.incrementAndGet()
        try {
            // Identical DAO call and bound used by SmsWorkflow's production reader.
            val result=db.smsProvenanceDao().pending(101)
            rows.set(result.size)
            lastReturn.set(android.os.SystemClock.elapsedRealtime())
            returned.incrementAndGet()
            result
        } catch(c: CancellationException) {
            cancelled.incrementAndGet();throw c
        } catch(e: Exception) {
            failed.incrementAndGet();throw e
        }
    })
    fun counts():Pair<Int,Int> = entered.get() to returned.get()
    fun summary():String="entered=${entered.get()} returned=${returned.get()} cancelled=${cancelled.get()} "+
        "failed=${failed.get()} lastRowCount=${rows.get()} lastStartedMs=${lastStart.get()} lastReturnedMs=${lastReturn.get()}"
}

/** Actual synthetic screen only. A diagnostic retry can never rescue the
 * first-load gate: both callers unconditionally rethrow the original failure. */
@OptIn(ExperimentalTestApi::class)
internal fun fixturePendingUiSnapshot(rule:ComposeContentTestRule):String {
    val tree=runCatching {
        val roots=rule.onAllNodes(isRoot(),useUnmergedTree=true)
        (0 until roots.fetchSemanticsNodes().size).joinToString("\n"){roots[it].printToString(25)}
    }.getOrDefault("Compose roots unavailable")
    val device=runCatching {
        val out=ByteArrayOutputStream()
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).dumpWindowHierarchy(out)
        out.toString("UTF-8").take(24000)
    }.getOrDefault("Device hierarchy unavailable")
    return "$tree\n$device"
}

@OptIn(ExperimentalTestApi::class)
internal fun fixturePendingDiagnosticRetry(rule:ComposeContentTestRule,trace:FixturePendingReadTrace):String {
    val before=trace.summary()
    val outcome=runCatching {
        val control=hasText("تازه‌سازی",substring=false) and hasClickAction()
        val actualRow=hasText("بررسی مورد ۱",substring=true) and hasClickAction()
        val timeout=hasText("زمان خواندن فهرست به پایان رسید",substring=true)
        val failed=hasText("خواندن فهرست ناموفق بود",substring=true)
        val empty=hasText("مورد معلق وجود ندارد",substring=true)
        fun exists(matcher:SemanticsMatcher)=rule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        if(exists(actualRow)) "actual first control appeared before diagnostic retry"
        else if(!exists(control)) "refresh control unavailable"
        else {
            // Use the real UI control only. We do not select, settle, dismiss,
            // modify provider rows, fake a response, or pass on retry.
            rule.onAllNodes(control)[0].assertIsDisplayed().performClick()
            rule.waitUntil(10000){exists(actualRow)||exists(timeout)||exists(failed)||exists(empty)}
            when {
                exists(actualRow) -> "actual first control visible after diagnostic refresh"
                exists(timeout) -> "typed timeout after diagnostic refresh"
                exists(failed) -> "typed failure after diagnostic refresh"
                exists(empty) -> "empty list after diagnostic refresh"
                else -> "no terminal visible state"
            }
        }
    }.getOrElse { "diagnostic refresh did not observe a terminal state: ${it.javaClass.simpleName}" }
    return "beforeRetry: $before; afterRetry: ${trace.summary()}; $outcome\n${fixturePendingUiSnapshot(rule)}"
}

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class SmsWorkflowUiTest {
    @get:Rule val composeRule=createComposeRule()
    private fun context(): Context {
        assertTrue(BuildConfig.DEBUG && android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        return ApplicationProvider.getApplicationContext()
    }
    private fun uri(path:String)=Uri.parse("content://com.polino.app.test.fixture_sms/$path")
    private class FixtureAccess : SmsIdentityAccess {
        private val vault=DisposableSmsIdentityVault("stage133a_fixture_" + UUID.randomUUID())
        private fun map(result: DisposableIdentityOpen) = when(result) {
            is DisposableIdentityOpen.Ready -> SmsIdentityAccessResult.Available(result.signer)
            DisposableIdentityOpen.Missing -> SmsIdentityAccessResult.Missing
            else -> SmsIdentityAccessResult.Failed
        }
        override suspend fun openExisting()=map(vault.open(false,false))
        override suspend fun createIfAbsent()=map(vault.open(false,true))
        fun remove(){vault.removeFixtureAlias();assertFalse(vault.exists())}
    }
    private class FixtureSource(private val context:Context) : SmsObservationSource {
        @Volatile var path="complete"
        private fun actual()=ContentResolverSmsSource(context.contentResolver,
            Uri.parse("content://com.polino.app.test.fixture_sms/$path"))
        override suspend fun page(signer:SmsIdentitySigner,request:SmsProviderPageRequest)=actual().page(signer,request)
        override suspend fun exact(signer:SmsIdentitySigner,rowId:Long)=actual().exact(signer,rowId)
    }
    private fun diagnostics(label: String): String {
        val compose = runCatching {
            val roots=composeRule.onAllNodes(isRoot(),useUnmergedTree=true)
            (0 until roots.fetchSemanticsNodes().size).joinToString("\n") { roots[it].printToString(25) }
        }.getOrDefault("Compose roots unavailable")
        val device = runCatching {
            val out=ByteArrayOutputStream()
            UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).dumpWindowHierarchy(out)
            out.toString("UTF-8").take(24000)
        }.getOrDefault("Device hierarchy unavailable")
        return "Missing exact fixture control: $label\n$compose\n$device"
    }
    private fun tap(label:String) {
        val matcher=hasText(label,substring=true) and hasClickAction()
        try {
            composeRule.waitForIdle()
            // If the row is outside the visible lazy viewport, use only its
            // actual scroll semantics; never substitute a coordinate or action.
            if(composeRule.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()) {
                val count=composeRule.onAllNodes(hasScrollAction()).fetchSemanticsNodes().size
                for(i in count-1 downTo 0) {
                    try { composeRule.onAllNodes(hasScrollAction())[i].performScrollToNode(matcher) }
                    catch(_: AssertionError) { } catch(_: IllegalStateException) { }
                    if(composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()) break
                }
            }
            composeRule.waitUntil(15000){composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()}
            val target=composeRule.onAllNodes(matcher)[0]
            try { target.performScrollTo() } catch(_: AssertionError) { } catch(_: IllegalStateException) { }
            target.assertIsDisplayed().performClick()
            composeRule.waitForIdle()
        } catch(e: Throwable) {
            throw AssertionError(diagnostics(label),e)
        }
    }
    private fun requireText(label:String) {
        try {
            composeRule.waitUntil(15000){composeRule.onAllNodes(hasText(label,substring=true)).fetchSemanticsNodes().isNotEmpty()}
        } catch(e: Throwable) {
            throw AssertionError(diagnostics(label),e)
        }
    }
    private fun marker(stage: String) { android.util.Log.i("PolinoSmsWorkflowFixture",stage) }
    // Completion text is observed before physical polling, so v2 drives the
    // real UI scheduler before any wall-clock Room-only polling.
    private suspend fun awaitState(condition:suspend ()->Boolean) {
        repeat(80){if(condition())return;delay(150)}
        fail("Disposable SMS workflow did not reach expected DB state")
    }

    @Test fun actualSharedReviewDialogRequiresExplicitConfirmRequeriesAndContinues()=runBlocking {
        val ctx=context();val name="stage133c2_fixture_"+UUID.randomUUID()
        // Passive test-only diagnostic: count bounded metadata SELECTs, never
        // record SQL arguments or raw content. Default Room executors unchanged.
        val pendingQueries=AtomicInteger()
        val lastPendingQueryMillis=java.util.concurrent.atomic.AtomicLong(-1L)
        val db=Room.databaseBuilder(ctx,PolinoDatabase::class.java,name)
            .setQueryCallback(RoomDatabase.QueryCallback { sql, _ ->
                if(sql.trimStart().startsWith("SELECT",ignoreCase=true) &&
                    sql.contains("sms_provenance_v1",ignoreCase=true) &&
                    sql.contains("LIMIT",ignoreCase=true)) {
                    pendingQueries.incrementAndGet()
                    lastPendingQueryMillis.set(android.os.SystemClock.elapsedRealtime())
                }
            }, java.util.concurrent.Executor { it.run() })
            .build()
        val access=FixtureAccess();val source=FixtureSource(ctx)
        try {
            val t=FixtureSmsProvider.RECEIVED
            db.withTransaction {
                db.accountDao().upsert(AccountEntity("main","Fixture account"))
                db.categoryDao().upsert(CategoryEntity("سایر",false))
                db.transactionDao().insertPayment(TransactionEntity("fixture-old","Old fixture",100,true,"سایر",t,"main","keep"))
            }
            val coordinator=SmsIngestionCoordinator(db,access,source)
            val allowed=java.util.concurrent.atomic.AtomicBoolean(true) // injected fixture predicate, no Android permission change
            val pendingTrace=FixturePendingReadTrace(db)
            val workflow=SmsWorkflow(db,coordinator,{allowed.get()},pendingTrace.reader()){discoverSmsAddresses(ctx.contentResolver,uri=uri("address-only"))}
            val initial=coordinator.scan(true,SmsScanBudget(pageSize=2,maxRows=2))
            assertEquals(SmsScanCounts(pending=2),initial.counts)
            assertEquals(SmsScanEnd.Bounded(SmsScanBound.ROWS),initial.end)
            val refreshes=AtomicInteger()
            composeRule.setContent {
                MaterialTheme {
                    var report by remember{mutableStateOf(initial)}
                    var busy by remember{mutableStateOf(false)}
                    val scope=rememberCoroutineScope()
                    Column {
                        Text(smsScanMessage(report))
                        SmsReviewActions(workflow,report,busy,onContinue={after->
                            busy=true
                            scope.launch { try{report=workflow.scan(after)}finally{busy=false} }
                        },onLedgerChanged={refreshes.incrementAndGet()})
                    }
                }
            }
            requireText("بررسی کامل نشده است")
            marker("actual shared workflow initially incomplete")
            // Prove the real underlying fixture has two pending sources before opening
            // the actual shared dialog; still require its real visible row and click.
            assertEquals(2,(workflow.pending() as SmsPendingList.Available).sources.size)
            val beforeDialogQueryCount=pendingQueries.get()
            assertTrue("Passive bounded SELECT diagnostic did not observe fixture pre-read",beforeDialogQueryCount>0)
            val openedAt=android.os.SystemClock.elapsedRealtime()
            tap("بررسی موارد معلق پیامک")
            requireText("فقط اطلاعات استخراج‌شده نمایش داده می‌شود")
            try {
                tap("بررسی مورد ${persianNumber(1)}")
            } catch (original: AssertionError) {
                // Diagnose only; never retry the UI action, substitute a
                // result or turn the original missing control into a pass.
                val failedAt=android.os.SystemClock.elapsedRealtime()
                val beforeProbe=pendingQueries.get()
                val lastBeforeProbe=lastPendingQueryMillis.get()
                val traceBeforeProbe=pendingTrace.summary()
                val initialUi=fixturePendingUiSnapshot(composeRule)
                val probeStartedAt=android.os.SystemClock.elapsedRealtime()
                val probe=withTimeoutOrNull(4000L) { workflow.pending() }
                val probeElapsed=android.os.SystemClock.elapsedRealtime()-probeStartedAt
                val probeQueryCount=pendingQueries.get()-beforeProbe
                val probeOutcome=when(probe) {
                    null -> "timeout"
                    SmsPendingList.Failed -> "failed"
                    SmsPendingList.TimedOut -> "timed out"
                    is SmsPendingList.Available -> "available count=${probe.sources.size}"
                }
                val traceAfterProbe=pendingTrace.summary()
                val retryDiagnostic=fixturePendingDiagnosticRetry(composeRule,pendingTrace)
                throw AssertionError("Initial shared-dialog pending read did not deliver actual control; "+
                    "elapsedMillis=${failedAt-openedAt}; beforeDialogQueries=$beforeDialogQueryCount; "+
                    "beforeProbeQueries=$beforeProbe; lastBeforeProbeSinceOpenMillis=${lastBeforeProbe-openedAt}; "+
                    "probeResult=$probeOutcome; probeQueries=$probeQueryCount; "+
                    "probeElapsedMillis=$probeElapsed; "+
                    "traceBeforeProbe=$traceBeforeProbe; traceAfterProbe=$traceAfterProbe\n"+
                    "initialUi:\n$initialUi\nexplicit diagnostic retry:\n$retryDiagnostic", original)
            }
            requireText("تراکنش مشابه قبلی")
            requireText("Fixture account")
            marker("actual first pending row reviewed without refresh")
            composeRule.onAllNodes(hasText("FIXTURE-BANK",substring=true)).assertCountEquals(0)
            composeRule.onAllNodes(hasText("واریز 100 تومان",substring=true)).assertCountEquals(0)
            tap("ثبت جداگانه")
            requireText("سابقه قبلی حذف یا به پیامک متصل نمی‌شود")
            assertEquals(1,db.transactionDao().getAll().size)
            assertEquals(2,db.smsProvenanceDao().all().count{it.status==SmsBindingStatus.PENDING_REVIEW.name})
            tap("تأیید ثبت جداگانه")
            requireText("تراکنش جداگانه ثبت شد")
            awaitState{db.transactionDao().getAll().size==2}
            marker("actual separate confirmation visible; physical ledger count=2")
            assertEquals("keep",db.transactionDao().getAll().single{it.id=="fixture-old"}.note)

            // Re-query after preview: changed provider source blocks even metadata-only dismissal.
            assertEquals(1,(workflow.pending() as SmsPendingList.Available).sources.size)
            tap("بررسی مورد ${persianNumber(1)}")
            tap("رد این مورد")
            source.path="exact-stale"
            tap("تأیید رد")
            requireText("پیامک اصلی تغییر کرده است")
            marker("actual stale provider rejection shown")
            assertEquals(2,db.transactionDao().getAll().size)
            assertEquals(1,db.smsProvenanceDao().all().count{it.status==SmsBindingStatus.PENDING_REVIEW.name})
            source.path="complete"
            tap("بررسی مورد ${persianNumber(1)}")
            tap("رد این مورد")
            allowed.set(false)
            tap("تأیید رد")
            requireText("دسترسی خواندن پیامک در دسترس نیست")
            marker("actual denied provider rejection shown")
            assertEquals(1,db.smsProvenanceDao().all().count{it.status==SmsBindingStatus.PENDING_REVIEW.name})
            allowed.set(true)
            tap("بررسی مورد ${persianNumber(1)}")
            tap("رد این مورد")
            assertEquals(1,db.smsProvenanceDao().all().count{it.status==SmsBindingStatus.PENDING_REVIEW.name})
            tap("تأیید رد")
            requireText("مورد رد شد")
            awaitState{db.smsProvenanceDao().all().any{it.status==SmsBindingStatus.DISMISSED.name}}
            marker("actual dismissal visible; physical provenance dismissed")
            requireText("مورد معلق وجود ندارد")
            assertEquals(2,db.transactionDao().getAll().size)
            tap("بستن")
            tap("ادامه بررسی پیامک‌ها")
            requireText("بررسی تا پایان محدوده خوانده‌شده انجام شد")
            awaitState{db.transactionDao().getAll().size==5}
            marker("actual continuation reported complete; physical ledger count=5")
            assertEquals(5,db.smsProvenanceDao().all().size)
            assertEquals(4,db.smsProvenanceDao().all().count{it.status==SmsBindingStatus.RECORDED.name})
            assertEquals("keep",db.transactionDao().getAll().single{it.id=="fixture-old"}.note)
            assertTrue(refreshes.get()>=2)
        } finally {db.close();access.remove();ctx.deleteDatabase(name)}
    }

    @Test fun actualPendingReadTimeoutFailureRetryAndCloseDoNotHideCommittedDismissal()=runBlocking {
        val ctx=context();val name="stage136_fixture_"+UUID.randomUUID()
        val db=Room.databaseBuilder(ctx,PolinoDatabase::class.java,name).build();val access=FixtureAccess()
        try {
            db.withTransaction {
                db.accountDao().upsert(AccountEntity("main","Fixture"))
                db.categoryDao().upsert(CategoryEntity("سایر",false))
            }
            val coordinator=SmsIngestionCoordinator(db,access,ContentResolverSmsSource(ctx.contentResolver,uri("strict-financial")))
            val report=coordinator.scan(true,SmsScanBudget(pageSize=1,maxRows=1),startAfterRowId=102L)
            assertEquals(SmsScanCounts(pending=1),report.counts)
            assertEquals(103L,report.afterRowId)
            val original=db.smsProvenanceDao().all().single()
            val calls=AtomicInteger()
            val cancelled=AtomicInteger()
            val refreshed=AtomicInteger()
            // Cooperative, deterministic timeout/failure controls only the metadata
            // read; successful iterations execute the real disposable Room SELECT.
            val reader=SmsPendingReader({
                when(calls.incrementAndGet()) {
                    1,3,6,8 -> try { awaitCancellation() } finally { cancelled.incrementAndGet() }
                    4 -> throw IllegalStateException("synthetic metadata read failure")
                    else -> db.smsProvenanceDao().pending(101)
                }
            },timeoutMillis=3500L)
            val workflow=SmsWorkflow(db,coordinator,{true},reader){SmsAddressDiscovery.Complete(emptyList(),0)}
            composeRule.setContent {
                MaterialTheme { SmsReviewActions(workflow,null,false,onContinue={},onLedgerChanged={refreshed.incrementAndGet()}) }
            }
            tap("بررسی موارد معلق پیامک")
            requireText("زمان خواندن فهرست به پایان رسید")
            marker("actual deterministic initial metadata timeout")
            assertEquals(1,calls.get())
            assertEquals(original,db.smsProvenanceDao().all().single())
            assertTrue(db.transactionDao().getAll().isEmpty())
            tap("تازه‌سازی")
            tap("بررسی مورد ۱")
            requireText("مبلغ دقیق در دفتر کلِ تومان صحیح قابل نمایش نیست")
            tap("رد این مورد")
            assertEquals(original,db.smsProvenanceDao().all().single())
            tap("تأیید رد")
            requireText("مورد رد شد")
            assertEquals(1,refreshed.get())
            awaitState{db.smsProvenanceDao().all().single().status==SmsBindingStatus.DISMISSED.name}
            marker("committed dismissal physically present before reload timeout")
            requireText("زمان خواندن فهرست به پایان رسید")
            assertEquals(3,calls.get())
            assertEquals(2,cancelled.get())
            assertEquals(1,refreshed.get())
            assertNull(db.smsProvenanceDao().all().single().transactionId)
            assertTrue(db.transactionDao().getAll().isEmpty())
            tap("تازه‌سازی")
            requireText("خواندن فهرست ناموفق بود")
            requireText("مورد رد شد")
            assertEquals(4,calls.get())
            tap("تازه‌سازی")
            requireText("مورد معلق وجود ندارد")
            requireText("مورد رد شد")
            assertEquals(5,calls.get())
            tap("بستن")

            // A new dialog can close while its read is in flight; this
            // cancels that generation, and reopening obtains a fresh list.
            tap("بررسی موارد معلق پیامک")
            composeRule.waitUntil(10000){calls.get()==6}
            requireText("در حال خواندن فهرست")
            tap("بستن")
            composeRule.waitUntil(10000){cancelled.get()==3}
            composeRule.onAllNodes(hasText("تازه‌سازی",substring=false)).assertCountEquals(0)
            tap("بررسی موارد معلق پیامک")
            requireText("مورد معلق وجود ندارد")
            assertEquals(7,calls.get())
            assertEquals(1,refreshed.get())
            assertEquals(SmsBindingStatus.DISMISSED.name,db.smsProvenanceDao().all().single().status)
            assertTrue(db.transactionDao().getAll().isEmpty())
            tap("بستن")

            // Explicit refresh while loading likewise supersedes the older
            // generation and cannot overwrite the fresh empty result.
            tap("بررسی موارد معلق پیامک")
            composeRule.waitUntil(10000){calls.get()==8}
            requireText("در حال خواندن فهرست")
            tap("تازه‌سازی")
            requireText("مورد معلق وجود ندارد")
            composeRule.waitUntil(10000){cancelled.get()==4}
            assertEquals(9,calls.get())
            assertEquals(1,refreshed.get())
            marker("real refresh superseded older generation with no duplicate ledger callback")
            composeRule.onAllNodes(hasText("زمان خواندن فهرست به پایان رسید",substring=true)).assertCountEquals(0)
            tap("بستن")
        } finally {db.close();access.remove();ctx.deleteDatabase(name)}
    }

    @Test fun actualAddressOnlyDiscoveryReportsPartialAndDeniedWithoutLedgerMutation()=runBlocking {
        val ctx=context();val name="stage133c2_fixture_"+UUID.randomUUID()
        val db=Room.databaseBuilder(ctx,PolinoDatabase::class.java,name).build();val access=FixtureAccess()
        try {
            val allowed=java.util.concurrent.atomic.AtomicBoolean(true)
            val source=FixtureSource(ctx)
            val coordinator=SmsIngestionCoordinator(db,access,source)
            val workflow=SmsWorkflow(db,coordinator,{allowed.get()}){discoverSmsAddresses(ctx.contentResolver,limit=1,uri=uri("address-only"))}
            val partial=smsDiscoveryPresentation(workflow.discover())
            assertEquals(listOf(DetectedSender("A",1)),partial.rows)
            assertTrue(partial.message.contains("این فهرست کامل نیست"))
            allowed.set(false)
            val denied=smsDiscoveryPresentation(workflow.discover())
            assertNull(denied.rows);assertTrue(denied.message.contains("دسترسی"))
            assertEquals(SmsScanEnd.Failed(SmsCoordinatorBlock.Provider(SmsAdapterFailure.DENIED)),workflow.scan().end)
            assertTrue(db.transactionDao().getAll().isEmpty())
            assertTrue(db.smsProvenanceDao().all().isEmpty())
            assertTrue(db.smsPatternDao().getAll().isEmpty())
            assertTrue(db.accountSmsSenderDao().getAll().isEmpty())
            assertEquals(SmsIdentityAccessResult.Missing,access.openExisting())
        } finally {db.close();access.remove();ctx.deleteDatabase(name)}
    }
}
