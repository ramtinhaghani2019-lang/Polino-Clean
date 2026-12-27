package com.polino.app.sms

import com.polino.app.data.AccountSmsSenderEntity
import com.polino.app.data.MoneyTransaction
import com.polino.app.data.SmsPatternEntity
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.Assert.*
import org.junit.Test

class SmsObservationContractTest {
    private val t = 1762300000000L
    private val proofA = "a".repeat(64)
    private val proofB = "b".repeat(64)
    private val body = "واریز ۱۰۰ تومان"
    private val sender = "BANK-A"
    private val noLedger = SmsLedgerRead.Available(emptyList())
    private val noBindings = SmsProvenanceRead.Available(emptyList())
    private val rules = SmsRoutingRead.Available(emptyList(), emptyList(), setOf("main", "wallet"))
    private fun row(
        id: Long, received: Long = t + 2000, sent: Long? = t,
        proof: String = proofA, namespace: String = "fixture_install_A",
        bodyText: String = body, senderText: String = sender
    ) = SmsProviderObservation(SmsSourceToken(SmsProviderKey(namespace, id), received, sent, proof), senderText, bodyText)
    private fun envelope(parts: List<SmsLivePart> = listOf(SmsLivePart(sender, body, t))): SmsLiveEnvelope =
        (SmsLiveEnvelope.assemble(parts) as SmsEnvelopeResult.Ready).envelope
    private fun assess(
        obs: SmsProviderObservation,
        routing: SmsRoutingRead = rules,
        ledger: SmsLedgerRead = noLedger,
        provenance: SmsProvenanceRead = noBindings
    ) = assessProviderObservation(obs, routing, ledger, provenance)
    private fun expectReview(reason: SmsReviewReason, result: SmsObservationDecision) {
        assertEquals(reason, (result as SmsObservationDecision.Review).reason)
    }
    private fun expectLiveReview(reason: SmsReviewReason, result: SmsLiveBindingResult) {
        assertEquals(reason, (result as SmsLiveBindingResult.Review).reason)
    }
    private fun legacy(
        id: String = "legacy-uuid", date: Long = t + 1000, title: String = "تراکنش بانکی",
        account: String = "main", value: Long = 100L, income: Boolean = true
    ) = MoneyTransaction(id, title, value, income, "سایر", date, account)

    @Test fun identicalPayloadAndTimeOnDifferentProviderRowsRemainIndependent() {
        val first = row(10)
        val second = row(11)
        val third = row(12, received = t + 30000, sent = t + 29000, proof = proofB)
        val batch = assessProviderRead(SmsProviderRead.Available(listOf(first, second, third)), rules, noLedger, noBindings)
            as SmsBatchDecision.Reviewed
        assertEquals(3, batch.decisions.size)
        assertEquals(3, batch.decisions.map { it.first }.toSet().size)
        val decisions = batch.decisions.map { it.second as SmsObservationDecision.Candidate }
        assertEquals(listOf(100L, 100L, 100L), decisions.map { it.financial.amount })
        assertEquals(first.source.proof, second.source.proof)
        assertNotEquals(first.source.key, second.source.key)
        val ambiguous = bindLiveEnvelope(envelope(), SmsProviderRead.Available(listOf(first, second)))
        expectLiveReview(SmsReviewReason.MULTIPLE_PROVIDER_ROWS, ambiguous)
        assertEquals(2, (ambiguous as SmsLiveBindingResult.Review).candidateCount)
    }

    @Test fun exactLiveBindingUsesSentTimestampNotReceivedProximity() {
        val obs = row(1, received = t + 119000, sent = t)
        assertEquals(SmsLiveBindingResult.Unique(obs.source), bindLiveEnvelope(envelope(), SmsProviderRead.Available(listOf(obs))))
        // No date_sent or different date_sent must not become a match even
        // when provider date exactly equals the PDU timestamp.
        expectLiveReview(SmsReviewReason.PROVIDER_TIMESTAMP_MISMATCH,
            bindLiveEnvelope(envelope(), SmsProviderRead.Available(listOf(row(1, received = t, sent = null)))))
        expectLiveReview(SmsReviewReason.PROVIDER_TIMESTAMP_MISMATCH,
            bindLiveEnvelope(envelope(), SmsProviderRead.Available(listOf(row(1, received = t, sent = t + 1000)))))
        expectLiveReview(SmsReviewReason.PROVIDER_NOT_VISIBLE,
            bindLiveEnvelope(envelope(), SmsProviderRead.Available(emptyList())))
        expectLiveReview(SmsReviewReason.PROVIDER_NOT_VISIBLE,
            bindLiveEnvelope(envelope(), SmsProviderRead.Available(listOf(row(1, bodyText = body + " " )))))
        expectLiveReview(SmsReviewReason.PROVIDER_READ_UNAVAILABLE,
            bindLiveEnvelope(envelope(), SmsProviderRead.Unavailable(SmsReadFailure.INVALID_PROJECTION)))
    }

