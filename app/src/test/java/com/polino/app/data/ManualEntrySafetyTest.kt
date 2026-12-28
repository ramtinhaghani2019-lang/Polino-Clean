package com.polino.app.data

import org.junit.Assert.*
import org.junit.Test

class ManualEntrySafetyTest {
    @Test fun exactPositiveIntegerParserDoesNotRoundWrapOrDiscardRawInput() {
        for(raw in listOf("1","۱","١","0001","۰۰۰۱","٠٠٠١")) assertEquals(raw,1L,parseManualEntryAmount(raw))
        assertEquals(Long.MAX_VALUE,parseManualEntryAmount("9223372036854775807"))
        assertEquals(Long.MAX_VALUE,parseManualEntryAmount("۹۲۲۳۳۷۲۰۳۶۸۵۴۷۷۵۸۰۷"))
        for(raw in listOf("","0","۰۰","-1","+1","1.5","۱٫۵","1,000","۱٬۰۰۰"," 1","1 ","1e3","9223372036854775808","۹۲۲۳۳۷۲۰۳۶۸۵۴۷۷۵۸۰۸","18446744073709551617"))
            assertNull(raw,parseManualEntryAmount(raw))
    }

    @Test fun directionAndChildParentAreReviewedAndFallbackIsSharedOnlyWhenPresent() {
        val expense=CategoryEntity("expense",false)
        val income=CategoryEntity("income",true)
        val asset=CategoryEntity("asset",false,isInvestment=true)
        val child=CategoryEntity("child",false,parentId=expense.name)
        val fallback=CategoryEntity(FALLBACK_CATEGORY,false)
        val choices=listOf(expense,income,asset,child,fallback)
        assertTrue(isManualCategoryAvailable(expense,choices,false))
        assertFalse(isManualCategoryAvailable(expense,choices,true))
        assertTrue(isManualCategoryAvailable(income,choices,true))
        assertFalse(isManualCategoryAvailable(asset,choices,false))
        assertTrue(isManualCategoryAvailable(child,choices,false))
        assertFalse(isManualCategoryAvailable(child,choices-expense,false))
        assertFalse(isManualCategoryAvailable(child,choices-expense+expense.copy(isIncome=true),false))
        assertTrue(isManualCategoryAvailable(fallback,choices,false))
        assertTrue(isManualCategoryAvailable(fallback,choices,true))
        assertFalse(isManualCategoryAvailable(fallback,choices-fallback,true))
    }
}
