package com.polino.app.backup

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.polino.app.dashboard.ExportContent
import com.polino.app.dashboard.ExportRange
import com.polino.app.dashboard.ExportSheet
import com.polino.app.dashboard.JalaliDate
import com.polino.app.dashboard.buildExportSections
import com.polino.app.dashboard.exportRangeBounds
import com.polino.app.dashboard.sectionsToXlsx
import com.polino.app.data.BackupData
import com.polino.app.data.BudgetRepository
import com.polino.app.data.TransactionRepository
import com.polino.app.data.fullBackupToJson
import com.polino.app.data.BackupFormat
import com.polino.app.data.BackupImport
import com.polino.app.data.BackupImportIssue
import com.polino.app.data.*
import com.polino.app.data.readBackupImportText
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val SheetDark = Color(0xFF1E1438)
private val SheetMuted = Color(0xFFB3ACD6)
private val SheetPurple = Color(0xFFA855F7)
private val SheetGreen = Color(0xFF64C0AB)

private const val V2_COVERAGE_NOTICE =
    "پشتیبان نسخهٔ ۲ همهٔ اطلاعات را شامل نمی‌شود: بدهی و طلب، کارها، رویدادها، دارایی‌ها، " +
        "الگوهای پیامک و یادآورهای چک در فایل ذخیره نمی‌شوند. " +
        "در بازیابی فعلی، رنگ، آیکون، والد و نوع سرمایه‌گذاری دسته‌ها حفظ نمی‌شوند؛ " +
        "دسته‌های موجود هم جایگزین نمی‌شوند. بازیابی فعلی یک عملیات یکپارچهٔ بازگشت‌پذیر نیست."

private fun mergeIssueMessage(issues: List<V3MergeIssue>): String =
    issues.take(5).joinToString("؛ ") {
        val detail = when (it.code) {
            V3MergeIssueCode.PROVENANCE_CONFLICT -> "تعارض هویت یا سابقهٔ حذف پیامک؛ ورود متوقف شد"
            V3MergeIssueCode.CONFLICT -> "رکورد هم‌شناسه متفاوت است"
            V3MergeIssueCode.INVALID_REFERENCE -> "اتصال به حساب یا دسته نامعتبر است"
            V3MergeIssueCode.STALE_BASELINE, V3MergeIssueCode.PLAN_ALREADY_USED -> "اطلاعات پس از بررسی تغییر کرده؛ دوباره بررسی کنید"
            V3MergeIssueCode.DUPLICATE_IDENTITY -> "شناسه تکراری است"
            V3MergeIssueCode.INVALID_INPUT -> "مقدار نامعتبر است"
            V3MergeIssueCode.READ_FAILED -> "خواندن اطلاعات ناموفق بود"
            V3MergeIssueCode.WRITE_FAILED -> "ثبت تأیید نشد؛ وضعیت را دوباره بررسی کنید"
            V3MergeIssueCode.FINALIZATION_WARNING -> "پایان عملیات نیازمند بررسی دوباره است"
        }
        "$detail [${it.table}${it.key?.let { k -> ": $k" } ?: ""}${it.field?.let { f -> " / $f" } ?: ""}]"
    }

private fun mergeSummaryText(summary: V3MergeSummary): String =
    "جدید: ${summary.newRows} • یکسان: ${summary.identical} • فقط در گوشی: ${summary.retained}\n" +
        summary.tables.entries.joinToString("\n") { (table, count) ->
            "$table: ${count.newRows} جدید، ${count.identical} یکسان، ${count.retained} حفظ‌شده"
        }