    @Test fun multipartRequiresCompleteConsistentEnvelopeAndNeverParsesFragmentsSeparately() {
        val parts = listOf(SmsLivePart(" BANK-A ", "واریز ۱", t), SmsLivePart("bank-a", "۰۰ تومان", t))
        val joined = envelope(parts)
        val obs = row(1)
        assertEquals(SmsLiveBindingResult.Unique(obs.source), bindLiveEnvelope(joined, SmsProviderRead.Available(listOf(obs))))
        assertEquals(100L, (assess(obs) as SmsObservationDecision.Candidate).financial.amount)
        // Repeated text may be genuine repeated segments, never silently deduplicate.
        val repeat = envelope(listOf(SmsLivePart(sender, "A", t), SmsLivePart(sender, "A", t)))
        assertEquals(SmsLiveBindingResult.Unique(row(2, bodyText = "AA").source),
            bindLiveEnvelope(repeat, SmsProviderRead.Available(listOf(row(2, bodyText = "AA")))))
        for (invalid in listOf(
            emptyList(), listOf(SmsLivePart(sender, null, t)), listOf(SmsLivePart(sender, "", t)),
            listOf(SmsLivePart("", body, t)), listOf(SmsLivePart(sender, body, null)),
            listOf(SmsLivePart(sender, "a", t), SmsLivePart("BANK-B", "b", t)),
            listOf(SmsLivePart(sender, "a", t), SmsLivePart(sender, "b", t + 1000)),
            List(256) { SmsLivePart(sender, "a", t) }
        )) {
            assertEquals(SmsEnvelopeResult.Review(SmsReviewReason.INVALID_MULTIPART), SmsLiveEnvelope.assemble(invalid))
        }
    }

    @Test fun exactRedeliveryAfterLedgerEditDeletionOrDismissalNeverBecomesCandidate() {
        val obs = row(4)
        val binding = SmsKnownBinding(obs.source, SmsBindingStatus.RECORDED, "linked-id")
        val existing = SmsProvenanceRead.Available(listOf(binding))
        val edited = legacy("linked-id", title = "edited by owner", value = 999L)
        assertEquals(SmsObservationDecision.AlreadyHandled(SmsBindingStatus.RECORDED),
            assess(obs, ledger = SmsLedgerRead.Available(listOf(edited)), provenance = existing))
        assertEquals(SmsObservationDecision.AlreadyHandled(SmsBindingStatus.RECORDED), assess(obs, provenance = existing))
        assertEquals(SmsObservationDecision.AlreadyHandled(SmsBindingStatus.DISMISSED),
            assess(obs, provenance = SmsProvenanceRead.Available(listOf(SmsKnownBinding(obs.source, SmsBindingStatus.DISMISSED)))))
        expectReview(SmsReviewReason.PENDING_REVIEW,
            assess(obs, provenance = SmsProvenanceRead.Available(listOf(SmsKnownBinding(obs.source, SmsBindingStatus.PENDING_REVIEW)))))
        expectReview(SmsReviewReason.PROVIDER_IDENTITY_CHANGED, assess(row(4, proof = proofB), provenance = existing))
        expectReview(SmsReviewReason.PROVIDER_IDENTITY_CHANGED, assess(row(4, received = t + 5000), provenance = existing))
    }

