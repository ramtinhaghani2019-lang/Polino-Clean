package com.polino.app.data

import org.junit.Assert.*
import org.junit.Test

class V3MergeProgressTest {
    @Test
    fun scopeProgressNeverCallsPartialOrUnreviewedRestoreComplete() {
        val primary = V3MergeApply.Applied(V3MergeScope.PRIMARY,
            V3MergeSummary(V3MergeScope.PRIMARY, mapOf("transactions" to V3TableMergeCounts(1, 2, 3))))
        val budgets = V3MergeApply.Applied(V3MergeScope.BUDGETS,
            V3MergeSummary(V3MergeScope.BUDGETS, mapOf("budgets" to V3TableMergeCounts(0, 1, 0))))
        val failure = V3MergeApply.Failed(V3MergeScope.BUDGETS, V3MergeIssue(V3MergeIssueCode.WRITE_FAILED, "budgets"))
        assertEquals(1, primary.summary.newRows)
        assertEquals(2, primary.summary.identical)
        assertEquals(3, primary.summary.retained)
        assertFalse(V3RestoreProgress().complete)
        assertFalse(V3RestoreProgress(primary).complete)
        assertTrue(V3RestoreProgress(primary).needsSeparateBudgetReview)
        assertFalse(V3RestoreProgress(primary, failure).complete)
        assertTrue(V3RestoreProgress(primary, failure).primaryCommitted)
        assertFalse(V3RestoreProgress(primary, failure).budgetsCommitted)
        assertTrue(V3RestoreProgress(primary, failure).needsSeparateBudgetReview)
        assertTrue(V3RestoreProgress(primary, budgets).complete)
        assertFalse(V3RestoreProgress(primary, budgets).needsSeparateBudgetReview)
        assertFalse(V3RestoreProgress(primary, budgets.copy(warning =
            V3MergeIssue(V3MergeIssueCode.FINALIZATION_WARNING, "categories"))).complete)
        assertTrue(runCatching { V3RestoreProgress(budgets, primary) }.isFailure)
    }
}
