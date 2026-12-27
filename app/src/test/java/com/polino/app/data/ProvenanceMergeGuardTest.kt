package com.polino.app.data

import com.polino.app.sms.SmsBindingStatus
import com.polino.app.sms.SmsProviderKey
import org.junit.Assert.*
import org.junit.Test

class ProvenanceMergeGuardTest {
    private val t = 1762300000000L
    private fun ledger(id: String, date: Long = t + 2000, amount: Long = 100L, title: String = "fixture",
                       account: String = "main", income: Boolean = true) =
        TransactionEntity(id, title, amount, income, "سایر", date, account, "", "")
    private fun rec(row: Long, id: String, ns: String = "fixture_A", proof: String = "a".repeat(64),
                    received: Long = t + 2000) =
        syntheticV4Record(row, SmsBindingStatus.RECORDED, id, namespace = ns, proof = proof, received = received)
    private fun requireIssue(code: ProvenanceIssueCode, result: ProvenanceGuardPlan) {
        assertFalse(result.accepted)
        assertTrue("Expected $code but got ${result.issues}", result.issues.any { it.code == code })
        // Rejected plan cannot leak partially approved writes/no-ops.
        assertTrue(result.additions.isEmpty())
        assertTrue(result.protectedLedgerNoOps.isEmpty())
    }

    @Test fun legacySubsetsProtectEveryLinkedLedgerIdAndDeletedTombstone() {
        val existing = ledger("linked")
        val protected = rec(1, existing.id)
        val tombstone = rec(2, "deleted")
        val base = listOf(protected, tombstone)
        val same = assessProvenanceMerge(listOf(existing), base, listOf(existing), null)
        assertTrue(same.accepted)
        assertEquals(setOf("linked"), same.protectedLedgerNoOps)
        assertEquals(2, same.retained)
        assertTrue(same.additions.isEmpty())
        requireIssue(ProvenanceIssueCode.PROTECTED_LEDGER_CHANGED,
            assessProvenanceMerge(listOf(existing), base, listOf(existing.copy(title = "changed")), null))
        requireIssue(ProvenanceIssueCode.PROTECTED_TOMBSTONE,
            assessProvenanceMerge(listOf(existing), base, listOf(ledger("deleted")), null))
        // Legacy unprotected overwrite behavior is intentionally outside this
        // pure guard, not silently prohibited or called a new atomic restore.
        val ordinary = ledger("ordinary", date = t + 900000)
        assertTrue(assessProvenanceMerge(listOf(existing, ordinary), base,
            listOf(ordinary.copy(amount = 500L)), null).accepted)
        assertTrue(assessProvenanceMerge(listOf(ordinary), emptyList(),
            listOf(ordinary.copy(amount = 777L)), null).accepted)
    }

    @Test fun exactV4MetadataAndLedgerNoOpsWhileChangedProofStatusOrLinkConflict() {
        val ledger = ledger("recorded")
        val record = rec(1, "recorded")
        val dismissed = syntheticV4Record(2, SmsBindingStatus.DISMISSED, null, namespace = "fixture_A")
        val result = assessProvenanceMerge(listOf(ledger), listOf(record, dismissed),
            listOf(ledger), listOf(record, dismissed))
        assertTrue(result.accepted)
        assertEquals(2, result.identical)
        assertEquals(0, result.retained)
        assertEquals(setOf("recorded"), result.protectedLedgerNoOps)
        assertTrue(result.additions.isEmpty())
        for (different in listOf(
            record.copy(source = record.source.copy(proof = "b".repeat(64))),
            record.copy(source = record.source.copy(receivedMillis = t + 5000)),
            record.copy(status = SmsBindingStatus.DISMISSED, transactionId = null),
            record.copy(transactionId = "different-link")
        )) {
            requireIssue(ProvenanceIssueCode.SOURCE_CONFLICT,
                assessProvenanceMerge(listOf(ledger), listOf(record), listOf(ledger), listOf(different)))
        }
        // A different key/namespace may not claim the same linked ledger ID.
        requireIssue(ProvenanceIssueCode.LINK_CONFLICT,
            assessProvenanceMerge(listOf(ledger), listOf(record), listOf(ledger),
                listOf(rec(1, "recorded", ns = "fixture_B"))))
    }

