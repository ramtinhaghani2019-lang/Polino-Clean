package com.polino.app.dashboard

import com.polino.app.data.exact
import com.polino.app.data.sumExact
import com.polino.app.data.boundedMoneyRatio
import java.math.BigInteger

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.polino.app.data.AccountEntity
import com.polino.app.data.BudgetEntity
import com.polino.app.data.BudgetRepository
import com.polino.app.data.BudgetWriteResult
import com.polino.app.data.ReviewedBudgetWrite
import com.polino.app.data.CategoryEntity
import com.polino.app.data.DebtEntity
import com.polino.app.data.expenseCategoryNames
import com.polino.app.data.MoneyTransaction
import com.polino.app.data.TransactionRepository
import com.polino.app.backup.BackupSheet
import com.polino.app.data.nextJalaliYearMonth
import kotlinx.coroutines.launch

@Composable
fun ReportsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val transactionRepository = remember { TransactionRepository(context) }
    val budgetRepository = remember { BudgetRepository(context) }
    val scope = rememberCoroutineScope()
    var transactions by remember { mutableStateOf<List<MoneyTransaction>>(emptyList()) }
    var budgets by remember { mutableStateOf<List<BudgetEntity>>(emptyList()) }
    var accounts by remember { mutableStateOf<List<AccountEntity>>(emptyList()) }
    var selectedAccountId by remember { mutableStateOf("all") }
    var accountExpanded by remember { mutableStateOf(false) }
    var categories by remember { mutableStateOf<List<CategoryEntity>>(emptyList()) }
    var error by remember { mutableStateOf("") }
    var legacyMigrationNotice by remember { mutableStateOf("") }
    var info by remember { mutableStateOf("") }
    var showBudgetDialog by remember { mutableStateOf(false) }
    var budgetDeleteCandidate by remember { mutableStateOf<BudgetEntity?>(null) }
    var showBackupSheet by remember { mutableStateOf(false) }
    var debts by remember { mutableStateOf<List<DebtEntity>>(emptyList()) }
    var showExportSheet by remember { mutableStateOf(false) }
    var pendingExport by remember {
        mutableStateOf<Pair<ExportRange, ExportContent>?>(null)
    }

    var selectedYearMonth by remember { mutableStateOf(JalaliDate.currentJalaliYearMonth()) }
    var period by remember { mutableStateOf(ReportPeriod.MONTHLY) }
    /** لنگر بازه گزارشی؛ دکمه‌های ناوبری آن را جابه‌جا می‌کنند، نه «امروز» را. */
    var periodAnchorMillis by remember { mutableStateOf(System.currentTimeMillis()) }

    LaunchedEffect(Unit) {
        runCatching {
            legacyMigrationNotice = transactionRepository.migrateIfNeeded().notice()
            transactions = transactionRepository.getAll()
            accounts = transactionRepository.getAccounts()
            categories = transactionRepository.getCategories()
            debts = transactionRepository.getDebts()
        }.onFailure {
            error = "بارگذاری اطلاعات ناموفق بود. دوباره تلاش کنید."
        }
    }

    LaunchedEffect(selectedYearMonth) {
        budgets = budgetRepository.getBudgets(selectedYearMonth)
    }

    val csvExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching {
                    val viewed = transactionsInMonth(transactions, selectedYearMonth).filter {
                        selectedAccountId == "all" || it.accountId == selectedAccountId
                    }
                    context.contentResolver.openOutputStream(uri)?.use { stream ->
                        stream.write(transactionsToCsv(viewed).toByteArray(Charsets.UTF_8))
                    } ?: throw IllegalStateException("no output stream")
                    viewed.size
                }.onSuccess { count -> info = "خروجی CSV $count تراکنش انجام شد." }
                    .onFailure { error = "خروجی CSV ناموفق بود. دوباره تلاش کنید." }
            }
        }
    }

    val pdfExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching {
                    val viewed = transactionsInMonth(transactions, selectedYearMonth).filter {
                        selectedAccountId == "all" || it.accountId == selectedAccountId
                    }
                    val accountLabel = if (selectedAccountId == "all") "همه حساب‌ها"
                    else accounts.firstOrNull { it.id == selectedAccountId }?.name ?: "همه حساب‌ها"
                    val lines = monthlyPdfLines(selectedYearMonth,accountLabel,viewed,transactions,budgets)
                    context.contentResolver.openOutputStream(uri)?.use { stream ->
                        writePdfReport(stream, lines)
                    } ?: throw IllegalStateException("no output stream")
                }.onSuccess { info = "خروجی PDF انجام شد." }
                    .onFailure { error = "خروجی PDF ناموفق بود. دوباره تلاش کنید." }
            }
        }
    }

    val xlsxExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching {
                    val (range, content) = pendingExport
                        ?: (ExportRange.THIS_MONTH to ExportContent())
                    val bounds = exportRangeBounds(range, JalaliDate.currentJalaliYearMonth())
                    val viewed = transactions.filter {
                        it.dateMillis in bounds.startMillis until bounds.endExclusiveMillis &&
                            (selectedAccountId == "all" || it.accountId == selectedAccountId)
                    }
                    val debtList = debts.filter {
                        selectedAccountId == "all" || it.accountId == selectedAccountId
                    }
                    val sections = buildExportSections(viewed, debtList, content)
                    val encoded = sectionsToXlsx(sections)
                    context.contentResolver.openOutputStream(uri)?.use { stream ->
                        stream.write(encoded)
                    } ?: throw IllegalStateException("no output stream")
                }.onSuccess { info = "خروجی اکسل انجام شد." }
                    .onFailure { error = "خروجی اکسل ناموفق بود. دوباره تلاش کنید." }
            }
        }
    }

    val monthTransactionsAll = transactionsInMonth(transactions, selectedYearMonth)
    val monthTransactions = monthTransactionsAll.filter {
        selectedAccountId == "all" || it.accountId == selectedAccountId
    }
    /** پیشرفت بودجه همیشه نسبت به کل ماه سنجیده می‌شود، نه حساب فیلترشده. */
    val spentAll = spentByCategory(monthTransactionsAll)

    val nowMillis = System.currentTimeMillis()
    val periodTransactions = transactionsInPeriod(
        transactions, period, periodAnchorMillis, selectedYearMonth
    ).filter { selectedAccountId == "all" || it.accountId == selectedAccountId }
    val periodTotals = monthTotals(periodTransactions)
    val periodSpent = spentByCategory(periodTransactions)
    val periodTitle = when (period) {
        ReportPeriod.DAILY -> if (isSameJalaliDay(periodAnchorMillis, nowMillis)) {
            "امروز ${JalaliDate.formatJalali(periodAnchorMillis)}"
        } else {
            JalaliDate.formatJalali(periodAnchorMillis)
        }
        ReportPeriod.WEEKLY -> {
            val start = jalaliWeekStartMillis(periodAnchorMillis)
            "هفته ${JalaliDate.formatJalali(start)} تا " +
                JalaliDate.formatJalali(start + 6L * 24 * 60 * 60 * 1000)
        }
        ReportPeriod.MONTHLY -> "ماه ${JalaliDate.jalaliMonthDisplay(selectedYearMonth)}"
        ReportPeriod.YEARLY -> "سال ${jalaliYearOf(periodAnchorMillis)}"
    }
    /** آیا بازه لنگر همان بازه جاری است؟ اگر بله، دکمه «بعد» خاموش می‌شود. */
    val isAnchorCurrent = when (period) {
        ReportPeriod.DAILY -> isSameJalaliDay(periodAnchorMillis, nowMillis)
        ReportPeriod.WEEKLY -> jalaliWeekStartMillis(periodAnchorMillis) ==
            jalaliWeekStartMillis(nowMillis)
        ReportPeriod.MONTHLY -> selectedYearMonth == JalaliDate.currentJalaliYearMonth()
        ReportPeriod.YEARLY -> jalaliYearOf(periodAnchorMillis) == jalaliYearOf(nowMillis)
    }
    val periodFaName = when (period) {
        ReportPeriod.DAILY -> "روزانه"
        ReportPeriod.WEEKLY -> "هفتگی"
        ReportPeriod.MONTHLY -> "ماهانه"
        ReportPeriod.YEARLY -> "سالانه"
    }
    val periodBuckets = when (period) {
        ReportPeriod.DAILY -> bucketByHourOfDay(periodTransactions, periodAnchorMillis)
        ReportPeriod.WEEKLY -> bucketByWeekday(
            periodTransactions, jalaliWeekStartMillis(periodAnchorMillis)
        )
        ReportPeriod.MONTHLY -> bucketByDayOfMonth(periodTransactions, selectedYearMonth)
        ReportPeriod.YEARLY -> bucketByJalaliMonth(
            periodTransactions, jalaliYearOf(periodAnchorMillis)
        )
    }
    val maxBucket = (periodBuckets.maxOfOrNull { maxOf(it.income, it.expense) } ?: BigInteger.ZERO)
        .takeIf { it.signum() > 0 } ?: BigInteger.ONE

    val previousMonthTransactions = transactionsInMonth(
        transactions, JalaliDate.previousJalaliYearMonth(selectedYearMonth)
    ).filter { selectedAccountId == "all" || it.accountId == selectedAccountId }
    val radarInsights = spendingInsights(monthTransactions, previousMonthTransactions)

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Button(onClick = onBack) { Text("بازگشت") }
            Text("گزارش و بودجه", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
        }
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(start = 20.dp, top = 20.dp, end = 20.dp, bottom = 120.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (legacyMigrationNotice.isNotEmpty()) {
                item { Text(legacyMigrationNotice, color = MaterialTheme.colorScheme.error) }
            }
            item {
                Box {
                    OutlinedButton(onClick = { accountExpanded = true }) {
                        Text(
                            if (selectedAccountId == "all") "همه حساب‌ها"
                            else accounts.firstOrNull { it.id == selectedAccountId }?.name
                                ?: "همه حساب‌ها"
                        )
                    }
                    DropdownMenu(
                        expanded = accountExpanded,
                        onDismissRequest = { accountExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("همه حساب‌ها") },
                            onClick = { selectedAccountId = "all"; accountExpanded = false }
                        )
                        accounts.forEach { account ->
                            DropdownMenuItem(
                                text = { Text(account.name) },
                                onClick = { selectedAccountId = account.id; accountExpanded = false }
                            )
                        }
                    }
                }
            }
            item {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ReportPeriod.entries.forEach { entry ->
                        FilterChip(
                            selected = period == entry,
                            onClick = {
                                period = entry
                                periodAnchorMillis = System.currentTimeMillis()
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primary,
                                selectedLabelColor = Color.White
                            ),
                            label = {
                                Text(
                                    when (entry) {
                                        ReportPeriod.DAILY -> "روزانه"
                                        ReportPeriod.WEEKLY -> "هفتگی"
                                        ReportPeriod.MONTHLY -> "ماهانه"
                                        ReportPeriod.YEARLY -> "سالانه"
                                    }
                                )
                            }
                        )
                    }
                }
            }
            item {
                if (period == ReportPeriod.MONTHLY) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(onClick = {
                            selectedYearMonth = JalaliDate.previousJalaliYearMonth(selectedYearMonth)
                        }) { Text("ماه قبل") }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                Icons.Filled.DateRange,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                JalaliDate.jalaliMonthDisplay(selectedYearMonth),
                                style = MaterialTheme.typography.titleMedium
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                selectedYearMonth = nextJalaliYearMonth(selectedYearMonth)
                            },
                            enabled = selectedYearMonth != JalaliDate.currentJalaliYearMonth()
                        ) { Text("ماه بعد") }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(onClick = {
                            periodAnchorMillis = when (period) {
                                ReportPeriod.DAILY -> periodAnchorMillis - 24L * 60 * 60 * 1000
                                ReportPeriod.WEEKLY -> periodAnchorMillis - 7L * 24 * 60 * 60 * 1000
                                ReportPeriod.YEARLY -> shiftJalaliYear(periodAnchorMillis, -1)
                                ReportPeriod.MONTHLY -> periodAnchorMillis
                            }
                        }) { Text("دوره قبل") }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                Icons.Filled.DateRange,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(periodTitle, style = MaterialTheme.typography.titleMedium)
                        }
                        OutlinedButton(
                            onClick = {
                                periodAnchorMillis = when (period) {
                                    ReportPeriod.DAILY -> periodAnchorMillis + 24L * 60 * 60 * 1000
                                    ReportPeriod.WEEKLY -> periodAnchorMillis + 7L * 24 * 60 * 60 * 1000
                                    ReportPeriod.YEARLY -> shiftJalaliYear(periodAnchorMillis, 1)
                                    ReportPeriod.MONTHLY -> periodAnchorMillis
                                }
                            },
                            enabled = !isAnchorCurrent
                        ) { Text("دوره بعد") }
                    }
                }
            }
            item {
                // تم تیره: کارت تیره با بوردر بنفش؛ تم روشن: کارت روشن با بوردر بنفش.
                val isDarkSummary = MaterialTheme.colorScheme.background.luminance() < 0.5f
                val summaryContainer = if (isDarkSummary) ReportDarkCard else MaterialTheme.colorScheme.surface
                val summaryBorder = if (isDarkSummary) ReportDarkBorder else MaterialTheme.colorScheme.outline
                val summaryLabel = if (isDarkSummary) ReportDarkMuted else MaterialTheme.colorScheme.onSurfaceVariant
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(28.dp),
                    colors = CardDefaults.cardColors(containerColor = summaryContainer),
                    border = BorderStroke(1.dp, summaryBorder)
                ) {
                    Column(
                        Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "گزارش $periodTitle",
                            style = MaterialTheme.typography.titleMedium,
                            color = summaryLabel
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFF1E3A2F)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "↙",
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontWeight = FontWeight.Bold
                                    ),
                                    color = IncomeGreen
                                )
                            }
                            Text(
                                "درآمد: ${money(periodTotals.income)}",
                                color = IncomeGreen
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFF3D1F1F)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "↗",
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontWeight = FontWeight.Bold
                                    ),
                                    color = ExpenseRed
                                )
                            }
                            Text(
                                "هزینه: ${money(periodTotals.expense)}",
                                color = ExpenseRed
                            )
                        }
                        Text(
                            "مانده: ${money(periodTotals.income - periodTotals.expense)}",
                            style = MaterialTheme.typography.titleMedium,
                            color = if ((periodTotals.income - periodTotals.expense).signum() >= 0) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.error
                            }
                        )
                    }
                }
            }
            item {
                PeriodBucketChartCard(
                    title = "نمودار $periodFaName",
                    buckets = periodBuckets,
                    maxValue = maxBucket
                )
            }
            item { Text("هزینه‌ها به تفکیک دسته", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface) }
            val maxSpent = periodSpent.maxOfOrNull { it.second } ?: BigInteger.ONE
            if (periodSpent.isEmpty()) {
                item { Text("در این بازه هزینه‌ای ثبت نشده است.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            } else {
                periodSpent.forEach { (category, amount) ->
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(category, color = MaterialTheme.colorScheme.onSurface)
                                Text(money(amount), color = MaterialTheme.colorScheme.onSurface)
                            }
                            LinearProgressIndicator(
                                progress = {
                                    boundedMoneyRatio(amount,maxSpent)
                                },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }
            item { Text("رادار مالی", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface) }
            if (radarInsights.isEmpty()) {
                item { Text("هنوز داده‌ای برای تحلیل رادار نیست.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            } else {
                radarInsights.forEach { insight ->
                    item {
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                insight.text,
                                modifier = Modifier.padding(16.dp),
                                color = when (insight.kind) {
                                    RadarKind.UP -> MaterialTheme.colorScheme.error
                                    RadarKind.DOWN -> MaterialTheme.colorScheme.primary
                                    RadarKind.NEW -> MaterialTheme.colorScheme.secondary
                                }
                            )
                        }
                    }
                }
            }
            item { Text("روند ۶ ماه اخیر", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface) }
            val trendBase = if (selectedAccountId == "all") transactions
            else transactions.filter { it.accountId == selectedAccountId }
            val trend = monthlyTrend(trendBase, JalaliDate.lastJalaliYearMonths(6, selectedYearMonth))
            val maxTrend = (trend.maxOfOrNull { maxOf(it.income, it.expense) } ?: BigInteger.ZERO)
                .takeIf { it.signum() > 0 } ?: BigInteger.ONE
            item {
                CashFlowBarChartCard(months = trend, maxValue = maxTrend)
            }
            item { Text("بودجه‌های ماه ${JalaliDate.jalaliMonthDisplay(selectedYearMonth)}", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface) }
            if (budgets.isEmpty()) {
                item { Text("هنوز بودجه‌ای تعیین نشده است.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            budgets.forEach { budget ->
                val spentAmount = spentAll.firstOrNull { it.first == budget.category }?.second ?: BigInteger.ZERO
                val remaining = budget.limitAmount.exact() - spentAmount
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(budget.category, style = MaterialTheme.typography.titleMedium)
                                IconButton(onClick = {
                                    if(budgetDeleteCandidate==null)budgetDeleteCandidate=budget
                                }) {
                                    Icon(Icons.Default.Delete, contentDescription = "حذف بودجه")
                                }
                            }
                            Text("خرج شده: ${money(spentAmount)} از ${money(budget.limitAmount)}")
                            LinearProgressIndicator(
                                progress = {
                                    boundedMoneyRatio(spentAmount,budget.limitAmount.exact())
                                },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                if (remaining.signum() >= 0) {
                                    "باقی‌مانده: ${money(remaining)}"
                                } else {
                                    "بیشتر از بودجه: ${money(-remaining)}"
                                },
                                color = if (remaining.signum() >= 0) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.error
                                }
                            )
                        }
                    }
                }
            }
            item {
                Button(
                    onClick = { showBudgetDialog = true },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("تعیین بودجه")
                }
            }
            item { Text("پشتیبان‌گیری", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface) }
            item {
                Button(
                    onClick = { showBackupSheet = true },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (legacyMigrationNotice.isEmpty()) "پشتیبان کامل و بازیابی" else "پشتیبان بانک فعلی و بازیابی")
                }
            }
            item {
                Text("در CSV، متن‌های حساس و مبالغ ۱۶ رقمی و بزرگ‌تر برای باز شدن امن و بدون گرد کردن با پیشوند متنی ذخیره می‌شوند؛ فایل پشتیبان خام نیست. در XLSX مبالغ بزرگ به‌صورت متن دقیق‌اند.", style = MaterialTheme.typography.bodySmall)
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { csvExportLauncher.launch("polino-transactions.csv") }) {
                        Text("خروجی CSV (اکسل)")
                    }
                    Button(onClick = { pdfExportLauncher.launch("polino-report.pdf") }) {
                        Text("خروجی PDF گزارش ماه")
                    }
                }
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { showExportSheet = true }) {
                        Text("خروجی اکسل (.xlsx)")
                    }
                }
            }
            item {
                if (info.isNotEmpty()) Text(info, color = MaterialTheme.colorScheme.primary)
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        }
    }

    if (showBudgetDialog) {
        val reviewedMonth=remember { selectedYearMonth }
        val reviewedBudgets=remember { budgets.toList() }
        BudgetDialog(
            expenseCategories = expenseCategoryNames(categories),
            month=reviewedMonth,
            reviewedBudgets=reviewedBudgets,
            onDismiss = { showBudgetDialog = false },
            onReview = { key -> budgetRepository.currentReviewedBudget(reviewedMonth,key) },
            onSave = { input -> budgetRepository.writeReviewedBudget(input) },
            onApplied = { row ->
                // Commit already succeeded; the actual dialog closes before any
                // best-effort refresh, which cannot turn success into a retry.
                if(selectedYearMonth==row.yearMonth)budgets=budgets.filterNot{it.yearMonth==row.yearMonth&&it.category==row.category}+row
                showBudgetDialog=false
                scope.launch {
                    try {
                        val refreshed=budgetRepository.getBudgets(row.yearMonth)
                        if(selectedYearMonth==row.yearMonth)budgets=refreshed
                    }catch(e:kotlinx.coroutines.CancellationException){throw e}
                    catch(_:Exception){error="بودجه ذخیره شد؛ تازه‌سازی فهرست ناموفق بود."}
                }
            }
        )
    }

    budgetDeleteCandidate?.let { candidate ->
        ReviewedBudgetDeleteDialog(
            expected=candidate,
            onDismiss={budgetDeleteCandidate=null},
            onDelete={row->budgetRepository.removeReviewedBudget(row)},
            onReadLatest={row->budgetRepository.currentReviewedBudget(row.yearMonth,row.category)},
            onDeleted={row->
                if(selectedYearMonth==row.yearMonth)
                    budgets=budgets.filterNot{it.yearMonth==row.yearMonth&&it.category==row.category}
                budgetDeleteCandidate=null
                scope.launch {
                    try {
                        val refreshed=budgetRepository.getBudgets(row.yearMonth)
                        if(selectedYearMonth==row.yearMonth)budgets=refreshed
                    }catch(e:kotlinx.coroutines.CancellationException){throw e}
                    catch(_:Exception){error="بودجه حذف شد؛ تازه‌سازی فهرست ناموفق بود."}
                }
            },
            onLatest={old,latest->
                // A read-only review changes only the displayed card; a new
                // actual trash and separate confirmation are required.
                if(selectedYearMonth==old.yearMonth)
                    budgets=budgets.filterNot{it.yearMonth==old.yearMonth&&it.category==old.category}+listOfNotNull(latest)
                budgetDeleteCandidate=null
                if(latest==null)info="این بودجه دیگر وجود ندارد."
            }
        )
    }

    if (showBackupSheet) {
        BackupSheet(
            transactionRepository = transactionRepository,
            budgetRepository = budgetRepository,
            onRestored = {
                scope.launch {
                    runCatching {
                        transactions = transactionRepository.getAll()
                        accounts = transactionRepository.getAccounts()
                        categories = transactionRepository.getCategories()
                        debts = transactionRepository.getDebts()
                        budgets = budgetRepository.getBudgets(selectedYearMonth)
                    }.onFailure {
                        error = "بارگذاری اطلاعات گزارش پس از بازیابی ناموفق بود. دوباره تلاش کنید."
                    }
                }
            },
            onDismiss = { showBackupSheet = false }
        )
    }

    if (showExportSheet) {
        ExportSheet(
            onDismiss = { showExportSheet = false },
            onConfirm = { range, content ->
                pendingExport = range to content
                showExportSheet = false
                xlsxExportLauncher.launch("polino-transactions.xlsx")
            }
        )
    }

}


