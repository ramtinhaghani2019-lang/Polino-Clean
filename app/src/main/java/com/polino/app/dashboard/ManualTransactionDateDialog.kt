package com.polino.app.dashboard

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import java.time.ZoneId

/** Mounted only while the manual transaction calendar is open. Cancel never
 * changes the draft and reopening starts from the committed draft timestamp. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ManualTransactionDateDialog(
    originalMillis: Long,
    enabled: Boolean,
    onConfirmed: (Long) -> Unit,
    onDismiss: () -> Unit,
    calendarTestTag: String = "manual-transaction-calendar"
) {
    val original = remember { originalMillis }
    val zone = remember { ZoneId.systemDefault() }
    val yearRange = DatePickerDefaults.YearRange
    val initialSelection: Long? = remember {
        ManualTransactionPickerDates.initialSelection(original, zone, yearRange.first, yearRange.last)
    }
    val initialDisplay = remember {
        ManualTransactionPickerDates.initialDisplay(original, System.currentTimeMillis(), zone, yearRange.first, yearRange.last)
    }
    val state = rememberDatePickerState(
        initialSelectedDateMillis = initialSelection,
        initialDisplayedMonthMillis = initialDisplay,
        yearRange = yearRange
    )
    val chosen: Long? = ManualTransactionPickerDates.explicitlySelected(
        original, state.selectedDateMillis, zone, yearRange.first, yearRange.last
    )
    var zoneChanged by remember { mutableStateOf(false) }
    DatePickerDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag(calendarTestTag),
        confirmButton = {
            TextButton(
                enabled = enabled && chosen != null && !zoneChanged,
                onClick = {
                    if (enabled && chosen != null) {
                        if (ZoneId.systemDefault() != zone) zoneChanged = true
                        else onConfirmed(chosen)
                    }
                }
            ) { Text("تأیید") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("انصراف") } }
    ) {
        Column {
            if (zoneChanged) Text("منطقهٔ زمانی تغییر کرده است. تقویم را دوباره باز کنید.")
            else if (state.selectedDateMillis != null && chosen == null) Text("این تاریخ قابل ثبت نیست.")
            DatePicker(state = state)
        }
    }
}
