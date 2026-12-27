package com.polino.app.data

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import com.polino.app.BuildConfig
import com.polino.app.MainActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class PaymentUiTest {
    @get:Rule val composeRule = createEmptyComposeRule()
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

        fun requireText(label: String) {
            try {
                composeRule.waitUntil(10000) {
                    composeRule.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty()
                }
            } catch (e: Throwable) {
                val tree = java.io.ByteArrayOutputStream()
                device.dumpWindowHierarchy(tree)
                android.util.Log.e("PolinoPaymentUi", "Missing screen label: $label\n" + tree.toString("UTF-8"))
                throw e
            }
        }

        fun tap(label: String) {
            val matcher = hasText(label) and hasClickAction()
            composeRule.waitForIdle()
            if (composeRule.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()) {
                // Use the real Compose lazy-list semantics to reveal the clickable control.
                val count = composeRule.onAllNodes(hasScrollAction()).fetchSemanticsNodes().size
                for (i in count - 1 downTo 0) {
                    try {
                        composeRule.onAllNodes(hasScrollAction())[i].performScrollToNode(matcher)
                    } catch (_: AssertionError) {
                        // A different list may own the requested row.
                    } catch (_: IllegalStateException) {
                        // Overlay or layout changed; inspect remaining scroll containers.
                    }
                    if (composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()) break
                }
            }
            try {
                composeRule.onNode(matcher).assertExists().performClick()
            } catch (e: AssertionError) {
                composeRule.onRoot(useUnmergedTree = true).printToLog("PolinoPaymentUi")
                throw e
            }
            composeRule.waitForIdle()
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
            requireText("مدیریت مالی")
            tap("طلب و بدهی")
            requireText("طلب از دیگران")
            tap("تسویه")
            awaitState("debt settlement") {
                repository.getDebts().single { it.id == debt.id }.settled
            }
            requireText("تسویه شد")
            requireText("تسویه و تراکنش ثبت شد.")
            tap("بازگشت")
            requireText("مدیریت مالی")
            tap("اقساط")
            tap("پرداخت قسط")
            awaitState("installment payment") {
                repository.getInstallments().single { it.id == installment.id }.paidCount == 1
            }
            requireText("تمام شد")
            requireText("قسط و تراکنش هزینه ثبت شد.")
        }
        val rows = repository.getAll()
        assertEquals(2, rows.size)
        assertTrue(rows.single { it.title == "تسویه: fixture-ui-person" }.income)
        val payment = rows.single { it.title == "قسط: fixture-ui-loan" }
        assertEquals(200L, payment.amount)
        assertFalse(payment.income)
    }
}
