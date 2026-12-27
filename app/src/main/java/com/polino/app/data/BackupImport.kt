package com.polino.app.data

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * File-import validation only. The older tolerant parser remains reserved for
 * in-app legacy migration; no file can fall back to it after classification.
 * A validated immutable value is reused by preview and confirmation.
 */
internal enum class BackupFormat { LEGACY, V2 }
internal enum class BackupImportIssue {
    MALFORMED, UNSUPPORTED_VERSION, INVALID_MARKER, UNKNOWN_TYPE, UNKNOWN_FIELD,
    REQUIRED_FIELD, INVALID_VALUE, DUPLICATE, NO_STABLE_ID, TOO_LARGE
}

internal sealed class BackupImport {
    data class Accepted(val format: BackupFormat, val data: BackupData) : BackupImport() {
        val recordCount: Int get() = data.run {
            transactions.size + budgets.size + categories.size + accounts.size +
                accountSmsSenders.size + recurring.size + goals.size + installments.size +
                plans.size + notes.size
        }
    }
    data class Rejected(val issue: BackupImportIssue, val row: Int? = null) : BackupImport()
}

internal const val MAX_IMPORT_BYTES = 32 * 1024 * 1024
internal const val MAX_IMPORT_ROWS = 200_000
private const val MAX_ROW_FIELDS = 64

/** Read a bounded UTF-8 document; never silently replace invalid byte sequences. */
internal fun readBackupImportText(input: InputStream): String {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (output.size() > MAX_IMPORT_BYTES - count) throw IllegalArgumentException("backup too large")
        output.write(buffer, 0, count)
    }
    return Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(output.toByteArray())).toString()
}

internal class InvalidBackup(val issue: BackupImportIssue, val row: Int? = null) :
    IllegalArgumentException(issue.name)

/** Strict, non-mutating classifier of the actual historical unversioned format and V2. */
internal fun inspectBackupImport(raw: String): BackupImport {
    if (raw.length > MAX_IMPORT_BYTES) return BackupImport.Rejected(BackupImportIssue.TOO_LARGE)
    return try {
        validateRows(FlatBackupJson(raw).read())
    } catch (e: InvalidBackup) {
        BackupImport.Rejected(e.issue, e.row)
    }
}

/** Both historical formats are flat arrays; nested values cannot be faithfully restored. */
internal data class BackupDecimalToken(val token: String)

/**
 * The decimal grammar is enabled ONLY by the internal V3 codec.
 * The file-import classifier retains its original integer-only behavior.
 */
internal class FlatBackupJson(private val input: String, private val allowDecimals: Boolean = false) {
    private var cursor = if (input.startsWith('\uFEFF')) 1 else 0
    private var row = 1

    private fun bad(issue: BackupImportIssue = BackupImportIssue.MALFORMED): Nothing =
        throw InvalidBackup(issue, row)

    private fun ws() {
        while (cursor < input.length && input[cursor] in " \t\r\n") cursor++
    }

    private fun take(ch: Char): Boolean {
        ws()
        if (cursor >= input.length || input[cursor] != ch) return false
        cursor++
        return true
    }

    private fun expect(ch: Char) { if (!take(ch)) bad() }

    fun read(): List<Map<String, Any?>> {
        val result = mutableListOf<Map<String, Any?>>()
        expect('[')
        if (!take(']')) {
            while (true) {
                if (result.size >= MAX_IMPORT_ROWS) bad(BackupImportIssue.TOO_LARGE)
                result.add(readRow())
                if (take(']')) break
                expect(',')
                row++
            }
        }
        ws()
        if (cursor != input.length) bad()
        return result
    }

    private fun readRow(): Map<String, Any?> {
        val values = linkedMapOf<String, Any?>()
        expect('{')
        if (take('}')) return values
        while (true) {
            if (values.size >= MAX_ROW_FIELDS) bad(BackupImportIssue.TOO_LARGE)
            val key = string()
            if (values.containsKey(key)) bad(BackupImportIssue.DUPLICATE)
            expect(':')
            values[key] = primitive()
            if (take('}')) return values
            expect(',')
        }
    }

