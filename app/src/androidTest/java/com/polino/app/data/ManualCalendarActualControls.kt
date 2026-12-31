package com.polino.app.data

import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.ui.test.*
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

/** Actual calendar controls only. No direct state writes or product bridge calls.
 * Local-to-UTC fixture expectation is independently expressed using java.time. */
@OptIn(ExperimentalMaterial3Api::class)
internal class ManualCalendarActualControls(
    private val locale: Locale,
    private val locate: (SemanticsMatcher, String) -> SemanticsNodeInteraction,
    private val calendarTestTag: String = "manual-transaction-calendar",
    private val waitForIdle: () -> Unit
) {
    private val scope = hasAnyAncestor(hasTestTag(calendarTestTag))
    private val formatter = DatePickerDefaults.dateFormatter()
    private fun dayMatcher(day: LocalDate): SemanticsMatcher {
        val utc = day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val description = requireNotNull(formatter.formatDate(utc, locale, true))
        return scope and hasClickAction() and
            (hasText(description, substring = true) or hasContentDescription(description, substring = true))
    }
    fun assertSelected(day: LocalDate) {
        locate(dayMatcher(day), "calendar day selected: $day").assertIsDisplayed().assertIsSelected()
    }
    fun selectOther(day: LocalDate) {
        val node = locate(dayMatcher(day), "calendar day change: $day")
            .assertIsDisplayed().assertIsEnabled().assertIsNotSelected()
        node.performClick()
        waitForIdle()
        assertSelected(day)
    }
    fun finish(confirm: Boolean) {
        val label = if (confirm) "تأیید" else "انصراف"
        locate(scope and hasText(label) and hasClickAction(), "calendar $label")
            .assertIsDisplayed().assertIsEnabled().performClick()
        waitForIdle()
    }
    companion object {
        fun otherDayInMonth(day: LocalDate): LocalDate =
            if (day.dayOfMonth == 1) day.plusDays(1) else day.minusDays(1)
    }
}
