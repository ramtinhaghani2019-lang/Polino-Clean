package com.polino.app.dashboard

import com.polino.app.data.MoneyTransaction

/**
 * خروجی CSV تراکنش‌ها برای باز کردن در اکسل؛ BOM ابتدای فایل باعث می‌شود
 * اکسل متن فارسی را درست نشان دهد.
 */
internal fun transactionsToCsv(transactions: List<MoneyTransaction>): String = buildString {
    append('\uFEFF')
    append("عنوان,مبلغ,نوع,دسته,تاریخ شمسی,یادداشت\n")
    transactions.forEach { t ->
        append(csvCell(t.title))
        append(',')
        append(csvMoney(t.amount))
        append(',')
        append(if (t.income) "درآمد" else "هزینه")
        append(',')
        append(csvCell(t.category))
        append(',')
        append(csvCell(JalaliDate.formatJalali(t.dateMillis)))
        append(',')
        append(csvCell(t.note))
        append('\n')
    }
}

/** CSV is a spreadsheet-safe view, not a byte-for-byte raw backup.
 * Prefix text that could be interpreted as a spreadsheet expression.
 * Monetary numbers are known numeric fields; large integers become text
 * to avoid the spreadsheet's 15-digit numerical precision loss.
 */
private fun csvMoney(value: Long): String {
    val digits = value.toString()
    return csvQuoted(if(digits.trimStart('-').length >= 16) "'$digits" else digits)
}
private fun csvCell(value: String): String {
    val first = value.firstOrNull()
    val dangerous = first != null && (first in "=+-@" || first.isWhitespace() ||
        first.isISOControl() || first == '\uFEFF' || Character.getType(first) == Character.FORMAT.toInt())
    return csvQuoted(if(dangerous) "'$value" else value)
}
private fun csvQuoted(value: String): String {
    val needsQuotes = value.contains(',') || value.contains('"') || value.contains('\n') || value.contains('\r')
    val escaped = value.replace("\"", "\"\"")
    return if (needsQuotes) "\"$escaped\"" else escaped
}
