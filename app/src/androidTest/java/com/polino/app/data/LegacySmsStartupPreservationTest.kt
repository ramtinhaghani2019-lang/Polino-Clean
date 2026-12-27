package com.polino.app.data

import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.polino.app.BuildConfig
import com.polino.app.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Runs only on a fresh disposable emulator. Exercises the real launch activity and Room. */
@RunWith(AndroidJUnit4::class)
class LegacySmsStartupPreservationTest {
    @Test
    fun sameDayBankRowsSurviveActualStartupAndReopen() = runBlocking {
        assertTrue("Only debug builds are allowed", BuildConfig.DEBUG)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("polino_finance_v1", Context.MODE_PRIVATE)
        val repository = TransactionRepository(context)
        // Never clear or modify a database that already contains user records.
        assertTrue("Fresh disposable emulator required", repository.getAll().isEmpty())
        assertFalse("Fresh startup required", prefs.getBoolean("sms_pattern_seeds_v1", false))
        assertFalse("Legacy cleanup must not have run", prefs.getBoolean("sms_duplicate_cleanup_v1", false))
        val date = java.time.LocalDate.of(2026, 11, 6).atTime(10, 0)
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        repository.upsertAccount(AccountEntity("main", "Fixture A"))
        repository.upsertAccount(AccountEntity("fixture-b", "Fixture B"))
        val fixture = listOf(
            MoneyTransaction("fixture-a", "تراکنش بانکی", 128000L, false, "سایر", date, "main", "one"),
            MoneyTransaction("fixture-b", "تراکنش بانکی", 128000L, false, "سایر", date + 60000L, "main", "two"),
            MoneyTransaction("fixture-c", "تراکنش بانکی", 128000L, false, "سایر", date + 120000L, "fixture-b", "three"),
            MoneyTransaction("fixture-d", "تراکنش بانکی", 128000L, false, "سایر", date + 120000L, "fixture-b", "four"),
            MoneyTransaction("fixture-e", "تراکنش بانکی", 128000L, true, "سایر", date, "main"),
            MoneyTransaction("fixture-f", "تراکنش بانکی", 129000L, false, "سایر", date, "main"),
            MoneyTransaction("fixture-g", "تراکنش بانکی", 128000L, false, "سایر", date + 86400000L, "main"),
            MoneyTransaction("fixture-h", "خرید", 128000L, false, "سایر", date, "main")
        )
        fixture.forEach { repository.upsert(it) }
        val expected = fixture.associateBy { it.id }
        assertEquals(expected, repository.getAll().associateBy { it.id })
        ActivityScenario.launch(MainActivity::class.java).use {
            val deadline = SystemClock.elapsedRealtime() + 30000L
            while (!prefs.getBoolean("sms_pattern_seeds_v1", false) && SystemClock.elapsedRealtime() < deadline) {
                kotlinx.coroutines.delay(100)
            }
            // This proves the dashboard LaunchedEffect ran past the previous cleanup location.
            assertTrue("Dashboard startup did not reach pattern seeding", prefs.getBoolean("sms_pattern_seeds_v1", false))
            assertTrue("Legacy migration did not run", prefs.getBoolean("room_migrated_v1", false))
            assertEquals(expected, repository.getAll().associateBy { it.id })
            assertFalse(prefs.getBoolean("sms_duplicate_cleanup_v1", false))
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            kotlinx.coroutines.delay(2000)
            assertEquals(expected, repository.getAll().associateBy { it.id })
        }
    }
}