    @Test fun distinctProviderRowsNeverSuppressEachOtherButHistoricalRowsNeedReviewRegardlessOfTitle() {
        val first = row(1)
        val second = row(2, received = t + 30000)
        val historical = legacy("old-uuid", title = "manual title", date = t)
        val oldGeneric = legacy("another-old-uuid", title = "تراکنش بانکی", date = t + 10000)
        val result = assess(second, ledger = SmsLedgerRead.Available(listOf(historical, oldGeneric))) as SmsObservationDecision.Review
        assertEquals(SmsReviewReason.POSSIBLE_HISTORICAL_MATCH, result.reason)
        assertEquals(listOf("another-old-uuid", "old-uuid"), result.candidateTransactionIds)
        val linked = legacy("first-proven-id", date = t + 2000)
        val binding = SmsKnownBinding(first.source, SmsBindingStatus.RECORDED, linked.id)
        assertTrue(assess(second, ledger = SmsLedgerRead.Available(listOf(linked)),
            provenance = SmsProvenanceRead.Available(listOf(binding))) is SmsObservationDecision.Candidate)
        // Old PDU date signal remains review only, even if provider arrival is far away.
        val delayed = row(8, received = t + 3600000, sent = t)
        expectReview(SmsReviewReason.POSSIBLE_HISTORICAL_MATCH,
            assess(delayed, ledger = SmsLedgerRead.Available(listOf(historical))))
        val unrelated = legacy("unrelated", date = t + 600000)
        assertTrue(assess(first, ledger = SmsLedgerRead.Available(listOf(unrelated))) is SmsObservationDecision.Candidate)
    }

    @Test fun crossDeviceOrRestoredNamespaceNeverClaimsSameIdentity() {
        val old = row(1)
        val restored = row(1, namespace = "fixture_install_B")
        val oldLedger = legacy("prior-device-transaction")
        val oldBinding = SmsKnownBinding(old.source, SmsBindingStatus.RECORDED, oldLedger.id)
        assertNotEquals(old.source.key, restored.source.key)
        expectReview(SmsReviewReason.POSSIBLE_HISTORICAL_MATCH,
            assess(restored, ledger = SmsLedgerRead.Available(listOf(oldLedger)),
                provenance = SmsProvenanceRead.Available(listOf(oldBinding))))
        expectLiveReview(SmsReviewReason.INVALID_OBSERVATION,
            bindLiveEnvelope(envelope(), SmsProviderRead.Available(listOf(old, restored))))
    }

    @Test fun conflictingAccountAndFinancialRulesReviewWithoutFuzzyFirstMatch() {
        val obs = row(1)
        val acctLinks = listOf(AccountSmsSenderEntity("main", "BANK"), AccountSmsSenderEntity("wallet", "BANK-A"))
        val conflict = SmsRoutingRead.Available(emptyList(), acctLinks, setOf("main", "wallet"))
        expectReview(SmsReviewReason.ROUTE_ACCOUNT_CONFLICT, assess(obs, routing = conflict))
        val same = SmsRoutingRead.Available(emptyList(), acctLinks.map { it.copy(accountId = "wallet") }, setOf("main", "wallet"))
        assertEquals("wallet", (assess(obs, routing = same) as SmsObservationDecision.Candidate).financial.accountId)
        expectReview(SmsReviewReason.ROUTE_ACCOUNT_MISSING,
            assess(obs, routing = SmsRoutingRead.Available(emptyList(), listOf(AccountSmsSenderEntity("missing", "BANK")), setOf("main"))))
        expectReview(SmsReviewReason.ROUTE_ACCOUNT_MISSING,
            assess(obs, routing = SmsRoutingRead.Available(emptyList(), emptyList(), setOf("wallet"))))
        val incoming = SmsPatternEntity("income", "BANK-A", "واریز", true, true)
        val outgoing = SmsPatternEntity("expense", "BANK", "", true, false)
        val info = SmsPatternEntity("info", "BANK", "", false, false)
        fun with(vararg p: SmsPatternEntity) = SmsRoutingRead.Available(p.toList(), emptyList(), setOf("main"))
        expectReview(SmsReviewReason.PATTERN_CONFLICT, assess(obs, routing = with(incoming, outgoing)))
        expectReview(SmsReviewReason.PATTERN_CONFLICT, assess(obs, routing = with(incoming, info)))
        assertEquals(SmsObservationDecision.ExplicitNonFinancialRule, assess(obs, routing = with(info)))
        assertTrue((assess(obs, routing = with(incoming, incoming.copy(id = "same-result"))) as SmsObservationDecision.Candidate).financial.income)
        expectReview(SmsReviewReason.UNPARSEABLE, assess(row(2, bodyText = "نامعلوم")))
    }

