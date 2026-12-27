package com.polino.app.sms

import com.polino.app.data.DEFAULT_SMS_PATTERNS
import com.polino.app.data.SmsPatternEntity
import com.polino.app.dashboard.normalizeDigits
import org.junit.Assert.*
import org.junit.Test

class StrictSmsFinancialEvidenceTest {
    private val t=1762300000000L
    private fun row(body:String,sender:String="FIXTURE",id:Long=1)=SmsProviderObservation(
        SmsSourceToken(SmsProviderKey("strict_fixture",id),t,t,"a".repeat(64)),sender,body)
    private fun rules(patterns:List<SmsPatternEntity> = emptyList()) =
        SmsRoutingRead.Available(patterns,emptyList(),setOf("main"))
    private fun assess(body:String,patterns:List<SmsPatternEntity> = emptyList()) =
        assessProviderObservation(row(body),rules(patterns),SmsLedgerRead.Available(emptyList()),
            SmsProvenanceRead.Available(emptyList()))
    private fun exact(body:String,amount:Long) {
        assertEquals(body,SmsStrictAmount(true,amount),strictSmsAmount(body))
    }
    private fun blocked(body:String,positive:Boolean,reason:SmsReviewReason) {
        assertEquals(body,SmsStrictAmount(positive,blocked=reason),strictSmsAmount(body))
    }

    @Test fun exactIntegralTomanAndRialPreservePersianArabicGroupingAndLabeledBalance() {
        exact("واریز مبلغ ۲٬۵۰۰٬۰۰۰ تومان به حساب شما انجام شد. مانده: ۱۲٬۰۰۰٬۰۰۰ تومان",2500000)
        exact("برداشت ٥٬٠٠٠٬٠٠٠ ریال",500000)
        exact("واریز 1,000.00 تومان",1000)
        exact("واریز ۱۰۰٫۰۰ تومان",100)
        exact("واریز ۱۰۰۰٫۰ ریال",100)
        exact("واریز مبلغ:100 تومان",100)
        exact("واریز، 100 تومان",100)
        exact("واریز 100 تومان مانده 500 تومان",100)
        exact("مانده حساب شما: ۲٬۰۰۰ تومان\nبرداشت ۱۰۰ تومان",100)
        exact("واریز ۹۲۲۳۳۷۲۰۳۶۸۵۴۷۷۵۸۰۷ تومان",Long.MAX_VALUE)
        exact("واریز 92233720368547758070 ریال",Long.MAX_VALUE)
        exact("واریز 1،234،567 تومان",1234567)
        exact("واریز ${"0".repeat(129)}1 تومان",1)
        exact("واریز 100.${"0".repeat(129)} تومان",100)
    }

    @Test fun rejectsWholeMalformedSignedSpaceExponentDecimalAndHiddenBoundaryTokens() {
        val malformed=listOf("1,23","1٬000,000","1،23","-100","+100","−100","100-",
            "1 234","1\u00a0234","1\u202f234","1.","٫5",".5","1٫2.3","1,000.2,0",
            "1e3","1e 3","1 E3","1/234","1;234","1:234","1~234","1€234","1*234","1%234","ID123",
            "۱۲\u200c۳۴","1\u200e234","(100)","12_345","1. 5")
        malformed.forEach { token ->
            val body="واریز $token تومان"
            blocked(body,false,SmsReviewReason.AMOUNT_MALFORMED)
            val evidence=financialEvidence(row(body),rules())
            assertFalse("No positive magnitude proved: $token",evidence.recognizedPositive)
            assertNull(evidence.candidate)
        }
        // Never interpret the valid suffix of a malformed amount as a transaction.
        blocked("واریز 0 تومان",false,SmsReviewReason.UNPARSEABLE)
        blocked("پیام عادی",false,SmsReviewReason.UNPARSEABLE)
    }

    @Test fun positiveRemainderFractionOverflowAndDuplicateMagnitudeNeverRoundOrPickFirst() {
        listOf("واریز ۱۰۱ ریال","واریز ۱.۵ تومان","واریز ۰٫۱ تومان",
            "واریز 100.5 ریال","واریز 9,223,372,036,854,775,808 تومان",
            "واریز ${"9".repeat(129)} تومان").forEach {
            blocked(it,true,SmsReviewReason.AMOUNT_NOT_REPRESENTABLE)
            val e=financialEvidence(row(it),rules())
            assertTrue(e.recognizedPositive);assertNull(e.candidate)
        }
        listOf("واریز ۱۰۰ تومان و ۲۰۰ تومان","واریز 100 تومان 100 تومان",
            "واریز 100 تومان و مبلغ 1,23 تومان","واریز 100 تومان یا مبلغ نامشخص تومان","واریز 100 تومان و موجودی 500 تومان").forEach{
            blocked(it,true,SmsReviewReason.AMOUNT_AMBIGUOUS)
        }
        blocked("مانده حساب شما: ۲٬۰۰۰٬۰۰۰ تومان",false,SmsReviewReason.UNPARSEABLE)
        // A clearly labelled balance is not independent transaction magnitude.
        blocked("مانده: 100 تومان واریز 1,23 تومان",false,SmsReviewReason.AMOUNT_MALFORMED)
    }

