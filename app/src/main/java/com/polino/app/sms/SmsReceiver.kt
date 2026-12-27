package com.polino.app.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.polino.app.data.TransactionRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Preserve the existing opt-in. The whole ordered PDU envelope must match
 * one exact provider source; no independent fragment or fuzzy ledger writes,
 * no startup/receiver key generation, no raw persisted queue or logs.
 */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val prefs = context.getSharedPreferences(SMS_PREFS_NAME,Context.MODE_PRIVATE)
        if (!prefs.getBoolean(SMS_ENABLED_KEY,false)) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            var repository: TransactionRepository? = null
            try {
                withTimeoutOrNull(8_000L) {
                    val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
                    val parts = messages.map { sms -> SmsLivePart(sms.originatingAddress,sms.messageBody,sms.timestampMillis) }
                    if (!prefs.getBoolean(SMS_ENABLED_KEY,false)) return@withTimeoutOrNull
                    val owner = TransactionRepository(context)
                    repository = owner
                    owner.ingestVerifiedLiveSms(parts)
                    // Unavailable/ambiguous observations are recovered by explicit re-scan;
                    // a provider call is not a guaranteed hard-cancellable operation.
                }
            } catch (_: Exception) {
                // No raw content/log or fallback transaction. Explicit scan is recovery.
            } finally {
                try { repository?.closeReceiverRepository() } catch (_: Exception) { } finally { pending.finish() }
            }
        }
    }
}
