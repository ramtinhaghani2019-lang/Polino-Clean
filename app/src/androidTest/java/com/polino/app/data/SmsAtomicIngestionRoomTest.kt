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
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SmsAtomicIngestionRoomTest {
    private val t = FixtureSmsProvider.RECEIVED
    private val sender = "FIXTURE-BANK"
    private val category = CategoryEntity("سایر", false)
    private fun context(): Context {
        assertTrue(BuildConfig.DEBUG && android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        return ApplicationProvider.getApplicationContext()
    }
    private fun vault() = DisposableSmsIdentityVault("stage133a_fixture_" + UUID.randomUUID())
    private fun open(vault: DisposableSmsIdentityVault) =
        (vault.open(existingMetadata = false, allowCreate = true) as DisposableIdentityOpen.Ready).signer
    private fun database(context: Context, name: String) =
        Room.databaseBuilder(context, PolinoDatabase::class.java, name).build()
    private suspend fun seed(db: PolinoDatabase) = db.withTransaction {
        db.accountDao().upsert(AccountEntity("main","Fixture"))
        db.accountDao().upsert(AccountEntity("other","Fixture other"))
        db.categoryDao().upsert(category)
        db.transactionDao().insertPayment(TransactionEntity("unrelated", "Fixture", 987L, false,
            "سایر", t - 1000000, "main", "keep"))
    }
    private fun row(signer: SmsIdentitySigner, id: Long, body: String, date: Long = t,
        sender: String = this.sender, sent: Long? = t - 1000): SmsProviderObservation {
        val token = (signer.token(id,date,sent,sender,body) as SmsTokenResult.Available).token
        return SmsProviderObservation(token,sender,body)
    }
    private suspend fun provider(context: Context, signer: SmsIdentitySigner) =
        (readSmsProviderPage(context.contentResolver, signer,
            uri = Uri.parse("content://com.polino.app.test.fixture_sms/complete")) as SmsProviderPage.Complete).rows
    private suspend fun capture(db: PolinoDatabase): CompleteBackupV4 = db.withTransaction {
        CompleteBackupV4(CompleteBackupV3(readPrimaryRowsInTransactionV3(db), emptyList()),
            readProvenanceInTransaction(db))
    }
    private suspend fun checkFixture(db: PolinoDatabase) {
        assertEquals(TransactionEntity("unrelated","Fixture",987L,false,"سایر",t - 1000000,"main","keep"),
            db.transactionDao().getAll().single { it.id == "unrelated" })
    }
    private suspend fun sql(db: PolinoDatabase, command: String) = withContext(Dispatchers.IO) {
        db.openHelper.writableDatabase.execSQL(command)
    }
    private suspend fun plan(gate: SmsAtomicIngestion, row: SmsProviderObservation) =
        (gate.reviewPending(row) as SmsPendingReview.Ready).plan

    @Test fun physicalConcurrentProviderClaimsDistinctRowsAndV4Tombstones() = runBlocking {
        val context = context()
        val name = "stage133b_fixture_" + UUID.randomUUID()
        val targetName = name + "_target"
        val vault = vault()
        var db = database(context,name)
        val second = database(context,name)
        val target = database(context,targetName)
        try {
            seed(db)
            val signer = open(vault)
            val rows = provider(context, signer)
            assertEquals(5, rows.size)
            val gate = SmsAtomicIngestion(db, signer)
            val parallel = SmsAtomicIngestion(second,signer)
            // Two independent Room objects and fresh provider observations of identical identity.
            val start = CompletableDeferred<Unit>()
            val first = async(Dispatchers.IO) { val fresh = provider(context,signer)[0]; start.await(); gate.ingest(fresh) }
            val duplicate = async(Dispatchers.IO) { val fresh = provider(context,signer)[0]; start.await(); parallel.ingest(fresh) }
            start.complete(Unit)
            val outcomes = listOf(first.await(), duplicate.await())
            assertEquals(1, outcomes.count { it == SmsAtomicResult.Recorded })
            assertEquals(1, outcomes.count { it == SmsAtomicResult.AlreadyHandled(SmsBindingStatus.RECORDED) })
            assertEquals(SmsAtomicResult.Recorded, gate.ingest(rows[1]))
            assertEquals(SmsAtomicResult.Recorded, gate.ingest(rows[3])) // nullable sent timestamp
            assertEquals(4, db.transactionDao().getAll().size)
            val records = db.smsProvenanceDao().all()
            assertEquals(listOf(1L,2L,4L), records.map { it.providerRowId })
            assertEquals(3, records.map { it.transactionId }.toSet().size)
            assertNull(records.last().sentMillis)
            val firstLink = records.first().transactionId!!
            val original = db.transactionDao().getAll().single { it.id == firstLink }
            assertEquals(100L, original.amount)
            assertEquals("",original.note); assertEquals("",original.store)
            assertEquals("تراکنش بانکی",original.title)
            db.transactionDao().upsert(original.copy(title="Fixture edited"))
            assertEquals(SmsAtomicResult.AlreadyHandled(SmsBindingStatus.RECORDED), gate.ingest(rows[0]))
            db.transactionDao().deleteById(firstLink)
            assertEquals(SmsAtomicResult.AlreadyHandled(SmsBindingStatus.RECORDED), parallel.ingest(rows[0]))
            checkFixture(db)
            val full = capture(db)
            assertTrue(full.legacy.primary.transactions.none { it.id == firstLink })
            assertEquals(firstLink, full.provenance.first().transactionId)
            val encoded = (encodeCompleteBackupV4(full) as CompleteV3Result.Accepted<String>).value
            val decoded = (inspectBackupDocument(encoded) as BackupDocument.V4).data
            assertEquals(full,decoded)
            val merge = (V3PrimaryMergePlan.review(target,decoded.legacy.primary,decoded.provenance) as V3MergePreview.Ready).plan
            assertTrue(merge.apply(target) is V3MergeApply.Applied)
            assertEquals(full,capture(target))
            assertEquals(SmsAtomicResult.AlreadyHandled(SmsBindingStatus.RECORDED),SmsAtomicIngestion(target,signer).ingest(rows[0]))
            db.close(); db = database(context,name)
            assertEquals(full,capture(db))
            checkFixture(db)
        } finally {
            db.close(); second.close(); target.close()
            vault.removeFixtureAlias()
            assertFalse(vault.exists())
            listOf(name,targetName).forEach { assertTrue(it.startsWith("stage133b_fixture_")); context.deleteDatabase(it) }
        }
    }

    @Test fun pendingReviewRejectsStaleProofRoutingHistoryAndNeverAttachesOldLedger() = runBlocking {
        val context = context(); val name = "stage133b_fixture_" + UUID.randomUUID()
        val vault = vault(); val otherVault = vault(); val db = database(context,name)
        try {
            seed(db)
            val signer = open(vault); val otherSigner = open(otherVault); val gate = SmsAtomicIngestion(db,signer)
            val historical = TransactionEntity("old-uuid","Old fixture",100,true,"سایر",t,"main","keep history")
            db.transactionDao().insertPayment(historical)
            val observed = provider(context,signer)[0]
            // Old UUID has no provenance: review only and absolutely no hidden matching/overwrite.
            assertEquals(SmsAtomicResult.Pending(SmsReviewReason.POSSIBLE_HISTORICAL_MATCH),gate.ingest(observed))
            val pending = db.smsProvenanceDao().all().single()
            assertEquals(SmsBindingStatus.PENDING_REVIEW.name,pending.status)
            assertNull(pending.transactionId)
            assertEquals(2,db.transactionDao().getAll().size)
            val pendingFull = capture(db)
            val pendingEncoded = (encodeCompleteBackupV4(pendingFull) as CompleteV3Result.Accepted<String>).value
            assertEquals(pendingFull,(inspectBackupDocument(pendingEncoded) as BackupDocument.V4).data)
            val oldPlan = plan(gate,observed)
            assertTrue(oldPlan.canRecordSeparately); assertEquals(1,oldPlan.historicalCount)
            db.transactionDao().upsert(historical.copy(note="Changed fixture history"))
            assertEquals(SmsAtomicResult.Rejected(SmsAtomicRejection.STALE_REVIEW),oldPlan.apply(observed,SmsPendingAction.RECORD_SEPARATELY))
            assertEquals(SmsAtomicResult.Rejected(SmsAtomicRejection.REVIEW_USED),oldPlan.apply(observed,SmsPendingAction.DISMISS))
            val freshPlan = plan(gate,observed)
            val changed = row(signer,1,"واریز 101 تومان")
            assertEquals(SmsAtomicResult.Rejected(SmsAtomicRejection.INVALID_PROOF),freshPlan.apply(changed,SmsPendingAction.RECORD_SEPARATELY))
            assertEquals(SmsAtomicResult.Rejected(SmsAtomicRejection.INCONSISTENT_STATE),gate.ingest(changed))
            val forged = SmsProviderObservation(observed.source,sender,"واریز 101 تومان")
            assertEquals(SmsAtomicResult.Rejected(SmsAtomicRejection.INVALID_PROOF),gate.ingest(forged))
            assertEquals(SmsAtomicResult.Rejected(SmsAtomicRejection.INVALID_PROOF),gate.ingest(provider(context,otherSigner)[0]))
            val routingPlan = plan(gate,observed)
            db.accountSmsSenderDao().upsert(AccountSmsSenderEntity("other",sender))
            assertEquals(SmsAtomicResult.Rejected(SmsAtomicRejection.STALE_REVIEW),routingPlan.apply(observed,SmsPendingAction.RECORD_SEPARATELY))
            db.accountSmsSenderDao().deleteForAccount("other")
            val a = plan(gate,provider(context,signer)[0]); val b = plan(gate,observed)
            assertEquals(SmsAtomicResult.Recorded,a.apply(provider(context,signer)[0],SmsPendingAction.RECORD_SEPARATELY))
            assertEquals(SmsAtomicResult.Rejected(SmsAtomicRejection.NOT_PENDING),b.apply(observed,SmsPendingAction.DISMISS))
            val link = db.smsProvenanceDao().all().single().transactionId
            assertNotNull(link); assertNotEquals("old-uuid",link)
            assertEquals(historical.copy(note="Changed fixture history"),db.transactionDao().getAll().single{it.id=="old-uuid"})

            // Other namespace active history is never proven equivalent; a fresh positive observation is review.
            val remoteGate = SmsAtomicIngestion(db,otherSigner)
            val remote = provider(context,otherSigner)[0]
            assertEquals(SmsAtomicResult.Pending(SmsReviewReason.POSSIBLE_HISTORICAL_MATCH),remoteGate.ingest(remote))
            val remotePlan = plan(remoteGate,remote)
            assertEquals(2,remotePlan.historicalCount)
            assertEquals(SmsAtomicResult.Dismissed,remotePlan.apply(remote,SmsPendingAction.DISMISS))
            assertEquals(SmsAtomicResult.AlreadyHandled(SmsBindingStatus.DISMISSED),remoteGate.ingest(remote))

            // No metadata for ordinary/unparseable content or explicit nonfinancial rule.
            val before = capture(db)
            assertEquals(SmsAtomicResult.NotFinancial,gate.ingest(row(signer,10,"Fixture ordinary message")))
            assertEquals(SmsAtomicResult.NotFinancial,gate.ingest(row(signer,11,"100 تومان")))
            db.smsPatternDao().upsert(SmsPatternEntity("nonfinancial",sender,"تبلیغ",false,false))
            assertEquals(SmsAtomicResult.NotFinancial,gate.ingest(row(signer,12,"تبلیغ واریز 100 تومان")))
            assertEquals(before.provenance,capture(db).provenance)
            assertEquals(before.legacy.primary.transactions,capture(db).legacy.primary.transactions)

            // Conflicting positive financial direction is pending, not guessed; can't record
            // until user resolves existing rule config and obtains a new preview.
            db.smsPatternDao().upsert(SmsPatternEntity("income",sender,"خاص",true,true))
            db.smsPatternDao().upsert(SmsPatternEntity("expense",sender,"خاص",true,false))
            val conflict = row(signer,13,"خاص واریز 250 تومان")
            assertEquals(SmsAtomicResult.Pending(SmsReviewReason.PATTERN_CONFLICT),gate.ingest(conflict))
            val blocked = plan(gate,conflict)
            assertFalse(blocked.canRecordSeparately)
            assertEquals(SmsAtomicResult.Rejected(SmsAtomicRejection.ACTION_NOT_AVAILABLE),
                blocked.apply(conflict,SmsPendingAction.RECORD_SEPARATELY))
            db.smsPatternDao().deleteById("expense")
            val corrected = plan(gate,conflict)
            assertTrue(corrected.canRecordSeparately)
            assertEquals(SmsAtomicResult.Recorded,corrected.apply(conflict,SmsPendingAction.RECORD_SEPARATELY))
            // A missing destination or ambiguous configured route never guesses an account.
            db.accountSmsSenderDao().upsert(AccountSmsSenderEntity("main",sender))
            db.accountSmsSenderDao().upsert(AccountSmsSenderEntity("other",sender))
            val ambiguous = row(signer,14,"واریز 799 تومان")
            assertEquals(SmsAtomicResult.Pending(SmsReviewReason.ROUTE_ACCOUNT_CONFLICT),gate.ingest(ambiguous))
            assertFalse(plan(gate,ambiguous).canRecordSeparately)
            db.accountSmsSenderDao().deleteForAccount("other")
            assertEquals(SmsAtomicResult.Recorded,plan(gate,ambiguous).apply(ambiguous,SmsPendingAction.RECORD_SEPARATELY))
            checkFixture(db)
            val statuses = capture(db)
            assertTrue(statuses.provenance.any { it.status == SmsBindingStatus.DISMISSED && it.transactionId == null })
            val encoded = (encodeCompleteBackupV4(statuses) as CompleteV3Result.Accepted<String>).value
            assertEquals(statuses,(inspectBackupDocument(encoded) as BackupDocument.V4).data)
        } finally { db.close(); vault.removeFixtureAlias(); otherVault.removeFixtureAlias(); context.deleteDatabase(name) }
    }

    @Test fun lateInsertAndExactCasFailuresRollbackThenFreshReviewSucceeds() = runBlocking {
        val context = context(); val name = "stage133b_fixture_" + UUID.randomUUID()
        val vault = vault(); val db = database(context,name)
        try {
            seed(db)
            val signer = open(vault); val gate = SmsAtomicIngestion(db,signer)
            val first = row(signer,20,"واریز 333 تومان",sent=null)
            val initial = capture(db)
            sql(db,"CREATE TRIGGER fixture_abort_sms BEFORE INSERT ON sms_provenance_v1 BEGIN SELECT RAISE(ABORT, 'fixture'); END")
            assertEquals(SmsAtomicResult.Rejected(SmsAtomicRejection.READ_OR_WRITE_FAILED),gate.ingest(first))
            assertEquals(initial,capture(db))
            sql(db,"DROP TRIGGER fixture_abort_sms")
            sql(db,"""CREATE TRIGGER fixture_collision BEFORE INSERT ON transactions
                WHEN NEW.title = 'تراکنش بانکی' BEGIN
                INSERT INTO transactions(id,title,amount,income,category,dateMillis,accountId,note,store)
                VALUES(NEW.id,NEW.title,NEW.amount,NEW.income,NEW.category,NEW.dateMillis,NEW.accountId,NEW.note,NEW.store);
                END""".trimIndent())
            assertEquals(SmsAtomicResult.Rejected(SmsAtomicRejection.READ_OR_WRITE_FAILED),gate.ingest(first))
            assertEquals(initial,capture(db))
            sql(db,"DROP TRIGGER fixture_collision")
            assertEquals(SmsAtomicResult.Recorded,gate.ingest(first))
            val historical = TransactionEntity("historical","Fixture history",445,true,"سایر",t,"main","")
            db.transactionDao().insertPayment(historical)
            val second = row(signer,21,"واریز 445 تومان",sent=null)
            assertEquals(SmsAtomicResult.Pending(SmsReviewReason.POSSIBLE_HISTORICAL_MATCH),gate.ingest(second))
            val before = capture(db)
            sql(db,"CREATE TRIGGER fixture_abort_cas BEFORE UPDATE ON sms_provenance_v1 BEGIN SELECT RAISE(ABORT, 'fixture'); END")
            assertEquals(SmsAtomicResult.Rejected(SmsAtomicRejection.READ_OR_WRITE_FAILED),
                plan(gate,second).apply(second,SmsPendingAction.RECORD_SEPARATELY))
            assertEquals(before,capture(db))
            sql(db,"DROP TRIGGER fixture_abort_cas")
            sql(db,"CREATE TRIGGER fixture_ignore_cas BEFORE UPDATE ON sms_provenance_v1 BEGIN SELECT RAISE(IGNORE); END")
            assertEquals(SmsAtomicResult.Rejected(SmsAtomicRejection.READ_OR_WRITE_FAILED),
                plan(gate,second).apply(second,SmsPendingAction.RECORD_SEPARATELY))
            assertEquals(before,capture(db))
            sql(db,"DROP TRIGGER fixture_ignore_cas")
            assertEquals(SmsAtomicResult.Recorded,plan(gate,second).apply(second,SmsPendingAction.RECORD_SEPARATELY))
            val after = capture(db)
            assertEquals(before.legacy.primary.transactions.size+1,after.legacy.primary.transactions.size)
            assertEquals(SmsBindingStatus.RECORDED,after.provenance.single { it.source == second.source }.status)
            assertEquals(historical,db.transactionDao().getAll().single{it.id=="historical"})
            checkFixture(db)
        } finally { db.close(); vault.removeFixtureAlias(); context.deleteDatabase(name) }
    }
}