@Composable
private fun BudgetDialog(
    expenseCategories: List<String>,
    month:String,
    reviewedBudgets:List<BudgetEntity>,
    onDismiss: () -> Unit,
    onReview:suspend (String)->BudgetEntity?,
    onSave:suspend (ReviewedBudgetWrite)->BudgetWriteResult,
    onApplied:(BudgetEntity)->Unit
) {
    val draft=remember { BudgetReviewDraft(month,reviewedBudgets) }
    val scope=rememberCoroutineScope()
    var amount by remember { mutableStateOf("") }
    var categoryExpanded by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = {if(!draft.busy)onDismiss()},
        shape = RoundedCornerShape(28.dp),
        containerColor = if (MaterialTheme.colorScheme.background.luminance() < 0.5f) Color(0xFF1E1438) else MaterialTheme.colorScheme.surface,
        title = { Text("تعیین بودجه", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Box {
                    OutlinedButton(
                        onClick = { categoryExpanded = true },
                        enabled=draft.canChoose,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(draft.category?:"انتخاب دسته‌بندی")
                    }
                    DropdownMenu(
                        expanded = categoryExpanded && draft.canChoose,
                        onDismissRequest = { categoryExpanded = false }
                    ) {
                        expenseCategories.forEach { item ->
                            DropdownMenuItem(
                                text = { Text(item) },
                                onClick = { draft.select(item); categoryExpanded = false }
                            )
                        }
                    }
                }
                Text(draft.priorText)
                OutlinedTextField(
                    value = amount,
                    onValueChange = { newAmount -> amount = newAmount },
                    enabled=!draft.busy,
                    label = { Text("سقف بودجه به تومان") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true
                )
                if (draft.validation.isNotEmpty()) {
                    Text(draft.validation, color = MaterialTheme.colorScheme.error)
                }
                if(draft.stale) {
                    OutlinedButton(onClick={scope.refreshBudgetDraft(draft,onReview)},enabled=!draft.busy,
                        modifier=Modifier.fillMaxWidth()) {Text(if(draft.reviewing)"در حال بررسی…" else "بررسی دوباره")}
                }
            }
        },
        confirmButton = {
            Button(onClick = {scope.submitBudgetDraft(draft,amount,onSave,onApplied)},enabled=draft.canSave) {
                Text(if(draft.saving)"در حال ذخیره…" else "ذخیره")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss,enabled=!draft.busy) { Text("انصراف") }
        }
    )
}

