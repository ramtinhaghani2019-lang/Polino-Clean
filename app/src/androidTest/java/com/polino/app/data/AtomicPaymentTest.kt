package com.polino.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.polino.app.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AtomicPaymentTest {
    @Test
    fun concurrentStalePaymentsAndRollbackPreserveRealRoomRows() = runBlocking {
        assertTrue(BuildConfig.DEBUG)
        assertTrue("Only disposable Android emulators are allowed", android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val first = TransactionRepository(context)
        val second = TransactionRepository(context)
        // Do not operate on a real or pre-populated wallet.
        assertTrue("Fresh disposable emulator required", first.getAll().isEmpty())
        assertTrue(first.getDebts().isEmpty())
        assertTrue(first.getInstallments().isEmpty())

        val unrelated = MoneyTransaction("fixture-unrelated", "unrelated", 900L, true, "سایر", 101L)
        first.upsert(unrelated)
        first.upsertAccount(AccountEntity("fixture-account", "Fixture"))
        val debt = DebtEntity("fixture-debt", "fixture-person", 700L, true, accountId = "fixture-account")
        val installment = InstallmentEntity("fixture-installment", "fixture-loan", 1200L, 3,
            installmentAmount = 400L, accountId = "fixture-account")
        first.addDebt(debt)
        first.addInstallment(installment)

        suspend fun race(action1: suspend () -> PaymentResult, action2: suspend () -> PaymentResult): List<PaymentResult> =
            coroutineScope {
                val start = CompletableDeferred<Unit>()
                val a = async(Dispatchers.IO) { start.await(); action1() }
                val b = async(Dispatchers.IO) { start.await(); action2() }
                start.complete(Unit)
                listOf(a.await(), b.await())
            }

        assertEquals(setOf(PaymentResult.APPLIED, PaymentResult.STALE),
            race({ first.settleDebt(debt) }, { second.settleDebt(debt) }).toSet())
        assertEquals(PaymentResult.STALE, first.settleDebt(debt))
        assertTrue(first.getDebts().single { it.id == debt.id }.settled)

        assertEquals(setOf(PaymentResult.APPLIED, PaymentResult.STALE),
            race({ first.payInstallment(installment) }, { second.payInstallment(installment) }).toSet())
        assertEquals(PaymentResult.STALE, first.payInstallment(installment))
        val current = first.getInstallments().single { it.id == installment.id }
        assertEquals(1, current.paidCount)
        assertEquals(PaymentResult.APPLIED, second.payInstallment(current))
        val afterSecond = first.getInstallments().single { it.id == installment.id }
        assertEquals(2, afterSecond.paidCount)
        assertEquals(PaymentResult.APPLIED, first.payInstallment(afterSecond))
        assertEquals(PaymentResult.STALE, second.payInstallment(first.getInstallments().single { it.id == installment.id }))
        assertEquals(3, first.getInstallments().single { it.id == installment.id }.paidCount)

        // Deleted and changed rows must never be recreated or paid using stale amounts.
        val removedDebt = debt.copy(id = "fixture-removed", settled = false)
        first.addDebt(removedDebt)
        first.deleteDebt(removedDebt.id)
        assertEquals(PaymentResult.MISSING, first.settleDebt(removedDebt))
        assertFalse(first.getDebts().any { it.id == removedDebt.id })
        val changed = installment.copy(id = "fixture-changed")
        first.addInstallment(changed)
        first.addInstallment(changed.copy(installmentAmount = 500L))
        assertEquals(PaymentResult.STALE, second.payInstallment(changed))
        assertEquals(0, first.getInstallments().single { it.id == changed.id }.paidCount)
        first.deleteInstallment(changed.id)
        assertEquals(PaymentResult.MISSING, second.payInstallment(changed))

        val payable = debt.copy(id = "fixture-payable", isReceivable = false, amount = 300L, personName = "fixture-payable")
        first.addDebt(payable)
        assertEquals(PaymentResult.APPLIED, second.settleDebt(payable))

        val rollbackDebt = debt.copy(id = "fixture-rollback-debt", personName = "fixture-rollback", settled = false)
        val rollbackInstallment = installment.copy(id = "fixture-rollback-installment", title = "fixture-rollback")
        first.addDebt(rollbackDebt)
        first.addInstallment(rollbackInstallment)
        // Real SQL trigger causes the SECOND write to fail. No production hooks or mocks.
        val control = Room.databaseBuilder(context, PolinoDatabase::class.java, "polino_db").build()
        withContext(Dispatchers.IO) {
            control.openHelper.writableDatabase.execSQL("""
                CREATE TRIGGER fixture_fail_payment BEFORE INSERT ON transactions
                WHEN NEW.title IN ('قسط: fixture-rollback', 'تسویه: fixture-rollback')
                BEGIN SELECT RAISE(ABORT, 'fixture_abort'); END
            """.trimIndent())
        }
        try {
            val debtError = runCatching { first.settleDebt(rollbackDebt) }.exceptionOrNull()
            val installmentError = runCatching { second.payInstallment(rollbackInstallment) }.exceptionOrNull()
            fun expectedAbort(error: Throwable?): Boolean =
                generateSequence(error) { it.cause }.any { it.message?.contains("fixture_abort") == true }
            assertTrue("Must be deterministic ledger insert failure", expectedAbort(debtError))
            assertTrue("Must be deterministic ledger insert failure", expectedAbort(installmentError))
            assertEquals(rollbackDebt, first.getDebts().single { it.id == rollbackDebt.id })
            assertEquals(rollbackInstallment, first.getInstallments().single { it.id == rollbackInstallment.id })
            assertFalse(first.getAll().any { it.title.endsWith("fixture-rollback") })
        } finally {
            withContext(Dispatchers.IO) {
                control.openHelper.writableDatabase.execSQL("DROP TRIGGER fixture_fail_payment")
                control.close()
            }
        }

        val rows = first.getAll()
        assertEquals(unrelated, rows.single { it.id == unrelated.id })
        val receipt = rows.single { it.title == "تسویه: fixture-person" }
        assertEquals(700L, receipt.amount)
        assertTrue(receipt.income)
        assertEquals("fixture-account", receipt.accountId)
        val outflow = rows.single { it.title == "تسویه: fixture-payable" }
        assertEquals(300L, outflow.amount)
        assertFalse(outflow.income)
        val payments = rows.filter { it.title == "قسط: fixture-loan" }
        assertEquals(3, payments.size)
        assertTrue(payments.all { it.amount == 400L && !it.income && it.accountId == "fixture-account" })
        assertEquals(6, rows.size)
    }
}
