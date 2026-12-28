package com.polino.app.dashboard

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.polino.app.sms.*
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun smsBlockMessage(block: SmsCoordinatorBlock): String = when (block) {
    is SmsCoordinatorBlock.Identity -> when(block.reason) {
        SmsCoordinatorIdentityFailure.MISSING -> "شناسه امن هنوز آماده نیست؛ یک‌بار بررسی دستی پیامک‌ها را انجام دهید."
        SmsCoordinatorIdentityFailure.LOST_WITH_METADATA -> "کلید قبلی در دسترس نیست؛ سوابق حفظ شده‌اند. هیچ کلید جایگزینی خودکار ساخته نشد."
        SmsCoordinatorIdentityFailure.NAMESPACE_MISMATCH -> "این مورد متعلق به شناسه دیگری است؛ ارتباط آن قابل اثبات نیست."
        SmsCoordinatorIdentityFailure.ACCESS_FAILED -> "شناسه امن در دسترس نیست؛ هیچ ثبت حدسی انجام نشد."
    }
    is SmsCoordinatorBlock.Provider -> when(block.reason) {
        SmsAdapterFailure.DENIED -> "دسترسی خواندن پیامک در دسترس نیست."
        else -> "خواندن معتبر پیامک ممکن نشد؛ این مورد ثبت نشده است."
    }
    is SmsCoordinatorBlock.Atomic -> when(block.reason) {
        SmsAtomicRejection.STALE_REVIEW, SmsAtomicRejection.NOT_PENDING, SmsAtomicRejection.REVIEW_USED ->
            "وضعیت تغییر کرده است؛ مورد را دوباره بررسی کنید."
        SmsAtomicRejection.ACTION_NOT_AVAILABLE -> "با اطلاعات فعلی ثبت جداگانه مجاز نیست."
        else -> "ثبت این مورد انجام نشد؛ اطلاعات را دوباره بررسی کنید."
    }
    is SmsCoordinatorBlock.LiveReview -> "پیامک یکتای معتبر پیدا نشد؛ بررسی دستی لازم است."
    SmsCoordinatorBlock.SourceMissing -> "پیامک اصلی دیگر در دسترس نیست؛ هیچ تغییری انجام نشد."
    SmsCoordinatorBlock.SourceChanged -> "پیامک اصلی تغییر کرده است؛ هیچ تغییری انجام نشد."
    SmsCoordinatorBlock.InvalidRequest, SmsCoordinatorBlock.InvalidPage -> "پاسخ صندوق پیامک معتبر نبود."
    SmsCoordinatorBlock.ReviewUsed -> "بررسی قبلی مصرف شده است؛ دوباره بررسی کنید."
}

internal fun smsScanMessage(report: SmsScanReport): String {
    val c = report.counts
    val summary = "${persianNumber(c.recorded)} ثبت جدید • ${persianNumber(c.pending)} نیازمند بررسی • " +
        "${persianNumber(c.handled)} قبلاً رسیدگی شده • ${persianNumber(c.nonFinancial)} غیرمالی یا غیرقابل تشخیص • ${persianNumber(c.rejected)} ناموفق"
    val ending = when(val end = report.end) {
        SmsScanEnd.Complete -> "بررسی تا پایان محدوده خوانده‌شده انجام شد."
        is SmsScanEnd.Bounded -> "بررسی کامل نشده است؛ برای ادامه دکمه ادامه بررسی را بزنید."
        is SmsScanEnd.Failed -> "بررسی کامل نشده است. " + smsBlockMessage(end.block)
    }
    return "$summary\n$ending"
}

internal data class SmsDiscoveryPresentation(val rows: List<DetectedSender>?, val message: String)
internal fun smsDiscoveryPresentation(result: SmsAddressDiscovery): SmsDiscoveryPresentation =
    when(result) {
        is SmsAddressDiscovery.Complete -> SmsDiscoveryPresentation(
            result.senders.map { DetectedSender(it.sender,it.count) },
            if (result.senders.isEmpty()) "فرستنده‌ای در محدوده خوانده‌شده پیدا نشد." else "")
        is SmsAddressDiscovery.Partial -> SmsDiscoveryPresentation(
            result.senders.map { DetectedSender(it.sender,it.count) },
            "فقط ${persianNumber(result.examined)} پیامک بررسی شد؛ این فهرست کامل نیست.")
        is SmsAddressDiscovery.Failed -> SmsDiscoveryPresentation(null,smsBlockMessage(SmsCoordinatorBlock.Provider(result.failure)))
    }

