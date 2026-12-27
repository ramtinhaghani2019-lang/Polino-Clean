package com.polino.app.data

import java.math.BigInteger
import java.math.BigDecimal
import java.math.MathContext

/** Integral toman is stored as Long per row. Read models add without narrowing. */
internal fun Long.exact(): BigInteger = BigInteger.valueOf(this)
internal inline fun <T> Iterable<T>.sumExact(selector: (T) -> Long): BigInteger =
    fold(BigInteger.ZERO) { sum, row -> sum + selector(row).exact() }
internal inline fun <T> Iterable<T>.sumExactValues(selector: (T) -> BigInteger): BigInteger =
    fold(BigInteger.ZERO) { sum, row -> sum + selector(row) }
internal fun <T> Iterable<T>.sumSignedExact(selector: (T) -> Long, positive: (T) -> Boolean): BigInteger =
    fold(BigInteger.ZERO) { sum, row ->
        val value = selector(row).exact()
        sum + if (positive(row)) value else value.negate()
    }

/** Visual progress only; no financial comparison may use the rounded result. */
internal fun boundedMoneyRatio(numerator: BigInteger, denominator: BigInteger): Float {
    if (denominator.signum() <= 0 || numerator.signum() <= 0) return 0f
    if (numerator >= denominator) return 1f
    return BigDecimal(numerator).divide(BigDecimal(denominator), MathContext.DECIMAL128).toFloat().coerceIn(0f,1f)
}
/** Exact integer percentage for progress labels; floor, bounded to 0..100. */
internal fun exactMoneyPercent(numerator: BigInteger, denominator: BigInteger): Int {
    if (denominator.signum() <= 0 || numerator.signum() <= 0) return 0
    if (numerator >= denominator) return 100
    return (numerator * 100L.exact() / denominator).toInt()
}