private fun rejectedBackupMessage(rejected: BackupImport.Rejected): String {
    val detail = when (rejected.issue) {
        BackupImportIssue.MALFORMED -> "ساختار فایل یا پایان آن معتبر نیست."
        BackupImportIssue.UNSUPPORTED_VERSION -> "نسخهٔ پشتیبان پشتیبانی نمی‌شود."
        BackupImportIssue.INVALID_MARKER -> "نشانگر نسخه یا ساختار ردیف‌ها معتبر نیست."
        BackupImportIssue.UNKNOWN_TYPE -> "نوعی از داده‌های فایل پشتیبانی نمی‌شود."
        BackupImportIssue.UNKNOWN_FIELD -> "فیلدی ناشناخته در فایل وجود دارد."
        BackupImportIssue.REQUIRED_FIELD -> "فیلد ضروری یک ردیف وجود ندارد."
        BackupImportIssue.INVALID_VALUE -> "مقدار یا محدودهٔ یک فیلد معتبر نیست."
        BackupImportIssue.DUPLICATE -> "شناسه، کلید یا اتصال تکراری یا مبهم است."
        BackupImportIssue.NO_STABLE_ID -> "شناسهٔ مطمئن رکورد وجود ندارد؛ برای جلوگیری از ثبت تکراری، ورود این فایل ممکن نیست."
        BackupImportIssue.TOO_LARGE -> "حجم فایل بیش از حد مجاز است."
    }
    val location = rejected.row?.let { " ردیف $it." } ?: ""
    return "$detail$location بازیابی انجام نشد و هیچ داده‌ای از این فایل وارد نشد."
}

