package com.polino.app.data

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.polino.app.BuildConfig
import com.polino.app.sms.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SmsIngestionCoordinatorAndroidTest {
    private val t = FixtureSmsProvider.RECEIVED
    private val sent = FixtureSmsProvider.SENT
    private val sender = "FIXTURE-BANK"
    private fun context(): Context {
        assertTrue(BuildConfig.DEBUG && android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        return ApplicationProvider.getApplicationContext()
    }
    private fun uri(path: String) = Uri.parse("content://com.polino.app.test.fixture_sms/$path")
    private fun database(context: Context,name: String) =
        Room.databaseBuilder(context,PolinoDatabase::class.java,name).build()
    private class Access : SmsIdentityAccess {
        private val vault = DisposableSmsIdentityVault("stage133a_fixture_" + UUID.randomUUID())
        val creations = AtomicInteger()
        private fun map(result: DisposableIdentityOpen) = when (result) {
            is DisposableIdentityOpen.Ready -> SmsIdentityAccessResult.Available(result.signer)
            DisposableIdentityOpen.Missing -> SmsIdentityAccessResult.Missing
            else -> SmsIdentityAccessResult.Failed
        }
        override suspend fun openExisting() = map(vault.open(existingMetadata=false,allowCreate=false))
        override suspend fun createIfAbsent(): SmsIdentityAccessResult {
            creations.incrementAndGet()
            return map(vault.open(existingMetadata=false,allowCreate=true))
        }
        suspend fun signer() = (openExisting() as SmsIdentityAccessResult.Available).signer
        fun exists() = vault.exists()
        fun delete() = vault.removeFixtureAlias()
    }
    private class MutableFixtureSource(private val context: Context, var path: String = "complete") : SmsObservationSource {
        private fun actual() = ContentResolverSmsSource(context.contentResolver,
            Uri.parse("content://com.polino.app.test.fixture_sms/$path"))
        override suspend fun page(signer: SmsIdentitySigner,request: SmsProviderPageRequest) = actual().page(signer,request)
        override suspend fun exact(signer: SmsIdentitySigner,rowId: Long) = actual().exact(signer,rowId)
    }
    private suspend fun seed(db: PolinoDatabase,historical: Boolean = false) = db.withTransaction {
        db.accountDao().upsert(AccountEntity("main","Fixture"))
        db.categoryDao().upsert(CategoryEntity("سایر",false))
        db.transactionDao().insertPayment(TransactionEntity("fixture-unrelated","Keep",934,false,"سایر",t-1000000,"main","keep"))
        if (historical) db.transactionDao().insertPayment(TransactionEntity("fixture-old","Old",100,true,"سایر",t,"main","history"))
    }
    private suspend fun capture(db: PolinoDatabase) = db.withTransaction {
        CompleteBackupV4(CompleteBackupV3(readPrimaryRowsInTransactionV3(db),emptyList()),readProvenanceInTransaction(db))
    }
    private fun blocked(block: SmsCoordinatorBlock) = SmsCoordinatorResult.Blocked(block)
    private fun liveReview(reason: SmsReviewReason) = blocked(SmsCoordinatorBlock.LiveReview(reason))
    private fun parts(body: String = "واریز 100 تومان",stamp: Long = sent,from:String=sender) =
        listOf(SmsLivePart(from,body,stamp))
    private suspend fun exact(ctx: Context, access: Access, id: Long, path: String = "complete") =
        readExactSmsProviderRow(ctx.contentResolver,access.signer(),id,uri(path))

    @Test fun exactIdQueriesAndStrictLiveMultipartNeverCreateKeyOrGuessIdentity() = runBlocking {
        val ctx=context();val name="stage133c1_fixture_" + UUID.randomUUID()
        val db=database(ctx,name);val db2=database(ctx,name);val access=Access()
        try {
            seed(db)
            val source=MutableFixtureSource(ctx)
            val coordinator=SmsIngestionCoordinator(db,access,source)
            val parallel=SmsIngestionCoordinator(db2,access,source)
            val initial=capture(db)
            assertEquals(blocked(SmsCoordinatorBlock.Identity(SmsCoordinatorIdentityFailure.MISSING)),coordinator.ingestLive(parts()))
            val missing=coordinator.scan(false)
            assertEquals(SmsScanEnd.Failed(SmsCoordinatorBlock.Identity(SmsCoordinatorIdentityFailure.MISSING)),missing.end)
            assertEquals(0,access.creations.get());assertFalse(access.exists());assertEquals(initial,capture(db))

            // Two independent physical Room handles: one explicit initialization, no duplicate key or ledger.
            val start=CompletableDeferred<Unit>()
            val a=async(Dispatchers.IO){start.await();coordinator.scan(true,SmsScanBudget(pageSize=1,maxRows=1))}
            val b=async(Dispatchers.IO){start.await();parallel.scan(true,SmsScanBudget(pageSize=1,maxRows=1))}
            start.complete(Unit)
            val both=listOf(a.await(),b.await())
            assertEquals(1,access.creations.get());assertTrue(access.exists())
            assertEquals(1,both.sumOf { it.counts.recorded });assertEquals(1,both.sumOf { it.counts.handled })
            assertTrue(both.all{it.end==SmsScanEnd.Bounded(SmsScanBound.ROWS)&&it.afterRowId==1L})
            val first=(exact(ctx,access,1L) as SmsExactRead.Found).row
            assertEquals(1L,first.source.key.rowId)
            val nullable=(exact(ctx,access,4L) as SmsExactRead.Found).row
            assertNull(nullable.source.sentMillis)
            assertEquals(SmsExactRead.Missing,exact(ctx,access,999L))
            assertEquals(SmsExactRead.Missing,exact(ctx,access,1L,"exact-missing"))
            assertEquals(SmsExactRead.Failed(SmsAdapterFailure.MALFORMED_ROW),exact(ctx,access,2L,"exact-wrong-row"))
            assertEquals(SmsExactRead.Failed(SmsAdapterFailure.DUPLICATE_ROW_ID),exact(ctx,access,1L,"exact-duplicate"))
            assertEquals(SmsExactRead.Failed(SmsAdapterFailure.DENIED),exact(ctx,access,1L,"denied"))
            assertEquals(SmsExactRead.Failed(SmsAdapterFailure.NULL_CURSOR),exact(ctx,access,1L,"null"))
            assertEquals(SmsExactRead.Failed(SmsAdapterFailure.READ_FAILED),exact(ctx,access,1L,"failed"))
            assertEquals(SmsExactRead.Failed(SmsAdapterFailure.MALFORMED_PROJECTION),exact(ctx,access,1L,"projection"))
            assertEquals(SmsExactRead.Failed(SmsAdapterFailure.INVALID_REQUEST),exact(ctx,access,0L))
            assertNotEquals(first.source,(exact(ctx,access,1L,"exact-stale") as SmsExactRead.Found).row.source)

            val before=capture(db)
            assertEquals(liveReview(SmsReviewReason.MULTIPLE_PROVIDER_ROWS),coordinator.ingestLive(parts()))
            assertEquals(liveReview(SmsReviewReason.INVALID_MULTIPART),coordinator.ingestLive(listOf(
                SmsLivePart(sender,"واریز ",sent+1000),SmsLivePart("fixture-bank","250 تومان",sent+1000))))
            assertEquals(liveReview(SmsReviewReason.PROVIDER_NOT_VISIBLE),coordinator.ingestLive(parts("واریز 250 تومان",sent+1000,"fixture-bank")))
            assertEquals(liveReview(SmsReviewReason.PROVIDER_NOT_VISIBLE),coordinator.ingestLive(parts("واریز 250 تومان ",sent+1000)))
            assertEquals(liveReview(SmsReviewReason.PROVIDER_NOT_VISIBLE),coordinator.ingestLive(parts("واریز 500 تومان",t+3000)))
            source.path="partial-live"
            assertEquals(liveReview(SmsReviewReason.PROVIDER_READ_UNAVAILABLE),coordinator.ingestLive(parts()))
            source.path="null"
            assertEquals(blocked(SmsCoordinatorBlock.Provider(SmsAdapterFailure.NULL_CURSOR)),coordinator.ingestLive(parts()))
            source.path="exact-stale"
            assertEquals(blocked(SmsCoordinatorBlock.SourceChanged),coordinator.ingestLive(parts("واریز 250 تومان",sent+1000)))
            assertEquals(before,capture(db))
            source.path="complete"
            val ordered=listOf(SmsLivePart(sender,"واریز ",sent+1000),SmsLivePart(sender,"250 تومان",sent+1000))
            assertEquals(SmsCoordinatorResult.Applied(SmsAtomicResult.Recorded),coordinator.ingestLive(ordered))
            assertEquals(SmsCoordinatorResult.Applied(SmsAtomicResult.AlreadyHandled(SmsBindingStatus.RECORDED)),coordinator.ingestLive(ordered))
            assertEquals(2,db.smsProvenanceDao().all().size)
            assertEquals(3,db.transactionDao().getAll().size)
            assertEquals(1,access.creations.get())
        } finally { db.close();db2.close();access.delete();assertFalse(access.exists());ctx.deleteDatabase(name) }
    }

    @Test fun boundedPagedScanReportsCommittedCountsAndNeverTreatsFailureAsEmpty() = runBlocking {
        val ctx=context();val name="stage133c1_fixture_" + UUID.randomUUID()
        val db=database(ctx,name);val access=Access()
        try {
            seed(db,historical=true)
            val source=MutableFixtureSource(ctx,"fail-second-page")
            val coordinator=SmsIngestionCoordinator(db,access,source)
            val failed=coordinator.scan(true,SmsScanBudget(pageSize=2,maxRows=10))
            assertEquals(SmsScanCounts(pending=2),failed.counts)
            assertEquals(SmsScanEnd.Failed(SmsCoordinatorBlock.Provider(SmsAdapterFailure.READ_FAILED)),failed.end)
            assertEquals(2L,failed.afterRowId)
            assertEquals(2,db.smsProvenanceDao().all().size)
            assertEquals(2,db.transactionDao().getAll().size)

            source.path="complete"
            val resumed=coordinator.scan(false,SmsScanBudget(pageSize=2,maxRows=10),failed.afterRowId)
            assertEquals(SmsScanCounts(recorded=3),resumed.counts)
            assertEquals(SmsScanEnd.Complete,resumed.end);assertEquals(5L,resumed.afterRowId)
            val full=capture(db)
            val repeated=coordinator.scan(false,SmsScanBudget(pageSize=2,maxRows=10))
            assertEquals(SmsScanCounts(pending=2,handled=3),repeated.counts)
            assertEquals(SmsScanEnd.Complete,repeated.end);assertEquals(full,capture(db))
            val pages=coordinator.scan(false,SmsScanBudget(pageSize=2,maxPages=1))
            assertEquals(SmsScanCounts(pending=2),pages.counts)
            assertEquals(SmsScanEnd.Bounded(SmsScanBound.PAGES),pages.end);assertEquals(2L,pages.afterRowId)
            var tick=0L
            val timed=SmsIngestionCoordinator(db,access,source){(tick++)*100L}
                .scan(false,SmsScanBudget(pageSize=5,maxMillis=400L))
            assertEquals(SmsScanCounts(pending=1),timed.counts)
            assertEquals(SmsScanEnd.Bounded(SmsScanBound.TIME),timed.end);assertEquals(1L,timed.afterRowId)
            assertEquals(full,capture(db))
            source.path="nonfinancial"
            val ordinary=coordinator.scan(false)
            assertEquals(SmsScanCounts(nonFinancial=2),ordinary.counts)
            assertEquals(SmsScanEnd.Complete,ordinary.end)
            assertEquals(11L,ordinary.afterRowId)
            assertEquals(full,capture(db))
            source.path="exact-stale"
            val changed=coordinator.scan(false)
            assertEquals(SmsScanCounts(rejected=1),changed.counts)
            assertEquals(SmsScanEnd.Failed(SmsCoordinatorBlock.SourceChanged),changed.end)
            assertEquals(0L,changed.afterRowId)
            source.path="null"
            val unavailable=coordinator.scan(false)
            assertEquals(SmsScanCounts(),unavailable.counts)
            assertEquals(SmsScanEnd.Failed(SmsCoordinatorBlock.Provider(SmsAdapterFailure.NULL_CURSOR)),unavailable.end)
            assertEquals(full,capture(db));assertEquals(1,access.creations.get())
        } finally {db.close();access.delete();ctx.deleteDatabase(name)}
    }

    @Test fun reviewRequeriesExactSourceAndLostKeyWithMetadataNeverRecreates() = runBlocking {
        val ctx=context();val name="stage133c1_fixture_" + UUID.randomUUID()
        val db=database(ctx,name);val access=Access();val foreign=Access()
        try {
            seed(db,historical=true)
            val source=MutableFixtureSource(ctx)
            val coordinator=SmsIngestionCoordinator(db,access,source)
            val scan=coordinator.scan(true,SmsScanBudget(pageSize=2,maxRows=2))
            assertEquals(SmsScanCounts(pending=2),scan.counts)
            val row=(exact(ctx,access,1L) as SmsExactRead.Found).row.source
            val second=(exact(ctx,access,2L) as SmsExactRead.Found).row.source
            val initial=capture(db)
            assertEquals(SmsIdentityAccessResult.Missing,foreign.openExisting())
            val foreignSigner=(foreign.createIfAbsent() as SmsIdentityAccessResult.Available).signer
            val foreignRow=(readExactSmsProviderRow(ctx.contentResolver,foreignSigner,1L,uri("complete")) as SmsExactRead.Found).row
            assertEquals(SmsCoordinatorReview.Blocked(SmsCoordinatorBlock.Identity(SmsCoordinatorIdentityFailure.NAMESPACE_MISMATCH)),
                coordinator.review(foreignRow.source))
            val reviewed=(coordinator.review(row) as SmsCoordinatorReview.Ready).plan
            assertEquals(1,reviewed.historicalCount);assertTrue(reviewed.canRecordSeparately)
            source.path="exact-stale"
            assertEquals(blocked(SmsCoordinatorBlock.SourceChanged),reviewed.apply(SmsPendingAction.RECORD_SEPARATELY))
            assertEquals(blocked(SmsCoordinatorBlock.ReviewUsed),reviewed.apply(SmsPendingAction.DISMISS))
            assertEquals(initial,capture(db))
            source.path="complete"
            val missing=(coordinator.review(row) as SmsCoordinatorReview.Ready).plan
            source.path="exact-missing"
            assertEquals(blocked(SmsCoordinatorBlock.SourceMissing),missing.apply(SmsPendingAction.DISMISS))
            assertEquals(SmsCoordinatorReview.Blocked(SmsCoordinatorBlock.SourceMissing),coordinator.review(row))
            assertEquals(initial,capture(db))
            source.path="complete"
            val denied=(coordinator.review(row) as SmsCoordinatorReview.Ready).plan
            source.path="denied"
            assertEquals(blocked(SmsCoordinatorBlock.Provider(SmsAdapterFailure.DENIED)),denied.apply(SmsPendingAction.DISMISS))
            assertEquals(initial,capture(db))
            source.path="complete"
            val good=(coordinator.review(row) as SmsCoordinatorReview.Ready).plan
            assertEquals(SmsCoordinatorResult.Applied(SmsAtomicResult.Recorded),good.apply(SmsPendingAction.RECORD_SEPARATELY))
            val separate=db.smsProvenanceDao().all().single{it.providerRowId==1L}
            assertNotEquals("fixture-old",separate.transactionId)
            val dismiss=(coordinator.review(second) as SmsCoordinatorReview.Ready).plan
            assertEquals(SmsCoordinatorResult.Applied(SmsAtomicResult.Dismissed),dismiss.apply(SmsPendingAction.DISMISS))
            val final=capture(db)
            assertEquals(3,db.transactionDao().getAll().size)
            assertEquals("history",db.transactionDao().getAll().single{it.id=="fixture-old"}.note)

            access.delete();assertFalse(access.exists())
            val lost=SmsCoordinatorBlock.Identity(SmsCoordinatorIdentityFailure.LOST_WITH_METADATA)
            assertEquals(SmsScanEnd.Failed(lost),coordinator.scan(true).end)
            assertEquals(blocked(lost),coordinator.ingestLive(parts()))
            assertEquals(SmsCoordinatorReview.Blocked(lost),coordinator.review(row))
            assertEquals(1,access.creations.get());assertFalse(access.exists())
            assertEquals(final,capture(db))
        } finally {db.close();access.delete();foreign.delete();ctx.deleteDatabase(name)}
    }
}
