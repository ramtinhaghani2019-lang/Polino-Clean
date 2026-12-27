package com.polino.app.sms

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset

/**
 * Unused, key-agnostic identity contract. Production creates/loads no key
 * here. The caller supplies an opaque 32-byte MAC operation. Raw message
 * input is length-framed in memory, never logged, exported, or persisted.
 */
internal fun interface SmsOpaqueMac {
    fun sign(payload: ByteArray): ByteArray
}

internal enum class SmsIdentityFailure { MAC_UNAVAILABLE, INVALID_MAC_SIZE, INVALID_FIELDS }
internal sealed class SmsIdentityAvailability {
    class Available(val signer: SmsIdentitySigner) : SmsIdentityAvailability() {
        override fun toString() = "SmsIdentityAvailability.Available(redacted)"
    }
    data class Unavailable(val reason: SmsIdentityFailure) : SmsIdentityAvailability()
}
internal sealed class SmsTokenResult {
    class Available(val token: SmsSourceToken) : SmsTokenResult() {
        override fun toString() = "SmsTokenResult.Available(redacted)"
    }
    data class Unavailable(val reason: SmsIdentityFailure) : SmsTokenResult()
}

private const val NAMESPACE_DOMAIN = "polino.sms.namespace.v1"
private const val ROW_DOMAIN = "polino.sms.row-proof.v1"
internal const val MAX_OBSERVED_SENDER_CHARS = 256
internal const val MAX_OBSERVED_BODY_CHARS = 65536

internal fun isSmsProviderTimestampValid(millis: Long): Boolean =
    millis > 0L && runCatching { Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).year in 560..3798 }.getOrDefault(false)

private fun strictUtf8(value: String): ByteArray {
    val result = StandardCharsets.UTF_8.newEncoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .encode(CharBuffer.wrap(value))
    return ByteArray(result.remaining()).also { result.get(it) }.also {
        if (result.hasArray()) result.array().fill(0)
    }
}

private fun DataOutputStream.writeFramed(value: String) {
    val bytes = strictUtf8(value)
    try {
        writeInt(bytes.size)
        write(bytes)
    } finally { bytes.fill(0) }
}

private class SensitiveFrame : ByteArrayOutputStream() {
    fun wipe() { buf.fill(0); reset() }
}
private fun frame(block: DataOutputStream.() -> Unit): ByteArray {
    // All lengths are fixed, big-endian integers; null sent date is a
    // separate presence bit, not an ambiguous string or delimiter.
    val buffer = SensitiveFrame()
    try {
        DataOutputStream(buffer).use { it.block() }
        return buffer.toByteArray()
    } finally { buffer.wipe() }
}

private fun ByteArray.hexLower(): String {
    val alphabet = "0123456789abcdef"
    return buildString(size * 2) {
        this@hexLower.forEach {
            val byte = it.toInt() and 0xff
            append(alphabet[byte ushr 4]); append(alphabet[byte and 15])
        }
    }
}

private sealed class MacResult {
    data class Value(val hex: String) : MacResult()
    data class Failed(val failure: SmsIdentityFailure) : MacResult()
}

private fun signHex(mac: SmsOpaqueMac, frame: ByteArray): MacResult = try {
    val signed = mac.sign(frame)
    try {
        if (signed.size == 32) MacResult.Value(signed.hexLower())
        else MacResult.Failed(SmsIdentityFailure.INVALID_MAC_SIZE)
    } finally { signed.fill(0) }
} catch (_: Exception) {
    MacResult.Failed(SmsIdentityFailure.MAC_UNAVAILABLE)
} finally { frame.fill(0) }

/**
 * Namespace is derived from a distinct MAC domain, not device ID, phone
 * number, sender, raw digest, or provider row ID. It is local identity
 * only; equivalent messages in another installation have no proven link.
 */
internal class SmsIdentitySigner private constructor(
    val namespace: String,
    private val mac: SmsOpaqueMac
) {
    companion object {
        fun create(mac: SmsOpaqueMac): SmsIdentityAvailability =
            when (val signed = signHex(mac, frame { writeFramed(NAMESPACE_DOMAIN) })) {
                is MacResult.Value -> SmsIdentityAvailability.Available(SmsIdentitySigner(signed.hex, mac))
                is MacResult.Failed -> SmsIdentityAvailability.Unavailable(signed.failure)
            }
    }

    fun token(rowId: Long, receivedMillis: Long, sentMillis: Long?,
              originalSender: String, originalBody: String): SmsTokenResult {
        if (rowId <= 0L || !isSmsProviderTimestampValid(receivedMillis) ||
            (sentMillis != null && !isSmsProviderTimestampValid(sentMillis)) ||
            originalSender.isBlank() || originalSender.length > MAX_OBSERVED_SENDER_CHARS ||
            originalBody.isBlank() || originalBody.length > MAX_OBSERVED_BODY_CHARS)
            return SmsTokenResult.Unavailable(SmsIdentityFailure.INVALID_FIELDS)
        val payload = try {
            frame {
                writeFramed(ROW_DOMAIN)
                writeFramed(namespace)
                writeLong(rowId)
                writeLong(receivedMillis)
                writeBoolean(sentMillis != null)
                if (sentMillis != null) writeLong(sentMillis)
                writeFramed(originalSender)
                writeFramed(originalBody)
            }
        } catch (_: Exception) {
            return SmsTokenResult.Unavailable(SmsIdentityFailure.INVALID_FIELDS)
        }
        return when (val signed = signHex(mac, payload)) {
            is MacResult.Value -> SmsTokenResult.Available(
                SmsSourceToken(SmsProviderKey(namespace, rowId), receivedMillis, sentMillis, signed.hex))
            is MacResult.Failed -> SmsTokenResult.Unavailable(signed.failure)
        }
    }

    override fun toString() = "SmsIdentitySigner(redacted)"
}