    @Test fun directionMustBeUnambiguousEvenWithConfiguredRulesAndFailures() {
        assertEquals(SmsStrictDirection(true,true),strictSmsDirection("واریز مبلغ 100 تومان",null))
        assertEquals(SmsStrictDirection(true,false),strictSmsDirection("برداشت 100 تومان",null))
        assertEquals(SmsStrictDirection(true,false),strictSmsDirection("انتقال 100 تومان",false))
        assertEquals(SmsStrictDirection(true,true),strictSmsDirection("خاص 100 تومان",true))
        listOf("واریز برداشت 100 تومان","انتقال واریز 100 تومان","انتقال 100 تومان").forEach{
            assertEquals(SmsReviewReason.DIRECTION_AMBIGUOUS,strictSmsDirection(it,null).blocked)
        }
        assertEquals(SmsReviewReason.DIRECTION_AMBIGUOUS,strictSmsDirection("برداشت 100 تومان",true).blocked)
        listOf("واریز ناموفق 100 تومان","خرید 100 تومان انجام نشد","لغو پرداخت 100 تومان","رد شد دریافت 100 تومان","پرداخت نا موفق 100 تومان","واریز 100 تومان انجام نشده").forEach{
            assertEquals(SmsReviewReason.FINANCIAL_STATUS_UNCLEAR,strictSmsDirection(it,null).blocked)
        }
        assertFalse(strictSmsDirection("100 تومان",null).financialSignal)
        val configured=SmsPatternEntity("configured","FIXTURE","خاص",true,true)
        val e=financialEvidence(row("خاص برداشت 100 تومان"),rules(listOf(configured)))
        assertTrue(e.recognizedPositive);assertNull(e.candidate)
        assertEquals(SmsReviewReason.DIRECTION_AMBIGUOUS,(e.blocked as SmsObservationDecision.Review).reason)
        val candidate=assess("خاص 100 تومان",listOf(configured)) as SmsObservationDecision.Candidate
        assertEquals(100L,candidate.financial.amount);assertTrue(candidate.financial.income)
        val nonfinancial=configured.copy(isFinancial=false)
        assertEquals(SmsObservationDecision.ExplicitNonFinancialRule,assess("خاص واریز 100 تومان",listOf(nonfinancial)))
        val unknown=financialEvidence(row("100 تومان"),rules())
        assertFalse(unknown.recognizedPositive);assertNull(unknown.candidate)
    }

    @Test fun allDocumentedDefaultPatternsRetainClearlyExactLabeledExamples() {
        assertEquals(36,DEFAULT_SMS_PATTERNS.size)
        DEFAULT_SMS_PATTERNS.forEach { configured ->
            val direction=if(configured.isIncome) "واریز" else "برداشت"
            val observed=row("$direction مبلغ ۱٬۰۰۰ ریال. مانده حساب: ۲٬۰۰۰ ریال",configured.sender)
            val decision=assessProviderObservation(observed,rules(DEFAULT_SMS_PATTERNS),
                SmsLedgerRead.Available(emptyList()),SmsProvenanceRead.Available(emptyList()))
            assertTrue("Documented clearly exact pattern must remain eligible",decision is SmsObservationDecision.Candidate)
            val amount=(decision as SmsObservationDecision.Candidate).financial
            assertEquals(100L,amount.amount);assertEquals(configured.isIncome,amount.income)
        }
    }

    @Test fun existingManualIntegralPositiveValidationDoesNotRoundOrStripPunctuation() {
        // Same normalizeDigits + toLongOrNull + positive check used by the
        // existing manual edit; keypad produces only integers. No form changes.
        fun manual(value:String)=normalizeDigits(value).toLongOrNull()?.takeIf{it>0L}
        assertEquals(100L,manual("۱۰۰"));assertEquals(100L,manual("١٠٠"))
        assertEquals(Long.MAX_VALUE,manual(Long.MAX_VALUE.toString()))
        listOf("0","-1","1.5","۱٫۵","1 234","1,23","9223372036854775808").forEach{assertNull(manual(it))}
    }
}
