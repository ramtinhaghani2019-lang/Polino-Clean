package com.polino.app.data

import java.math.BigInteger

/**
 * تقسیم مساوی مبلغ کل بین نفرات؛ باقیمانده (کمتر از تعداد نفرات) یکی‌یکی
 * به نفرات اول می‌رسد تا جمع سهم‌ها دقیقاً برابر مبلغ کل بماند.
 * ورودی نامعتبر (مبلغ منفی یا کمتر از یک نفر) فهرست خالی می‌دهد.
 */
fun dongiShares(total: Long, people: Int): List<Long> {
    if (total < 0 || people < 1) return emptyList()
    val base = total / people
    val remainder = (total % people).toInt()
    return List(people) { index -> base + if (index < remainder) 1 else 0 }
}

/**
 * عضو گروه دنگی: نام، مبلغی که تاکنون پرداخته، و آیا تسویه‌اش ثبت شده است.
 * پرداختی منفی در قرارداد دقیق نامعتبر است.
 */
data class DongiMember(
    val name: String,
    val paid: Long,
    val settled: Boolean = false
)

/** یک پرداخت تسویه: from مبلغ amount را به to می‌پردازد. */
data class DongiSettlement(
    val from: String,
    val to: String,
    val amount: Long
)

/**
 * تسویه‌حساب دنگی با الگوریتم حریصانه: مانده هر عضو = پرداختی − سهم مساوی
 * (سهم‌ها همان dongiShares با باقیمانده یکی‌یکی به نفرات اول است).
 * بدهکاران به ترتیب اعضا به بستانکاران می‌پردازند تا یک طرف تمام شود.
 * اعضای «تسویه شده» از محاسبه کنار گذاشته می‌شوند؛ وقتی همه متوازن‌اند
 * (یا عضوی نیست) فهرست خالی برمی‌گردد.
 */
fun dongiSettlements(members: List<DongiMember>): List<DongiSettlement> =
    calculateExactDongi(members)?.settlements?.map {
        DongiSettlement(members[it.fromIndex].name, members[it.toIndex].name, it.amount)
    }.orEmpty()

internal data class IndexedDongiSettlement(val fromIndex: Int, val toIndex: Int, val amount: Long)
internal data class ExactDongiCalculation(
    val total: BigInteger,
    val shares: List<Long>,
    val balances: List<Long>,
    val settlements: List<IndexedDongiSettlement>,
    val unmatchedDebt: BigInteger,
    val unmatchedCredit: BigInteger
) {
    val unresolved: Boolean get() = unmatchedDebt.signum() != 0 || unmatchedCredit.signum() != 0
}

/**
 * Exact aggregate of nonnegative Long payments; mathematical average <= MAX
 * and every per-person difference is in [-MAX,MAX]. Still check all conversions
 * and arithmetic. Excluded settled members keep their original share rule;
 * unmatched OPEN residuals are explicit, not falsely described as balanced.
 */
internal fun calculateExactDongi(members: List<DongiMember>): ExactDongiCalculation? {
    if (members.isEmpty() || members.any { it.paid < 0L }) return null
    return try {
        val total = members.fold(BigInteger.ZERO) { sum, member -> sum + BigInteger.valueOf(member.paid) }
        val divided = total.divideAndRemainder(BigInteger.valueOf(members.size.toLong()))
        // Android API26 does not have BigInteger.longValueExact/intValueExact.
        // Compare mathematical range first, then convert without lost bits.
        if (divided[0] < BigInteger.ZERO || divided[0] > BigInteger.valueOf(Long.MAX_VALUE) ||
            divided[1] < BigInteger.ZERO || divided[1] >= BigInteger.valueOf(members.size.toLong())) return null
        val base = divided[0].toLong()
        val rem = divided[1].toInt()
        val shares = List(members.size) { i -> Math.addExact(base, if (i < rem) 1L else 0L) }
        val balances = members.mapIndexed { i, member -> Math.subtractExact(member.paid, shares[i]) }
        val debtors = ArrayDeque<Pair<Int, Long>>()
        val creditors = ArrayDeque<Pair<Int, Long>>()
        balances.forEachIndexed { index, balance ->
            if (!members[index].settled) when {
                balance < 0L -> debtors.add(index to Math.negateExact(balance))
                balance > 0L -> creditors.add(index to balance)
            }
        }
        val transfers = mutableListOf<IndexedDongiSettlement>()
        while (debtors.isNotEmpty() && creditors.isNotEmpty()) {
            val (debtor, debt) = debtors.removeFirst()
            val (creditor, credit) = creditors.removeFirst()
            val amount = minOf(debt, credit)
            transfers.add(IndexedDongiSettlement(debtor, creditor, amount))
            if (debt > amount) debtors.addFirst(debtor to Math.subtractExact(debt, amount))
            if (credit > amount) creditors.addFirst(creditor to Math.subtractExact(credit, amount))
        }
        val residualDebt = debtors.fold(BigInteger.ZERO) { sum, row -> sum + BigInteger.valueOf(row.second) }
        val residualCredit = creditors.fold(BigInteger.ZERO) { sum, row -> sum + BigInteger.valueOf(row.second) }
        ExactDongiCalculation(total, shares, balances, transfers.toList(), residualDebt, residualCredit)
    } catch (_: ArithmeticException) { null }
}
