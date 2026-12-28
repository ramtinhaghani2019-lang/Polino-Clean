package com.polino.app.data

import org.junit.Assert.*
import org.junit.Test

class FinancialRawAmountTest {
    @Test fun exactPositiveRequiredTomanOnlyAcceptsThreeDigitScripts() {
        for(raw in listOf("1","۱","١","0۱٢","۱۲۳۴۵","١٢٣٤٥","12345")){
            val expected=when(raw){"0۱٢"->12L;"1","۱","١"->1L;else->12345L}
            assertEquals(raw,expected,parseManualEntryAmount(raw))
        }
        for(raw in listOf("9223372036854775807","۹۲۲۳۳۷۲۰۳۶۸۵۴۷۷۵۸۰۷","٩٢٢٣٣٧٢٠٣٦٨٥٤٧٧٥٨٠٧"))
            assertEquals(raw,Long.MAX_VALUE,parseManualEntryAmount(raw))
        for(raw in listOf("","0","۰","٠","000","-100","+2","1.5","۱٫۵","1,000","۱٬۰۰۰",
            "x","1x"," "," 1","1 ","1\n","１２","१२","9223372036854775808","۹۲۲۳۳۷۲۰۳۶۸۵۴۷۷۵۸۰۸",
            "00000000000000000001"))
            assertNull(raw,parseManualEntryAmount(raw))
    }

    @Test fun optionalSavedRequiresLiteralEmptyOrExactUnsignedToman() {
        for(raw in listOf("","0","۰","٠","000"))assertEquals(raw,0L,parseOptionalSavedAmount(raw))
        for(raw in listOf("123","۱۲۳","١٢٣"))assertEquals(raw,123L,parseOptionalSavedAmount(raw))
        assertEquals(Long.MAX_VALUE,parseOptionalSavedAmount("9223372036854775807"))
        for(raw in listOf("-10","+2","1.5","۱٫۵","1,000","۱٬۰۰۰","x"," ","\t","0 ",
            " 0","１２","१२","9223372036854775808","00000000000000000000"))
            assertNull(raw,parseOptionalSavedAmount(raw))
    }
}
