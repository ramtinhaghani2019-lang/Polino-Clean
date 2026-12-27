package com.polino.app.data

import com.polino.app.dashboard.money
import com.polino.app.dashboard.normalizeDigits
import java.math.BigInteger
import org.junit.Assert.*
import org.junit.Test

class ExactFinanceWriteArithmeticTest {
    @Test fun wholeInputRejectsSignsFractionsSpacesAndOverflow() {
        assertEquals(123L, parseWholeToman("123"))
        assertEquals(123L, parseWholeToman("۱۲٣"))
        assertEquals(Long.MAX_VALUE, parseWholeToman(Long.MAX_VALUE.toString()))
        assertEquals(0L, parseWholeToman("", emptyMeansZero=true))
        assertEquals(0, parseWholeCount("", emptyMeansZero=true))
        assertNull(parseWholeToman(""))
        for (invalid in listOf("-100","+100","1.5","۱٫۵","1,000","۱٬۰۰۰"," 1","1 ","1 2","١٢x","9223372036854775808","१२३"," ".repeat(2))) {
            assertNull(invalid, parseWholeToman(invalid, emptyMeansZero=true))
        }
        assertEquals(Int.MAX_VALUE, parseWholeCount(Int.MAX_VALUE.toString()))
        assertNull(parseWholeCount("2147483648"))
    }

    @Test fun checkedInstallmentAndQuickAddBoundaries() {
        assertEquals(Long.MAX_VALUE-1, exactInstallmentTotal(Long.MAX_VALUE/2, 2))
        assertNull(exactInstallmentTotal(Long.MAX_VALUE/2+1, 2))
        assertNull(exactInstallmentTotal(0, 2))
        assertNull(exactInstallmentTotal(100, 0))
        assertEquals(50_000L, exactQuickAdd("", 50_000))
        assertEquals(50_010L, exactQuickAdd("۱۰", 50_000))
        assertNull(exactQuickAdd(Long.MAX_VALUE.toString(), 50_000))
        assertNull(exactQuickAdd("1.5", 50_000))
        assertNull(exactQuickAdd("50", -1))
    }

    @Test fun exactDongiAggregateExceedsLongWithoutLosingAnyShare() {
        val members = listOf(DongiMember("A",Long.MAX_VALUE),DongiMember("B",Long.MAX_VALUE),DongiMember("C",10))
        val exact = requireNotNull(calculateExactDongi(members))
        assertEquals(BigInteger("18446744073709551624"), exact.total)
        assertEquals(listOf(6148914691236517208L,6148914691236517208L,6148914691236517208L),exact.shares)
        assertEquals(exact.total,exact.shares.fold(BigInteger.ZERO){a,b->a+BigInteger.valueOf(b)})
        assertEquals(BigInteger.ZERO,exact.balances.fold(BigInteger.ZERO){a,b->a+BigInteger.valueOf(b)})
        assertFalse(exact.unresolved)
        assertTrue(exact.settlements.all{it.fromIndex==2 && it.amount>0L})
        val remainder = requireNotNull(calculateExactDongi(members.mapIndexed{i,m->if(i==2)m.copy(paid=11L)else m}))
        assertEquals(BigInteger("18446744073709551625"),remainder.total)
        assertEquals(listOf(6148914691236517209L,6148914691236517208L,6148914691236517208L),remainder.shares)
    }

    @Test fun settledMemberResidualAndInvalidIdentityStayExplicit() {
        val group = listOf(DongiMember("A",100_000),DongiMember("B",0),DongiMember("C",0,true))
        val exact = requireNotNull(calculateExactDongi(group))
        assertEquals(listOf(IndexedDongiSettlement(1,0,33_333)),exact.settlements)
        assertEquals(BigInteger.ZERO,exact.unmatchedDebt)
        assertEquals(BigInteger("33333"),exact.unmatchedCredit)
        assertTrue(exact.unresolved)
        assertNull(calculateExactDongi(listOf(DongiMember("A",-1))))
        assertNull(calculateExactDongi(emptyList()))
        assertFalse(validDongiNames(listOf(DongiMember("A",10),DongiMember(" A ",10))))
        assertFalse(validDongiNames(listOf(DongiMember(" ",10))))
        assertTrue(validDongiNames(group))
    }

    @Test fun reviewedGroupIsDefensiveAndIndexRemainsExplicit() {
        val members = mutableListOf(DongiMember("A",5),DongiMember("B",0))
        val request = ReviewedDongiShare("fixture",members,1,BigInteger.valueOf(5),2,"account",1762300000000L)
        members.removeAt(1)
        assertEquals(2,request.members.size)
        assertEquals("B",request.members[request.selectedIndex].name)
        assertEquals(2L,request.expectedShare)
        assertEquals(2L,requireNotNull(calculateExactDongi(request.members)).shares[request.selectedIndex])
    }

    @Test fun bigIntegerMoneyFormattingDoesNotUseRoundedDouble() {
        val amount = BigInteger("18446744073709551625")
        val digits = normalizeDigits(money(amount)).filter { it in '0'..'9' }
        assertEquals(amount.toString(),digits)
    }
}