    private fun primitive(): Any? {
        ws()
        if (cursor >= input.length) bad()
        return when (input[cursor]) {
            '"' -> string()
            't' -> { literal("true"); true }
            'f' -> { literal("false"); false }
            'n' -> { literal("null"); null }
            '-', in '0'..'9' -> number()
            else -> bad()
        }
    }

    private fun literal(value: String) {
        if (!input.startsWith(value, cursor)) bad()
        cursor += value.length
    }

    private fun number(): Any {
        val start = cursor
        if (input[cursor] == '-') cursor++
        if (cursor >= input.length) bad()
        if (input[cursor] == '0') {
            cursor++
            if (cursor < input.length && input[cursor] in '0'..'9') bad()
        } else {
            if (input[cursor] !in '1'..'9') bad()
            while (cursor < input.length && input[cursor] in '0'..'9') cursor++
        }
        var decimal = false
        if (allowDecimals && cursor < input.length && input[cursor] == '.') {
            decimal = true
            cursor++
            val digits = cursor
            while (cursor < input.length && input[cursor] in '0'..'9') cursor++
            if (cursor == digits) bad()
        }
        if (allowDecimals && cursor < input.length && input[cursor] in "eE") {
            decimal = true
            cursor++
            if (cursor < input.length && input[cursor] in "+-") cursor++
            val digits = cursor
            while (cursor < input.length && input[cursor] in '0'..'9') cursor++
            if (cursor == digits) bad()
        }
        val token = input.substring(start, cursor)
        if (!decimal) token.toLongOrNull()?.let { return it }
        if (!allowDecimals || token.length > 128) bad(BackupImportIssue.INVALID_VALUE)
        // Keep the lexical value until the V3 field validator decides whether a Double is allowed.
        return BackupDecimalToken(token)
    }

    private fun string(): String {
        expect('"')
        val result = StringBuilder()
        while (cursor < input.length) {
            val c = input[cursor++]
            when {
                c == '"' -> {
                    // Reject unpaired UTF-16 surrogates instead of producing replacement bytes later.
                    var j = 0
                    while (j < result.length) {
                        val unit = result[j++]
                        if (unit.isHighSurrogate()) {
                            if (j >= result.length || !result[j++].isLowSurrogate()) bad()
                        } else if (unit.isLowSurrogate()) bad()
                    }
                    return result.toString()
                }
                c == '\\' -> {
                    if (cursor >= input.length) bad()
                    when (val e = input[cursor++]) {
                        '"', '\\', '/' -> result.append(e)
                        'b' -> result.append('\b')
                        'f' -> result.append('\u000C')
                        'n' -> result.append('\n')
                        'r' -> result.append('\r')
                        't' -> result.append('\t')
                        'u' -> {
                            if (cursor + 4 > input.length) bad()
                            var unit = 0
                            repeat(4) {
                                val hex = input[cursor++]
                                val digit = when (hex) {
                                    in '0'..'9' -> hex - '0'
                                    in 'a'..'f' -> hex - 'a' + 10
                                    in 'A'..'F' -> hex - 'A' + 10
                                    else -> bad()
                                }
                                unit = unit * 16 + digit
                            }
                            result.append(unit.toChar())
                        }
                        else -> bad()
                    }
                }
                c < ' ' -> bad()
                else -> result.append(c)
            }
        }
        bad()
    }
}

internal class BackupRow(val values: Map<String, Any?>, val number: Int) {
    fun fail(issue: BackupImportIssue): Nothing = throw InvalidBackup(issue, number)
    fun fields(vararg allowed: String) {
        if (values.keys.any { it !in allowed }) fail(BackupImportIssue.UNKNOWN_FIELD)
    }
    fun exactFields(vararg required: String) {
        fields(*required)
        if (values.keys != required.toSet()) fail(BackupImportIssue.REQUIRED_FIELD)
    }

