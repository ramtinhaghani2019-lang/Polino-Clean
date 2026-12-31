package com.polino.app.data

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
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
import androidx.test.uiautomator.StaleObjectException
import com.polino.app.BuildConfig
import com.polino.app.MainActivity
import com.polino.app.dashboard.JalaliDate
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/** Real disposable Android route, explicit selection only. Raw V4 evidence
 * covers every related and unrelated row; no direct product-state writes after seed. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ChequeDueDateSafetyAndroidTest {
    @get:Rule val composeRule = createEmptyComposeRule()
    private val account = AccountEntity("fixture-cheque-account", "Fixture Cheque Account")
    private val income = CategoryEntity("Fixture cheque income", true)
    private val expense = CategoryEntity("Fixture cheque expense", false)
    private val stamp = System.currentTimeMillis()
    private val sentinel = TransactionEntity("fixture-cheque-ledger", "Fixture untouched ledger", 88L, false,
        expense.name, stamp, account.id, "keep raw note", "keep raw store")
    private val debt = DebtEntity("fixture-cheque-debt", "Fixture unrelated debt", 600L, true, false, account.id, null)
    private val installment = InstallmentEntity("fixture-cheque-installment", "Fixture unrelated installment", 3000L, 3, 0, null, 1000L, null, account.id)
    private val formScope = hasAnyAncestor(hasTestTag("cheque-reminder-form"))
    private val verticalList = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and
        SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)

    private fun ctx(): Context {
        assertTrue("Disposable debug emulator required", BuildConfig.DEBUG &&
            android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        return ApplicationProvider.getApplicationContext()
    }
    private fun device() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private fun marker(s: String) { android.util.Log.i("PolinoChequeDateFixture", s) }
    private fun diagnostics(label: String): String {
        val tree = runCatching {
            val roots = composeRule.onAllNodes(isRoot(), useUnmergedTree = true)
            (0 until roots.fetchSemanticsNodes().size).joinToString("\n") { roots[it].printToString(20) }
        }.getOrDefault("Compose roots unavailable")
        val hierarchy = runCatching {
            val out = ByteArrayOutputStream()
            device().dumpWindowHierarchy(out)
            out.toString("UTF-8").take(26000)
        }.getOrDefault("Device hierarchy unavailable")
        return "Actual control unavailable: $label\n$tree\n$hierarchy"
    }
    private fun locate(matcher: SemanticsMatcher, label: String): SemanticsNodeInteraction {
        try {
            composeRule.waitForIdle()
            composeRule.waitUntil(15000) { composeRule.onAllNodes(matcher).fetchSemanticsNodes().size == 1 }
            return composeRule.onNode(matcher).assertExists().assertIsDisplayed()
        } catch (e: Throwable) { throw AssertionError(diagnostics(label), e) }
    }
    private fun exactId(id: Int) = SemanticsMatcher("actual live node id $id") { it.id == id }
    private fun visible(matcher: SemanticsMatcher): Boolean {
        val nodes = composeRule.onAllNodes(matcher).fetchSemanticsNodes()
        return nodes.size == 1 && runCatching { composeRule.onNode(matcher).assertIsDisplayed() }.isSuccess
    }
    /** If the exact target is clipped or virtualized, reveal only the source-reviewed
     * index in the one live visible LazyColumn. No background scroll or hidden click. */
    private fun revealAt(matcher: SemanticsMatcher, label: String, scroller: SemanticsMatcher, index: Int, requireFormProgress: Boolean = false): SemanticsNodeInteraction {
        try {
            composeRule.waitForIdle()
            if (!visible(matcher)) {
                val containers = composeRule.onAllNodes(scroller, useUnmergedTree = true).fetchSemanticsNodes()
                assertEquals("One actual target vertical list", 1, containers.size)
                val live = containers.single()
                val axis = live.config[SemanticsProperties.VerticalScrollAxisRange]
                val before = axis.value()
                assertTrue(before.isFinite() && !axis.reverseScrolling && index >= 0)
                val existing = composeRule.onAllNodes(matcher).fetchSemanticsNodes()
                assertTrue("No ambiguous actual target", existing.size <= 1)
                marker("actual $label reveal index=$index list=${live.id} prior=$before")
                composeRule.onNode(exactId(live.id), useUnmergedTree = true).assertIsDisplayed().performScrollToIndex(index)
                composeRule.waitForIdle()
                composeRule.waitUntil(8000) { visible(matcher) }
                val after = composeRule.onAllNodes(scroller, useUnmergedTree = true).fetchSemanticsNodes()
                assertEquals(1, after.size); assertEquals(live.id, after.single().id)
                val observed = after.single().config[SemanticsProperties.VerticalScrollAxisRange].value()
                assertTrue(observed.isFinite())
                if (requireFormProgress) assertTrue("Actual scoped cheque form scroll made measured progress", observed != before)
                marker("actual $label revealed prior=$before after=$observed")
                // The list may recompose an item on scroll; require fresh unique displayed match.
            }
            return locate(matcher, label)
        } catch (e: Throwable) { throw AssertionError(diagnostics(label), e) }
    }
    private fun click(node: SemanticsNodeInteraction, label: String) {
        node.assertIsDisplayed().assertIsEnabled().performClick()
        composeRule.waitForIdle()
        marker("actual displayed tap: $label")
    }
    private fun denyFixturePermissions() {
        listOf("com.android.permissioncontroller", "com.google.android.permissioncontroller", "com.android.packageinstaller").forEach { pkg ->
            device().findObject(By.res(pkg, "permission_deny_button"))?.click()
        }
    }
    private fun openManagement() {
        denyFixturePermissions()
        locate(hasContentDescription("لوگوی پولینو"), "actual Home logo")
        click(locate(hasText("مدیریت") and hasClickAction(), "Management"), "Management")
        locate(hasText("مدیریت مالی"), "management title")
    }
    private fun openChequeRoute(expectedHubStatus: String) {
        val card = hasText("یادآورها") and hasText("یک‌جا، همه سررسیدها") and hasClickAction()
        // Main management list: header 0, summary 1, seven cards 2–8, reminder 9.
        revealAt(card, "actual Management reminder card", verticalList, 9)
        // Management data loads asynchronously; require the actual merged clickable
        // card with the reviewed status, not the summary tile or stale placeholder.
        val action = locate(card and hasText(expectedHubStatus), "actual Management reminder status $expectedHubStatus")
        assertTrue("Expected exact reminder status on actual card",
            action.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.any { it.text == expectedHubStatus } == true)
        marker("actual Management reminder card status=$expectedHubStatus")
        click(action, "actual reminder card")
        locate(hasText("یک‌جا، همه سررسیدها"), "Reminders hub")
        click(locate(hasText("یادآور چک‌ها") and hasClickAction(), "Cheque hub card"), "Cheque hub card")
        locate(hasText("یادآوری چک و قبض"), "Cheque screen")
    }
    private fun formAt(matcher: SemanticsMatcher, label: String, index: Int) =
        revealAt(formScope and matcher, label, verticalList and hasTestTag("cheque-reminder-form"), index, requireFormProgress = true)
    private fun openDate() {
        ensureDateFormReady()
        click(formAt(hasContentDescription("انتخاب تاریخ سررسید") and hasClickAction(), "actual due-date calendar", 3),
            "actual due-date calendar")
        locate(hasTestTag("cheque-reminder-calendar"), "actual cheque calendar dialog")
    }
    private fun requireDraftDate(label: String) {
        ensureDateFormReady()
        formAt(hasText(label) and hasClickAction(), "actual committed date $label", 3)
    }
    private data class ReviewedCard(val titleId: Int, val statusId: Int, val editId: Int)
    private fun reviewedCard(row: ChequeReminderEntity, statusText: String): ReviewedCard? {
        val titles = composeRule.onAllNodes(hasText(row.title), useUnmergedTree = true).fetchSemanticsNodes()
        if (titles.size != 1) return null
        val edits = composeRule.onAllNodes(hasText("ویرایش"), useUnmergedTree = true).fetchSemanticsNodes()
        val statuses = composeRule.onAllNodes(hasText(statusText, substring = true), useUnmergedTree = true).fetchSemanticsNodes()
        fun within(node: androidx.compose.ui.semantics.SemanticsNode, id: Int) =
            generateSequence(node.parent) { it.parent }.any { it.id == id }
        val card = generateSequence(titles.single().parent) { it.parent }.firstOrNull { n ->
            edits.count { within(it, n.id) } == 1 && statuses.count { within(it, n.id) } == 1
        } ?: return null
        val status = statuses.single { within(it, card.id) }
        val label = edits.single { within(it, card.id) }
        val actionable = generateSequence(label) { it.parent }.firstOrNull { n ->
            within(n, card.id) && n.config.getOrNull(SemanticsActions.OnClick) != null
        } ?: return null
        return ReviewedCard(titles.single().id, status.id, actionable.id)
    }
    private fun displayed(id: Int) = composeRule.onNode(exactId(id), useUnmergedTree = true).assertIsDisplayed()
    private fun cardVisible(card: ReviewedCard): Boolean =
        listOf(card.titleId, card.statusId, card.editId).all { runCatching { displayed(it) }.isSuccess }

    private fun openReviewedEdit(row: ChequeReminderEntity, index: Int, statusText: String) {
        revealAt(hasText(row.title), "actual cheque title", verticalList, index)
        composeRule.waitUntil(10000) { reviewedCard(row, statusText) != null }
        var card = requireNotNull(reviewedCard(row, statusText))
        if (!cardVisible(card)) {
            val list = composeRule.onAllNodes(verticalList, useUnmergedTree = true).fetchSemanticsNodes()
            assertEquals("Unique actual cheque list", 1, list.size)
            val live = list.single()
            val prior = live.config[SemanticsProperties.VerticalScrollAxisRange].value()
            assertTrue(prior.isFinite())
            marker("actual associated cheque clipped; scoped reveal index=$index prior=$prior")
            composeRule.onNode(exactId(live.id), useUnmergedTree = true).assertIsDisplayed().performScrollToIndex(index)
            composeRule.waitForIdle()
            composeRule.waitUntil(8000) { reviewedCard(row, statusText)?.let(::cardVisible) == true }
            val now = composeRule.onAllNodes(verticalList, useUnmergedTree = true).fetchSemanticsNodes()
            assertEquals(1, now.size); assertEquals(live.id, now.single().id)
            val after = now.single().config[SemanticsProperties.VerticalScrollAxisRange].value()
            assertTrue(after.isFinite())
            marker("actual associated cheque reveal prior=$prior after=$after")
            card = requireNotNull(reviewedCard(row, statusText))
        }
        displayed(card.titleId); displayed(card.statusId)
        marker("actual associated card ${row.id} status=$statusText")
        click(displayed(card.editId), "exact associated cheque edit")
        formAt(hasText("ویرایش یادآور"), "actual edit sheet", 0)
        // API 26 opens the edit sheet with title focused and IME visible.
        // Wait for actual observed IME resolution before checking a clipped date.
        stabilizeOpenedForm()
        formAt(hasText("ویرایش یادآور"), "actual edit sheet", 0)
    }
    private fun assertSheetClosed() {
        composeRule.waitUntil(20000) { composeRule.onAllNodes(hasTestTag("cheque-reminder-form")).fetchSemanticsNodes().isEmpty() }
    }
    private fun save() {
        click(formAt(hasText("ذخیره یادآور") and hasClickAction(), "actual cheque save", 5), "actual cheque save")
        assertSheetClosed()
    }
    private fun observeIme(): String {
        var unknown = false
        for (pkg in listOf("com.google.android.inputmethod.latin", "com.android.inputmethod.latin")) {
            try {
                for (node in device().findObjects(By.pkg(pkg))) {
                    try {
                        val b = node.visibleBounds
                        if (b.width() > 0 && b.height() > 0) return "VISIBLE"
                    } catch (_: StaleObjectException) { unknown = true }
                }
            } catch (_: StaleObjectException) { unknown = true }
        }
        return if (unknown) "UNKNOWN" else "ABSENT"
    }
    private fun closeObservedIme() {
        var ime = observeIme()
        if (ime == "ABSENT") try { composeRule.waitUntil(2500) { observeIme() != "ABSENT" } } catch (_: ComposeTimeoutException) {}
        ime = observeIme()
        if (ime == "UNKNOWN") composeRule.waitUntil(5000) { ime = observeIme(); ime != "UNKNOWN" }
        if (ime == "VISIBLE") {
            marker("actual visible IME; single Back")
            assertTrue(device().pressKeyCode(android.view.KeyEvent.KEYCODE_BACK))
            composeRule.waitUntil(10000) { observeIme() == "ABSENT" }
        } else assertEquals("ABSENT", ime)
        composeRule.waitForIdle()
        locate(hasTestTag("cheque-reminder-form"), "same actual cheque sheet")
    }
    private fun formIdentity(): Int =
        locate(hasTestTag("cheque-reminder-form"), "actual visible cheque form").fetchSemanticsNode().id

    private fun stabilizeOpenedForm() {
        val id = formIdentity()
        closeObservedIme() // one Back only when the existing observer sees a visible IME
        assertEquals("Actual cheque form unchanged after IME resolution", id, formIdentity())
        assertEquals("Actual IME absent before date controls", "ABSENT", observeIme())
        marker("actual same cheque form id=$id; IME absent after opening")
    }

    private fun ensureDateFormReady() {
        composeRule.waitForIdle()
        if (observeIme() != "ABSENT") stabilizeOpenedForm()
        assertEquals("Actual IME absent before date interaction", "ABSENT", observeIme())
    }

    private fun enterField(placeholder: String, value: String, index: Int) {
        val field = formAt(hasText(placeholder) and hasSetTextAction(), "actual cheque field $placeholder", index)
        field.performTextReplacement(value)
        composeRule.waitForIdle()
        val exact = SemanticsMatcher("actual editable value") {
            it.config.getOrNull(SemanticsProperties.EditableText)?.text == value
        } and hasSetTextAction()
        formAt(exact, "exact typed $placeholder", index)
        closeObservedIme()
        formAt(exact, "raw value persists after IME closes", index)
    }
    private fun rows(v: CompleteBackupV4) = v.legacy.primary.chequeReminders
    private fun withRows(v: CompleteBackupV4, rows: List<ChequeReminderEntity>) =
        v.copy(legacy = v.legacy.copy(primary = v.legacy.primary.copy(chequeReminders = rows.sortedBy { it.id })))
    private fun assertValid(v: CompleteBackupV4) {
        assertTrue(validateStandaloneV4(v).valid)
        val bytes = encodeCompleteBackupV4(v)
        assertTrue(bytes is CompleteV3Result.Accepted)
        assertEquals(CompleteV3Result.Accepted(v), decodeCompleteBackupV4((bytes as CompleteV3Result.Accepted<String>).value))
    }

    @Test fun actualChequeCalendarPreservesRawDateAndCreatesOnlyReviewedReminder() = runBlocking {
        val context = ctx()
        val db = Room.databaseBuilder(context, PolinoDatabase::class.java, "polino_db").build()
        val repo = TransactionRepository(context)
        val budgets = BudgetRepository(context)
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        fun ensureCalendarStable() { assertEquals(zone, ZoneId.systemDefault()); assertEquals(today, LocalDate.now(zone)) }
        val legacyRaw = today.atTime(12, 30, 24, 123_000_000).atZone(zone).toInstant().toEpochMilli()
        val alt = ManualCalendarActualControls.otherDayInMonth(today)
        val altRaw = alt.atStartOfDay(zone).toInstant().toEpochMilli()
        val edited = ChequeReminderEntity("fixture-cheque-open", "Fixture open cheque", 12345L, legacyRaw, false, "keep raw note")
        val settled = ChequeReminderEntity("fixture-cheque-settled", "Fixture settled cheque", 456L, legacyRaw + 1L, true, "settled raw")
        val calendar = ManualCalendarActualControls(context.resources.configuration.locales[0], ::locate,
            "cheque-reminder-calendar") { composeRule.waitForIdle() }
        assertTrue(CompleteBackupV3(snapshotPrimaryV3(db), emptyList()).tableCounts().values.all { it == 0 })
        assertTrue(db.smsProvenanceDao().all().isEmpty()); assertTrue(budgets.getAllBudgets().isEmpty())
        try {
            db.withTransaction {
                db.accountDao().upsert(account); db.categoryDao().upsert(income); db.categoryDao().upsert(expense)
                db.transactionDao().insertPayment(sentinel); db.debtDao().upsert(debt); db.installmentDao().upsert(installment)
                db.chequeReminderDao().upsert(edited); db.chequeReminderDao().upsert(settled)
                db.smsProvenanceDao().insert(listOf(
                    SmsProvenanceEntity("fixture_cheque_date", 1L, stamp, stamp, "a".repeat(64), "RECORDED", sentinel.id),
                    SmsProvenanceEntity("fixture_cheque_date", 2L, stamp + 1000L, null, "b".repeat(64), "DISMISSED", null)))
            }
            budgets.setBudget(JalaliDate.currentJalaliYearMonth(), expense.name, 4321L)
            val config = context.resources.configuration
            assertTrue("Actual narrow viewport", config.screenWidthDp <= 360)
            marker("actual viewport ${device().displayWidth}x${device().displayHeight} dp ${config.screenWidthDp}x${config.screenHeightDp}")
            ActivityScenario.launch(MainActivity::class.java).use {
                openManagement()
                openChequeRoute("۱ یادآور برای امروز")
                val baseline = repo.captureManualBackupV4(budgets); assertValid(baseline)
                assertEquals(listOf(edited, settled).sortedBy { it.id }, rows(baseline))
                openReviewedEdit(edited, 2, "سررسید امروز")
                requireDraftDate("امروز")
                openDate(); calendar.assertSelected(today); calendar.selectOther(alt); calendar.finish(false)
                requireDraftDate("امروز"); assertEquals(baseline, repo.captureManualBackupV4(budgets))
                openDate(); calendar.assertSelected(today); calendar.finish(true)
                requireDraftDate("امروز"); assertEquals(baseline, repo.captureManualBackupV4(budgets))
                save(); ensureCalendarStable()
                assertEquals("Same-day save preserves all raw V4 rows", baseline, repo.captureManualBackupV4(budgets))
                marker("actual cheque calendar cancel/reopen/same-day save retained exact legacy raw and unrelated V4")
                openReviewedEdit(edited, 2, "سررسید امروز")
                openDate(); calendar.assertSelected(today); calendar.selectOther(alt); calendar.finish(true)
                requireDraftDate(JalaliDate.formatJalali(altRaw))
                assertEquals(baseline, repo.captureManualBackupV4(budgets))
                save(); ensureCalendarStable()
                val changed = repo.captureManualBackupV4(budgets)
                val newer = edited.copy(dueMillis = altRaw)
                assertEquals("Only reviewed cheque dueMillis changes", withRows(baseline, listOf(newer, settled)), changed)
                assertValid(changed)
                val expectedStatus = if (alt.isBefore(today)) "سررسید گذشته" else "سررسید: ${JalaliDate.formatJalali(altRaw)}"
                val newIndex = if (alt.isBefore(today)) 2 else 3
                revealAt(hasText(newer.title), "actual changed cheque", verticalList, newIndex)
                // Read actual associated card before opening editor, then close without mutation.
                openReviewedEdit(newer, newIndex, expectedStatus)
                requireDraftDate(JalaliDate.formatJalali(altRaw))
                click(formAt(hasContentDescription("بستن") and hasClickAction(), "actual close edit", 0), "close changed edit")
                assertSheetClosed(); assertEquals(changed, repo.captureManualBackupV4(budgets))
                marker("actual cheque changed date exact local start only; displayed expected civil-day status")
                click(revealAt(hasText("+ ثبت یادآور جدید") and hasClickAction(), "actual create cheque", verticalList, 1), "actual create cheque")
                formAt(hasText("افزودن یادآور چک / قبض"), "actual create sheet", 0)
                stabilizeOpenedForm()
                formAt(hasText("افزودن یادآور چک / قبض"), "actual create sheet", 0)
                enterField("عنوان (مثلاً چک صیادی یا قبض برق)", "Fixture new cheque", 1)
                enterField("مبلغ (تومان)", "9876", 2)
                requireDraftDate("امروز")
                openDate(); calendar.assertSelected(today); calendar.selectOther(alt); calendar.finish(false)
                requireDraftDate("امروز"); assertEquals(changed, repo.captureManualBackupV4(budgets))
                openDate(); calendar.assertSelected(today); calendar.selectOther(alt); calendar.finish(true)
                requireDraftDate(JalaliDate.formatJalali(altRaw)); assertEquals(changed, repo.captureManualBackupV4(budgets))
                save(); ensureCalendarStable()
                val final = repo.captureManualBackupV4(budgets)
                val added = rows(final).filter { r -> rows(changed).none { it.id == r.id } }
                assertEquals(1, added.size)
                val created = added.single()
                assertTrue(created.id.isNotBlank())
                assertEquals(ChequeReminderEntity(created.id, "Fixture new cheque", 9876L, altRaw, false, ""), created)
                assertEquals(withRows(changed, rows(changed) + created), final); assertValid(final)
                marker("actual cheque create exact explicit local due date and only one new row, all unrelated raw V4 unchanged")
                click(locate(hasText("بازگشت") and hasClickAction(), "actual Reminders exit"), "Reminders exit")
                locate(hasText("مدیریت مالی"), "actual management returned")
                // Two open cheques on alternate day plus one unpaid installment; settled excluded.
                openChequeRoute("۳ سررسید")
                assertEquals(final, repo.captureManualBackupV4(budgets)); ensureCalendarStable()
                marker("actual Management due summary after changed/create excludes settled, exact final V4")
            }
        } finally { db.clearAllTables(); db.close() }
    }
}
