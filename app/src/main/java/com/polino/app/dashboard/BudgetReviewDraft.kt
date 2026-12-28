package com.polino.app.dashboard

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.polino.app.data.BudgetEntity
import com.polino.app.data.BudgetWriteResult
import com.polino.app.data.ReviewedBudgetWrite
import com.polino.app.data.parseManualEntryAmount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Mounted review state shared by both real budget forms. No implicit refresh
 * or category default; another Save is possible only after explicit review. */
internal class BudgetReviewDraft(val month:String,initial:List<BudgetEntity>) {
    private var reviewed by mutableStateOf(initial.filter{it.yearMonth==month}.associateBy{it.category})
    var category by mutableStateOf<String?>(null)
        private set
    var stale by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    var reviewing by mutableStateOf(false)
        private set
    var validation by mutableStateOf("")
        private set
    val busy get()=saving||reviewing
    val canChoose get()=!busy&&!stale
    val canSave get()=!busy&&!stale
    val priorText: String get() {
        val key=category ?: return "ابتدا دسته را انتخاب کنید."
        val prior=reviewed[key]
        return if(prior==null)"برای این دسته بودجه‌ای ثبت نشده است."
        else "سقف ثبت‌شده: ${money(prior.limitAmount)}"
    }

    fun select(key:String) {
        if(!canChoose)return
        category=key
        validation=""
    }

    fun beginSave(raw:String):ReviewedBudgetWrite? {
        if(!canSave)return null
        val key=category
        val amount=parseManualEntryAmount(raw)
        validation=when {
            key==null -> "دسته را انتخاب کنید."
            amount==null -> "مبلغ معتبر وارد کنید."
            else -> ""
        }
        if(key==null||amount==null)return null
        // Set synchronously before coroutine launch, including same-frame taps.
        saving=true
        return ReviewedBudgetWrite(reviewed[key],BudgetEntity(month,key,amount))
    }

    fun finishSave(result:BudgetWriteResult) {
        saving=false
        validation=when(result) {
            BudgetWriteResult.APPLIED -> ""
            BudgetWriteResult.STALE -> {
                stale=true
                "بودجه تغییر کرده است؛ دوباره بررسی کنید."
            }
            BudgetWriteResult.INVALID -> "مبلغ معتبر وارد کنید."
            BudgetWriteResult.FAILED -> "ذخیره بودجه ناموفق بود. دوباره تلاش کنید."
        }
    }

    fun cancelSave() { saving=false }

    fun beginReview():String? {
        if(!stale||busy)return null
        val key=category ?: return null
        reviewing=true
        return key
    }

    fun finishReview(key:String,current:BudgetEntity?) {
        check(category==key && (current==null||(current.yearMonth==month&&current.category==key)))
        reviewed=if(current==null)reviewed-key else reviewed+(key to current)
        stale=false
        reviewing=false
        validation=""
        // The user sees the latest prior amount/absence. Never save here.
    }

    fun failReview() {
        reviewing=false
        validation="بررسی دوباره بودجه ناموفق بود. دوباره تلاش کنید."
    }

    fun cancelReview() { reviewing=false }
}

/** Called on the mounted UI thread: claim the draft before starting work. */
internal fun CoroutineScope.submitBudgetDraft(
    draft:BudgetReviewDraft,raw:String,
    save:suspend (ReviewedBudgetWrite)->BudgetWriteResult,
    onApplied:(BudgetEntity)->Unit
) {
    val input=draft.beginSave(raw) ?: return
    launch {
        try {
            val result=try{save(input)}catch(e:CancellationException){throw e}
                catch(_:Exception){BudgetWriteResult.FAILED}
            draft.finishSave(result)
            if(result==BudgetWriteResult.APPLIED)onApplied(input.proposed)
        }finally{draft.cancelSave()}
    }
}

/** Explicit review reads one key; no save happens from this action. */
internal fun CoroutineScope.refreshBudgetDraft(
    draft:BudgetReviewDraft,read:suspend (String)->BudgetEntity?
) {
    val key=draft.beginReview() ?: return
    launch {
        try { draft.finishReview(key,read(key)) }
        catch(e:CancellationException){throw e}
        catch(_:Exception){draft.failReview()}
        finally{draft.cancelReview()}
    }
}
