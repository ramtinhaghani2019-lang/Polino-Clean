package com.polino.app.sms

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One stable app-owned nonexportable identity. Existing-only opens never create.
 * Only SmsIngestionCoordinator's explicit manual scan + empty metadata gate may
 * call createIfAbsent. No reset, delete, export, backup or fallback key path.
 */
internal object SmsProductionIdentityAccess : SmsIdentityAccess {
    private const val ALIAS = "polino.sms.identity.v1"
    private val lock = Mutex()
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun existing(): SmsIdentityAccessResult {
        val ks = store()
        if (!ks.containsAlias(ALIAS)) return SmsIdentityAccessResult.Missing
        val key = ks.getKey(ALIAS,null) as? SecretKey ?: return SmsIdentityAccessResult.Failed
        if (!key.algorithm.equals("HmacSHA256",ignoreCase=true) || key.format != null)
            return SmsIdentityAccessResult.Failed
        val signer = SmsIdentitySigner.create(SmsOpaqueMac { bytes ->
            Mac.getInstance("HmacSHA256").apply { init(key) }.doFinal(bytes)
        }) as? SmsIdentityAvailability.Available ?: return SmsIdentityAccessResult.Failed
        return SmsIdentityAccessResult.Available(signer.signer)
    }

    override suspend fun openExisting(): SmsIdentityAccessResult = lock.withLock {
        try { existing() } catch (_: Exception) { SmsIdentityAccessResult.Failed }
    }

    override suspend fun createIfAbsent(): SmsIdentityAccessResult = lock.withLock {
        try {
            val current = existing()
            if (current != SmsIdentityAccessResult.Missing) return@withLock current
            // Never overwrite an existing alias, including an incompatible/unavailable key.
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256,"AndroidKeyStore")
            generator.init(KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setDigests(KeyProperties.DIGEST_SHA256).setUserAuthenticationRequired(false).build())
            generator.generateKey()
            existing()
        } catch (_: Exception) { SmsIdentityAccessResult.Failed }
    }
}
