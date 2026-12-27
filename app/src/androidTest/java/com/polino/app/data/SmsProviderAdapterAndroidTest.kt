package com.polino.app.data

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.polino.app.BuildConfig
import com.polino.app.sms.*
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SmsProviderAdapterAndroidTest {
    private val t = FixtureSmsProvider.RECEIVED
    private val sent = FixtureSmsProvider.SENT
    private fun checkEmulator() {
        assertTrue(BuildConfig.DEBUG && android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
    }
    private fun uri(path: String) = Uri.parse("content://com.polino.app.test.fixture_sms/$path")
    private fun syntheticSigner(): SmsIdentitySigner {
        // Fixed synthetic test key, never a device or user key.
        val key = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "HmacSHA256")
        return (SmsIdentitySigner.create(SmsOpaqueMac { bytes ->
            Mac.getInstance("HmacSHA256").apply { init(key) }.doFinal(bytes)
        }) as SmsIdentityAvailability.Available).signer
    }

    @Test fun actualProviderTypedReadFailuresAndBoundedContinuation() = runBlocking {
        checkEmulator()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resolver = context.contentResolver
        val signer = syntheticSigner()
        suspend fun read(path: String, request: SmsProviderPageRequest = SmsProviderPageRequest()) =
            readSmsProviderPage(resolver, signer, request, uri(path))
        val expected = mapOf(
            "denied" to SmsAdapterFailure.DENIED,
            "null" to SmsAdapterFailure.NULL_CURSOR,
            "failed" to SmsAdapterFailure.READ_FAILED,
            "projection" to SmsAdapterFailure.MALFORMED_PROJECTION,
            "duplicate" to SmsAdapterFailure.DUPLICATE_ROW_ID,
            "wrong-order" to SmsAdapterFailure.INVALID_ROW_ORDER,
            "malformed-id" to SmsAdapterFailure.MALFORMED_ROW,
            "malformed-body" to SmsAdapterFailure.MALFORMED_ROW,
            "malformed-date" to SmsAdapterFailure.MALFORMED_ROW
        )
        expected.forEach { (path, failure) ->
            val actual = read(path)
            assertTrue("$path must be an explicit failure, not empty", actual is SmsProviderPage.Failed)
            assertEquals(path, failure, (actual as SmsProviderPage.Failed).failure)
        }
        val transportFailure = read("transport-null")
        assertTrue("A non-parcel-supported remote exception must stay unavailable",
            transportFailure is SmsProviderPage.Failed &&
                transportFailure.failure in setOf(SmsAdapterFailure.NULL_CURSOR, SmsAdapterFailure.READ_FAILED))
        assertEquals(SmsProviderPage.Failed(SmsAdapterFailure.INVALID_REQUEST),
            read("complete", SmsProviderPageRequest(limit = 0)))
        val first = read("complete", SmsProviderPageRequest(limit = 2)) as SmsProviderPage.Partial
        assertEquals(listOf(1L, 2L), first.rows.map { it.source.key.rowId })
        assertEquals(2L, first.nextAfterId)
        val rest = read("complete", SmsProviderPageRequest(afterRowId = first.nextAfterId, limit = 3)) as SmsProviderPage.Complete
        assertEquals(listOf(3L, 4L, 5L), rest.rows.map { it.source.key.rowId })
        assertNull(rest.rows[1].source.sentMillis)
        assertNull(rest.rows[2].source.sentMillis)
        val empty = read("complete", SmsProviderPageRequest(afterRowId = 5L)) as SmsProviderPage.Complete
        assertTrue(empty.rows.isEmpty())
        val bounded = read("large", SmsProviderPageRequest(limit = 100)) as SmsProviderPage.Partial
        assertTrue(bounded.rows.size < 40)
        assertTrue(bounded.rows.sumOf { it.sender.length.toLong() + it.body.length } <= MAX_SMS_PROVIDER_PAGE_CHARS)
        val largeRest = read("large", SmsProviderPageRequest(afterRowId = bounded.nextAfterId, limit = 100)) as SmsProviderPage.Complete
        assertEquals(40, bounded.rows.size + largeRest.rows.size)
        assertEquals((1L..40L).toList(), (bounded.rows + largeRest.rows).map { it.source.key.rowId })
        val brokenMac = (SmsIdentitySigner.create(object : SmsOpaqueMac {
            private var calls = 0
            override fun sign(payload: ByteArray): ByteArray {
                if (++calls > 1) error("Synthetic MAC unavailable")
                return ByteArray(32) { 1 }
            }
        }) as SmsIdentityAvailability.Available).signer
        assertEquals(SmsProviderPage.Failed(SmsAdapterFailure.IDENTITY_UNAVAILABLE, 1),
            readSmsProviderPage(resolver, brokenMac, uri = uri("complete")))
    }

    @Test fun actualAddressOnlyReadsAndExactProviderMultipartBindings() = runBlocking {
        checkEmulator()
        val resolver = ApplicationProvider.getApplicationContext<Context>().contentResolver
        val detected = discoverSmsAddresses(resolver, uri = uri("address-only")) as SmsAddressDiscovery.Complete
        assertEquals(5, detected.examined)
        assertEquals(listOf(SmsObservedSender("A", 2), SmsObservedSender("B", 1)), detected.senders)
        assertFalse(detected.toString().contains("sender=A"))
        assertFalse(detected.senders.first().toString().contains("sender=A"))
        val partial = discoverSmsAddresses(resolver, limit = 2, uri = uri("address-only")) as SmsAddressDiscovery.Partial
        assertEquals(2, partial.examined)
        assertEquals(listOf(SmsObservedSender("A", 2)), partial.senders)
        assertEquals(SmsAddressDiscovery.Failed(SmsAdapterFailure.MALFORMED_ROW, 1),
            discoverSmsAddresses(resolver, uri = uri("address-malformed")))
        assertEquals(SmsAddressDiscovery.Failed(SmsAdapterFailure.DENIED),
            discoverSmsAddresses(resolver, uri = uri("denied")))
        assertEquals(SmsAddressDiscovery.Failed(SmsAdapterFailure.NULL_CURSOR),
            discoverSmsAddresses(resolver, uri = uri("null")))
        assertEquals(SmsAddressDiscovery.Failed(SmsAdapterFailure.READ_FAILED),
            discoverSmsAddresses(resolver, uri = uri("failed")))
        val transportFailure = discoverSmsAddresses(resolver, uri = uri("transport-null"))
        assertTrue("A non-parcel-supported remote exception must stay unavailable",
            transportFailure is SmsAddressDiscovery.Failed &&
                transportFailure.failure in setOf(SmsAdapterFailure.NULL_CURSOR, SmsAdapterFailure.READ_FAILED))

        val signer = syntheticSigner()
        val exact = readSmsProviderPage(resolver, signer,
            SmsProviderPageRequest(exactSentMillis = sent), uri("complete")) as SmsProviderPage.Complete
        assertEquals(2, exact.rows.size)
        assertNotEquals(exact.rows[0].source.key, exact.rows[1].source.key)
        assertNotEquals(exact.rows[0].source.proof, exact.rows[1].source.proof)
        val multipart = SmsLiveEnvelope.assemble(listOf(
            SmsLivePart("FIXTURE-BANK", "واریز ", sent),
            SmsLivePart("FIXTURE-BANK", "100 تومان", sent)
        )) as SmsEnvelopeResult.Ready
        assertEquals(SmsLiveBindingResult.Review(SmsReviewReason.MULTIPLE_PROVIDER_ROWS, 2),
            bindLiveEnvelope(multipart.envelope, exact.asCompleteRead()))
        val uniqueSent = sent + 1000L
        val unique = readSmsProviderPage(resolver, signer,
            SmsProviderPageRequest(exactSentMillis = uniqueSent), uri("complete")) as SmsProviderPage.Complete
        val uniqueEnvelope = (SmsLiveEnvelope.assemble(listOf(
            SmsLivePart("FIXTURE-BANK", "واریز 250 تومان", uniqueSent)
        )) as SmsEnvelopeResult.Ready).envelope
        assertEquals(SmsLiveBindingResult.Unique(unique.rows.single().source),
            bindLiveEnvelope(uniqueEnvelope, unique.asCompleteRead()))
        assertTrue(SmsLiveEnvelope.assemble(listOf(
            SmsLivePart("FIXTURE-BANK", "الف", sent), SmsLivePart("OTHER", "ب", sent)
        )) is SmsEnvelopeResult.Review)
        assertFalse(exact.toString().contains("FIXTURE-BANK"))
        assertFalse(exact.rows.first().toString().contains("100 تومان"))
        assertFalse(exact.rows.first().source.toString().contains(exact.rows.first().source.proof))
    }

    @Test fun disposableAndroidKeyStoreIdentityReopensAndLostKeyFailsClosed() {
        checkEmulator()
        val alias = "stage133a_fixture_" + UUID.randomUUID().toString()
        val vault = DisposableSmsIdentityVault(alias)
        assertFalse(vault.exists())
        try {
            assertTrue(vault.open(existingMetadata = false, allowCreate = false) is DisposableIdentityOpen.Missing)
            assertTrue(vault.open(existingMetadata = true, allowCreate = true) is DisposableIdentityOpen.LostWithMetadata)
            assertFalse(vault.exists())
            val first = vault.open(existingMetadata = false, allowCreate = true) as DisposableIdentityOpen.Ready
            assertTrue(first.newlyCreated)
            assertTrue(vault.exists())
            val a = (first.signer.token(1L, t, sent, "SYNTHETIC", "fixture") as SmsTokenResult.Available).token
            // A second vault/KeyStore load retrieves the same opaque physical
            // AndroidKeyStore alias, not an in-memory cached software key.
            val reopened = DisposableSmsIdentityVault(alias).open(existingMetadata = true, allowCreate = false) as DisposableIdentityOpen.Ready
            assertFalse(reopened.newlyCreated)
            val b = (reopened.signer.token(1L, t, sent, "SYNTHETIC", "fixture") as SmsTokenResult.Available).token
            assertEquals(a, b)
            val changed = (reopened.signer.token(2L, t, sent, "SYNTHETIC", "fixture") as SmsTokenResult.Available).token
            assertNotEquals(a.proof, changed.proof)
            vault.removeFixtureAlias()
            assertFalse(vault.exists())
            // Existing metadata means a missing key must never be recreated
            // silently, even when initialization would otherwise be allowed.
            assertTrue(DisposableSmsIdentityVault(alias).open(existingMetadata = true, allowCreate = true)
                is DisposableIdentityOpen.LostWithMetadata)
            assertFalse(vault.exists())
        } finally {
            if (vault.exists()) vault.removeFixtureAlias()
        }
    }
}