    /** V3 only: quantity/price are true finite doubles, not integer coercions. */
    fun finiteDouble(key: String): Double {
        if (!values.containsKey(key)) fail(BackupImportIssue.REQUIRED_FIELD)
        val raw = values[key]
        val value = when (raw) {
            is Long -> raw.toDouble()
            is BackupDecimalToken -> {
                val parsed = raw.token.toDoubleOrNull() ?: fail(BackupImportIssue.INVALID_VALUE)
                if (parsed == 0.0) {
                    // A nonzero decimal that underflowed to zero would silently lose value.
                    val exact = try { java.math.BigDecimal(raw.token) }
                        catch (_: NumberFormatException) { fail(BackupImportIssue.INVALID_VALUE) }
                    if (exact.signum() != 0) fail(BackupImportIssue.INVALID_VALUE)
                }
                parsed
            }
            else -> fail(BackupImportIssue.INVALID_VALUE)
        }
        if (!value.isFinite()) fail(BackupImportIssue.INVALID_VALUE)
        return value
    }
    fun nullableFiniteDouble(key: String): Double? {
        if (!values.containsKey(key)) fail(BackupImportIssue.REQUIRED_FIELD)
        return if (values[key] == null) null else finiteDouble(key)
    }
    fun text(key: String, default: String? = null, nonBlank: Boolean = false): String {
        if (!values.containsKey(key)) return default ?: fail(BackupImportIssue.REQUIRED_FIELD)
        val out = values[key] as? String ?: fail(BackupImportIssue.INVALID_VALUE)
        if (nonBlank && out.isBlank()) fail(BackupImportIssue.INVALID_VALUE)
        return out
    }
    fun nullableText(key: String): String? {
        val value = values[key] ?: return null
        return value as? String ?: fail(BackupImportIssue.INVALID_VALUE)
    }
    fun long(key: String, default: Long? = null): Long {
        if (!values.containsKey(key)) return default ?: fail(BackupImportIssue.REQUIRED_FIELD)
        return values[key] as? Long ?: fail(BackupImportIssue.INVALID_VALUE)
    }
    fun nullableLong(key: String): Long? {
        val value = values[key] ?: return null
        return value as? Long ?: fail(BackupImportIssue.INVALID_VALUE)
    }
    fun date(key: String, default: Long? = null): Long {
        val millis = long(key, default)
        checkDate(millis)
        return millis
    }
    fun nullableDate(key: String): Long? = nullableLong(key)?.also(::checkDate)
    private fun checkDate(millis: Long) {
        // The app's Jalali conversion table is bounded, unlike Long epoch milliseconds.
        val year = java.time.Instant.ofEpochMilli(millis).atZone(java.time.ZoneOffset.UTC).year
        if (year !in 560..3798) fail(BackupImportIssue.INVALID_VALUE)
    }
    fun bool(key: String, default: Boolean? = null): Boolean {
        if (!values.containsKey(key)) return default ?: fail(BackupImportIssue.REQUIRED_FIELD)
        return values[key] as? Boolean ?: fail(BackupImportIssue.INVALID_VALUE)
    }
    fun id(): String = (values["id"] as? String)
        ?.takeIf { it.isNotBlank() } ?: fail(BackupImportIssue.NO_STABLE_ID)
    fun amount(key: String, default: Long? = null, zeroAllowed: Boolean = false): Long {
        val out = long(key, default)
        if (out < 0 || (!zeroAllowed && out == 0L)) fail(BackupImportIssue.INVALID_VALUE)
        return out
    }
    fun int(key: String, min: Int, max: Int, default: Int? = null): Int {
        val out = long(key, default?.toLong())
        if (out !in min.toLong()..max.toLong()) fail(BackupImportIssue.INVALID_VALUE)
        return out.toInt()
    }
    fun yearMonth(key: String, optional: Boolean = false): String? {
        val out = if (optional) nullableText(key) else text(key, nonBlank = true)
        if (out == null) return null
        val parts = out.split('-')
        val year = parts.getOrNull(0)?.toIntOrNull()
        val month = parts.getOrNull(1)?.toIntOrNull()
        if (parts.size != 2 || parts[0].length != 4 || parts[1].length != 2 ||
            parts[0].any { it !in '0'..'9' } || parts[1].any { it !in '0'..'9' } ||
            year == null || year !in 1..3177 || month == null || month !in 1..12
        ) fail(BackupImportIssue.INVALID_VALUE)
        return out
    }
}