private val ReportDarkCard = Color(0xFF1E1438)
private val ReportDarkBorder = Color(0xFF3D3368)
private val ReportDarkMuted = Color(0xFFB3ACD6)
private val IncomeGreen = Color(0xFF34C89E)
private val ExpenseRed = Color(0xFFFF6B6B)

@Composable
private fun PeriodBucketChartCard(
    title: String,
    buckets: List<PeriodBucket>,
    maxValue: BigInteger
) {
    var selectedIndex by remember { mutableStateOf(buckets.indices.lastOrNull() ?: -1) }
    val isDarkChart = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val chartContainer = if (isDarkChart) ReportDarkCard else MaterialTheme.colorScheme.surface
    val chartBorder = if (isDarkChart) ReportDarkBorder else MaterialTheme.colorScheme.outline
    val chartLabel = if (isDarkChart) ReportDarkMuted else MaterialTheme.colorScheme.onSurfaceVariant
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(containerColor = chartContainer),
        border = BorderStroke(1.dp, chartBorder)
    ) {
        Column(
            Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = chartLabel
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                buckets.forEachIndexed { index, bucket ->
                    Column(
                        modifier = Modifier
                            .size(width = 64.dp, height = 168.dp)
                            .clickable { selectedIndex = index },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Canvas(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(140.dp)
                        ) {
                            val barWidth = size.width * 0.28f
                            val incomeHeight =
                                boundedMoneyRatio(bucket.income,maxValue) * size.height
                            val expenseHeight =
                                boundedMoneyRatio(bucket.expense,maxValue) * size.height
                            drawRect(
                                color = IncomeGreen,
                                topLeft = Offset(size.width * 0.12f, size.height - incomeHeight),
                                size = Size(barWidth, incomeHeight)
                            )
                            drawRect(
                                color = ExpenseRed,
                                topLeft = Offset(size.width * 0.60f, size.height - expenseHeight),
                                size = Size(barWidth, expenseHeight)
                            )
                        }
                        Text(
                            bucket.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = chartLabel,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Canvas(modifier = Modifier.size(10.dp)) { drawRect(color = IncomeGreen) }
                    Text("درآمد", style = MaterialTheme.typography.labelSmall, color = chartLabel)
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Canvas(modifier = Modifier.size(10.dp)) { drawRect(color = ExpenseRed) }
                    Text("هزینه", style = MaterialTheme.typography.labelSmall, color = chartLabel)
                }
            }
            val selected = buckets.getOrNull(selectedIndex)
            if (selected != null) {
                Text(
                    "${selected.label}: " +
                        "درآمد ${money(selected.income)} · هزینه ${money(selected.expense)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
private fun CashFlowBarChartCard(months: List<MonthTrend>, maxValue: BigInteger) {
    var selectedIndex by remember { mutableStateOf(months.indices.lastOrNull() ?: -1) }
    val isDarkChart = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val chartContainer = if (isDarkChart) ReportDarkCard else MaterialTheme.colorScheme.surface
    val chartBorder = if (isDarkChart) ReportDarkBorder else MaterialTheme.colorScheme.outline
    val chartLabel = if (isDarkChart) ReportDarkMuted else MaterialTheme.colorScheme.onSurfaceVariant
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(containerColor = chartContainer),
        border = BorderStroke(1.dp, chartBorder)
    ) {
        Column(
            Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                "نمودار جریان مالی",
                style = MaterialTheme.typography.titleMedium,
                color = chartLabel
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                months.forEachIndexed { index, month ->
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clickable { selectedIndex = index },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Canvas(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(140.dp)
                        ) {
                            val barWidth = size.width * 0.28f
                            val incomeHeight =
                                boundedMoneyRatio(month.income,maxValue) * size.height
                            val expenseHeight =
                                boundedMoneyRatio(month.expense,maxValue) * size.height
                            drawRect(
                                color = IncomeGreen,
                                topLeft = Offset(size.width * 0.12f, size.height - incomeHeight),
                                size = Size(barWidth, incomeHeight)
                            )
                            drawRect(
                                color = ExpenseRed,
                                topLeft = Offset(size.width * 0.60f, size.height - expenseHeight),
                                size = Size(barWidth, expenseHeight)
                            )
                        }
                        Text(
                            JalaliDate.jalaliMonthDisplay(month.yearMonth).substringBefore(" "),
                            style = MaterialTheme.typography.labelSmall,
                            color = chartLabel,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Canvas(modifier = Modifier.size(10.dp)) { drawRect(color = IncomeGreen) }
                    Text("درآمد", style = MaterialTheme.typography.labelSmall, color = chartLabel)
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Canvas(modifier = Modifier.size(10.dp)) { drawRect(color = ExpenseRed) }
                    Text("هزینه", style = MaterialTheme.typography.labelSmall, color = chartLabel)
                }
            }
            val selected = months.getOrNull(selectedIndex)
            if (selected != null) {
                Text(
                    "${JalaliDate.jalaliMonthDisplay(selected.yearMonth)}: " +
                        "درآمد ${money(selected.income)} · هزینه ${money(selected.expense)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}
