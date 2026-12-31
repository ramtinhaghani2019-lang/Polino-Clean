package com.polino.app.data

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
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
import java.time.Instant
import java.time.ZoneId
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
        val staleAccount = "fixture-entry-stale-deletion"
        val category = "Fixture entry expense"
        val staleCategory = "Fixture stale expense"
        repository.upsertAccount(AccountEntity(account,"Fixture Entry Account"))
        repository.upsertAccount(AccountEntity(reserve,"Fixture Reserve Account"))
        repository.upsertAccount(AccountEntity(staleAccount,"Fixture Stale Account"))
        assertTrue(repository.addCategory(category,false))
        assertTrue(repository.addCategory(staleCategory,false))
        val db = Room.databaseBuilder(ctx,PolinoDatabase::class.java,"polino_db").build()
        val device=UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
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
            return "Missing or inaccessible actual control: $label\n"+tree.take(18000)+"\n"+hierarchy.take(10000)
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
                val revealEligible=label in setOf("ثبت و ذخیره تراکنش ✓",
                    "عنوان (اختیاری؛ خالی = نام دسته)", "توضیحات یا بابت (اختیاری)", "فروشگاه/مبدأ (اختیاری)")
                if(revealEligible && runCatching { node.assertIsDisplayed() }.isFailure) {
                    marker("exact composed clipped control $label bounds=${node.fetchSemanticsNode().boundsInRoot}; actual reveal")
                    // A real node may already be composed but clipped at a lazy viewport edge.
                    // Reacquire by exact matcher and explicitly reveal in an actual scroller.
                    val scrolls=composeRule.onAllNodes(hasScrollAction()).fetchSemanticsNodes().size
                    for(i in scrolls-1 downTo 0) {
                        try { composeRule.onAllNodes(hasScrollAction())[i].performScrollToNode(matcher) }
                        catch(_:AssertionError){}catch(_:IllegalStateException){}
                        val matches=composeRule.onAllNodes(matcher).fetchSemanticsNodes()
                        if(matches.size==1 && runCatching { composeRule.onNode(matcher).assertIsDisplayed() }.isSuccess) break
                    }
                }
                return composeRule.onNode(matcher).assertExists().assertIsDisplayed()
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
            composeRule.waitUntil(15000) { composeRule.onAllNodes(hasText(label) and hasClickAction() and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            control.assertIsEnabled().performClick()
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
        fun open(chooseCategory:Boolean=true) {
            tapDesc("افزودن تراکنش")
            requireText(sheetTitle)
            tap("۱")
            if(chooseCategory) tap(category)
        }
        val fields=listOf(
            "عنوان (اختیاری؛ خالی = نام دسته)" to "Fixture manual title",
            "توضیحات یا بابت (اختیاری)" to "Fixture manual note",
            "فروشگاه/مبدأ (اختیاری)" to "Fixture manual store"
        )
        fun exactField(label:String,value:String,edit:Boolean) {
            val matcher=hasText(label) and hasSetTextAction()
            val node=locate(matcher,label)
            if(edit) node.performTextReplacement(value)
            composeRule.waitUntil(15000) {
                val nodes=composeRule.onAllNodes(matcher).fetchSemanticsNodes()
                nodes.size==1 && nodes.single().config.getOrNull(SemanticsProperties.EditableText)?.text==value
            }
        }
        fun visibleKeyboardPackage(): String? =
            listOf("com.google.android.inputmethod.latin","com.android.inputmethod.latin").firstOrNull { pkg ->
                device.findObjects(By.pkg(pkg)).any { node ->
                    val bounds=node.visibleBounds
                    bounds.width()>0 && bounds.height()>0
                }
            }
        fun hideKeyboardIfVisible(waitForAppearance:Boolean=false):Boolean {
            if(waitForAppearance && visibleKeyboardPackage()==null) {
                // A real SetText may asynchronously show the IME after its text
                // semantics have already updated. Observe its window, not a sleep.
                try { composeRule.waitUntil(5000) { visibleKeyboardPackage()!=null } }
                catch(_:ComposeTimeoutException) { marker("no actual IME during bounded appearance check") }
            }
            val keyboard=visibleKeyboardPackage()
            if(keyboard!=null) {
                marker("observed actual IME $keyboard; one Back")
                val injected=device.pressKeyCode(android.view.KeyEvent.KEYCODE_BACK)
                marker("single KEYCODE_BACK injection reported=$injected")
                composeRule.waitUntil(10000) { visibleKeyboardPackage()==null }
                marker("actual IME absent after Back")
                assertTrue("Actual KEYCODE_BACK injection was not successful",injected)
            }
            composeRule.waitForIdle()
            return keyboard!=null
        }
        fun verifyDetails() {
            fields.forEach { (label,value)->exactField(label,value,false) }
            assertNull("IME reappeared without a new edit",visibleKeyboardPackage())
            // The input sheet and exact displayed save stay present after an IME dismissal.
            button(save).assertIsDisplayed()
        }
        fun setDetails() {
            tap("اطلاعات تکمیلی (تاریخ، بابت، فروشگاه)")
            fields.forEach { (label,value)->
                exactField(label,value,true)
                marker("exact optional edit completed: $label")
                // A new edit may open a distinct actual keyboard. Reveal the
                // next field only after that observed keyboard is absent.
                var dismissed=hideKeyboardIfVisible(waitForAppearance=true)
                if(!dismissed && visibleKeyboardPackage()!=null)
                    dismissed=hideKeyboardIfVisible()
                exactField(label,value,false)
                if(visibleKeyboardPackage()!=null) {
                    assertFalse("IME reappeared after one actual Back for this edit",dismissed)
                    // Initial absence was not a dismissal. A delayed actual IME
                    // can be handled once, then the exact field is rechecked.
                    marker("late actual IME observed before any Back for this edit")
                    hideKeyboardIfVisible()
                    exactField(label,value,false)
                }
                assertNull("IME remains or reappeared after exact edit verification",visibleKeyboardPackage())
            }
            verifyDetails()
        }
        fun currentReparentedCategoryChip(): SemanticsNodeInteraction {
            // Navigate the actual refreshed group first, not an arbitrary scroll
            // container (the underlying Home screen also contains a LazyColumn).
            val parentLabel="Fixture parent expense"
            requireText(parentLabel)
            val matcher=hasText(category) and hasClickAction()
            assertEquals("Unique current category chip",1,composeRule.onAllNodes(matcher).fetchSemanticsNodes().size)
            val chip=composeRule.onNode(matcher).assertExists()
            if(runCatching { chip.assertIsDisplayed() }.isFailure) {
                val group = SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and
                    hasAnyDescendant(hasText(parentLabel))
                val groups=composeRule.onAllNodes(group,useUnmergedTree=true).fetchSemanticsNodes()
                assertEquals("Unique actual horizontal parent group",1,groups.size)
                val row=composeRule.onNode(group,useUnmergedTree=true).assertExists().assertIsDisplayed()
                marker("actual refreshed parent group visible; bounded horizontal child reveal")
                row.performScrollToNode(hasText(category))
                composeRule.waitForIdle()
            }
            return composeRule.onNode(matcher).assertExists().assertIsDisplayed()
        }
        fun sheetVisible() = composeRule.onAllNodes(hasText(save) or hasText("در حال ذخیره…")).fetchSemanticsNodes().isNotEmpty()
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
        fun assertExactNewRow(row:MoneyTransaction,expectedAccount:String,expectedCategory:String) {
            assertTrue(row.id.isNotBlank())
            assertEquals(1L,row.amount)
            assertFalse(row.income)
            assertEquals(expectedAccount,row.accountId)
            assertEquals(expectedCategory,row.category)
            assertEquals("Fixture manual title",row.title)
            assertEquals("Fixture manual note",row.note)
            assertEquals("Fixture manual store",row.store)
            assertTrue(row.dateMillis>0L)
        }
        suspend fun awaitOneNew(label:String,before:List<MoneyTransaction>,expectedAccount:String,expectedCategory:String): MoneyTransaction {
            withTimeout(20000) { while(repository.getAll().size<=before.size) delay(100) }
            awaitDismiss()
            val after=repository.getAll()
            assertEquals("$label expected exactly one new row",before.size+1,after.size)
            assertTrue("$label previous physical rows unchanged",before.all{it in after})
            val row=after.single{ candidate -> before.none{it.id==candidate.id} }
            assertExactNewRow(row,expectedAccount,expectedCategory)
            marker("$label added=1 valid=1 exact reviewed fields")
            return row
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
                // Case 1: the original missing-main regression. No implicit account choice.
                val entryZone = ZoneId.systemDefault()
                val firstEntryStart = System.currentTimeMillis()
                open()
                val firstEntryEnd = System.currentTimeMillis()
                val initialDay = Instant.ofEpochMilli(firstEntryStart).atZone(entryZone).toLocalDate()
                assertEquals("Fixture must not straddle a local midnight",initialDay,
                    Instant.ofEpochMilli(firstEntryEnd).atZone(entryZone).toLocalDate())
                val calendar = ManualCalendarActualControls(ctx.resources.configuration.locales[0], ::locate) { composeRule.waitForIdle() }
                tap(save)
                assertEquals(0,awaitObservation("unselected",0,"حساب را انتخاب کنید.").size)
                requireText("حساب را انتخاب کنید.")
                button(save).assertIsDisplayed()

                // Case 2a: changed account under the same ID. The first stale
                // write rejects and preserves exact optional fields; observing the
                // new label is not an explicit review. Second Save still rejects.
                setDetails()
                tap("Fixture Entry Account")
                val reviewedAccount=db.accountDao().getAll().single{it.id==account}
                db.accountDao().upsert(reviewedAccount.copy(name="Fixture Renamed Account"))
                val beforeRename=repository.getAll()
                tap(save)
                assertEquals(beforeRename,awaitObservation("renamed account stale",beforeRename.size,"حساب انتخاب‌شده دیگر معتبر نیست."))
                requireText("حساب انتخاب‌شده دیگر معتبر نیست.")
                verifyDetails()
                requireText("Fixture Renamed Account")
                assertTrue("Obsolete account label must not remain an actionable current choice",
                    composeRule.onAllNodes(hasText("Fixture Entry Account") and hasClickAction()).fetchSemanticsNodes().isEmpty())
                marker("same-ID rename refreshed; obsolete label absent; attempt without reselect")
                tap(save)
                assertEquals("Same-ID account rename requires explicit reselection",beforeRename,
                    awaitObservation("renamed account no reselect",beforeRename.size,"حساب را انتخاب کنید."))
                requireText("حساب را انتخاب کنید.")
                verifyDetails()
                // Revisit the live renamed control without selecting it. Do not
                // invoke a detached Compose Modifier callback as if it were user input.
                requireText("Fixture Renamed Account")
                assertTrue(composeRule.onAllNodes(hasText("Fixture Entry Account") and hasClickAction()).fetchSemanticsNodes().isEmpty())
                marker("live changed account inspected, no selection action")
                tap(save)
                assertEquals(beforeRename,awaitObservation("renamed account repeated save no reselect",beforeRename.size,"حساب را انتخاب کنید."))
                requireText("حساب را انتخاب کنید.")
                verifyDetails()
                // Explicit review of the new account label only; category retained.
                tap("Fixture Renamed Account")
                // The actual calendar opens from the optional quick-entry details.
                // Cancel a different day, reopen and confirm the original selected day.
                val dateLabel = "تاریخ تراکنش: ${JalaliDate.formatJalali(firstEntryStart)}"
                requireText(dateLabel)
                tap("تغییر تاریخ")
                calendar.assertSelected(initialDay)
                calendar.selectOther(ManualCalendarActualControls.otherDayInMonth(initialDay))
                calendar.finish(false)
                requireText(dateLabel)
                assertEquals(beforeRename,repository.getAll())
                tap("تغییر تاریخ")
                calendar.assertSelected(initialDay)
                calendar.finish(true)
                requireText(dateLabel)
                assertEquals(beforeRename,repository.getAll())
                assertEquals(entryZone,ZoneId.systemDefault())
                tap(save)
                val renamed=awaitOneNew("renamed account explicitly reselected",beforeRename,account,category)
                assertTrue("Same date confirmation must preserve the actual entry creation time interval",
                    renamed.dateMillis in firstEntryStart..firstEntryEnd)
                marker("actual quick-entry calendar cancel/reopen/same day; raw creation time retained")

                // Case 2b: keep the original deleted-account gate, using a distinct
                // disposable account so the valid previously saved row is not orphaned.
                val secondEntryStart=System.currentTimeMillis()
                open()
                val secondEntryEnd=System.currentTimeMillis()
                setDetails()
                // The expanded fields plus Save reveal can leave the actual account
                // chip below the viewport. Navigate through the real optional header,
                // select only the displayed account, and re-check every preserved raw value.
                tap("اطلاعات تکمیلی (تاریخ، بابت، فروشگاه)")
                marker("deleted-account case actual optional details collapsed")
                tap("Fixture Stale Account")
                tap("اطلاعات تکمیلی (تاریخ، بابت، فروشگاه)")
                marker("deleted-account case actual optional details reopened; verify exact preserved raw values")
                verifyDetails()
                db.accountDao().deleteById(staleAccount)
                val beforeStale=repository.getAll()
                tap(save)
                assertEquals(beforeStale,awaitObservation("deleted account",beforeStale.size,"حساب انتخاب‌شده دیگر معتبر نیست."))
                requireText("حساب انتخاب‌شده دیگر معتبر نیست.")
                verifyDetails()

                // Case 3: valid existing account and category; two actual OnClick events in one frame,
                // before any recomposition or coroutine dispatch can disable the control.
                tap("Fixture Reserve Account")
                val beforeRapid=repository.getAll()
                val secondDay=Instant.ofEpochMilli(secondEntryStart).atZone(entryZone).toLocalDate()
                assertEquals(secondDay,Instant.ofEpochMilli(secondEntryEnd).atZone(entryZone).toLocalDate())
                val pickedDay=ManualCalendarActualControls.otherDayInMonth(secondDay)
                val expectedPickedMillis=pickedDay.atStartOfDay(entryZone).toInstant().toEpochMilli()
                tap("تغییر تاریخ")
                calendar.assertSelected(secondDay)
                calendar.selectOther(pickedDay)
                calendar.finish(true)
                requireText("تاریخ تراکنش: ${JalaliDate.formatJalali(expectedPickedMillis)}")
                assertEquals(beforeRapid,repository.getAll())
                assertEquals(entryZone,ZoneId.systemDefault())
                val control=button(save)
                composeRule.waitUntil(15000) { composeRule.onAllNodes(hasText(save) and hasClickAction() and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
                val click=control.assertIsEnabled().fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
                composeRule.runOnIdle {
                    assertTrue(click())
                    assertTrue(click())
                }
                val rapid=awaitOneNew("rapid two actual events",beforeRapid,reserve,category)
                assertEquals("Actual selected local date must persist at its local start",expectedPickedMillis,rapid.dateMillis)
                marker("actual quick-entry explicit changed date persisted exact local start; rapid save gate retained")

                // Case 4a: no category chosen. Then same category key, compatible new parent.
                open(chooseCategory=false)
                tap("Fixture Reserve Account")
                val beforeUnselectedCategory=repository.getAll()
                tap(save)
                assertEquals(beforeUnselectedCategory,awaitObservation("unselected category",beforeUnselectedCategory.size,"دسته را انتخاب کنید."))
                requireText("دسته را انتخاب کنید.")
                tap(category)
                setDetails()
                val reviewedCategory=db.categoryDao().getAll().single{it.name==category}
                db.categoryDao().upsert(CategoryEntity("Fixture parent expense",false))
                db.categoryDao().upsert(reviewedCategory.copy(parentId="Fixture parent expense"))
                val beforeParentRows=repository.getAll()
                tap(save)
                assertEquals(beforeParentRows,awaitObservation("same-key category changed parent stale",beforeParentRows.size,"دسته انتخاب‌شده دیگر معتبر نیست."))
                requireText("دسته انتخاب‌شده دیگر معتبر نیست.")
                verifyDetails()
                tap("همه دسته‌ها")
                currentReparentedCategoryChip().assertIsNotSelected()
                marker("same-key category changed parent; actual new chip not selected; attempt without reselect")
                tap(save)
                assertEquals("Same-key category parent change requires explicit reselection",beforeParentRows,
                    awaitObservation("category parent no reselect",beforeParentRows.size,"دسته را انتخاب کنید."))
                requireText("دسته را انتخاب کنید.")
                verifyDetails()
                // The expanded details can push the child chip completely out of
                // the sheet viewport. Collapse through its real header only;
                // do not edit or reset a field, and verify them again after re-open.
                tap("اطلاعات تکمیلی (تاریخ، بابت، فروشگاه)")
                marker("actual optional details collapsed without editing")
                currentReparentedCategoryChip().assertIsNotSelected()
                marker("live changed category chip still not selected")
                tap(save)
                assertEquals(beforeParentRows,awaitObservation("category parent repeated save no reselect",beforeParentRows.size,"دسته را انتخاب کنید."))
                requireText("دسته را انتخاب کنید.")
                // Explicit review of the refreshed child only; account retained.
                val freshChild=currentReparentedCategoryChip().assertIsNotSelected()
                marker("fresh actual displayed reparented child click")
                freshChild.performClick()
                composeRule.waitUntil(10000) { composeRule.onAllNodes(hasText(category) and hasClickAction() and isSelected()).fetchSemanticsNodes().size==1 }
                currentReparentedCategoryChip().assertIsSelected()
                tap("اطلاعات تکمیلی (تاریخ، بابت، فروشگاه)")
                marker("actual optional details reopened; verify exact preserved raw values")
                verifyDetails()
                tap(save)
                val reparented=awaitOneNew("category parent explicitly reselected",beforeParentRows,reserve,category)

                // Case 4b: original physically deleted category gate, on a separate
                // fixture with no saved rows. Existing valid rows remain referentially valid.
                open(chooseCategory=false)
                tap("Fixture Reserve Account")
                tap("همه دسته‌ها")
                tap(staleCategory)
                db.categoryDao().deleteByName(staleCategory)
                val beforeCategory=repository.getAll()
                tap(save)
                assertEquals(beforeCategory,awaitObservation("deleted category",beforeCategory.size,"دسته انتخاب‌شده دیگر معتبر نیست."))
                requireText("دسته انتخاب‌شده دیگر معتبر نیست.")
                button(save).assertIsDisplayed()

                // Original keypad overflow test; no implicit account/category or rounded amount.
                tapDesc("بستن")
                open(chooseCategory=false)
                tapDesc("حذف رقم")
                repeat(19) { tap("۹") }
                requireText("9999999999999999999")
                val beforeOverflow=repository.getAll()
                tap(save)
                assertEquals(beforeOverflow,awaitObservation("overflow amount",beforeOverflow.size,"مبلغ مثبت و صحیح را وارد کنید."))
                requireText("مبلغ مثبت و صحیح را وارد کنید.")
                requireText("9999999999999999999")
                val finalRows=repository.getAll()
                assertEquals(3,finalRows.size)
                assertEquals(setOf(renamed,rapid,reparented),finalRows.toSet())
                val actualAccounts=db.accountDao().getAll().map{it.id}.toSet()
                val actualCategories=db.categoryDao().getAll().map{it.name}.toSet()
                assertTrue(finalRows.all{it.accountId in actualAccounts && it.category in actualCategories})
                assertFalse("main" in actualAccounts)
                assertFalse(staleAccount in actualAccounts)
                assertFalse(staleCategory in actualCategories)
                marker("exact three separately reviewed rows preserved; no orphan or duplicate")
            }
        } finally { db.close(); repository.closeReceiverRepository() }
    }

    @Test fun physicalReviewedEntryRejectsStaleAndConcurrentDuplicateWithoutOverwriting() = runBlocking {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        assertTrue(BuildConfig.DEBUG && android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        val name = "stage137a_manual_"+java.util.UUID.randomUUID()
        val db=Room.databaseBuilder(ctx,PolinoDatabase::class.java,name).build()
        val other=Room.databaseBuilder(ctx,PolinoDatabase::class.java,name).build()
        val account=AccountEntity("fixture-account","Fixture Account","Fixture bank")
        val category=CategoryEntity("Fixture expense",false)
        val incomeCategory=CategoryEntity("Fixture income",true)
        val fallback=CategoryEntity(FALLBACK_CATEGORY,false)
        val stamp=1762300000000L
        val sentinel=TransactionEntity("fixture-sentinel","existing",42,false,category.name,stamp,account.id,"keep","shop")
        fun input(id:String, amount:Long=Long.MAX_VALUE, a:AccountEntity=account, c:CategoryEntity=category,
            income:Boolean=false)=ReviewedManualEntry(MoneyTransaction(id,"fixture amount",amount,income,c.name,
                stamp,a.id,"fixture note","fixture store"),a,c)
        suspend fun unchanged() = assertEquals(listOf(sentinel),db.transactionDao().getAll())
        try {
            db.withTransaction {
                db.accountDao().upsert(account)
                db.categoryDao().upsert(category)
                db.categoryDao().upsert(incomeCategory)
                db.categoryDao().upsert(fallback)
                db.transactionDao().insertPayment(sentinel)
            }
            for(amount in listOf(0L,-1L,Long.MIN_VALUE)) {
                assertEquals(ManualEntrySaveResult.INVALID,insertReviewedManualEntry(db,input("bad-$amount",amount)))
                unchanged()
            }
            assertEquals(ManualEntrySaveResult.ACCOUNT_STALE,insertReviewedManualEntry(db,input("missing-main",a=AccountEntity("main","main"))))
            assertEquals(ManualEntrySaveResult.CATEGORY_STALE,insertReviewedManualEntry(db,input("wrong-direction",c=incomeCategory)))
            assertEquals(ManualEntrySaveResult.ID_CONFLICT,insertReviewedManualEntry(db,input(sentinel.id)))
            unchanged()
            // Changes via an independent physical DB handle between review and save.
            other.accountDao().upsert(account.copy(name="Changed account"))
            assertEquals(ManualEntrySaveResult.ACCOUNT_STALE,insertReviewedManualEntry(db,input("renamed-account")))
            other.accountDao().deleteById(account.id)
            assertEquals(ManualEntrySaveResult.ACCOUNT_STALE,insertReviewedManualEntry(db,input("deleted-account")))
            unchanged()
            other.accountDao().upsert(account)
            other.categoryDao().upsert(category.copy(isIncome=true))
            assertEquals(ManualEntrySaveResult.CATEGORY_STALE,insertReviewedManualEntry(db,input("changed-category")))
            other.categoryDao().deleteByName(category.name)
            assertEquals(ManualEntrySaveResult.CATEGORY_STALE,insertReviewedManualEntry(db,input("deleted-category")))
            unchanged()
            other.categoryDao().upsert(category)
            // Writer and delete overlap, but the deletion holds the write lock
            // first; the later reviewed entry must not insert against that stale review.
            val disposable=AccountEntity("fixture-concurrent-delete","Concurrent account")
            other.accountDao().upsert(disposable)
            coroutineScope {
                val deleted=CompletableDeferred<Unit>()
                val letCommit=CompletableDeferred<Unit>()
                val removal=async(Dispatchers.IO) {
                    other.withTransaction {
                        other.accountDao().deleteById(disposable.id)
                        deleted.complete(Unit)
                        letCommit.await()
                    }
                }
                deleted.await()
                val submitting=CompletableDeferred<Unit>()
                val save=async(Dispatchers.IO) {
                    submitting.complete(Unit)
                    insertReviewedManualEntry(db,input("concurrent-stale-account",a=disposable))
                }
                submitting.await()
                letCommit.complete(Unit)
                removal.await()
                assertEquals(ManualEntrySaveResult.ACCOUNT_STALE,save.await())
            }
            unchanged()
            val orphan=CategoryEntity("Fixture orphan",false,parentId="missing parent")
            other.categoryDao().upsert(orphan)
            assertEquals(ManualEntrySaveResult.CATEGORY_STALE,insertReviewedManualEntry(db,input("orphan-category",c=orphan)))
            unchanged()
            withContext(Dispatchers.IO) {
                db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fixture_manual_abort BEFORE INSERT ON transactions WHEN NEW.id='fixture-abort' BEGIN SELECT RAISE(ABORT, 'fixture'); END")
            }
            assertEquals(ManualEntrySaveResult.FAILED,insertReviewedManualEntry(db,input("fixture-abort")))
            unchanged()
            withContext(Dispatchers.IO) { db.openHelper.writableDatabase.execSQL("DROP TRIGGER fixture_manual_abort") }
            val reviewed=input("fixture-exact")
            val outcomes=coroutineScope{listOf(async(Dispatchers.IO){insertReviewedManualEntry(db,reviewed)},
                async(Dispatchers.IO){insertReviewedManualEntry(other,reviewed)}).awaitAll()}
            assertEquals(setOf(ManualEntrySaveResult.APPLIED,ManualEntrySaveResult.ALREADY_APPLIED),outcomes.toSet())
            assertEquals(reviewed.transaction.toEntity(),db.transactionDao().getById(reviewed.transaction.id))
            assertEquals(2,db.transactionDao().getAll().size)
            assertEquals(ManualEntrySaveResult.ID_CONFLICT,insertReviewedManualEntry(db,reviewed.copy(transaction=reviewed.transaction.copy(note="different"))))
            assertEquals(reviewed.transaction.toEntity(),db.transactionDao().getById(reviewed.transaction.id))
            assertEquals(sentinel,db.transactionDao().getById(sentinel.id))
            val fallbackIncome=input("fixture-fallback-income",1L,c=fallback,income=true)
            assertEquals(ManualEntrySaveResult.APPLIED,insertReviewedManualEntry(db,fallbackIncome))
            assertEquals(fallbackIncome.transaction.toEntity(),db.transactionDao().getById(fallbackIncome.transaction.id))
            assertEquals(3,db.transactionDao().getAll().size)
        } finally {
            db.close(); other.close()
            assertTrue(name.startsWith("stage137a_manual_")); ctx.deleteDatabase(name)
        }
    }
}