private fun validateRows(rows: List<Map<String, Any?>>): BackupImport.Accepted {
    val first = rows.firstOrNull()
    val format = if (first != null && first.containsKey("backupVersion")) {
        if (first.keys != setOf("backupVersion") || first["backupVersion"] !is Long)
            throw InvalidBackup(BackupImportIssue.INVALID_MARKER, 1)
        if (first["backupVersion"] != 2L)
            throw InvalidBackup(BackupImportIssue.UNSUPPORTED_VERSION, 1)
        BackupFormat.V2
    } else BackupFormat.LEGACY

    val transactions = mutableListOf<MoneyTransaction>()
    val budgets = mutableListOf<BudgetEntity>()
    val categories = mutableListOf<CategoryEntity>()
    val accounts = mutableListOf<AccountEntity>()
    val accountSmsSenders = mutableListOf<AccountSmsSenderEntity>()
    val recurring = mutableListOf<RecurringEntity>()
    val goals = mutableListOf<GoalEntity>()
    val installments = mutableListOf<InstallmentEntity>()
    val plans = mutableListOf<PlanEntity>()
    val notes = mutableListOf<NoteEntity>()
    val identities = mutableSetOf<List<String>>()
    val normalizedSenders = mutableSetOf<String>()

    for ((index, values) in rows.withIndex()) {
        if (format == BackupFormat.V2 && index == 0) continue
        val row = BackupRow(values, index + 1)
        if (values.containsKey("backupVersion")) row.fail(BackupImportIssue.INVALID_MARKER)
        val type = if (format == BackupFormat.LEGACY) {
            if (values.containsKey("type")) row.fail(BackupImportIssue.INVALID_MARKER)
            "transaction"
        } else row.text("type", nonBlank = true)
        fun unique(vararg components: String) {
            if (!identities.add(listOf(type) + components)) row.fail(BackupImportIssue.DUPLICATE)
        }
        fun allowedFields(vararg names: String) {
            if (format == BackupFormat.V2) row.fields("type", *names) else row.fields(*names)
        }
        with(row) {
            when (type) {
                "transaction" -> {
                    allowedFields("id", "title", "amount", "income", "category", "dateMillis", "accountId", "note", "store")
                    val id = id()
                    unique(id)
                    transactions += MoneyTransaction(
                        id, text("title", nonBlank = true), amount("amount"), bool("income"),
                        text("category", "سایر").ifBlank { "سایر" },
                        date("dateMillis", 0L), text("accountId", "main").ifBlank { "main" },
                        text("note", ""), text("store", "")
                    )
                }
                "budget" -> {
                    allowedFields("yearMonth", "category", "limitAmount")
                    val month = yearMonth("yearMonth")!!
                    val category = text("category", nonBlank = true)
                    unique(month, category)
                    budgets += BudgetEntity(month, category, amount("limitAmount", zeroAllowed = true))
                }
                "category" -> {
                    allowedFields("name", "isIncome", "isInvestment", "parentId", "iconKey", "colorArgb")
                    val name = text("name", nonBlank = true)
                    unique(name)
                    val color = long("colorArgb", 0L)
                    if (color !in Int.MIN_VALUE.toLong()..0xFFFFFFFFL) fail(BackupImportIssue.INVALID_VALUE)
                    categories += CategoryEntity(name, bool("isIncome"), bool("isInvestment", false),
                        nullableText("parentId"), text("iconKey", ""), color)
                }
                "account" -> {
                    allowedFields("id", "name", "bankName")
                    val id = id()
                    unique(id)
                    accounts += AccountEntity(id, text("name", nonBlank = true), nullableText("bankName")?.ifBlank { null })
                }
                "accountSmsSender" -> {
                    allowedFields("accountId", "sender")
                    val account = text("accountId", nonBlank = true)
                    val sender = text("sender", nonBlank = true)
                    unique(account, sender)
                    if (!normalizedSenders.add(sender.trim().lowercase(java.util.Locale.ROOT))) fail(BackupImportIssue.DUPLICATE)
                    accountSmsSenders += AccountSmsSenderEntity(account, sender)
                }
                "recurring" -> {
                    allowedFields("id", "title", "amount", "income", "category", "accountId", "dayOfMonth", "startYearMonth", "lastAppliedYearMonth", "active")
                    val id = id()
                    unique(id)
                    recurring += RecurringEntity(id, text("title", nonBlank = true), amount("amount"),
                        bool("income"), text("category", nonBlank = true), text("accountId", nonBlank = true),
                        int("dayOfMonth", 1, 31), yearMonth("startYearMonth")!!,
                        yearMonth("lastAppliedYearMonth", optional = true), bool("active", true))
                }
                "goal" -> {
                    allowedFields("id", "name", "target", "accountId", "savedAmount", "dueMillis", "priority", "category", "note")
                    val id = id()
                    unique(id)
                    goals += GoalEntity(id, text("name", nonBlank = true), amount("target"),
                        text("accountId", nonBlank = true), amount("savedAmount", 0L, zeroAllowed = true),
                        nullableDate("dueMillis"), text("priority", "متوسط"), text("category", ""), text("note", ""))
                }
                "installment" -> {
                    allowedFields("id", "title", "totalAmount", "monthCount", "paidCount", "installmentAmount", "bankName", "startMillis", "accountId")
                    val id = id()
                    unique(id)
                    val total = amount("totalAmount")
                    val count = int("monthCount", 1, Int.MAX_VALUE)
                    installments += InstallmentEntity(id, text("title", nonBlank = true), total, count,
                        int("paidCount", 0, count, 0), nullableText("bankName")?.ifBlank { null },
                        amount("installmentAmount", total / count), nullableDate("startMillis"),
                        text("accountId", nonBlank = true))
                }
                "plan" -> {
                    allowedFields("id", "title", "note", "dueMillis", "done")
                    val id = id()
                    unique(id)
                    plans += PlanEntity(id, text("title", nonBlank = true), text("note", ""),
                        nullableDate("dueMillis"), bool("done", false))
                }
                "note" -> {
                    allowedFields("id", "title", "body", "createdMillis", "updatedMillis")
                    val id = id()
                    unique(id)
                    val created = nullableDate("createdMillis")
                    val updated = nullableDate("updatedMillis")
                    notes += NoteEntity(id, text("title", nonBlank = true), text("body", ""),
                        created ?: updated ?: 0L, updated ?: created ?: 0L)
                }
                else -> fail(BackupImportIssue.UNKNOWN_TYPE)
            }
        }
    }
    return BackupImport.Accepted(format, BackupData(
        transactions.toList(), budgets.toList(), categories.toList(), accounts.toList(),
        recurring.toList(), goals.toList(), accountSmsSenders.toList(), installments.toList(),
        plans.toList(), notes.toList()
    ))
}

