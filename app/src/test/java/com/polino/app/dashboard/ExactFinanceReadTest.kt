package com.polino.app.dashboard

import com.polino.app.data.*
import java.math.BigInteger
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

class ExactFinanceReadTest {
    private val max = Long.MAX_VALUE
    private val doubleMax = BigInteger("18446744073709551614")
    private val ym = "1405-08"
    private val day = JalaliDate.jalaliToMillis(1405,8,12)
    private fun tx(id:String, amount:Long, income:Boolean=false, category:String="سایر",account:String="main", title:String=id,note:String="") =
        MoneyTransaction(id,title,amount,income,category,day,account,note)
    private val rows = listOf(tx("i1",max,true),tx("i2",max,true),tx("e1",max),tx("e2",max),tx("e3",11))
    @Test fun exactBalancesAndAllPeriodBucketsNeverNarrow() {
        val expense = doubleMax + 11L.exact()
        assertEquals(MonthTotals(doubleMax,expense),monthTotals(rows))
        assertEquals((-11L).exact(),accountBalance(rows,"main"))
        assertEquals(doubleMax.negate() - 11L.exact(), accountBalance(rows.filterNot{it.income},"main"))
        assertEquals(doubleMax,accountBalance(rows.filter{it.income},"main"))
        // Long.MIN_VALUE remains exactly representable even when negated.
        assertEquals(BigInteger("9223372036854775808"),accountBalance(listOf(tx("legacy",Long.MIN_VALUE)),"main"))
        assertEquals(listOf("سایر" to expense),spentByCategory(rows))
        val buckets = listOf(bucketByHourOfDay(rows,day),bucketByWeekday(rows,jalaliWeekStartMillis(day)),
            bucketByDayOfMonth(rows,ym),bucketByJalaliMonth(rows,1405))
        buckets.forEach { bucket ->
            assertEquals(doubleMax,bucket.sumExactValues{it.income})
            assertEquals(expense,bucket.sumExactValues{it.expense})
            assertEquals(1,bucket.count{it.income.signum()!=0})
        }
        assertEquals(DayTotal(12,doubleMax,expense),dailyTotals(rows,ym)[11])
        assertEquals(MonthTrend(ym,doubleMax,expense),monthlyTrend(rows,listOf(ym)).single())
    }
    @Test fun strictBudgetThresholdOrderingAndRadarPriority() {
        val near = max.exact() * 4L.exact() / 5L.exact()
        val at = near + BigInteger.ONE // smallest integral amount >= 80%
        val data=listOf(tx("below",near.toLong(),category="below"),tx("at",at.toLong(),category="at"),
            tx("almost",max-1,category="almost"),tx("equal",max,category="equal"),
            tx("over1",max,category="over"),tx("over2",max,category="over"))
        val budgets=listOf("below","at","almost","equal","over").map{BudgetEntity(ym,it,max)}
        assertEquals(listOf("almost","at"),nearingCategories(data,budgets).map{it.category})
        assertEquals(OverspentCategory("over",doubleMax,max.exact()),overspentCategories(data,budgets).single())
        val cur=listOf(tx("a1",max,category="old"),tx("a2",max,category="old"),tx("new",1,category="new"))
        val old=listOf(tx("prior",1,category="old"))
        val insights=spendingInsights(cur,old)
        assertEquals(listOf(RadarKind.NEW,RadarKind.UP),insights.map{it.kind})
        assertTrue(insights[1].text.contains(money(doubleMax-BigInteger.ONE)))
        assertTrue(spendingInsights(old,cur).last().text.contains(money(doubleMax)))
    }
    @Test fun exactDebtChequeAndGoalTotalsAndCompletion() {
        val debts=listOf(DebtEntity("d1","same",max,true),DebtEntity("d2","same",max,true),
            DebtEntity("p1","other",max,false),DebtEntity("p2","other",max,false),
            DebtEntity("s","same",max,true,true))
        assertEquals(doubleMax to doubleMax,unsettledTotals(debts))
        val cheques=listOf(ChequeReminderEntity("c1","one",max,day),ChequeReminderEntity("c2","two",max,day),
            ChequeReminderEntity("c3","settled",max,day,true))
        assertEquals(doubleMax,openChequeRemindersTotal(cheques))
        val goal=GoalEntity("g","goal",max,"main",savedAmount=max-1)
        assertFalse(isGoalCompleted(goal))
        assertEquals(99,exactMoneyPercent((max-1).exact(),max.exact()))
        assertEquals(100,exactMoneyPercent(max.exact(),max.exact()))
        assertEquals(0.5f,goalsOverallFraction(listOf(GoalEntity("a","a",max,"main",savedAmount=max),
            GoalEntity("b","b",max,"main",savedAmount=0))),0.00001f)
        assertEquals(0.5f,boundedMoneyRatio(doubleMax,doubleMax*2L.exact()),0.00001f)
        assertEquals(0f,boundedMoneyRatio(BigInteger.ONE,BigInteger.ZERO),0f)
    }
    @Test fun pdfLinesUseExactSignedAmountAndBudgets() {
        val lines=monthlyPdfLines(ym,"همه حساب‌ها",rows,rows,listOf(BudgetEntity(ym,"سایر",max)))
        assertEquals("درآمد: ${money(doubleMax)}",lines[1])
        assertEquals("هزینه: ${money(doubleMax+11L.exact())}",lines[2])
        assertEquals("مانده: ${money(-11L)}",lines[3])
        assertTrue(lines.contains("سایر: ${money(doubleMax+11L.exact())} از ${money(max)}"))
    }
    @Test fun csvLargeNumbersAreTextAndUntrustedCellsAreQuotedAndPrefixed() {
        val list=listOf(tx("a",max,title="=1+1",note="\t@SUM(1,2)"),tx("b",-123,title="normal",note=" +unsafe"),
            tx("c",999999999999999L,title="small",note="quoted,\"x\""),
            tx("d",1000000000000000L,title="-text",note="\rcontrol"))
        val csv=transactionsToCsv(list)
        assertTrue(csv.contains("'=1+1,'$max,"))
        assertTrue(csv.contains("\"'\t@SUM(1,2)\""))
        assertTrue(csv.contains("normal,-123,"))
        assertTrue(csv.contains("' +unsafe"))
        assertTrue(csv.contains("small,999999999999999,"))
        assertTrue(csv.contains("'-text,'1000000000000000,"))
        assertTrue(csv.contains("\"'\rcontrol\""))
        assertTrue(csv.contains("\"quoted,\"\"x\"\"\""))
    }
    private fun zip(bytes:ByteArray): Map<String,String> = buildMap {
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while(true){val e=z.nextEntry?:break;put(e.name,z.readBytes().toString(Charsets.UTF_8))}
        }
    }
    @Test fun xlsxHighMoneyTypedTextSmallNumericAndUntrustedTextNeverFormula() {
        val section=XlsxSection("exact",listOf("title","amount"),listOf(
            listOf(XlsxCell.Text("=1+1"),XlsxCell.Number(doubleMax)),
            listOf(XlsxCell.Text("  _x0041_ & <x>\r"),XlsxCell.Number(-999999999999999L)),
            listOf(XlsxCell.Text("@text"),XlsxCell.Number(BigInteger("-1000000000000000")))
        ))
        val entries=zip(sectionsToXlsx(listOf(section)))
        entries.values.forEach { DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(ByteArrayInputStream(it.toByteArray(Charsets.UTF_8))) }
        val sheet=entries.getValue("xl/worksheets/sheet1.xml")
        val shared=entries.getValue("xl/sharedStrings.xml")
        assertTrue(sheet.contains("r=\"B2\" t=\"s\""))
        assertTrue(sheet.contains("r=\"B3\"><v>-999999999999999</v>"))
        assertTrue(sheet.contains("r=\"B4\" t=\"s\""))
        assertTrue(shared.contains("count=\"7\""))
        assertTrue(shared.contains("xml:space=\"preserve\""))
        assertTrue(shared.contains("=1+1"))
        assertTrue(shared.contains("  _x005F_x0041_ &amp; &lt;x&gt;&#xD;"))
        assertTrue(shared.contains(doubleMax.toString()))
        assertTrue(shared.contains("-1000000000000000"))
        assertFalse(sheet.contains("<f>"))
        val old=zip(transactionsToXlsx(listOf(tx("one",max,title="=formula"))))
        assertTrue(old.getValue("xl/worksheets/sheet1.xml").contains("r=\"B2\" t=\"s\""))
        val bad=section.copy(rows=listOf(listOf(XlsxCell.Text("bad\u0001"),XlsxCell.Number(1))))
        assertTrue(runCatching{sectionsToXlsx(listOf(bad))}.isFailure)
    }
}
