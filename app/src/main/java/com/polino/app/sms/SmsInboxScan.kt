package com.polino.app.sms

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.polino.app.data.MoneyTransaction

/**
 * یک ردیف از صندوق پیامک دستگاه؛ فقط برای اسکن و شمارش فرستنده‌ها
 * خوانده می‌شود. متن پیامک فقط در لحظه خواندن برای استخراج مبلغ و جهت
 * استفاده می‌شود و هرگز به‌عنوان یادداشت تراکنش ذخیره نمی‌شود.
 */
data class InboxSmsRow(
    val sender: String,
    val body: String,
    val timestampMillis: Long
) { override fun toString() = "InboxSmsRow(redacted)" }

/** فرستنده شناسایی‌شده در صندوق پیامک + تعداد پیامک‌هایش. */
data class DetectedSender(
    val sender: String,
    val count: Int
) { override fun toString() = "DetectedSender(redacted, count=$count)" }

/**
 * فرستنده‌های صندوق را می‌شمارد: فرستنده خالی نادیده گرفته می‌شود،
 * بقیه بر اساس فرستنده (پس از trim) گروه‌بندی می‌شوند و خروجی اول بر
 * اساس تعداد نزولی و بعد نام فرستنده مرتب می‌شود.
 */
fun detectSenders(rows: List<InboxSmsRow>): List<DetectedSender> {
    return rows
        .map { it.sender.trim() }
        .filter { it.isNotEmpty() }
        .groupingBy { it }
        .eachCount()
        .map { (sender, count) -> DetectedSender(sender, count) }
        .sortedWith(compareByDescending<DetectedSender> { it.count }.thenBy { it.sender })
}

/** Historical review window; not a durable identity and never an active write filter. */
internal const val SMS_DUPLICATE_WINDOW_MILLIS = 5 * 60 * 1000L

/** Retained for old pure regression tests only. No runtime receiver/rescan calls it. */
internal fun isSmsDuplicate(
    existing: List<MoneyTransaction>,
    amount: Long,
    income: Boolean,
    accountId: String,
    timestampMillis: Long
): Boolean {
    return existing.any {
        it.title == "تراکنش بانکی" &&
            it.amount == amount &&
            it.income == income &&
            it.accountId == accountId &&
            kotlin.math.abs(it.dateMillis - timestampMillis) <= SMS_DUPLICATE_WINDOW_MILLIS
    }
}

/**
 * آیا دسترسی READ_SMS به‌طور دائم رد شده است؟ فقط در این حالت سیستم
 * دیگر پنجره درخواست دسترسی نشان نمی‌دهد: درخواست دوباره بی‌صدا رد
 * می‌شود و کاربر «هیچ اتفاقی نمی‌افتد» می‌بیند. این تابع فقط پس از
 * یک رد واقعی صدا زده می‌شود؛ پس از اولین رد، سیستم هنوز دفعه بعد
 * پنجره نشان می‌دهد (shouldShowRequestPermissionRationale درست
 * برمی‌گردد) و تابع نادرست می‌گوید. پس از رد دوم یا «دیگر نپرس»،
 * دلیل‌نما نادرست می‌شود و تابع درست می‌گوید.
 */
internal fun isReadSmsPermanentlyDenied(context: Context): Boolean {
    if (ContextCompat.checkSelfPermission(
            context, Manifest.permission.READ_SMS
        ) == PackageManager.PERMISSION_GRANTED
    ) {
        return false
    }
    val activity = context as? Activity ?: return false
    return !ActivityCompat.shouldShowRequestPermissionRationale(
        activity, Manifest.permission.READ_SMS
    )
}

/**
 * صفحه تنظیمات سیستمی برنامه را باز می‌کند تا کاربر دسترسی ردشده را
 * خودش دوباره بدهد؛ تنها راه برگرداندن دسترسی‌ای که به‌طور دائم رد
 * شده است.
 */
internal fun openAppSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null)
    )
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
}
