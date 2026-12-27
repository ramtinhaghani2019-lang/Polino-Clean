package com.polino.app.sms

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test

class SmsIdentityContractTest {
    private val t = 1762300000000L
    private fun signer(seed: Int = 1): SmsIdentitySigner {
        val key = SecretKeySpec(ByteArray(32) { (it + seed).toByte() }, "HmacSHA256")
        return (SmsIdentitySigner.create(SmsOpaqueMac { bytes ->
            Mac.getInstance("HmacSHA256").apply { init(key) }.doFinal(bytes)
        }) as SmsIdentityAvailability.Available).signer
    }
    private fun token(s: SmsIdentitySigner, id: Long = 1L, received: Long = t, sent: Long? = t - 10L,
                      sender: String = "BANK", body: String = "fixture"): SmsSourceToken =
        (s.token(id, received, sent, sender, body) as SmsTokenResult.Available).token

    @Test fun stableNamespaceAndProofAreLocalKeyedAndDomainSeparated() {
        val a = token(signer())
        val b = token(signer())
        val otherKey = token(signer(2))
        assertEquals(a, b)
        assertNotEquals(a.key.namespace, otherKey.key.namespace)
        assertNotEquals(a.proof, otherKey.proof)
        assertNotEquals(a.proof, a.key.namespace)
        assertTrue(a.isValid())
        val rawHash = MessageDigest.getInstance("SHA-256").digest("fixture".toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        assertNotEquals(rawHash, a.proof)
    }

    @Test fun lengthFramingPreventsDelimiterOrNullAliasingAndUsesOriginalFields() {
        val s = signer()
        assertNotEquals(token(s, sender = "ab", body = "c").proof,
            token(s, sender = "a", body = "bc").proof)
        assertNotEquals(token(s, sender = "A|B", body = "C").proof,
            token(s, sender = "A", body = "B|C").proof)
        assertNotEquals(token(s, sent = null).proof, token(s, sent = t - 10).proof)
        assertNotEquals(token(s, id = 2).proof, token(s).proof)
        assertNotEquals(token(s, received = t + 1).proof, token(s).proof)
        assertNotEquals(token(s, sender = " BANK ").proof, token(s).proof)
        assertNotEquals(token(s, sender = "bank").proof, token(s).proof)
        assertNotEquals(token(s, body = "fixture ").proof, token(s).proof)
        assertNotEquals(token(s, body = "é").proof, token(s, body = "e\u0301").proof)
    }

    @Test fun invalidFieldsAndMalformedUtf16NeverGenerateToken() {
        val s = signer()
        val invalid = SmsTokenResult.Unavailable(SmsIdentityFailure.INVALID_FIELDS)
        assertEquals(invalid, s.token(0, t, null, "A", "B"))
        assertEquals(invalid, s.token(1, 0, null, "A", "B"))
        assertEquals(invalid, s.token(1, t, -1, "A", "B"))
        assertEquals(invalid, s.token(1, Long.MAX_VALUE, null, "A", "B"))
        assertEquals(invalid, s.token(1, t, null, "", "B"))
        assertEquals(invalid, s.token(1, t, null, "A", " "))
        assertEquals(invalid, s.token(1, t, null, "A".repeat(MAX_OBSERVED_SENDER_CHARS + 1), "B"))
        assertEquals(invalid, s.token(1, t, null, "A", "B".repeat(MAX_OBSERVED_BODY_CHARS + 1)))
        assertEquals(invalid, s.token(1, t, null, "A", "\uD800"))
    }

    @Test fun missingOrWrongSizeMacFailsClosedAndNoRawStringLeavesResult() {
        assertEquals(SmsIdentityAvailability.Unavailable(SmsIdentityFailure.MAC_UNAVAILABLE),
            SmsIdentitySigner.create(SmsOpaqueMac { error("synthetic") }))
        assertEquals(SmsIdentityAvailability.Unavailable(SmsIdentityFailure.INVALID_MAC_SIZE),
            SmsIdentitySigner.create(SmsOpaqueMac { ByteArray(31) }))
        val s = (SmsIdentitySigner.create(object : SmsOpaqueMac {
            var call = 0
            override fun sign(payload: ByteArray): ByteArray {
                if (++call > 1) error("synthetic")
                return ByteArray(32) { 1 }
            }
        }) as SmsIdentityAvailability.Available).signer
        assertEquals(SmsTokenResult.Unavailable(SmsIdentityFailure.MAC_UNAVAILABLE),
            s.token(1, t, null, "SECRET-SENDER", "SECRET-BODY"))
        val ready = signer().token(1, t, null, "SECRET-SENDER", "SECRET-BODY") as SmsTokenResult.Available
        assertFalse(ready.toString().contains("SECRET"))
        assertFalse(ready.toString().contains(ready.token.proof))
    }
}
