package com.polino.app.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.polino.app.data.AccountEntity
import com.polino.app.data.AccountWriterResult
import com.polino.app.data.TransactionRepository
import kotlinx.coroutines.CancellationException

@Stable
internal class WriterAccountChoice(private val priorId: String?) {
    var accounts by mutableStateOf<List<AccountEntity>>(emptyList())
        private set
    var selected by mutableStateOf<AccountEntity?>(null)
        private set
    var loading by mutableStateOf(true)
        private set
    var priorSelected by mutableStateOf(false)
        private set
    var notice by mutableStateOf("")
        private set
    private var generation = 0

    suspend fun reload(repository: TransactionRepository, restorePrior: Boolean) {
        val token=++generation
        loading=true
        selected=null
        priorSelected=false
        notice=""
        try {
            val current=repository.readManualEntryChoices().accounts
            if (generation!=token) return
            accounts=current
            if(restorePrior && priorId!=null) {
                selected=current.singleOrNull { it.id==priorId }
                priorSelected=selected!=null
                if(selected==null) notice="حساب قبلی در دسترس نیست؛ یک حساب موجود را انتخاب کنید."
            }
        } catch(e:CancellationException) { throw e }
        catch(_:Exception) {
            if(generation==token) {
                accounts=emptyList()
                notice="خواندن حساب‌ها ناموفق بود. فرم را دوباره بررسی کنید."
            }
        } finally {
            if(generation==token) loading=false
        }
    }

    fun choose(candidate: AccountEntity) {
        if(!loading && accounts.contains(candidate)) {
            selected=candidate
            priorSelected=false
            notice=""
        }
    }
}

@Composable
internal fun rememberWriterAccountChoice(repository:TransactionRepository,priorId:String?):WriterAccountChoice {
    val state=remember(repository,priorId){WriterAccountChoice(priorId)}
    LaunchedEffect(state){state.reload(repository,restorePrior=true)}
    return state
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WriterAccountChoicePanel(choice:WriterAccountChoice,enabled:Boolean,labelColor:Color=MaterialTheme.colorScheme.onSurface) {
    Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text("حساب مرتبط",style=MaterialTheme.typography.titleSmall,color=labelColor)
        if(choice.loading) Text("در حال خواندن حساب‌ها…",color=labelColor)
        else {
            if(choice.accounts.isEmpty()) Text("حساب موجودی برای انتخاب نیست.",color=labelColor)
            if(choice.priorSelected) Text("حساب قبلی: ${choice.selected?.name.orEmpty()}",color=labelColor)
            if(choice.selected==null) Text("یک حساب موجود را انتخاب کنید.",color=labelColor)
            if(choice.notice.isNotEmpty()) Text(choice.notice,color=MaterialTheme.colorScheme.error)
            FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                choice.accounts.forEach { account ->
                    FilterChip(
                        selected=choice.selected==account,
                        enabled=enabled,
                        onClick={if(enabled)choice.choose(account)},
                        label={Text(account.name)}
                    )
                }
            }
        }
    }
}

internal fun accountWriterError(result:AccountWriterResult):String=when(result) {
    AccountWriterResult.APPLIED -> ""
    AccountWriterResult.ACCOUNT_STALE -> "حساب تغییر کرده یا حذف شده است؛ دوباره حساب را انتخاب کنید."
    AccountWriterResult.ROW_STALE -> "این رکورد تغییر کرده یا حذف شده است؛ برای ویرایش دوباره آن را بررسی کنید."
    AccountWriterResult.ID_CONFLICT -> "این شناسه قبلاً ثبت شده است؛ رکورد جدیدی ایجاد نشد."
    AccountWriterResult.INVALID -> "اطلاعات واردشده معتبر نیست؛ چیزی ذخیره نشد."
    AccountWriterResult.FAILED -> "ذخیره تأیید نشد؛ اطلاعات فرم حفظ شده است."
}
