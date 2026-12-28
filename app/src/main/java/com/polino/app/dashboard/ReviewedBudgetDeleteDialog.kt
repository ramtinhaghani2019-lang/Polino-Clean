package com.polino.app.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.polino.app.data.BudgetEntity
import com.polino.app.data.BudgetWriteResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Explicit confirmation of one immutable displayed budget. A stale result
 * can only reveal the latest card; that action can never perform deletion. */
@Composable
internal fun ReviewedBudgetDeleteDialog(
    expected:BudgetEntity,
    onDismiss:()->Unit,
    onDelete:suspend (BudgetEntity)->BudgetWriteResult,
    onReadLatest:suspend (BudgetEntity)->BudgetEntity?,
    onDeleted:(BudgetEntity)->Unit,
    onLatest:(BudgetEntity,BudgetEntity?)->Unit
) {
    val scope=rememberCoroutineScope()
    var busy by remember(expected){mutableStateOf(false)}
    var stale by remember(expected){mutableStateOf(false)}
    var message by remember(expected){mutableStateOf("")}
    val month=runCatching{JalaliDate.jalaliMonthDisplay(expected.yearMonth)}.getOrDefault(expected.yearMonth)
    AlertDialog(
        onDismissRequest={if(!busy)onDismiss()},
        title={Text("حذف بودجه")},
        text={
            Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text("دسته: ${expected.category}")
                Text("ماه: $month")
                Text("سقف بودجه: ${money(expected.limitAmount)}")
                Text("فقط همین بودجه حذف می‌شود؛ تراکنش‌ها تغییری نمی‌کنند.")
                if(message.isNotEmpty())Text(message,color=MaterialTheme.colorScheme.error)
                if(stale)OutlinedButton(
                    onClick={
                        if(!busy){
                            busy=true
                            scope.launch {
                                try {
                                    val latest=onReadLatest(expected)
                                    check(latest==null||(latest.yearMonth==expected.yearMonth&&latest.category==expected.category))
                                    onLatest(expected,latest)
                                }catch(e:CancellationException){throw e}
                                catch(_:Exception){message="نمایش بودجه جدید ناموفق بود. دوباره تلاش کنید."}
                                finally{busy=false}
                            }
                        }
                    },
                    enabled=!busy,
                    modifier=Modifier.fillMaxWidth()
                ){Text(if(busy)"در حال بررسی…" else "نمایش بودجه جدید")}
            }
        },
        confirmButton={
            Button(
                onClick={
                    if(!busy&&!stale){
                        // Claim synchronously; another same-frame confirm is ignored.
                        busy=true
                        message=""
                        scope.launch {
                            try {
                                val result=try{onDelete(expected)}catch(e:CancellationException){throw e}
                                    catch(_:Exception){BudgetWriteResult.FAILED}
                                when(result){
                                    BudgetWriteResult.APPLIED -> onDeleted(expected)
                                    BudgetWriteResult.STALE -> {
                                        stale=true
                                        message="بودجه تغییر کرده است؛ دوباره بررسی کنید."
                                    }
                                    BudgetWriteResult.INVALID -> message="بودجه معتبر نیست."
                                    BudgetWriteResult.FAILED -> message="حذف بودجه ناموفق بود. دوباره تلاش کنید."
                                }
                            }finally{busy=false}
                        }
                    }
                },enabled=!busy&&!stale
            ){Text("تأیید حذف بودجه")}
        },
        dismissButton={TextButton(onClick=onDismiss,enabled=!busy){Text("انصراف")}}
    )
}