/**
 * ورق «پشتیبان‌گیری و بازیابی» عین ورق پرگار: فهرست یکپارچه تاریخ‌دار
 * پشتیبان‌ها (دستی + خودکار؛ تاریخ + ساعت + اندازه + اشتراک + دکمه سبز
 * بازیابی برای هر فایل)، دکمه بنفش «ایجاد پشتیبان جدید»، دکمه «انتخاب
 * فایل پشتیبان از حافظه»، ردیف «خروج گزارش مالی اکسل» و دکمه بنفش بستن.
 * پشتیبان‌گیری خودکار روزانه در پوشه Documents/PolinoBackups فعال است و
 * پشتیبان‌های خودکار قدیمی‌تر از ۷ روز در هر اسکن حذف می‌شوند؛ پشتیبان‌های
 * دستی در حافظه داخلی برنامه‌اند و هرگز خودکار حذف نمی‌شوند.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BackupSheet(
    transactionRepository: TransactionRepository,
    budgetRepository: BudgetRepository,
    onRestored: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val mainScroll = rememberScrollState()
    val timeFormat = remember { SimpleDateFormat("HH:mm", Locale.US) }
    var files by remember { mutableStateOf<List<ListedBackup>>(emptyList()) }
    var message by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var unconfirmedLegacySource by remember { mutableStateOf<Boolean?>(null) }
    var pendingRestore by remember { mutableStateOf<BackupImport.Accepted?>(null) }
    var restoreBusy by remember { mutableStateOf(false) }
    var v3Input by remember { mutableStateOf<CompleteBackupV3?>(null) }
    var v4Metadata by remember { mutableStateOf<List<SmsProvenanceRecord>?>(null) }
    val versionLabel = if (v4Metadata == null) "۳" else "۴"
    var v3PrimaryPlan by remember { mutableStateOf<V3PrimaryMergePlan?>(null) }
    var v3BudgetPlan by remember { mutableStateOf<V3BudgetMergePlan?>(null) }
    var v3Progress by remember { mutableStateOf(V3RestoreProgress()) }
    fun clearV3() {
        v3Input = null
        v4Metadata = null
        v3PrimaryPlan = null
        v3BudgetPlan = null
        v3Progress = V3RestoreProgress()
    }
    var showExportSheet by remember { mutableStateOf(false) }
    var pendingExport by remember {
        mutableStateOf<Pair<ExportRange, ExportContent>?>(null)
    }

    // The operator may have scrolled to an action at the bottom of the sheet.
    // Bring its result into view; otherwise success/failure and the separate
    // budget review can be above the visible viewport.
    LaunchedEffect(message, error, restoreBusy) {
        if (!restoreBusy && (message.isNotEmpty() || error.isNotEmpty())) mainScroll.scrollTo(0)
    }

    fun refreshFiles() {
        scope.launch {
            // Listing is read-only: retention follows successful verified automatic publication.
            val manual = runCatching { listBackupFiles(context) }.getOrDefault(emptyList())
            val auto = listDocumentsAutoBackups(context)
            val privateV3 = withContext(Dispatchers.IO) { listPrivateAutoCompleteBackups(context) }
            files = mergeBackupLists(manual, auto, privateV3)
        }
    }

    LaunchedEffect(Unit) {
        unconfirmedLegacySource = transactionRepository.legacySourceUnconfirmed()
        refreshFiles()
    }

    fun shareFile(file: File) {
        runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "اشتراک پشتیبان"))
        }.onFailure {
            error = "اشتراک‌گذاری ناموفق بود. دوباره تلاش کنید."
        }
    }

    fun shareUri(uri: Uri) {
        runCatching {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "اشتراک پشتیبان"))
        }.onFailure {
            error = "اشتراک‌گذاری ناموفق بود. دوباره تلاش کنید."
        }
    }

    fun createBackup() {
        if (restoreBusy) return
        restoreBusy = true
        error = ""
        message = ""
        scope.launch {
            try {
                val data = transactionRepository.captureManualBackupV4(budgetRepository)
                val issues = withContext(Dispatchers.Default) { validateStandaloneV4(data) }
                if (!issues.valid) {
                    error = "پشتیبان ساخته نشد؛ داده‌های موجود نیاز به بررسی دارند. " + mergeIssueMessage(issues.legacyIssues) + if (issues.provenanceIssues.isNotEmpty()) " سابقهٔ هویت پیامک نامعتبر است." else ""
                } else {
                    withContext(Dispatchers.IO) { writeVerifiedManualV4(context, data, System.currentTimeMillis()) }
                    refreshFiles()
                    message = "پشتیبان دستی نسخهٔ ۴ ساخته و بازخوانی شد: ۱۷ جدول، شامل بودجه‌ها و سابقهٔ هویت پیامک. نسخه‌های قدیمی برنامه فایل نسخهٔ ۴ را نمی‌خوانند."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "ساخت پشتیبان ناموفق بود؛ فایل ناقص منتشر نشد. دوباره تلاش کنید."
            } finally { restoreBusy = false }
        }
    }

    fun reviewPrimary(data: CompleteBackupV3) {
        scope.launch {
            try {
                when (val preview = transactionRepository.reviewPrimaryV3(data.primary, v4Metadata)) {
                    is V3MergePreview.Ready -> v3PrimaryPlan = preview.plan
                    is V3MergePreview.Rejected -> {
                        error = "ورود داده‌های اصلی انجام نشد. " + mergeIssueMessage(preview.issues)
                    }
                }
            } finally { restoreBusy = false }
        }
    }

    fun applyPrimary(plan: V3PrimaryMergePlan) {
        if (restoreBusy) return
        restoreBusy = true
        v3PrimaryPlan = null
        error = ""
        scope.launch {
            try {
                val result = transactionRepository.applyPrimaryV3(plan)
                v3Progress = V3RestoreProgress(primary = result)
                when (result) {
                    is V3MergeApply.Applied -> {
                        message = "داده‌های اصلی: ${result.summary.newRows} رکورد جدید، ${result.summary.identical} یکسان؛ بودجه‌ها هنوز وارد نشده‌اند."
                        onRestored()
                    }
                    is V3MergeApply.Rejected -> error = "داده‌های اصلی وارد نشدند. " + mergeIssueMessage(result.issues)
                    is V3MergeApply.Failed -> error = "ورود داده‌های اصلی تأیید نشد. " + mergeIssueMessage(listOf(result.issue))
                }
            } finally { restoreBusy = false }
        }
    }

    fun reviewBudgets() {
        val data = v3Input ?: return
        if (restoreBusy || !v3Progress.primaryCommitted) return
        restoreBusy = true
        error = ""
        scope.launch {
            try {
                when (val preview = transactionRepository.reviewBudgetsV3(budgetRepository, data.budgets)) {
                    is V3MergePreview.Ready -> v3BudgetPlan = preview.plan
                    is V3MergePreview.Rejected -> error = "داده‌های اصلی ثبت شده‌اند؛ بودجه‌ها وارد نشدند. " + mergeIssueMessage(preview.issues)
                }
            } finally { restoreBusy = false }
        }
    }

    fun applyBudgets(plan: V3BudgetMergePlan) {
        if (restoreBusy || !v3Progress.primaryCommitted) return
        restoreBusy = true
        v3BudgetPlan = null
        error = ""
        scope.launch {
            try {
                val result = transactionRepository.applyBudgetsV3(budgetRepository, plan)
                v3Progress = v3Progress.copy(budgets = result)
                when (result) {
                    is V3MergeApply.Applied -> {
                        message = if (v3Progress.complete)
                            "ورود دو بخش نسخهٔ $versionLabel پایان یافت؛ بودجه‌ها: ${result.summary.newRows} جدید، ${result.summary.identical} یکسان. داده‌های قبلی جایگزین نشدند."
                        else
                            "بودجه‌ها ثبت شدند؛ پایان عملیات نیازمند بررسی دوباره است."
                        if (result.warning != null) error = mergeIssueMessage(listOf(result.warning))
                        onRestored()
                    }
                    is V3MergeApply.Rejected -> error = "داده‌های اصلی ثبت شده‌اند؛ بودجه‌ها وارد نشدند. " + mergeIssueMessage(result.issues)
                    is V3MergeApply.Failed -> error = "داده‌های اصلی ثبت شده‌اند؛ ورود بودجه‌ها تأیید نشد. " + mergeIssueMessage(listOf(result.issue))
                }
            } finally { restoreBusy = false }
        }
    }

    fun applyRestore(accepted: BackupImport.Accepted) {
        if (restoreBusy || accepted.recordCount == 0) return
        restoreBusy = true
        error = ""
        message = ""
        scope.launch {
            try {
                val backup = accepted.data
                val issues = transactionRepository.applyLegacyPrimary(accepted)
                if (issues.isNotEmpty()) {
                    error = "هیچ داده‌ای از فایل وارد نشد. " + mergeIssueMessage(issues)
                    return@launch
                }
                if (accepted.format == BackupFormat.V2) {
                    backup.budgets.forEach { budgetRepository.setBudget(it.yearMonth, it.category, it.limitAmount) }
                }
                onRestored()
                message = if (accepted.format == BackupFormat.V2) {
                    "ورود بخش‌های پشتیبانی‌شده پایان یافت: ${backup.transactions.size} تراکنش در فایل. " +
                        "محدودیت‌های نسخهٔ ۲ و دسته‌ها همچنان برقرار است."
                } else {
                    "ورود ${backup.transactions.size} تراکنش پایان یافت."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "بازیابی به خطا رسید؛ ممکن است فقط بخشی از داده‌ها وارد شده باشد. " +
                    "پیش از تلاش دوباره، داده‌ها را بررسی کنید."
            } finally {
                restoreBusy = false
            }
        }
    }

    /** All file sources use one strict classifier, and confirmation reuses its result. */
    fun queueRestore(read: () -> String) {
        if (restoreBusy) return
        restoreBusy = true
        pendingRestore = null
        clearV3()
        error = ""
        message = ""
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { inspectBackupDocument(read()) }
                when (result) {
                    is BackupDocument.Rejected -> error = rejectedBackupMessage(result.issue)
                    is BackupDocument.Older -> {
                        if (result.accepted.recordCount == 0) {
                            error = "در فایل رکوردی برای ورود وجود ندارد؛ داده‌ای وارد نشد."
                        } else {
                            pendingRestore = result.accepted
                        }
                    }
                    is BackupDocument.V4 -> {
                        val validation = withContext(Dispatchers.Default) { validateStandaloneV4(result.data) }
                        if (!validation.valid) {
                            error = "فایل نسخهٔ ۴ نامعتبر است؛ داده‌ای وارد نشد. " + mergeIssueMessage(validation.legacyIssues)
                        } else {
                            v3Input = result.data.legacy
                            v4Metadata = result.data.provenance
                            when (val preview = transactionRepository.reviewPrimaryV3(result.data.legacy.primary, result.data.provenance)) {
                                is V3MergePreview.Ready -> v3PrimaryPlan = preview.plan
                                is V3MergePreview.Rejected -> error = "ورود داده‌های اصلی انجام نشد. " + mergeIssueMessage(preview.issues)
                            }
                        }
                    }
                    is BackupDocument.V3 -> {
                        val issues = withContext(Dispatchers.Default) { validateStandaloneV3(result.data) }
                        if (issues.isNotEmpty()) {
                            error = "فایل نسخهٔ ۳ دارای اتصال نامعتبر است؛ داده‌ای وارد نشد. " + mergeIssueMessage(issues)
                        } else {
                            v3Input = result.data
                            when (val preview = transactionRepository.reviewPrimaryV3(result.data.primary)) {
                                is V3MergePreview.Ready -> v3PrimaryPlan = preview.plan
                                is V3MergePreview.Rejected -> error = "ورود داده‌های اصلی انجام نشد. " + mergeIssueMessage(preview.issues)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "فایل خوانده نشد، رمزگذاری UTF-8 معتبر نیست یا حجم بیش از حد مجاز است؛ داده‌ای وارد نشد."
            } finally {
                restoreBusy = false
            }
        }
    }

    val pickFileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            queueRestore {
                context.contentResolver.openInputStream(uri)?.use(::readBackupImportText)
                    ?: throw IllegalStateException("missing input")
            }
        }
    }

    val xlsxLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        )
    ) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching {
                    val (range, content) = pendingExport
                        ?: (ExportRange.THIS_MONTH to ExportContent())
                    val bounds = exportRangeBounds(range, JalaliDate.currentJalaliYearMonth())
                    val all = transactionRepository.getAll()
                    val viewed = all.filter {
                        it.dateMillis in bounds.startMillis until bounds.endExclusiveMillis
                    }
                    val debts = transactionRepository.getDebts()
                    val sections = buildExportSections(viewed, debts, content)
                    context.contentResolver.openOutputStream(uri)?.use { stream ->
                        stream.write(sectionsToXlsx(sections))
                    } ?: throw IllegalStateException("no output stream")
                }.onSuccess {
                    message = "خروجی اکسل انجام شد."
                }.onFailure {
                    error = "خروجی اکسل ناموفق بود. دوباره تلاش کنید."
                }
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!restoreBusy) onDismiss() },
        sheetState = sheetState,
        containerColor = SheetDark
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(mainScroll)
                .padding(start = 20.dp, end = 20.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                "پشتیبان‌گیری و بازیابی",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                "پشتیبان خودکار نسخهٔ ۴ از بانک اطلاعات فعلی در حافظه خصوصی برنامه و خارج از پشتیبان‌گیری ابری سیستم نگهداری می‌شود؛ با حذف برنامه از بین می‌رود. " +
                    "پشتیبان خودکار ناقص نسخهٔ ۲ در Documents/PolinoBackups (اندروید ۱۰ به بالا) همچنان برقرار است. " +
                    "حذف خودکار نسخه‌های قدیمی‌تر از ۷ روز فقط پس از وجود فایل معتبر همان روز انجام می‌شود؛ پشتیبان‌های دستی حذف خودکار نمی‌شوند.",
                style = MaterialTheme.typography.bodySmall,
                color = SheetMuted
            )
            Text("پشتیبان خصوصی خودکار و پشتیبان دستی نسخهٔ ۴ شامل ۱۷ جدول بانک اطلاعات فعلی‌اند. نسخهٔ ۳ فاقد سابقهٔ هویت پیامک است؛ نسخهٔ ۱ فقط تراکنش‌ها را دارد. خودکارِ Documents نسخهٔ ۲ و ناقص است. " +
                "نسخهٔ ۴ در نسخه‌های قدیمی برنامه قابل خواندن نیست. تنظیمات، کلیدها، مجوزهای گوشی و سوابق قدیمی واردنشده در فایل نیستند؛ ثبت بودجه جداگانه است.",
                style = MaterialTheme.typography.bodySmall, color = SheetMuted)
            if (unconfirmedLegacySource == true) {
                Text("مهاجرت منبع سوابق قدیمی هنوز تأیید نشده است. اصل سوابق محلی محفوظ است؛ بخش واردنشده در دفتر کل یا پشتیبان فعلی نیست.",
                    style = MaterialTheme.typography.bodySmall, color = Color(0xFFFB7185))
            }
            Text(V2_COVERAGE_NOTICE, style = MaterialTheme.typography.bodySmall, color = SheetMuted)
            if (restoreBusy) Text("در حال بررسی یا ورود فایل…", color = SheetMuted)
            if (message.isNotEmpty()) {
                Text(message, style = MaterialTheme.typography.bodyMedium, color = SheetGreen)
            }
            if (error.isNotEmpty()) {
                Text(error, style = MaterialTheme.typography.bodyMedium, color = Color(0xFFFB7185))
            }
            if (v3Input != null && !restoreBusy) {
                if (!v3Progress.primaryCommitted && v3PrimaryPlan == null) {
                    OutlinedButton(onClick = {
                        restoreBusy = true
                        error = ""
                        reviewPrimary(v3Input!!)
                    }) { Text("بررسی دوباره داده‌های اصلی") }
                } else if (v3Progress.primaryCommitted && !v3Progress.complete && v3BudgetPlan == null) {
                    Text("وضعیت: داده‌های اصلی ثبت شده‌اند؛ بازیابی دو بخشی هنوز کامل نیست.", color = SheetMuted)
                    OutlinedButton(onClick = { reviewBudgets() }) { Text("بررسی جداگانه بودجه‌ها") }
                }
            }
            Text(
                "پشتیبان‌های اخیر",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            if (files.isEmpty()) {
                Text(
                    "هنوز پشتیبانی ساخته نشده است؛ با دکمه زیر اولین پشتیبان را بسازید " +
                        "یا منتظر پشتیبان خودکار روزانه بمانید.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = SheetMuted
                )
            } else {
                files.forEach { listed ->
                    Row(
                        modifier = Modifier.fillMaxWidth().testTag("backup-row-${listed.info.name}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                JalaliDate.formatJalali(listed.info.createdMillis) +
                                    " • " + timeFormat.format(Date(listed.info.createdMillis)),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                backupDisplaySize(listed.info.sizeBytes) +
                                    when {
                                        listed.isPrivateV3 && listed.info.name.startsWith("polino-v4-") -> " • خودکار خصوصی، نسخهٔ ۴ (بانک فعلی)"
                                        listed.isPrivateV3 -> " • خودکار خصوصی، نسخهٔ ۳ ناقص"
                                        listed.isAuto -> " • خودکار Documents، نسخهٔ ۲ ناقص"
                                        listed.info.name.startsWith("polino-v4-backup-") -> " • دستی، نسخهٔ ۴ (بانک فعلی)"
                                        listed.info.name.startsWith("polino-v3-backup-") -> " • دستی، نسخهٔ ۳ ناقص"
                                        else -> " • دستی، نسخهٔ قدیمی"
                                    },
                                style = MaterialTheme.typography.bodySmall,
                                color = SheetMuted
                            )
                        }
                        if (!listed.isPrivateV3) IconButton(onClick = {
                            val uri = listed.documentUri
                            if (uri != null) {
                                shareUri(uri)
                            } else {
                                shareFile(File(backupDir(context), listed.info.name))
                            }
                        }) {
                            Icon(Icons.Filled.Share, contentDescription = "اشتراک پشتیبان")
                        }
                        Button(
                            onClick = {
                                val uri = listed.documentUri
                                queueRestore {
                                    if (uri != null) {
                                        context.contentResolver.openInputStream(uri)?.use(::readBackupImportText)
                                            ?: throw IllegalStateException("missing input")
                                    } else if (listed.isPrivateV3) {
                                        privateAutoCompleteFile(context, listed.info.name).inputStream().use(::readBackupImportText)
                                    } else {
                                        File(backupDir(context), listed.info.name).inputStream().use(::readBackupImportText)
                                    }
                                }
                            },
                            enabled = !restoreBusy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SheetGreen,
                                contentColor = Color.Black
                            )
                        ) {
                            Text("بازیابی")
                        }
                    }
                }
            }
            Button(
                onClick = { createBackup() },
                enabled = !restoreBusy,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = SheetPurple)
            ) {
                Text("ایجاد پشتیبان دستی نسخهٔ ۴ (Export)", fontWeight = FontWeight.Bold)
            }
            OutlinedButton(
                onClick = { pickFileLauncher.launch(arrayOf("application/json", "*/*")) },
                enabled = !restoreBusy,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                shape = RoundedCornerShape(28.dp)
            ) {
                Text("انتخاب فایل پشتیبان از حافظه (Import)", fontWeight = FontWeight.Bold)
            }
            OutlinedButton(
                onClick = { showExportSheet = true },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = SheetGreen)
            ) {
                Text("خروج گزارش مالی اکسل", fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(4.dp))
            Button(
                onClick = onDismiss,
                enabled = !restoreBusy,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = SheetPurple)
            ) {
                Text("بستن", fontWeight = FontWeight.Bold)
            }
        }
    }

    pendingRestore?.let { accepted ->
        val backup = accepted.data
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            shape = RoundedCornerShape(28.dp),
            containerColor = SheetDark,
            title = { Text("بازیابی از فایل", fontWeight = FontWeight.Bold) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        if (accepted.format == BackupFormat.V2) {
                            "ورود بخش‌های نسخهٔ ۲: ${backup.transactions.size} تراکنش، " +
                                "${backup.budgets.size} بودجه، ${backup.categories.size} دسته، " +
                                "${backup.accounts.size} حساب، ${backup.accountSmsSenders.size} اتصال سرشماره، " +
                                "${backup.recurring.size} تکرارشونده، ${backup.installments.size} قسط، " +
                                "${backup.goals.size} هدف، ${backup.plans.size} برنامه و ${backup.notes.size} یادداشت. " +
                                "رکوردهای هم‌شناسه در بخش‌های قابل ورود ممکن است جایگزین شوند، به‌جز سابقهٔ محافظت‌شدهٔ پیامک. " +
                                V2_COVERAGE_NOTICE
                        } else {
                            "ورود ${backup.transactions.size} تراکنش با شناسهٔ معتبر؛ " +
                                "فقط تراکنش‌های هم‌شناسهٔ غیرمحافظت‌شده جایگزین می‌شوند."
                        }
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingRestore = null
                    applyRestore(accepted)
                }) { Text("تأیید بازیابی") }
            },
            dismissButton = {
                TextButton(onClick = { pendingRestore = null }) { Text("انصراف") }
            }
        )
    }

    v3PrimaryPlan?.let { plan ->
        AlertDialog(
            onDismissRequest = { v3PrimaryPlan = null },
            containerColor = SheetDark,
            title = { Text("بررسی داده‌های اصلی نسخهٔ $versionLabel") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("فقط رکوردهای جدید اضافه می‌شوند. داده‌های یکسان یا فقط روی گوشی حفظ می‌شوند. " +
                    "بودجه‌ها جداگانه بررسی می‌شوند؛ هیچ مبلغی پرداخت یا تسویه نمی‌شود.")
                if (v4Metadata == null) Text("نسخهٔ ۳ فاقد سابقهٔ هویت پیامک است؛ سابقهٔ فعلی حفظ می‌شود.")
                Text(mergeSummaryText(plan.summary))
            } },
            confirmButton = { TextButton(onClick = { applyPrimary(plan) }) { Text("تأیید ورود داده‌های اصلی") } },
            dismissButton = { TextButton(onClick = { v3PrimaryPlan = null }) { Text("انصراف") } }
        )
    }
    v3BudgetPlan?.let { plan ->
        AlertDialog(
            onDismissRequest = { v3BudgetPlan = null },
            containerColor = SheetDark,
            title = { Text("بررسی مستقل بودجه‌های نسخهٔ $versionLabel") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("داده‌های اصلی قبلاً ثبت شده‌اند. بودجه‌ها در عملیات مستقل ثبت می‌شوند؛ انصراف بودجه‌ها داده‌های اصلی را برنمی‌گرداند.")
                Text(mergeSummaryText(plan.summary))
            } },
            confirmButton = { TextButton(onClick = { applyBudgets(plan) }) { Text("تأیید ورود بودجه‌ها") } },
            dismissButton = { TextButton(onClick = { v3BudgetPlan = null }) { Text("انصراف بودجه‌ها") } }
        )
    }

    if (showExportSheet) {
        ExportSheet(
            onDismiss = { showExportSheet = false },
            onConfirm = { range, content ->
                pendingExport = range to content
                showExportSheet = false
                xlsxLauncher.launch("polino-report.xlsx")
            }
        )
    }
}
