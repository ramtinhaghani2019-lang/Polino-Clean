package com.polino.app.data

import com.polino.app.sms.SMS_DUPLICATE_WINDOW_MILLIS
import com.polino.app.sms.SmsBindingStatus
import java.util.ArrayList
import java.util.Collections

/**
 * Stage132A pure merge guard. No Room writes, no UI, no automatic linking,
 * deletion or ledger replay. Later active merge MUST reread and run this
 * guard inside the same authoritative primary transaction.
 */
internal data class ProvenanceGuardPlan(
    val additions: List<SmsProvenanceRecord>,
    val identical: Int,
    val retained: Int,
    /** Explicitly equal protected ledger rows must not be REPLACEd by old imports. */
    val protectedLedgerNoOps: Set<String>,
    val issues: List<ProvenanceIssue>
) {
    val accepted: Boolean get() = issues.isEmpty()
}

private data class FinancialKey(val amount: Long, val income: Boolean, val accountId: String)
private fun TransactionEntity.financialKey() = FinancialKey(amount, income, accountId)
private data class TimeEntry(val time: Long, val id: String, val namespace: String?)

/**
 * Bound possible-duplicate lookup: binary search a sorted time index; skip a
 * contiguous run of one already-proven namespace in O(1). No all-pairs scan,
 * even for many same-amount/same-time transactions.
 */
private class TimeIndex(entries: List<TimeEntry>) {
    private val rows = entries.sortedWith(compareBy<TimeEntry>({ it.time }, { it.id }))
    private val nextDifferent = IntArray(rows.size) { rows.size }.apply {
        for (i in rows.size - 2 downTo 0) {
            this[i] = if (rows[i].namespace != rows[i + 1].namespace) i + 1 else this[i + 1]
        }
    }

    private fun lowerBound(value: Long): Int {
        var lo = 0
        var hi = rows.size
        while (lo < hi) {
            val m = (lo + hi) ushr 1
            if (rows[m].time < value) lo = m + 1 else hi = m
        }
        return lo
    }

    fun possible(time: Long, excludeNamespace: String?): TimeEntry? {
        if (time <= 0L) return null
        val window = SMS_DUPLICATE_WINDOW_MILLIS
        val lo = (time - window).coerceAtLeast(1L)
        val hi = if (time > Long.MAX_VALUE - window) Long.MAX_VALUE else time + window
        var i = lowerBound(lo)
        if (i >= rows.size || rows[i].time > hi) return null
        if (excludeNamespace != null && rows[i].namespace == excludeNamespace) i = nextDifferent[i]
        return if (i < rows.size && rows[i].time <= hi) rows[i] else null
    }
}

private fun reviewIssue(
    code: ProvenanceIssueCode,
    record: SmsProvenanceRecord? = null,
    transactionId: String? = record?.transactionId,
    relatedTransactionId: String? = null
) = ProvenanceIssue(code, record?.source?.key, transactionId, relatedTransactionId)

private fun rejected(issues: List<ProvenanceIssue>) = ProvenanceGuardPlan(
    emptyList(), 0, 0, emptySet(), Collections.unmodifiableList(ArrayList(issues))
)

/**
 * incomingProvenance == null means a legacy V1/V2/V3 subset, not an empty
 * authoritative V4 provenance table. Its existing *unprotected* behavior is
 * outside this guard. Protected exact ledger IDs: same row no-op, absence
 * (recorded tombstone) or differing row reject before ANY write.
 */
