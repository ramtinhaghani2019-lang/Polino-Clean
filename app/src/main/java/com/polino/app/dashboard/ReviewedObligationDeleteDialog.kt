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
import com.polino.app.data.ReviewedObligationDeleteStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Explicit confirmation of the immutable reviewed obligation. A stale
 * result can reveal only the latest data; it can never retry deletion. */
@Composable
internal fun <T> ReviewedObligationDeleteDialog(
    expected:T,
    title:String,
    details:List<String>,
    onDismiss:()->Unit,
    onDelete:suspend (T)->ReviewedObligationDeleteStatus,
    onReadLatest:suspend (T)->T?,
    onDeleted:(T)->Unit,
    onLatest:(T,T?)->Unit
) {
    val scope=rememberCoroutineScope()
    var busy by remember(expected){mutableStateOf(false)}
    var stale by remember(expected){mutableStateOf(false)}
    var message by remember(expected){mutableStateOf("")}
    AlertDialog(
        onDismissRequest={if(!busy)onDismiss()},
        title={Text(title)},
        text={
            Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
                details.forEach{Text(it)}
                Text("فقط همین رکورد حذف می‌شود؛ تراکنش‌ها و پرداخت‌های ثبت‌شده در دفتر مالی باقی می‌مانند.")
                if(message.isNotEmpty())Text(message,color=MaterialTheme.colorScheme.error)
                if(stale)OutlinedButton(
                    onClick={
                        if(!busy){
                            busy=true
                            scope.launch {
                                try {
                                    val latest=onReadLatest(expected)
                                    onLatest(expected,latest)
                                }catch(e:CancellationException){throw e}
                                catch(_:Exception){message="نمایش اطلاعات جدید ناموفق بود. دوباره تلاش کنید."}
                                finally{busy=false}
                            }
                        }
                    },enabled=!busy,modifier=Modifier.fillMaxWidth()
                ){Text(if(busy)"در حال بررسی…" else "نمایش اطلاعات جدید")}
            }
        },
        confirmButton={
            Button(onClick={
                if(!busy&&!stale){
                    busy=true
                    message=""
                    scope.launch {
                        try {
                            val result=try{onDelete(expected)}catch(e:CancellationException){throw e}
                                catch(_:Exception){ReviewedObligationDeleteStatus.FAILED}
                            when(result){
                                ReviewedObligationDeleteStatus.APPLIED -> onDeleted(expected)
                                ReviewedObligationDeleteStatus.STALE -> {
                                    stale=true
                                    message="این رکورد تغییر کرده یا حذف شده است؛ دوباره بررسی کنید."
                                }
                                ReviewedObligationDeleteStatus.FAILED -> message="حذف ناموفق بود. دوباره تلاش کنید."
                            }
                        }finally{busy=false}
                    }
                }
            },enabled=!busy&&!stale){Text("تأیید حذف")}
        },
        dismissButton={TextButton(onClick=onDismiss,enabled=!busy){Text("انصراف")}}
    )
}