private fun reasonText(reason: SmsReviewReason?): String = when(reason) {
    SmsReviewReason.POSSIBLE_HISTORICAL_MATCH -> "تراکنش مشابه قبلی وجود دارد؛ تطبیق قطعی نیست."
    SmsReviewReason.PATTERN_CONFLICT -> "قوانین پیامک با هم ناسازگارند؛ ابتدا الگوها را بررسی کنید."
    SmsReviewReason.ROUTE_ACCOUNT_CONFLICT -> "چند حساب مقصد وجود دارد؛ ابتدا اتصال حساب‌ها را بررسی کنید."
    SmsReviewReason.ROUTE_ACCOUNT_MISSING -> "حساب مقصد معتبر نیست."
    SmsReviewReason.ROUTE_CATEGORY_MISSING -> "دسته لازم وجود ندارد."
    SmsReviewReason.UNPARSEABLE -> "مبلغ یا جهت با اطلاعات فعلی قابل تشخیص نیست."
    SmsReviewReason.AMOUNT_MALFORMED -> "قالب کامل مبلغ معتبر نیست؛ ثبت حدسی مجاز نیست."
    SmsReviewReason.AMOUNT_AMBIGUOUS -> "چند مبلغ یا عبارت عددی نامطمئن وجود دارد؛ مبلغ تراکنش یکتا نیست."
    SmsReviewReason.AMOUNT_NOT_REPRESENTABLE -> "مبلغ دقیق در دفتر کلِ تومان صحیح قابل نمایش نیست؛ گردکردن مجاز نیست."
    SmsReviewReason.DIRECTION_AMBIGUOUS -> "جهت تراکنش قطعی نیست یا با الگوی موجود تناقض دارد."
    SmsReviewReason.FINANCIAL_STATUS_UNCLEAR -> "وضعیت موفقیت تراکنش روشن نیست؛ ثبت خودکار انجام نشد."
    else -> "این مورد برای تصمیم صریح شما نگهداری شده است."
}
private fun smsDate(millis: Long): String = DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.SHORT).format(Date(millis))

/**
 * Parent-owned pending list lifecycle. Open/refresh/close are existing UI
 * actions on Main; the established parent observes [listing], even if the
 * first read finishes before the dialog's first composition. The parent job
 * remains the coroutine parent; only the dispatcher is explicitly Main.
 */
internal class SmsPendingListController(
    private val scope:CoroutineScope,
    private val read:suspend ()->SmsPendingList
) {
    var visible by mutableStateOf(false)
        private set
    var listing by mutableStateOf<SmsPendingList?>(null)
        private set
    private var generation=0L
    private var activeRead:Job?=null
    private var disposed=false

    private fun invalidate() {
        generation++
        activeRead?.cancel()
        activeRead=null
    }

    fun open() {
        if(disposed || visible) return
        visible=true
        reload()
    }

    fun reload() {
        if(disposed || !visible) return
        invalidate()
        val requested=generation
        listing=null
        // Reader performs the bounded metadata SELECT on IO. This explicit
        // platform Main dispatcher owns publication after the read returns.
        activeRead=scope.launch(Dispatchers.Main.immediate) {
            val result=read()
            if(!disposed && visible && generation==requested) listing=result
        }
    }

    fun canSelect(source:SmsSourceToken):Boolean =
        !disposed && visible && (listing as? SmsPendingList.Available)?.sources?.contains(source)==true

    fun close() {
        invalidate()
        visible=false
        listing=null
    }

    fun dispose() {
        disposed=true
        invalidate()
    }
}

/** Shared by Home, Management and SMS Reading; no permission request or implicit write. */
@Composable
internal fun SmsReviewActions(workflow: SmsWorkflow, report: SmsScanReport?, scanning: Boolean,
    onContinue: (Long) -> Unit, onLedgerChanged: () -> Unit) {
    val scope=rememberCoroutineScope()
    val pending=remember(workflow) { SmsPendingListController(scope, workflow::pending) }
    DisposableEffect(pending) { onDispose { pending.dispose() } }
    if (report != null && report.end != SmsScanEnd.Complete) {
        OutlinedButton(onClick = { onContinue(report.afterRowId) },enabled = !scanning,modifier=Modifier.fillMaxWidth()) {
            Text("ادامه بررسی پیامک‌ها")
        }
    }
    OutlinedButton(onClick={pending.open()},enabled=!scanning,modifier=Modifier.fillMaxWidth()) {
        Text("بررسی موارد معلق پیامک")
    }
    if (pending.visible) SmsPendingReviewDialog(workflow,pending,pending.listing,onClose={pending.close()},onLedgerChanged=onLedgerChanged)
}

