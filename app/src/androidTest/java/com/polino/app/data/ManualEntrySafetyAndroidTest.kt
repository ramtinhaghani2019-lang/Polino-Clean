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
                if(label=="ثبت و ذخیره تراکنش ✓" && runCatching { node.assertIsDisplayed() }.isFailure) {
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
        fun hideKeyboardIfVisible() {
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
        }
        fun verifyDetails() {
            fields.forEach { (label,value)->exactField(label,value,false) }
            assertNull("IME reappeared without a new edit",visibleKeyboardPackage())
            // The input sheet and exact displayed save stay present after an IME dismissal.
            button(save).assertIsDisplayed()
        }
        fun setDetails() {
            tap("اطلاعات تکمیلی (تاریخ، بابت، فروشگاه)")
            fields.forEach { (label,value)->exactField(label,value,true) }
            hideKeyboardIfVisible()
            verifyDetails()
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
                // Case 2: choose a real account, enter optional fields, then remove the reviewed account.
                setDetails()
                tap("Fixture Entry Account")
                val reviewedAccount=db.accountDao().getAll().single{it.id==account}
                db.accountDao().upsert(reviewedAccount.copy(name="Fixture Renamed Account"))
                val beforeRename=repository.getAll().size
                tap(save)
                assertEquals(beforeRename,awaitObservation("renamed account stale",beforeRename,"حساب انتخاب‌شده دیگر معتبر نیست.").size)
                requireText("حساب انتخاب‌شده دیگر معتبر نیست.")
                verifyDetails()
                // See actual refreshed label, but do not perform a selection action.
                requireText("Fixture Renamed Account")
                marker("same-ID rename refreshed; attempt without reselect")
                tap(save)
                val unreviewedRename=awaitObservation("renamed account no reselect",beforeRename,"حساب را انتخاب کنید.")
                if(unreviewedRename.size!=beforeRename) {
                    defects += "Same-ID account rename accepted without reselect"
                    val wrong=unreviewedRename.filter { it.accountId==account }.single()
                    assertEquals(1L,wrong.amount)
                    assertEquals("Fixture manual title",wrong.title)
                    assertEquals("Fixture manual note",wrong.note)
                    assertEquals("Fixture manual store",wrong.store)
                    marker("same-ID rename wrong committed row preserves exact reviewed fields")
                    awaitDismiss()
                    open()
                    setDetails()
                } else {
                    requireText("حساب را انتخاب کنید.")
                    verifyDetails()
                }
                tap("Fixture Renamed Account")
                db.accountDao().deleteById(account)
                val beforeStale=repository.getAll().size
                tap(save)
                val stale=awaitObservation("deleted account",beforeStale,"حساب انتخاب‌شده دیگر معتبر نیست.")
                if(stale.size!=beforeStale) {
                    defects += "Deleted account produced ${stale.filter{it.accountId==account}.size} ledger row(s)"
                    awaitDismiss()
                    open()
                    setDetails()
                } else {
                    requireText("حساب انتخاب‌شده دیگر معتبر نیست.")
                    button(save).assertIsDisplayed()
                    verifyDetails()
                }
                // Case 3: valid existing account and category; two actual OnClick events in one frame,
                // before any recomposition or coroutine dispatch can disable the control.
                tap("Fixture Reserve Account")
                val beforeRapid=repository.getAll().size
                val control=button(save)
                composeRule.waitUntil(15000) { composeRule.onAllNodes(hasText(save) and hasClickAction() and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
                val click=control.assertIsEnabled().fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
                composeRule.runOnIdle {
                    assertTrue(click())
                    assertTrue(click())
                }
                withTimeout(20000) { while(repository.getAll().size<=beforeRapid) delay(100) }
                awaitDismiss()
                val rapid=repository.getAll()
                val valid=rapid.filter{it.accountId==reserve}
                marker("rapid two actual events added=${rapid.size-beforeRapid} valid=${valid.size}")
                if(rapid.size-beforeRapid!=1 || valid.size!=1 ||
                    valid.singleOrNull()?.amount!=1L || valid.singleOrNull()?.category!=category ||
                    valid.singleOrNull()?.title!="Fixture manual title" ||
                    valid.singleOrNull()?.note!="Fixture manual note" || valid.singleOrNull()?.store!="Fixture manual store") {
                    defects += "Rapid two events produced ${rapid.size-beforeRapid} rows"
                }
                // Case 4: no category chosen. Then a reviewed category is physically removed.
                open(chooseCategory=false)
                tap("Fixture Reserve Account")
                val beforeUnselectedCategory=repository.getAll().size
                tap(save)
                assertEquals(beforeUnselectedCategory,awaitObservation("unselected category",beforeUnselectedCategory,"دسته را انتخاب کنید.").size)
                requireText("دسته را انتخاب کنید.")
                tap(category)
                setDetails()
                val reviewedCategory=db.categoryDao().getAll().single{it.name==category}
                db.categoryDao().upsert(CategoryEntity("Fixture parent expense",false))
                db.categoryDao().upsert(reviewedCategory.copy(parentId="Fixture parent expense"))
                val beforeParentRows=repository.getAll()
                val beforeParentChange=beforeParentRows.size
                tap(save)
                assertEquals(beforeParentChange,awaitObservation("same-key category changed parent stale",beforeParentChange,"دسته انتخاب‌شده دیگر معتبر نیست.").size)
                requireText("دسته انتخاب‌شده دیگر معتبر نیست.")
                verifyDetails()
                // Reveal the actual refreshed parent group, without a category selection.
                tap("همه دسته‌ها")
                requireText("Fixture parent expense")
                requireText(category)
                marker("same-key category changed parent; attempt without reselect")
                tap(save)
                val unreviewedCategory=awaitObservation("category parent no reselect",beforeParentChange,"دسته را انتخاب کنید.")
                if(unreviewedCategory.size!=beforeParentChange) {
                    defects += "Same-key category parent change accepted without reselect"
                    val wrong=unreviewedCategory.filter { row -> beforeParentRows.none{it.id==row.id} }.single()
                    assertEquals(1L,wrong.amount)
                    assertEquals(reserve,wrong.accountId)
                    assertEquals(category,wrong.category)
                    assertEquals("Fixture manual title",wrong.title)
                    assertEquals("Fixture manual note",wrong.note)
                    assertEquals("Fixture manual store",wrong.store)
                    marker("same-key parent change wrong committed row preserves exact reviewed fields")
                    awaitDismiss()
                    open(chooseCategory=false)
                    tap("Fixture Reserve Account")
                } else {
                    requireText("دسته را انتخاب کنید.")
                }
                tap(category)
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
                // The keypad itself keeps the entire out-of-range raw amount visible and
                // blocks writing it; no implicit account/category is created to make a save succeed.
                if(deletedCategory.size==beforeCategory) tapDesc("بستن")
                open(chooseCategory=false)
                tapDesc("حذف رقم")
                repeat(19) { tap("۹") }
                requireText("9999999999999999999")
                val beforeOverflow=repository.getAll().size
                tap(save)
                assertEquals(beforeOverflow,awaitObservation("overflow amount",beforeOverflow,"مبلغ مثبت و صحیح را وارد کنید.").size)
                requireText("مبلغ مثبت و صحیح را وارد کنید.")
                requireText("9999999999999999999")
                assertTrue(defects.joinToString("; "),defects.isEmpty())
                assertEquals(1,repository.getAll().size)
                assertEquals(valid.singleOrNull(),repository.getAll().singleOrNull())
                assertTrue(db.accountDao().getAll().none { it.id=="main" })
                assertTrue(db.categoryDao().getAll().none { it.name==category })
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