internal fun assessProvenanceMerge(
    baseLedger: List<TransactionEntity>,
    baseProvenance: List<SmsProvenanceRecord>,
    incomingLedger: List<TransactionEntity>,
    incomingProvenance: List<SmsProvenanceRecord>?
): ProvenanceGuardPlan {
    val incoming = incomingProvenance.orEmpty()
    if (baseLedger.size.toLong() + baseProvenance.size > MAX_IMPORT_ROWS ||
        incomingLedger.size.toLong() + incoming.size > MAX_IMPORT_ROWS)
        return rejected(listOf(reviewIssue(ProvenanceIssueCode.REVIEW_LIMIT)))

    val issues = mutableListOf<ProvenanceIssue>()
    issues += validateProvenanceRecords(baseProvenance)
    issues += validateProvenanceRecords(incoming)
    val baseRows = baseLedger.associateBy { it.id }
    val incomingRows = incomingLedger.associateBy { it.id }
    if (baseRows.size != baseLedger.size || incomingRows.size != incomingLedger.size)
        issues += reviewIssue(ProvenanceIssueCode.DUPLICATE_LEDGER)
    if (issues.isNotEmpty()) return rejected(issues)

    val baseByKey = baseProvenance.associateBy { it.source.key }
    val baseByTx = baseProvenance.mapNotNull { p -> p.transactionId?.let { it to p } }.toMap()
    val incomingByTx = incoming.mapNotNull { p -> p.transactionId?.let { it to p } }.toMap()
    val incomingKeys = incoming.map { it.source.key }.toSet()
    val noOps = linkedSetOf<String>()

    // Protect existing recorded ledger IDs, including absent ledger tombstones,
    // from every input format. No raw data guessing about an absent row.
    for ((id, protected) in baseByTx) {
        val requested = incomingRows[id] ?: continue
        val current = baseRows[id]
        when {
            current == null -> issues += reviewIssue(ProvenanceIssueCode.PROTECTED_TOMBSTONE, protected)
            current != requested -> issues += reviewIssue(ProvenanceIssueCode.PROTECTED_LEDGER_CHANGED, protected)
            else -> noOps += id
        }
    }

    val additions = mutableListOf<SmsProvenanceRecord>()
    var identical = 0
    for (record in incoming) {
        val current = baseByKey[record.source.key]
        if (current != null) {
            if (current != record) {
                issues += reviewIssue(ProvenanceIssueCode.SOURCE_CONFLICT, record)
                continue
            }
            identical++
        } else {
            val id = record.transactionId
            if (id != null && baseByTx.containsKey(id)) {
                issues += reviewIssue(ProvenanceIssueCode.LINK_CONFLICT, record)
                continue
            }
            additions += record
        }
        val id = record.transactionId ?: continue
        val localLedger = baseRows[id]
        val backupLedger = incomingRows[id]
        if (localLedger != null && backupLedger == null)
            issues += reviewIssue(ProvenanceIssueCode.INCOMING_TOMBSTONE_CONFLICT, record)
        if (localLedger != null && backupLedger != null && localLedger != backupLedger)
            issues += reviewIssue(ProvenanceIssueCode.PROTECTED_LEDGER_CHANGED, record)
        // If a *matching local source key* has a missing ledger row, the first
        // protected-ID loop already rejects an older incoming active copy.
        // A newly supplied provenance record with exact matching existing
        // ledger bytes is not a guessed association: the backup supplies the link.
    }

    if (issues.isNotEmpty()) return rejected(issues)

    // Other IDs: old namespaces/unknown provenance may be similar but never
    // prove identity. Ask for review instead of suppressing/merging them. The
    // prior window is only a warning signal. An absent tombstone has no amount
    // or account to compare, and is therefore protected by its exact ID only.
    val allTimes = linkedMapOf<FinancialKey, MutableList<TimeEntry>>()
    val linkedTimes = linkedMapOf<FinancialKey, MutableList<TimeEntry>>()
    val needAll = incomingByTx.isNotEmpty()
    val needLinked = baseByTx.isNotEmpty()
    for (row in baseLedger) {
        val record = baseByTx[row.id]
        if (!needAll && (record == null || !needLinked)) continue
        val namespace = record?.source?.key?.namespace
        val times = listOfNotNull(row.dateMillis, record?.source?.receivedMillis, record?.source?.sentMillis)
            .filter { it > 0L }.distinct()
        val key = row.financialKey()
        for (time in times) {
            val item = TimeEntry(time, row.id, namespace)
            if (needAll) allTimes.getOrPut(key) { mutableListOf() } += item
            if (needLinked && record != null) linkedTimes.getOrPut(key) { mutableListOf() } += item
        }
    }
    val allIndex = allTimes.mapValues { TimeIndex(it.value) }
    val linkedIndex = linkedTimes.mapValues { TimeIndex(it.value) }
    for (row in incomingLedger) {
        // Exact stable existing ledger ID is treated by primary merge and the
        // protection guard above, not fuzzy re-identification.
        if (row.id in baseRows) continue
        val record = incomingByTx[row.id]
        val namespace = record?.source?.key?.namespace
        // Legacy/unknown row only reviews against *protected* target rows;
        // no provenance => the existing legacy behavior is unchanged.
        val index = if (namespace == null) linkedIndex[row.financialKey()] else allIndex[row.financialKey()]
        val times = listOfNotNull(row.dateMillis, record?.source?.receivedMillis, record?.source?.sentMillis)
            .filter { it > 0L }.distinct()
        val possible = times.firstNotNullOfOrNull { time -> index?.possible(time, namespace) }
        if (possible != null)
            issues += reviewIssue(ProvenanceIssueCode.UNPROVEN_HISTORY, record, row.id, possible.id)
    }
    if (issues.isNotEmpty()) return rejected(issues)

    return ProvenanceGuardPlan(
        Collections.unmodifiableList(ArrayList(additions)), identical,
        baseProvenance.count { it.source.key !in incomingKeys },
        Collections.unmodifiableSet(LinkedHashSet(noOps)), emptyList()
    )
}