/** Single file-entry classifier. The older parser is used only for the V1/V2 subset. */
internal sealed class BackupDocument {
    data class Older(val accepted: BackupImport.Accepted) : BackupDocument()
    data class V4(val data: CompleteBackupV4) : BackupDocument()
    data class V3(val data: CompleteBackupV3) : BackupDocument()
    data class Rejected(val issue: BackupImport.Rejected) : BackupDocument()
}
internal fun inspectBackupDocument(raw: String): BackupDocument {
    if (raw.length > MAX_IMPORT_BYTES || raw.toByteArray(Charsets.UTF_8).size > MAX_IMPORT_BYTES)
        return BackupDocument.Rejected(BackupImport.Rejected(BackupImportIssue.TOO_LARGE))
    return try {
        val rows = FlatBackupJson(raw, allowDecimals = true).read()
        if (rows.firstOrNull()?.get("backupVersion") == 4L) {
            when (val decoded = decodeCompleteBackupV4(raw)) {
                is CompleteV3Result.Accepted -> BackupDocument.V4(decoded.value)
                is CompleteV3Result.Rejected -> BackupDocument.Rejected(BackupImport.Rejected(decoded.issue, decoded.row))
            }
        } else if (rows.firstOrNull()?.get("backupVersion") == 3L) {
            when (val decoded = decodeCompleteBackupV3(raw)) {
                is CompleteV3Result.Accepted -> BackupDocument.V3(decoded.value)
                is CompleteV3Result.Rejected -> BackupDocument.Rejected(BackupImport.Rejected(decoded.issue, decoded.row))
            }
        } else {
            // Revalidate with the original integer-only grammar. No tolerant fallback.
            when (val old = inspectBackupImport(raw)) {
                is BackupImport.Accepted -> BackupDocument.Older(old)
                is BackupImport.Rejected -> BackupDocument.Rejected(old)
            }
        }
    } catch (e: InvalidBackup) {
        BackupDocument.Rejected(BackupImport.Rejected(e.issue, e.row))
    }
}