    @Test fun everyReadFailureAndInconsistentIdentityIsExplicitNotEmptyOrReady() {
        val obs = row(1)
        expectReview(SmsReviewReason.ROUTING_READ_UNAVAILABLE,
            assess(obs, routing = SmsRoutingRead.Unavailable(SmsReadFailure.FAILED)))
        expectReview(SmsReviewReason.LEDGER_READ_UNAVAILABLE,
            assess(obs, ledger = SmsLedgerRead.Unavailable(SmsReadFailure.FAILED)))
        expectReview(SmsReviewReason.PROVENANCE_READ_UNAVAILABLE,
            assess(obs, provenance = SmsProvenanceRead.Unavailable(SmsReadFailure.DENIED)))
        assertEquals(SmsBatchDecision.Review(SmsReviewReason.PROVIDER_READ_UNAVAILABLE),
            assessProviderRead(SmsProviderRead.Unavailable(SmsReadFailure.DENIED), rules, noLedger, noBindings))
        assertEquals(SmsBatchDecision.Review(SmsReviewReason.LEDGER_READ_UNAVAILABLE),
            assessProviderRead(SmsProviderRead.Available(emptyList()), rules,
                SmsLedgerRead.Unavailable(SmsReadFailure.FAILED), noBindings))
        assertEquals(SmsBatchDecision.Review(SmsReviewReason.DUPLICATE_PROVIDER_KEY),
            assessProviderRead(SmsProviderRead.Available(listOf(obs, row(1, proof = proofB))), rules, noLedger, noBindings))
        expectReview(SmsReviewReason.INVALID_OBSERVATION, assess(row(0)))
        expectReview(SmsReviewReason.INVALID_OBSERVATION, assess(row(2, proof = "raw-body-is-not-a-digest")))
        expectReview(SmsReviewReason.PROVENANCE_INCONSISTENT,
            assess(obs, provenance = SmsProvenanceRead.Available(listOf(SmsKnownBinding(obs.source, SmsBindingStatus.RECORDED)))))
        expectReview(SmsReviewReason.PROVENANCE_INCONSISTENT,
            assess(obs, provenance = SmsProvenanceRead.Available(listOf(
                SmsKnownBinding(row(2).source, SmsBindingStatus.RECORDED, "same"),
                SmsKnownBinding(row(3).source, SmsBindingStatus.RECORDED, "same")
            ))))
        expectReview(SmsReviewReason.LEDGER_INCONSISTENT, assess(obs,
            ledger = SmsLedgerRead.Available(listOf(legacy(), legacy()))))
        assertTrue(assess(row(2, received = Long.MAX_VALUE, sent = Long.MAX_VALUE),
            ledger = SmsLedgerRead.Available(listOf(legacy(date = 1L)))) is SmsObservationDecision.Candidate)
    }

    @Test fun parallelLiveAndRescanPlanSameKeyButDoNotClaimAtomicInsertion() {
        val obs = row(7)
        val read = SmsProviderRead.Available(listOf(obs))
        val executor = Executors.newFixedThreadPool(2)
        try {
            val live = executor.submit(Callable {
                val match = bindLiveEnvelope(envelope(), read) as SmsLiveBindingResult.Unique
                assess(obs).let { decision -> match.source to decision }
            })
            val scan = executor.submit(Callable { assessProviderRead(read, rules, noLedger, noBindings) })
            val (source, liveDecision) = live.get()
            val scanDecision = (scan.get() as SmsBatchDecision.Reviewed).decisions.single().second
            assertEquals(obs.source, source)
            assertEquals(liveDecision, scanDecision)
            // Two optimistic planning decisions are NOT two permission-to-write
            // operations. The later Room stage must claim identity atomically.
            assertTrue(liveDecision is SmsObservationDecision.Candidate)
            val committed = SmsKnownBinding(source, SmsBindingStatus.RECORDED, "future-ledger-id")
            assertEquals(SmsObservationDecision.AlreadyHandled(SmsBindingStatus.RECORDED),
                assess(obs, provenance = SmsProvenanceRead.Available(listOf(committed))))
        } finally { executor.shutdownNow() }
    }

    @Test fun diagnosticStringificationDoesNotExposeRawSenderBodyOrOpaqueProof() {
        val secretSender = "SYNTHETIC-SENDER-CANARY"
        val secretBody = "SYNTHETIC-BODY-CANARY"
        val part = SmsLivePart(secretSender, secretBody, t)
        val obs = row(9, bodyText = secretBody, senderText = secretSender)
        val representations = listOf(part, envelope(listOf(part)), obs, obs.source,
            SmsProviderRead.Available(listOf(obs)), SmsRoutingRead.Available(
                listOf(SmsPatternEntity("x", secretSender, secretBody)), emptyList(), setOf("main")))
        for (v in representations) {
            assertFalse(v.toString().contains(secretSender))
            assertFalse(v.toString().contains(secretBody))
            assertFalse(v.toString().contains(proofA))
        }
    }
}
