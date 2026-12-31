package com.polino.app.data

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.polino.app.BuildConfig
import com.polino.app.dashboard.JalaliDate
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Fresh disposable primary+budget DB, no real SMS, permissions, or user records. */
@RunWith(AndroidJUnit4::class)
class AccountSmsSenderLinkSafetyAndroidTest {
    @Test fun physicalSenderLinkAndReviewedAccountDeleteAreAtomic(): Unit = runBlocking<Unit> {
        assertTrue("Disposable debug emulator required",BuildConfig.DEBUG&&android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        val context=ApplicationProvider.getApplicationContext<Context>()
        val fixture=Room.databaseBuilder(context,PolinoDatabase::class.java,"polino_db").build()
        // Each repository constructs its own Room handle. Neither writer is a fake DAO.
        val linker=TransactionRepository(context)
        val deleter=TransactionRepository(context)
        val observer=TransactionRepository(context)
        val budgets=BudgetRepository(context)
        val keeper=AccountEntity("fixture-link-keeper","Fixture keeper")
        val category=CategoryEntity("Fixture sender expense",false)
        val stamp=System.currentTimeMillis()
        val sentinel=TransactionEntity("fixture-link-ledger","Fixture untouched ledger",88L,false,category.name,stamp,keeper.id,"keep raw","keep store")
        val stableLink=AccountSmsSenderEntity(keeper.id,"FIXTURE-UNRELATED")
        val sender="FIXTURE-LINK"
        val trigger="fixture_sender_link_late_abort"
        suspend fun snapshot()=observer.captureManualBackupV4(budgets)
        fun validate(data:CompleteBackupV4) {
            assertTrue("No orphan links",data.legacy.primary.accountSmsSenders.all { l ->
                data.legacy.primary.accounts.any{it.id==l.accountId}
            })
            assertTrue("Valid synthetic V4",validateStandaloneV4(data).valid)
            val encoded=encodeCompleteBackupV4(data)
            assertTrue(encoded is CompleteV3Result.Accepted)
            assertEquals(CompleteV3Result.Accepted(data),decodeCompleteBackupV4((encoded as CompleteV3Result.Accepted<String>).value))
        }
        fun withAccount(data:CompleteBackupV4,account:AccountEntity)=data.copy(legacy=data.legacy.copy(primary=data.legacy.primary.copy(
            accounts=(data.legacy.primary.accounts+account).sortedBy{it.id})))
        fun withLink(data:CompleteBackupV4,link:AccountSmsSenderEntity)=data.copy(legacy=data.legacy.copy(primary=data.legacy.primary.copy(
            accountSmsSenders=(data.legacy.primary.accountSmsSenders+link).sortedWith(compareBy({it.accountId},{it.sender})))))
        suspend fun expect(expected:CompleteBackupV4) {
            val actual=snapshot();validate(actual);assertEquals("Exact complete unrelated V4",expected,actual)
            assertEquals(encodeCompleteBackupV4(expected),encodeCompleteBackupV4(actual))
        }
        suspend fun ready(account:AccountEntity):AccountDeletionDecision {
            val result=deleter.reviewAccountDeletion(account)
            assertEquals(AccountDeletionStatus.READY,result.status)
            assertEquals(false,result.dependencies?.hasAny)
            return result
        }
        suspend fun cleanup(account:AccountEntity) {
            // Only our exactly named fixture link and reviewed-empty account.
            linker.removeAccountSmsSender(account.id,sender)
            assertEquals(AccountDeletionStatus.DELETED,deleter.deleteReviewedAccount(ready(account)).status)
        }
        try {
            assertTrue("Fresh synthetic primary required",CompleteBackupV3(snapshotPrimaryV3(fixture),emptyList()).tableCounts().values.all{it==0})
            assertTrue(fixture.smsProvenanceDao().all().isEmpty());assertTrue(budgets.getAllBudgets().isEmpty())
            fixture.withTransaction {
                fixture.accountDao().upsert(keeper);fixture.categoryDao().upsert(category)
                fixture.transactionDao().insertPayment(sentinel)
                fixture.accountSmsSenderDao().upsert(stableLink)
                fixture.smsProvenanceDao().insert(listOf(
                    SmsProvenanceEntity("fixture_sender_link",1L,stamp,stamp,"a".repeat(64),"RECORDED",sentinel.id),
                    SmsProvenanceEntity("fixture_sender_link",2L,stamp+1000L,null,"b".repeat(64),"DISMISSED",null)
                ))
            }
            budgets.setBudget(JalaliDate.currentJalaliYearMonth(),category.name,4321L)
            val baseline=snapshot();validate(baseline)
            assertFalse(linker.addAccountSmsSender("fixture-link-missing",sender))
            assertFalse(linker.addAccountSmsSender(keeper.id," \t "))
            expect(baseline)
            val a=AccountEntity("fixture-link-delete-first","Fixture delete first")
            fixture.accountDao().upsert(a);expect(withAccount(baseline,a))
            assertEquals(AccountDeletionStatus.DELETED,deleter.deleteReviewedAccount(ready(a)).status)
            assertFalse(linker.addAccountSmsSender(a.id,sender));expect(baseline)
            val b=AccountEntity("fixture-link-link-first","Fixture link first")
            fixture.accountDao().upsert(b)
            val beforeB=withAccount(baseline,b);expect(beforeB)
            val reviewB=ready(b)
            assertTrue(linker.addAccountSmsSender(b.id,"  $sender  "))
            val linkedB=withLink(beforeB,AccountSmsSenderEntity(b.id,sender));expect(linkedB)
            assertTrue("Existing exact link stays idempotent success",linker.addAccountSmsSender(b.id,sender));expect(linkedB)
            val blocked=deleter.deleteReviewedAccount(reviewB)
            assertEquals(AccountDeletionStatus.BLOCKED_DEPENDENCIES,blocked.status)
            assertEquals(1L,blocked.dependencies?.smsSenders)
            expect(linkedB);cleanup(b);expect(baseline)
            val lateFailure=AccountEntity("fixture-link-fail","Fixture late failure")
            fixture.accountDao().upsert(lateFailure);val beforeFail=withAccount(baseline,lateFailure);expect(beforeFail)
            fixture.openHelper.writableDatabase.execSQL("CREATE TRIGGER $trigger AFTER INSERT ON account_sms_senders WHEN NEW.accountId='${lateFailure.id}' AND NEW.sender='$sender' BEGIN UPDATE transactions SET note='late synthetic mutation' WHERE id='${sentinel.id}'; SELECT RAISE(ABORT,'synthetic sender link late failure'); END")
            try {
                try {
                    linker.addAccountSmsSender(lateFailure.id,sender)
                    fail("Storage failure must propagate, not be reported as a missing account")
                } catch(e:CancellationException) {throw e}
                catch(_:Exception) {expect(beforeFail)}
            }
            finally {fixture.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS $trigger")}
            assertEquals(AccountDeletionStatus.DELETED,deleter.deleteReviewedAccount(ready(lateFailure)).status);expect(baseline)

            // Cancellation before the transaction begins must be propagated, not false success/failure.
            // This does not claim cancellation while an INSERT is in flight.
            val cancelled=AccountEntity("fixture-link-cancel","Fixture cancel before transaction")
            fixture.accountDao().upsert(cancelled);val beforeCancel=withAccount(baseline,cancelled);expect(beforeCancel)
            val observedCancellation=CompletableDeferred<Boolean>()
            val cancelledWriter=launch(Dispatchers.IO) {
                currentCoroutineContext().cancel()
                try {
                    linker.addAccountSmsSender(cancelled.id,sender)
                    observedCancellation.complete(false)
                } catch(e:CancellationException) {
                    observedCancellation.complete(true);throw e
                }
            }
            cancelledWriter.join()
            assertTrue("Active cancellation must propagate",withTimeout(10_000){observedCancellation.await()})
            expect(beforeCancel)
            assertEquals(AccountDeletionStatus.DELETED,deleter.deleteReviewedAccount(ready(cancelled)).status);expect(baseline)

            var deleteWins=0;var linkWins=0
            repeat(8){index->
                val race=AccountEntity("fixture-link-race-$index","Fixture race $index")
                fixture.accountDao().upsert(race)
                val beforeRace=withAccount(baseline,race);expect(beforeRace)
                val review=ready(race)
                val start=CompletableDeferred<Unit>()
                val linkReady=CompletableDeferred<Unit>();val deleteReady=CompletableDeferred<Unit>()
                val link=async(Dispatchers.IO){linkReady.complete(Unit);start.await();linker.addAccountSmsSender(race.id,sender)}
                val deletion=async(Dispatchers.IO){deleteReady.complete(Unit);start.await();deleter.deleteReviewedAccount(review)}
                withTimeout(10_000){linkReady.await();deleteReady.await()};start.complete(Unit)
                val linked=link.await();val removed=deletion.await()
                if(removed.status==AccountDeletionStatus.DELETED) {
                    assertFalse("Delete winner cannot leave a sender orphan",linked)
                    expect(baseline);deleteWins++
                } else {
                    assertEquals(AccountDeletionStatus.BLOCKED_DEPENDENCIES,removed.status)
                    assertTrue("Link winner must be committed",linked)
                    assertEquals(1L,removed.dependencies?.smsSenders)
                    expect(withLink(beforeRace,AccountSmsSenderEntity(race.id,sender)));linkWins++
                    cleanup(race);expect(baseline)
                }
            }
            assertEquals(8,deleteWins+linkWins)
            android.util.Log.i("PolinoSenderLinkFixture","physical actual repository race deleteWins=$deleteWins linkWins=$linkWins; deterministic both order controls; blank/missing/duplicate/late rollback/cancel exact unrelated V4")
        } finally {
            fixture.close()
            linker.closeReceiverRepository();deleter.closeReceiverRepository();observer.closeReceiverRepository()
        }
    }
}