    @Test fun incomingTombstoneNeverDeletesOrAttachesExistingLedgerAndOldCopyNeverResurrects() {
        val local = ledger("linked")
        val record = rec(1, "linked")
        // A complete incoming V4 recorded link with absent ledger row is a
        // tombstone, not permission to delete the local active transaction.
        requireIssue(ProvenanceIssueCode.INCOMING_TOMBSTONE_CONFLICT,
            assessProvenanceMerge(listOf(local), listOf(record), emptyList(), listOf(record)))
        requireIssue(ProvenanceIssueCode.INCOMING_TOMBSTONE_CONFLICT,
            assessProvenanceMerge(listOf(local), emptyList(), emptyList(), listOf(record)))
        requireIssue(ProvenanceIssueCode.PROTECTED_TOMBSTONE,
            assessProvenanceMerge(emptyList(), listOf(record), listOf(local), listOf(record)))
        val tombstoneOnly = assessProvenanceMerge(emptyList(), emptyList(), emptyList(), listOf(record))
        assertTrue(tombstoneOnly.accepted)
        assertEquals(listOf(record), tombstoneOnly.additions)
        val repeat = assessProvenanceMerge(emptyList(), listOf(record), emptyList(), listOf(record))
        assertTrue(repeat.accepted)
        assertEquals(1, repeat.identical)
        assertTrue(repeat.additions.isEmpty())
        // Omitting source/ledger does not delete a local binding or row.
        val omitted = assessProvenanceMerge(listOf(local), listOf(record), emptyList(), emptyList())
        assertTrue(omitted.accepted)
        assertEquals(1, omitted.retained)
    }

    @Test fun suppliedLinkToExactExistingStableLedgerRowAllowedButNoGuessingOrOverwrite() {
        val local = ledger("same-stable-id")
        val explicit = rec(1, local.id)
        val valid = assessProvenanceMerge(listOf(local), emptyList(), listOf(local), listOf(explicit))
        assertTrue(valid.accepted)
        assertEquals(listOf(explicit), valid.additions)
        requireIssue(ProvenanceIssueCode.PROTECTED_LEDGER_CHANGED,
            assessProvenanceMerge(listOf(local), emptyList(), listOf(local.copy(amount = 123L)), listOf(explicit)))
        val noInvented = assessProvenanceMerge(listOf(local), emptyList(),
            listOf(local), null)
        assertTrue(noInvented.accepted)
        assertTrue(noInvented.additions.isEmpty())
    }

    @Test fun sameKnownNamespaceDistinctRowsRemainDistinctButDifferentOrUnknownNeedReview() {
        val local = ledger("local")
        val original = rec(1, local.id)
        val incoming = ledger("distinct")
        val distinct = rec(2, incoming.id)
        val accepted = assessProvenanceMerge(listOf(local), listOf(original), listOf(incoming), listOf(distinct))
        assertTrue(accepted.accepted)
        assertEquals(listOf(distinct), accepted.additions)
        // Different namespace, same financial event evidence is ambiguous;
        // equality of opaque proof isn't cross-device identity.
        requireIssue(ProvenanceIssueCode.UNPROVEN_HISTORY,
            assessProvenanceMerge(listOf(local), listOf(original), listOf(incoming),
                listOf(rec(2, incoming.id, ns = "fixture_B"))))
        requireIssue(ProvenanceIssueCode.UNPROVEN_HISTORY,
            assessProvenanceMerge(listOf(local), emptyList(), listOf(incoming), listOf(distinct)))
        requireIssue(ProvenanceIssueCode.UNPROVEN_HISTORY,
            assessProvenanceMerge(listOf(local), listOf(original), listOf(incoming), null))
        val far = incoming.copy(dateMillis = t + 900000)
        val farRecord = rec(2, far.id, ns = "fixture_B", received = t + 900000)
            .let { it.copy(source = it.source.copy(sentMillis = t + 900000)) }
        assertTrue(assessProvenanceMerge(listOf(local), listOf(original), listOf(far), listOf(farRecord)).accepted)
        // Both sides unprotected and legacy subset: do not introduce new
        // heuristic suppression of legitimate same-value/manual transactions.
        assertTrue(assessProvenanceMerge(listOf(local), emptyList(), listOf(incoming), null).accepted)
        // Exact tombstone ID is protected, but a different ID is not a proven
        // duplicate of a deleted row for which no financial fields exist.
        assertTrue(assessProvenanceMerge(emptyList(), listOf(original), listOf(incoming), null).accepted)
    }

