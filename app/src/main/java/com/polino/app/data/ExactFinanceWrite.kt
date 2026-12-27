package com.polino.app.data

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import java.math.BigInteger

/** Preserve the visible input; only the three supported decimal digit alphabets. */
internal fun parseWholeToman(raw: String, emptyMeansZero: Boolean = false): Long? {
    if (raw.isEmpty()) return if (emptyMeansZero) 0L else null
    if (raw.length > 128) return null
    val normalized = buildString(raw.length) {
        for (c in raw) append(when (c) {
            in '0'..'9' -> c
            in '۰'..'۹' -> ('0'.code + c.code - '۰'.code).toChar()
            in '٠'..'٩' -> ('0'.code + c.code - '٠'.code).toChar()
            else -> return null
        })
    }
    return normalized.toLongOrNull()
}

internal fun parseWholeCount(raw: String, emptyMeansZero: Boolean = false): Int? =
    parseWholeToman(raw, emptyMeansZero)?.takeIf { it <= Int.MAX_VALUE.toLong() }?.toInt()

internal fun exactInstallmentTotal(amount: Long, count: Int): Long? {
    if (amount <= 0L || count <= 0) return null
    return try { Math.multiplyExact(amount, count.toLong()) } catch (_: ArithmeticException) { null }
}

internal fun exactQuickAdd(paidText: String, increment: Long): Long? {
    if (increment < 0L) return null
    val paid = parseWholeToman(paidText, emptyMeansZero = true) ?: return null
    return try { Math.addExact(paid, increment) } catch (_: ArithmeticException) { null }
}

internal enum class NewFinanceWriteResult { APPLIED, INVALID, STALE, FAILED }

/** New creation only. Existing historical restore/upsert APIs keep their separate semantics. */
internal suspend fun writeNewInstallment(db: PolinoDatabase, item: InstallmentEntity): NewFinanceWriteResult =
    try {
        db.withTransaction {
            val expected = exactInstallmentTotal(item.installmentAmount, item.monthCount)
            if (expected == null || item.totalAmount != expected || item.id.isBlank() || item.title.isBlank() ||
                item.paidCount !in 0..item.monthCount || item.startMillis == null || item.startMillis <= 0L ||
                db.accountDao().getAll().none { it.id == item.accountId })
                return@withTransaction NewFinanceWriteResult.INVALID
            if (db.installmentDao().getById(item.id) != null)
                return@withTransaction NewFinanceWriteResult.STALE
            // No payment or historical ledger action. ABORT prevents replacement
            // even if another writer races this exact stable request ID.
            db.v3PrimaryMergeDao().insertInstallments(listOf(item))
            NewFinanceWriteResult.APPLIED
        }
    } catch (c: CancellationException) { throw c }
      catch (_: Exception) { NewFinanceWriteResult.FAILED }

/** A fixed reviewed group and explicit member index. No inferred first row. */
internal class ReviewedDongiShare(
    val id: String,
    members: List<DongiMember>,
    val selectedIndex: Int,
    val expectedTotal: BigInteger,
    val expectedShare: Long,
    val accountId: String,
    val dateMillis: Long
) {
    val members: List<DongiMember> = java.util.Collections.unmodifiableList(ArrayList(members))
    override fun toString(): String = "ReviewedDongiShare(redacted)"
}

/** Names are unambiguous in the rendered payment suggestions; no silent matching. */
internal fun validDongiNames(members: List<DongiMember>): Boolean {
    val names = members.map { it.name.trim() }
    return names.isNotEmpty() && names.none { it.isBlank() } && names.toSet().size == names.size
}

/**
 * Recompute exact amounts from one immutable reviewed snapshot, guard current
 * account/category, then insert exactly one expense or nothing. No settlement,
 * no external payment, no overwrite of a previous transaction.
 */
internal suspend fun writeReviewedDongi(db: PolinoDatabase, reviewed: ReviewedDongiShare): NewFinanceWriteResult =
    try {
        db.withTransaction {
            val calculation = calculateExactDongi(reviewed.members)
            val actualShare = calculation?.shares?.getOrNull(reviewed.selectedIndex)
            if (!validDongiNames(reviewed.members) || calculation == null || actualShare == null ||
                actualShare <= 0L || actualShare != reviewed.expectedShare ||
                calculation.total != reviewed.expectedTotal || reviewed.id.isBlank() || reviewed.dateMillis <= 0L ||
                db.accountDao().getAll().none { it.id == reviewed.accountId } ||
                db.categoryDao().getAll().none { it.name == "سایر" })
                return@withTransaction NewFinanceWriteResult.INVALID
            if (db.transactionDao().getById(reviewed.id) != null)
                return@withTransaction NewFinanceWriteResult.STALE
            db.transactionDao().insertPayment(TransactionEntity(
                reviewed.id, "سهم دنگی", actualShare, false, "سایر",
                reviewed.dateMillis, reviewed.accountId,
                "محاسبه دنگی: ${calculation.total} تومان بین ${reviewed.members.size} نفر"
            ))
            NewFinanceWriteResult.APPLIED
        }
    } catch (c: CancellationException) { throw c }
      catch (_: Exception) { NewFinanceWriteResult.FAILED }
