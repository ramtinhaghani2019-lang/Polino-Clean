package com.polino.app.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.polino.app.data.AccountDeletionDecision
import com.polino.app.data.AccountDeletionStatus
import com.polino.app.data.AccountEntity
import com.polino.app.data.TransactionRepository
import kotlinx.coroutines.launch

/** Shared real account deletion review, used by both account presentation routes. */
@Composable
internal fun AccountDeleteDialog(
    repository: TransactionRepository,
    account: AccountEntity,
    onDismiss: () -> Unit,
    onDeleted: () -> Unit
) {
    var decision by remember(account) { mutableStateOf<AccountDeletionDecision?>(null) }
    var saving by remember(account) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(account) {
        decision = repository.reviewAccountDeletion(account)
    }
    val reviewed = decision
    val ready = reviewed?.status == AccountDeletionStatus.READY
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("حذف حساب") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(account.name, style = MaterialTheme.typography.titleMedium)
                val message = when (reviewed?.status) {
                    null -> "در حال بررسی وابستگی‌های حساب…"
                    AccountDeletionStatus.READY -> "این حساب هیچ وابستگی ثبت‌شده‌ای ندارد. فقط حساب حذف می‌شود."
                    AccountDeletionStatus.BLOCKED_DEPENDENCIES -> "این حساب وابستگی دارد؛ حذف نمی‌شود. ابتدا وابستگی‌ها را جداگانه بررسی کنید."
                    AccountDeletionStatus.PROTECTED_MAIN -> "حساب اصلی قابل حذف نیست."
                    AccountDeletionStatus.LAST_ACCOUNT -> "آخرین حساب قابل حذف نیست."
                    AccountDeletionStatus.MISSING -> "حساب دیگر وجود ندارد. فهرست را دوباره بررسی کنید."
                    AccountDeletionStatus.STALE -> "اطلاعات حساب تغییر کرده است. دوباره حساب را باز و بررسی کنید."
                    AccountDeletionStatus.FAILED -> "نتیجه حذف تأیید نشد. حساب را دوباره بررسی کنید."
                    AccountDeletionStatus.DELETED -> "حساب حذف شد."
                }
                Text(message, color = if (ready) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
                reviewed?.dependencies?.let { d ->
                    Text("تراکنش‌ها: ${d.transactions}")
                    Text("اهداف پس‌انداز: ${d.goals}")
                    Text("تراکنش‌های تکرارشونده: ${d.recurring}")
                    Text("اقساط: ${d.installments}")
                    Text("طلب و بدهی: ${d.debts}")
                    Text("دارایی‌ها: ${d.assets}")
                    Text("اتصال پیامک: ${d.smsSenders}")
                }
                Text("هیچ رکورد مالی یا اتصال پیامکی به‌طور خودکار جابه‌جا یا حذف نمی‌شود.")
            }
        },
        confirmButton = {
            if (ready && reviewed != null) {
                TextButton(
                    enabled = !saving,
                    onClick = {
                        if (!saving && decision == reviewed) {
                            saving = true
                            scope.launch {
                                val result = repository.deleteReviewedAccount(reviewed)
                                decision = result
                                saving = false
                                if (result.status == AccountDeletionStatus.DELETED) onDeleted()
                            }
                        }
                    }
                ) { Text(if (saving) "در حال حذف…" else "تأیید حذف حساب") }
            }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = onDismiss) { Text(if (ready) "انصراف" else "بستن") }
        }
    )
}