    @Test fun providerTimestampSignalsReviewEvenWhenLedgerDateWasEdited() {
        val local = ledger("owner-edited-date", date = t + 3600000)
        val original = rec(1, local.id)
        val incoming = ledger("unknown-old-uuid", date = t + 1000)
        requireIssue(ProvenanceIssueCode.UNPROVEN_HISTORY,
            assessProvenanceMerge(listOf(local), listOf(original), listOf(incoming), null))
        val result = assessProvenanceMerge(listOf(ledger("near-max", date = Long.MAX_VALUE)),
            listOf(rec(1, "near-max")), listOf(ledger("other-near-max", date = Long.MAX_VALUE)), null)
        requireIssue(ProvenanceIssueCode.UNPROVEN_HISTORY, result)
    }

    @Test fun invalidInputAndAnyConflictRefuseAllProposedAdditions() {
        val a = rec(1, "a")
        val b = rec(2, "b")
        requireIssue(ProvenanceIssueCode.DUPLICATE_SOURCE,
            assessProvenanceMerge(emptyList(), emptyList(), emptyList(), listOf(a, a)))
        requireIssue(ProvenanceIssueCode.DUPLICATE_LINK,
            assessProvenanceMerge(emptyList(), emptyList(), emptyList(), listOf(a, rec(3, "a"))))
        requireIssue(ProvenanceIssueCode.INVALID_RECORD,
            assessProvenanceMerge(emptyList(), emptyList(), emptyList(), listOf(a.copy(transactionId = null))))
        requireIssue(ProvenanceIssueCode.DUPLICATE_LEDGER,
            assessProvenanceMerge(listOf(ledger("a"), ledger("a")), emptyList(), emptyList(), null))
        // Valid new tombstone b plus conflicting a must reject whole plan.
        requireIssue(ProvenanceIssueCode.SOURCE_CONFLICT,
            assessProvenanceMerge(emptyList(), listOf(a), emptyList(), listOf(b, a.copy(source = a.source.copy(proof = "b".repeat(64))))))
        val tooMany = List(MAX_IMPORT_ROWS + 1) { a }
        requireIssue(ProvenanceIssueCode.REVIEW_LIMIT, assessProvenanceMerge(emptyList(), tooMany, emptyList(), null))
    }

    @Test fun boundedSameTimeIndexAllowsManyProvenDistinctRowsWithoutAllPairs() {
        val count = 5000
        val baseRows = (1..count).map { ledger("base-$it") }
        val baseRecords = (1..count).map { rec(it.toLong(), "base-$it") }
        val incomingRows = (1..count).map { ledger("incoming-$it") }
        val incomingRecords = (1..count).map { rec(count.toLong() + it, "incoming-$it") }
        val plan = assessProvenanceMerge(baseRows, baseRecords, incomingRows, incomingRecords)
        assertTrue(plan.accepted)
        assertEquals(count, plan.additions.size)
        assertEquals(count, plan.retained)
        // A differing namespace somewhere in the sorted range still creates
        // explicit review rather than accidentally skipping the entire group.
        val mixed = baseRecords.toMutableList()
        mixed[count / 2] = mixed[count / 2].copy(source = mixed[count / 2].source.copy(
            key = SmsProviderKey("fixture_B", mixed[count / 2].source.key.rowId)))
        requireIssue(ProvenanceIssueCode.UNPROVEN_HISTORY,
            assessProvenanceMerge(baseRows, mixed, listOf(incomingRows.first()), listOf(incomingRecords.first())))
    }
}
