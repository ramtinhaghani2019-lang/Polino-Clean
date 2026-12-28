package com.polino.app.data

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.semantics.SemanticsActions
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import com.polino.app.BuildConfig
import com.polino.app.MainActivity
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ManualEntrySafetyAndroidTest {
    @get:Rule val composeRule = createEmptyComposeRule()

    @Test fun actualQuickEntryRejectsUnselectedAndStaleReferencesAndRapidDoubleSave() = runBlocking {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        assertTrue(BuildConfig.DEBUG && android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        val repository = TransactionRepository(ctx)
        assertTrue("Fresh disposable emulator required",repository.getAll().isEmpty())
        val account = "fixture-entry-account"
        val reserve = "fixture-entry-reserve"
        val category = "Fixture entry expense"
        repository.upsertAccount(AccountEntity(account,"Fixture Entry Account"))
        repository.upsertAccount(AccountEntity(reserve,"Fixture Reserve Account"))
        assertTrue(repository.addCategory(category,false))
        val db = Room.databaseBuilder(ctx,PolinoDatabase::class.java,"polino_db").build()
        val device=UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val defects = mutableListOf<String>()
        fun marker(stage:String) { android.util.Log.i("PolinoManualEntryFixture",stage) }
        fun diagnostics(label: String): String {
            val tree=runCatching {
                val roots=composeRule.onAllNodes(isRoot(),useUnmergedTree=true)
                (0 until roots.fetchSemanticsNodes().size).joinToString("\n"){roots[it].printToString(20)}
            }.getOrDefault("Compose roots unavailable")
            val hierarchy=runCatching {
                val out=ByteArrayOutputStream()
                device.dumpWindowHierarchy(out)
                out.toString("UTF-8").take(24000)
            }.getOrDefault("Device hierarchy unavailable")
            return "Missing or inaccessible actual control: $label\n$tree\n$hierarchy"
        }
        fun locate(matcher: SemanticsMatcher, label: String): SemanticsNodeInteraction {
            try {
                composeRule.waitForIdle()
                if(composeRule.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()) {
                    val n=composeRule.onAllNodes(hasScrollAction()).fetchSemanticsNodes().size
                    for(i in n-1 downTo 0) {
                        try{composeRule.onAllNodes(hasScrollAction())[i].performScrollToNode(matcher)}
                        catch(_:AssertionError){}catch(_:IllegalStateException){}
                        if(composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty())break
                    }
                }
                composeRule.waitUntil(15000){composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()}
                val node=composeRule.onNode(matcher).assertExists()
                try{node.performScrollTo()}catch(_:AssertionError){}catch(_:IllegalStateException){}
                return node.assertIsDisplayed()
            } catch(e:Throwable){throw AssertionError(diagnostics(label),e)}
        }
        fun requireText(label:String,substring:Boolean=false) {
            locate(hasText(label,substring=substring),label)
        }
        fun button(label:String)=locate(hasText(label) and hasClickAction(),label)
        fun tap(label:String){
            marker("tap locate: $label")
            val control=button(label)
            marker("tap click: $label")
            control.performClick()
            marker("tap wait idle: $label")
            composeRule.waitForIdle()
            marker("tap complete: $label")
        }

        val save = "ثبت و ذخیره تراکنش ✓"
        val sheetTitle = "ثبت سریع تراکنش"
        fun tapDesc(label:String) {
            locate(hasContentDescription(label) and hasClickAction(),label).performClick()
            composeRule.waitForIdle()
        }
        fun open() {
            tapDesc("افزودن تراکنش")
            requireText(sheetTitle)
            tap("۱")
            tap(category)
        }
        fun sheetVisible() = composeRule.onAllNodes(hasText(save) and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        fun awaitDismiss() = composeRule.waitUntil(20000) { !sheetVisible() }
        suspend fun awaitObservation(label:String, start:Int, error:String):List<MoneyTransaction> {
            // Terminal observation is actual durable rows or actual displayed validation.
            // No timed action or delay to provoke a race.
            withTimeout(20000) {
                while(true) {
                    val rows=repository.getAll()
                    if(rows.size>start || composeRule.onAllNodes(hasText(error)).fetchSemanticsNodes().isNotEmpty()) break
                    delay(100)
                }
            }
            val rows=repository.getAll()
            marker("$label count=${rows.size-start} refs=${rows.map{it.accountId+":"+it.category}}")
            return rows
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                withTimeout(20000) {
                    while(!ctx.getSharedPreferences("polino_finance_v1",Context.MODE_PRIVATE)
                            .getBoolean("sms_pattern_seeds_v1",false)) delay(100)
                }
                listOf("com.android.permissioncontroller","com.google.android.permissioncontroller","com.android.packageinstaller").forEach{pkg->
                    device.findObject(By.res(pkg,"permission_deny_button"))?.click()
                }
                // Case 1: no explicit account, and no main exists.
                open()
                tap(save)
                val missing=awaitObservation("unselected",0,"حساب را انتخاب کنید.")
                if(missing.isNotEmpty()) {
                    defects += "Unselected account produced ${missing.map{it.accountId}}"
                    awaitDismiss()
                    open()
                } else {
                    requireText("حساب را انتخاب کنید.")
                    button(save).assertIsDisplayed()
                }
                // Case 2: choose a real account, then remove it through a separate physical handle.
                tap("Fixture Entry Account")
                db.accountDao().deleteById(account)
                val beforeStale=repository.getAll().size
                tap(save)
                val stale=awaitObservation("deleted account",beforeStale,"حساب انتخاب‌شده دیگر معتبر نیست.")
                if(stale.size!=beforeStale) {
                    defects += "Deleted account produced ${stale.filter{it.accountId==account}.size} ledger row(s)"
                    awaitDismiss()
                    open()
                } else {
                    requireText("حساب انتخاب‌شده دیگر معتبر نیست.")
                    button(save).assertIsDisplayed()
                }
                // Case 3: valid existing account and category; two actual OnClick events in one frame,
                // before any recomposition or coroutine dispatch can disable the control.
                tap("Fixture Reserve Account")
                val beforeRapid=repository.getAll().size
                val click=button(save).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
                composeRule.runOnIdle {
                    assertTrue(click())
                    assertTrue(click())
                }
                awaitDismiss()
                val rapid=repository.getAll()
                val valid=rapid.filter{it.accountId==reserve}
                marker("rapid two actual events added=${rapid.size-beforeRapid} valid=${valid.size}")
                if(rapid.size-beforeRapid!=1 || valid.size!=1 ||
                    valid.singleOrNull()?.amount!=1L || valid.singleOrNull()?.category!=category) {
                    defects += "Rapid two events produced ${rapid.size-beforeRapid} rows"
                }
                // Case 4: a previously selected category is removed before the tap.
                open()
                tap("Fixture Reserve Account")
                db.categoryDao().deleteByName(category)
                val beforeCategory=repository.getAll().size
                tap(save)
                val deletedCategory=awaitObservation("deleted category",beforeCategory,"دسته انتخاب‌شده دیگر معتبر نیست.")
                if(deletedCategory.size!=beforeCategory) {
                    defects += "Deleted category produced a ledger row"
                    awaitDismiss()
                } else {
                    requireText("دسته انتخاب‌شده دیگر معتبر نیست.")
                    button(save).assertIsDisplayed()
                }
                assertTrue(defects.joinToString("; "),defects.isEmpty())
            }
        } finally { db.close(); repository.closeReceiverRepository() }
    }
}
