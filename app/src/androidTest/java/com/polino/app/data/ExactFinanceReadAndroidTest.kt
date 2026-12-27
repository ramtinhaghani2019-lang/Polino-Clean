package com.polino.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.provider.DocumentsContract
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.room.Room
import androidx.room.withTransaction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import java.util.UUID
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import com.polino.app.BuildConfig
import com.polino.app.MainActivity
import com.polino.app.dashboard.*
import java.math.BigInteger
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ExactFinanceReadAndroidTest {
    @get:Rule val composeRule = createEmptyComposeRule()
    private val max=Long.MAX_VALUE
    private val dbl=BigInteger("18446744073709551614")
    private val cost=BigInteger("18446744073709551625")
    private val auth="com.polino.app.test.fixture_report_export"
    private fun ctx():Context {
        assertTrue(BuildConfig.DEBUG && android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        return ApplicationProvider.getApplicationContext()
    }
    private fun fixture(day:Long) = listOf(
        MoneyTransaction("inc1","=1+1",max,true,"حقوق",day,"main","\t@SUM(1,2)"),
        MoneyTransaction("inc2","income",max,true,"حقوق",day+1),
        MoneyTransaction("exp1","+fixture",max,false,"سایر",day+2,"main","  _x0041_ & <x>"),
        MoneyTransaction("exp2","expense",max,false,"سایر",day+3),
        MoneyTransaction("exp3","tiny",11,false,"سایر",day+4)
    )
    @Test fun physicalExactAggregateSnapshotsPreserveAllStoredRows() = runBlocking {
        val context=ctx()
        // The real UI test uses the app's normal database. JUnit may execute it
        // first; isolate physical fixtures in two unique disposable DB files.
        val primaryName="stage135b_primary_"+UUID.randomUUID()
        val budgetName="stage135b_budget_"+UUID.randomUUID()
        val db=Room.databaseBuilder(context,PolinoDatabase::class.java,primaryName).build()
        val fresh=Room.databaseBuilder(context,PolinoDatabase::class.java,primaryName).build()
        val bud=Room.databaseBuilder(context,BudgetDatabase::class.java,budgetName).build()
        try {
            assertTrue(db.transactionDao().getAll().isEmpty())
            assertTrue(bud.budgetDao().getAll().isEmpty())
            val ym="1405-08";val day=JalaliDate.jalaliToMillis(1405,8,12)
            val rows=fixture(day)
            db.withTransaction {
                db.accountDao().upsert(AccountEntity("main","Fixture account"))
                db.categoryDao().upsert(CategoryEntity("حقوق",true))
                db.categoryDao().upsert(CategoryEntity("سایر",false))
                rows.forEach{db.transactionDao().insertPayment(it.toEntity())}
                listOf(DebtEntity("d1","same",max,true),DebtEntity("d2","same",max,true),
                    DebtEntity("p1","other",max,false),DebtEntity("p2","other",max,false)).forEach{db.debtDao().upsert(it)}
                listOf(ChequeReminderEntity("c1","a",max,day),ChequeReminderEntity("c2","b",max,day)).forEach{db.chequeReminderDao().upsert(it)}
                listOf(GoalEntity("g1","a",max,"main",savedAmount=max),GoalEntity("g2","b",max,"main",savedAmount=max-1)).forEach{db.goalDao().upsert(it)}
            }
            bud.budgetDao().upsert(BudgetEntity(ym,"سایر",max))
            suspend fun snapshot(source:PolinoDatabase)=source.withTransaction {
                CompleteBackupV4(CompleteBackupV3(readPrimaryRowsInTransactionV3(source),snapshotBudgetsV3(bud)),
                    readProvenanceInTransaction(source))
            }
            val before=snapshot(db)
            val actual=fresh.transactionDao().getAll().map{it.toDomain()}
            val goals=fresh.goalDao().getAll()
            assertEquals(rows.toSet(),actual.toSet())
            assertEquals(MonthTotals(dbl,cost),monthTotals(actual))
            assertEquals((-11L).exact(),accountBalance(actual,"main"))
            assertEquals(dbl to dbl,unsettledTotals(fresh.debtDao().getAll()))
            assertEquals(dbl,openChequeRemindersTotal(fresh.chequeReminderDao().getAll()))
            assertFalse(isGoalCompleted(goals.first{it.id=="g2"}))
            assertEquals(99,exactMoneyPercent(goals.sumExact{it.savedAmount},goals.sumExact{it.target}))
            assertEquals(cost,overspentCategories(actual,bud.budgetDao().getForMonth(ym)).single().spent)
            assertEquals(DayTotal(12,dbl,cost),dailyTotals(actual,ym)[11])
            assertEquals(before,snapshot(fresh))
        } finally {
            db.close();fresh.close();bud.close()
            assertTrue(primaryName.startsWith("stage135b_primary_") && budgetName.startsWith("stage135b_budget_"))
            context.deleteDatabase(primaryName);context.deleteDatabase(budgetName)
        }
    }

    private fun entries(bytes:ByteArray): Map<String,ByteArray> = buildMap {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while(true){val e=zip.nextEntry?:break;put(e.name,zip.readBytes())}
        }
    }
    private fun xml(bytes:ByteArray)=DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(ByteArrayInputStream(bytes))
    private fun uri(id:String)=DocumentsContract.buildDocumentUri(auth,id)

    @Test fun actualReportsExactDisplayAndRealCsvXlsxPdfExports() = runBlocking {
        val context=ctx()
        val repo=TransactionRepository(context); val budgets=BudgetRepository(context)
        assertTrue(repo.getAll().isEmpty())
        repo.getAccounts();repo.getCategories()
        val ym=JalaliDate.currentJalaliYearMonth()
        val (year,month)=ym.split("-").map{it.toInt()}
        val day=JalaliDate.jalaliToMillis(year,month,1)+12*60*60*1000L
        val rows=fixture(day);rows.forEach{repo.upsert(it)}
        budgets.setBudget(ym,"سایر",max)
        val device=UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val pickers=setOf("com.android.documentsui","com.google.android.documentsui")
        fun diagnostics(label:String):String {
            val dump=ByteArrayOutputStream()
            runCatching{device.dumpWindowHierarchy(dump)}
            val tree=if(device.currentPackageName!=context.packageName) "Picker owns foreground" else runCatching {
                val roots=composeRule.onAllNodes(isRoot(),useUnmergedTree=true)
                (0 until roots.fetchSemanticsNodes().size).joinToString("\n"){roots[it].printToString(20)}
            }.getOrDefault("Compose roots unavailable")
            return "$label package=${device.currentPackageName}\n${dump.toString("UTF-8").take(26000)}\n$tree\n" + runCatching { device.executeShellCommand("logcat -d -s PolinoExportFixture:D DocumentsUI:E").takeLast(12000) }.getOrDefault("")
        }
        fun locate(matcher:SemanticsMatcher,label:String):SemanticsNodeInteraction {
            try {
                composeRule.waitUntil(20000) {
                    if(device.currentPackageName!=context.packageName) false else try {
                        composeRule.onAllNodes(isRoot()).fetchSemanticsNodes().isNotEmpty()
                    } catch(e:IllegalStateException) {
                        if(e.message?.contains("No compose hierarchies found")==true) false else throw e
                    }
                }
                val vertical=hasScrollAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
                fun shown():SemanticsNodeInteraction? {
                    val nodes=composeRule.onAllNodes(matcher)
                    val matches=nodes.fetchSemanticsNodes()
                    for(i in matches.indices) if(nodes[i].isDisplayed()) return nodes[i]
                    return null
                }
                // Lazy layouts can precompose a matching node that lies outside
                // the viewport. A semantics match alone is not visibility.
                repeat(6) { attempt ->
                    composeRule.waitForIdle()
                    shown()?.let{return it.assertIsDisplayed()}
                    val count=composeRule.onAllNodes(vertical).fetchSemanticsNodes().size
                    for(index in count-1 downTo 0) {
                        try {
                            composeRule.onAllNodes(vertical)[index].performScrollToNode(matcher)
                            composeRule.waitForIdle()
                            shown()?.let{return it.assertIsDisplayed()}
                        } catch(_:AssertionError){}catch(_:IllegalStateException){}
                    }
                    if(composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()) {
                        try{composeRule.onNode(matcher).performScrollTo()}
                        catch(_:AssertionError){}catch(_:IllegalStateException){}
                        composeRule.waitForIdle()
                        shown()?.let{return it.assertIsDisplayed()}
                    }
                    // If the actual matching child was still clipped, move the
                    // genuine scrollable viewport with its actual vertical
                    // ScrollBy action; reacquire after layout. Both directions
                    // are bounded, never tap a clipped/zero-sized node.
                    val delta=listOf(180f,-360f,540f,-720f,900f,-1080f)[attempt]
                    val scrolls=composeRule.onAllNodes(vertical)
                    for(index in scrolls.fetchSemanticsNodes().indices.reversed()) {
                        try {scrolls[index].performSemanticsAction(SemanticsActions.ScrollBy){move->move(0f,delta)}}
                        catch(_:AssertionError){}catch(_:IllegalStateException){}
                        composeRule.waitForIdle()
                        shown()?.let{return it.assertIsDisplayed()}
                    }
                }
                composeRule.waitUntil(15000){shown()!=null}
                return shown()!!.assertIsDisplayed()
            } catch(e:Throwable){throw AssertionError(diagnostics(label),e)}
        }
        fun requireText(label:String,substring:Boolean=false) {locate(hasText(label,substring=substring),label)}
        fun tap(label:String){locate(hasText(label) and hasClickAction(),label).performClick()}
        fun waitPicker(){val end=System.currentTimeMillis()+20000L
            while(device.currentPackageName !in pickers && System.currentTimeMillis()<end) Thread.sleep(150)
            if(device.currentPackageName !in pickers) fail(diagnostics("CreateDocument did not open"))}
        fun clickFresh(find:()->UiObject2?,timeout:Long):Boolean {
            val end=System.currentTimeMillis()+timeout
            do { try {val n=find();if(n!=null && !n.visibleBounds.isEmpty){n.click();return true}}
                catch(_:StaleObjectException){};Thread.sleep(150)
            } while(System.currentTimeMillis()<end)
            return false
        }
        fun saveFixture() {
            waitPicker()
            fun currentRoot():Boolean = pickers.any { pkg ->
                // Actual API35 breadcrumb and API26 toolbar title; never
                // confuse the root drawer row with a breadcrumb under it.
                device.findObject(By.res(pkg,"breadcrumb_text").text("Polino Export Fixtures"))?.let{!it.visibleBounds.isEmpty}==true ||
                    device.findObject(By.res(pkg,"toolbar"))?.children?.any{
                        it.text=="Polino Export Fixtures" && !it.visibleBounds.isEmpty
                    }==true
            }
            fun keyboardVisible():Boolean =
                device.findObject(By.pkg("com.google.android.inputmethod.latin"))?.let{!it.visibleBounds.isEmpty}==true
            fun hideActualKeyboard() {
                // API26 R03 actual IME covered the entire container_save.
                // Back is used only while that real IME is visibly foreground;
                // require the real picker remains open before proceeding.
                if(keyboardVisible()) {
                    device.pressBack()
                    val end=System.currentTimeMillis()+8000L
                    while(keyboardVisible() && System.currentTimeMillis()<end)Thread.sleep(150)
                    if(keyboardVisible() || device.currentPackageName !in pickers)
                        fail(diagnostics("Actual keyboard did not dismiss within picker"))
                }
            }
            fun rootMenu():UiObject2?=device.findObject(By.desc("Show roots"))
                ?:device.findObject(By.desc("Open navigation drawer"))
                ?:pickers.firstNotNullOfOrNull{pkg->device.findObject(By.res(pkg,"toolbar"))?.children?.firstOrNull{
                    it.contentDescription in setOf("Show roots","Open navigation drawer")}}
            fun rootRow():UiObject2? {
                val label=device.findObject(By.res("android:id/title").text("Polino Export Fixtures")) ?: return null
                var node:UiObject2?=label
                repeat(4) {
                    if(node?.isClickable==true && node?.visibleBounds?.isEmpty==false)return node
                    node=node?.parent
                }
                return label
            }
            hideActualKeyboard()
            // DocumentsUI can already remember the private synthetic root on
            // the next file export. Do not reopen drawer or select unrelated
            // Downloads; only change root when its actual title differs.
            if(!currentRoot()) {
                repeat(2) {
                    if(!currentRoot()) {
                        if(!clickFresh(::rootMenu,10000)) fail(diagnostics("Actual create root drawer"))
                        if(!clickFresh(::rootRow,15000)) fail(diagnostics("Actual isolated write root row"))
                        val until=System.currentTimeMillis()+10000L
                        while(!currentRoot() && System.currentTimeMillis()<until)Thread.sleep(150)
                    }
                }
            }
            if(!currentRoot()) fail(diagnostics("Actual export root selection"))
            hideActualKeyboard()
            fun save():UiObject2? {
                val button=device.findObject(By.res("android:id/button1").text("SAVE"))
                    ?:device.findObject(By.text("Save"))
                    ?:device.findObject(By.text("SAVE"))
                    ?:pickers.firstNotNullOfOrNull{pkg->device.findObject(By.res(pkg,"action_menu_save")) ?: device.findObject(By.res(pkg,"button_save"))}
                return button?.takeIf{it.isClickable && it.isEnabled && !it.visibleBounds.isEmpty}
            }
            if(!clickFresh(::save,12000)) fail(diagnostics("Actual picker save action"))
            val end=System.currentTimeMillis()+15000L
            while(device.currentPackageName!=context.packageName && System.currentTimeMillis()<end)Thread.sleep(150)
            if(device.currentPackageName!=context.packageName) fail(diagnostics("Actual result return"))
        }

        ActivityScenario.launch(MainActivity::class.java).use {
            repeat(80) {
                if(context.getSharedPreferences("polino_finance_v1",Context.MODE_PRIVATE).getBoolean("sms_pattern_seeds_v1",false))return@repeat
                delay(250)
            }
            listOf("com.android.permissioncontroller","com.google.android.permissioncontroller","com.android.packageinstaller").forEach{pkg->
                device.findObject(By.res(pkg,"permission_deny_button"))?.click()
            }
            val before=repo.captureManualBackupV4(budgets)
            tap("گزارش‌ها")
            requireText("درآمد: ${money(dbl)}")
            requireText("هزینه: ${money(cost)}")
            requireText("مانده: ${money(-11L)}")
            requireText("بیشتر از بودجه: ${money(cost-max.exact())}")
            requireText("فایل پشتیبان خام نیست",true)
            tap("خروجی CSV (اکسل)");saveFixture()
            requireText("خروجی CSV 5 تراکنش انجام شد.")
            val csv=context.contentResolver.openInputStream(uri("csv"))!!.use{it.readBytes().toString(Charsets.UTF_8)}
            assertEquals(transactionsToCsv(repo.getAll()),csv)
            assertTrue(csv.contains("'=1+1,'$max,"))
            assertTrue(csv.contains("'+fixture,'$max,"))
            assertTrue(csv.contains("\"'\t@SUM(1,2)\""))
            assertTrue(csv.contains("tiny,11,"))
            tap("خروجی اکسل (.xlsx)");tap("ایجاد فایل Excel");saveFixture()
            requireText("خروجی اکسل انجام شد.")
            val xlsx=context.contentResolver.openInputStream(uri("xlsx"))!!.use{it.readBytes()}
            val zip=entries(xlsx);val shared=xml(zip.getValue("xl/sharedStrings.xml")).getElementsByTagName("t")
            fun string(index:Int)=shared.item(index).textContent
            fun cell(sheet:String,address:String):Pair<String,String> {
                val nodes=xml(zip.getValue(sheet)).getElementsByTagName("c")
                for(i in 0 until nodes.length){val e=nodes.item(i) as Element
                    if(e.getAttribute("r")==address){
                        val type=e.getAttribute("t");val v=e.getElementsByTagName("v").item(0).textContent
                        return type to if(type=="s")string(v.toInt()) else v
                    }}
                fail("Missing XLSX cell $address");return "" to ""
            }
            assertEquals("s" to dbl.toString(),cell("xl/worksheets/sheet1.xml","B2"))
            assertEquals("s" to cost.toString(),cell("xl/worksheets/sheet1.xml","B3"))
            assertEquals("" to "-11",cell("xl/worksheets/sheet1.xml","B4"))
            assertEquals("s" to cost.toString(),cell("xl/worksheets/sheet3.xml","B2"))
            assertTrue((0 until shared.length).map{string(it)}.contains("=1+1"))
            assertTrue((0 until shared.length).map{string(it)}.contains("  _x005F_x0041_ & <x>"))
            assertTrue(zip.filterKeys{it.startsWith("xl/worksheets/")}.values.all{xml(it).getElementsByTagName("f").length==0})
            tap("خروجی PDF گزارش ماه");saveFixture()
            requireText("خروجی PDF انجام شد.")
            val pdf=context.contentResolver.openInputStream(uri("pdf"))!!.use{it.readBytes()}
            assertTrue(pdf.copyOfRange(0,5).toString(Charsets.US_ASCII)=="%PDF-")
            // Real framework render of the actual exported file. PdfRenderer
            // has no reliable text extraction, so exact line content is also
            // independently tested by the pure production line-builder test.
            context.contentResolver.openFileDescriptor(uri("pdf"),"r")!!.let{fd->
                PdfRenderer(fd).use{renderer->
                    assertTrue(renderer.pageCount>0)
                    renderer.openPage(0).use{page->
                        val bitmap=Bitmap.createBitmap(page.width,page.height,Bitmap.Config.ARGB_8888)
                        bitmap.eraseColor(android.graphics.Color.WHITE)
                        page.render(bitmap,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        val pixels=IntArray(bitmap.width*bitmap.height)
                        bitmap.getPixels(pixels,0,bitmap.width,0,0,bitmap.width,bitmap.height)
                        assertTrue(pixels.count{it!=android.graphics.Color.WHITE}>500)
                        bitmap.recycle()
                    }
                }
            }
            val lines=monthlyPdfLines(ym,"همه حساب‌ها",repo.getAll(),repo.getAll(),budgets.getBudgets(ym))
            assertEquals("درآمد: ${money(dbl)}",lines[1]);assertEquals("هزینه: ${money(cost)}",lines[2])
            assertEquals("مانده: ${money(-11L)}",lines[3])
            assertEquals(before,repo.captureManualBackupV4(budgets))
        }
    }
}
