package com.polino.app.data

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Static guard only; a real API 26/35 seeded-database startup test is still required. */
class SmsDuplicateCleanupTest {
    private fun productionSource(relative: String): String {
        val paths = listOf(File("src/main/java/com/polino/app", relative),
            File("app/src/main/java/com/polino/app", relative))
        val source = paths.firstOrNull { it.isFile }
            ?: error("Missing production source: $relative")
        return source.readText(Charsets.UTF_8)
    }

    @Test
    fun startupCannotInvokeTheLegacyDestructiveCleanup() {
        val dashboard = productionSource("dashboard/FinanceDashboard.kt")
        assertFalse(dashboard.contains("cleanupDuplicateSmsTransactionsOnce"))
        assertTrue(dashboard.contains("repository.migrateIfNeeded()"))
        assertTrue(dashboard.contains("transactions = repository.getAll()"))
    }

    @Test
    fun repositoryNoLongerExposesTheAmbiguousDeletionPolicy() {
        val repository = productionSource("data/TransactionRepository.kt")
        assertFalse(repository.contains("cleanupDuplicateSmsTransactionsOnce"))
        assertFalse(repository.contains("findDuplicateSmsTransactionIds"))
        assertFalse(repository.contains("sms_duplicate_cleanup_v1"))
        // Explicit per-record deletion is a separate, existing user action.
        assertTrue(repository.contains("dao.deleteById(id)"))
    }
}
