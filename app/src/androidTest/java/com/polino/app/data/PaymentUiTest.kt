package com.polino.app.data

import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.polino.app.BuildConfig
import com.polino.app.MainActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PaymentUiTest {
    @Test
    fun realManagementButtonsWriteOneLedgerEntryEach() = runBlocking {
        assertTrue(BuildConfig.DEBUG)
        assertTrue("Only disposable Android emulators are allowed", android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = TransactionRepository(context)
        assertTrue("Fresh disposable emulator required", repository.getAll().isEmpty())
        assertTrue(repository.getDebts().isEmpty())
        assertTrue(repository.getInstallments().isEmpty())
        repository.upsertAccount(AccountEntity("main", "Fixture"))
        val debt = DebtEntity("fixture-ui-debt", "fixture-ui-person", 600L, true)
        val installment = InstallmentEntity("fixture-ui-installment", "fixture-ui-loan", 200L, 1, installmentAmount = 200L)
        repository.addDebt(debt)
        repository.addInstallment(installment)
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

        fun tap(label: String) {
            // Search visible label and scroll the Compose list if necessary.
            repeat(8) {
                val found = device.wait(Until.findObject(By.text(label)), 1600)
                if (found != null) {
                    found.click()
                    device.waitForIdle()
                    return
                }
                device.swipe(device.displayWidth / 2, device.displayHeight * 3 / 4,
                    device.displayWidth / 2, device.displayHeight / 3, 18)
            }
            fail("Visible control not found: $label")
        }

        suspend fun awaitState(description: String, condition: suspend () -> Boolean) {
            repeat(60) {
                if (condition()) return
                delay(250)
            }
            fail("Timeout waiting for $description")
        }

        ActivityScenario.launch(MainActivity::class.java).use {
            awaitState("dashboard startup") {
                context.getSharedPreferences("polino_finance_v1", Context.MODE_PRIVATE)
                    .getBoolean("sms_pattern_seeds_v1", false)
            }
            // Only dismiss an Android permission prompt if one is actually displayed on this CI device.
            listOf("com.android.permissioncontroller", "com.google.android.permissioncontroller", "com.android.packageinstaller").forEach { pkg ->
                device.findObject(By.res(pkg, "permission_deny_button"))?.click()
            }
            tap("مدیریت")
            tap("طلب و بدهی")
            tap("تسویه")
            awaitState("debt settlement") {
                repository.getDebts().single { it.id == debt.id }.settled
            }
            assertNotNull("Settled state is visible", device.wait(Until.findObject(By.text("تسویه شد")), 5000))
            tap("بازگشت")
            tap("اقساط")
            tap("پرداخت قسط")
            awaitState("installment payment") {
                repository.getInstallments().single { it.id == installment.id }.paidCount == 1
            }
            assertNotNull("Paid state is visible", device.wait(Until.findObject(By.text("تمام شد")), 5000))
        }
        val rows = repository.getAll()
        assertEquals(2, rows.size)
        assertTrue(rows.single { it.title == "تسویه: fixture-ui-person" }.income)
        val payment = rows.single { it.title == "قسط: fixture-ui-loan" }
        assertEquals(200L, payment.amount)
        assertFalse(payment.income)
    }
}