@Composable
internal fun SmsPendingReviewDialog(workflow: SmsWorkflow,pending:SmsPendingListController,listing:SmsPendingList?,
    onClose:()->Unit,onLedgerChanged:()->Unit) {
    val scope = rememberCoroutineScope()
    val latestLedgerChanged by rememberUpdatedState(onLedgerChanged)
    var plan by remember(workflow) { mutableStateOf<SmsCoordinatorPendingPlan?>(null) }
    var confirmedAction by remember(workflow) { mutableStateOf<SmsPendingAction?>(null) }
    var busy by remember(workflow) { mutableStateOf(false) }
    var message by remember(workflow) { mutableStateOf("") }

    fun select(source: SmsSourceToken) {
        if (busy || !pending.canSelect(source)) return
        busy=true; message=""; confirmedAction=null; plan=null
        scope.launch {
            try {
                when(val result=workflow.review(source)) {
                    is SmsCoordinatorReview.Ready -> plan=result.plan
                    is SmsCoordinatorReview.Blocked -> message=smsBlockMessage(result.block)
                }
            } finally { busy=false }
        }
    }
    fun apply() {
        val reviewed=plan ?: return
        val action=confirmedAction ?: return
        if (busy) return
        busy=true
        scope.launch {
            try {
                val result=workflow.apply(reviewed,action)
                message=when(result) {
                    is SmsCoordinatorResult.Blocked -> smsBlockMessage(result.block)
                    is SmsCoordinatorResult.Applied -> when(result.result) {
                        SmsAtomicResult.Recorded -> "تراکنش جداگانه ثبت شد؛ سوابق قبلی دست‌نخورده‌اند."
                        SmsAtomicResult.Dismissed -> "مورد رد شد؛ هیچ تراکنشی ایجاد نشد."
                        else -> "نتیجه تغییر کرد؛ دوباره بررسی کنید."
                    }
                }
                plan=null; confirmedAction=null
                // Notify the caller of the completed operation without waiting for
                // the unrelated metadata reload. A failed/timed reload must not
                // hide a committed outcome or keep the review busy.
                try { latestLedgerChanged() } finally {
                    withContext(Dispatchers.Main.immediate) { pending.reload() }
                }
            } finally { busy=false }
        }
    }

    AlertDialog(
        onDismissRequest={if(!busy) onClose()},
        title={Text("بررسی موارد معلق پیامک")},
        text={
            Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                if(message.isNotEmpty()) Text(message,color=MaterialTheme.colorScheme.onSurface)
                if(busy) Text("در حال بررسی…")
                val current=plan
                if(current==null) {
                    Text("فقط اطلاعات استخراج‌شده نمایش داده می‌شود. هیچ موردی بدون تصمیم شما ثبت یا رد نمی‌شود.")
                    when(val rows=listing) {
                        null -> Text("در حال خواندن فهرست…")
                        SmsPendingList.Failed -> Text("خواندن فهرست ناموفق بود؛ دوباره تلاش کنید.")
                        SmsPendingList.TimedOut -> Text("زمان خواندن فهرست به پایان رسید؛ دوباره تلاش کنید.")
                        is SmsPendingList.Available -> {
                            if(rows.sources.isEmpty()) Text("مورد معلق وجود ندارد.")
                            if(rows.more) Text("فقط ۱۰۰ مورد نخست نمایش داده می‌شود؛ پس از رسیدگی تازه‌سازی کنید.")
                            LazyColumn(modifier=Modifier.fillMaxWidth().heightIn(max=300.dp),
                                verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                itemsIndexed(rows.sources) { index,source ->
                                    OutlinedButton(onClick={select(source)},enabled=!busy,modifier=Modifier.fillMaxWidth()) {
                                        Column {
                                            Text("بررسی مورد ${persianNumber(index+1)}")
                                            Text(smsDate(source.receivedMillis),style=MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Text(reasonText(current.reason))
                    Text("زمان دریافت: ${smsDate(current.source.receivedMillis)}")
                    current.financial?.let { financial ->
                        Text("مبلغ: ${financial.amount} تومان")
                        Text(if(financial.income) "جهت: درآمد" else "جهت: هزینه")
                        Text("حساب: ${current.accountName ?: "نامشخص"}")
                    }
                    Text("تعداد سوابق مشابه: ${persianNumber(current.historicalCount)}")
                    if (!current.canRecordSeparately) Text("ثبت جداگانه غیرفعال است؛ مبلغ و جهت دقیق لازم است. می‌توانید مورد را نگه دارید یا رد کنید. ثبت دستی مستقل فقط با مبلغ دقیق و قابل نمایش مجاز است.")
                    if(confirmedAction==null) {
                        Button(onClick={confirmedAction=SmsPendingAction.RECORD_SEPARATELY},
                            enabled=!busy && current.canRecordSeparately,modifier=Modifier.fillMaxWidth()) { Text("ثبت جداگانه") }
                        OutlinedButton(onClick={confirmedAction=SmsPendingAction.DISMISS},
                            enabled=!busy,modifier=Modifier.fillMaxWidth()) { Text("رد این مورد") }
                    } else {
                        Text(if(confirmedAction==SmsPendingAction.RECORD_SEPARATELY)
                            "یک تراکنش مستقل جدید ثبت می‌شود. سابقه قبلی حذف یا به پیامک متصل نمی‌شود."
                            else "فقط وضعیت این پیامک رد می‌شود؛ هیچ تراکنشی ساخته یا حذف نمی‌شود.")
                    }
                }
            }
        },
        confirmButton={
            if(confirmedAction!=null) Button(onClick={apply()},enabled=!busy) {
                Text(if(confirmedAction==SmsPendingAction.RECORD_SEPARATELY) "تأیید ثبت جداگانه" else "تأیید رد")
            } else if(plan==null) TextButton(onClick={
                if(!busy) pending.reload()
            },enabled=!busy){Text("تازه‌سازی")}
        },
        dismissButton={
            TextButton(onClick={
                if(confirmedAction!=null) confirmedAction=null
                else if(plan!=null) plan=null
                else onClose()
            },enabled=!busy){Text(if(plan!=null) "بازگشت" else "بستن")}
        }
    )
}
