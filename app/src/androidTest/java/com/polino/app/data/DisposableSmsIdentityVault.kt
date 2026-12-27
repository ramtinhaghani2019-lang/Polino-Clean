package com.polino.app.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.polino.app.sms.*
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

/**
 * Instrumentation-only disposable alias. Never used by a production
 * activity, receiver, device/user key or backup. No key bytes exported.
 */
internal sealed class DisposableIdentityOpen {
    class Ready(val signer: SmsIdentitySigner, val newlyCreated: Boolean) : DisposableIdentityOpen()
    object Missing : DisposableIdentityOpen()
    object LostWithMetadata : DisposableIdentityOpen()
    object Failed : DisposableIdentityOpen()
}

internal class DisposableSmsIdentityVault(private val alias: String) {
    init { require(alias.matches(Regex("stage133a_fixture_[a-f0-9-]{36}"))) }
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun open(existingMetadata: Boolean, allowCreate: Boolean): DisposableIdentityOpen {
        return try {
            val ks = store()
            val existed = ks.containsAlias(alias)
            if (!existed && existingMetadata) return DisposableIdentityOpen.LostWithMetadata
            if (!existed && !allowCreate) return DisposableIdentityOpen.Missing
            if (!existed) {
                val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore")
                generator.init(KeyGenParameterSpec.Builder(alias,
                    KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setUserAuthenticationRequired(false).build())
                generator.generateKey()
            }
            val key = store().getKey(alias, null) as? SecretKey ?: return DisposableIdentityOpen.Failed
            // AndroidKeyStore keys must stay opaque. Do not copy, log or return bytes.
            if (key.encoded != null) return DisposableIdentityOpen.Failed
            val opaque = SmsOpaqueMac { payload ->
                Mac.getInstance("HmacSHA256").apply { init(key) }.doFinal(payload)
            }
            when (val available = SmsIdentitySigner.create(opaque)) {
                is SmsIdentityAvailability.Available -> DisposableIdentityOpen.Ready(available.signer, !existed)
                is SmsIdentityAvailability.Unavailable -> DisposableIdentityOpen.Failed
            }
        } catch (_: Exception) { DisposableIdentityOpen.Failed }
    }

    fun exists(): Boolean = store().containsAlias(alias)

    /** Only the unique disposable fixture alias constructed above is eligible. */
    fun removeFixtureAlias() { store().deleteEntry(alias) }
}
