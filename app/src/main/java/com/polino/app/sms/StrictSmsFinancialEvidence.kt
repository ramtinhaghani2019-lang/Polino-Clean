package com.polino.app.sms

import java.math.BigDecimal

/**
 * Whole adjacent numeric expression, exact integral toman. The older parser is
 * retained for historical pure tests only. Never return an amount extracted
 * from a signed, grouped/decimal malformed, or partially matched suffix.
 */
internal data class SmsStrictAmount(val positiveProven: Boolean, val amount: Long? = null,
    val blocked: SmsReviewReason? = null)
internal data class SmsStrictDirection(val financialSignal: Boolean, val income: Boolean? = null,
    val blocked: SmsReviewReason? = null)

private fun normalizeAmountDigits(s: String) = s.map { c ->
    when(c) {
        in '۰'..'۹' -> ('0'.code + c.code - '۰'.code).toChar()
        in '٠'..'٩' -> ('0'.code + c.code - '٠'.code).toChar()
        else -> c
    }
}.joinToString("")

private val CURRENCY = Regex("(?:تومان|ریال)(?![\\p{L}\\p{M}])")
private val GROUP = setOf(',', '٬', '،')
private val DECIMAL = setOf('.', '٫')
// Keep punctuation that may be part of a malformed expression rather than
// silently matching its final digits. A label colon and sentence comma only
// become boundaries when clearly separated from the numeric expression.
private val NUMERIC_PUNCTUATION = GROUP + DECIMAL +
    setOf('+','-','−','–','—','﹣','－','＋','/','\\','⁄','_','%','٪','(',')','[',']','=',':','：','ـ',';','؛','|','*','×','÷','^','#','·','!','؟','?')
private fun Char.amountSpace() = isWhitespace() || this == '\u00a0' || this == '\u202f'
private val AMOUNT_ADJACENT_TYPES = setOf(Character.FORMAT,Character.CONTROL,Character.CONNECTOR_PUNCTUATION,
    Character.DASH_PUNCTUATION,Character.START_PUNCTUATION,Character.END_PUNCTUATION,
    Character.INITIAL_QUOTE_PUNCTUATION,Character.FINAL_QUOTE_PUNCTUATION,Character.OTHER_PUNCTUATION,
    Character.MATH_SYMBOL,Character.CURRENCY_SYMBOL,Character.MODIFIER_SYMBOL,Character.OTHER_SYMBOL).map { it.toInt() }.toSet()
private fun Char.amountRun() = isDigit() || amountSpace() || this in NUMERIC_PUNCTUATION ||
    Character.getType(this) in AMOUNT_ADJACENT_TYPES || Character.isSurrogate(this)
private fun Char.asciiDigit() = this in '0'..'9'
private fun String.onlyAsciiDigits() = isNotEmpty() && all { it.asciiDigit() }

private data class NumericField(val start: Int, val token: String)
private fun adjacentNumericField(text: String, unitStart: Int): NumericField? {
    var end = unitStart
    while(end > 0 && text[end-1].amountSpace()) end--
    if(end == 0 || !text[end-1].amountRun()) return null
    var start=end
    while(start>0 && text[start-1].amountRun()) {
        val c=text[start-1]
        // A colon immediately following an actual label, or a sentence
        // comma followed by whitespace, is not part of a number.
        if (start>1 && text[start-2].isLetter() &&
            (c==':' || c=='：' || ((c in GROUP || c in setOf(';','؛','|','!','؟','?','.')) &&
                start<end && text[start].amountSpace()))) break
        start--
    }
    var tokenStart=start
    while(tokenStart<end && text[tokenStart].amountSpace()) tokenStart++
    if(tokenStart==end) return null
    val token=text.substring(tokenStart,end)
    if(token.none { it.isDigit() }) return null
    // A letter immediately adjacent to the number (e.g. 1e3 or ID123)
    // means the full expression is not an isolated decimal token.
    if(tokenStart==start && start>0 && text[start-1] !in setOf(':','：'))
        return NumericField(tokenStart, "") // malformed, not a positive suffix
    if(start>1 && text[start-1] in setOf('e','E') && text[start-2].isDigit())
        return NumericField(tokenStart, "") // malformed exponent split by whitespace
    return NumericField(tokenStart,token)
}

private const val BALANCE_WORDS = "(?:مانده|موجودی)(?:\\s+(?:حساب|کارت|شما))*"
private val EXPLICIT_BALANCE = Regex("(?<![\\p{L}\\p{M}])$BALANCE_WORDS\\s*[:：]\\s*$")
private val BALANCE_FIELD = Regex("(?:^|[\\r\\n؛;|.!؟?،,]|(?:تومان|ریال)\\s+)\\s*$BALANCE_WORDS\\s*$")
private fun isLabeledBalance(text: String, start: Int): Boolean {
    // Look only at the immediately adjacent label, with an explicit colon
    // or a field boundary; no arbitrary time/character-distance heuristic.
    val prefix=text.substring(0,start)
    return EXPLICIT_BALANCE.containsMatchIn(prefix) || BALANCE_FIELD.containsMatchIn(prefix)
}

private data class ParsedMagnitude(val positive: Boolean, val amount: Long?, val malformed: Boolean)
private fun parseMagnitude(token: String, rial: Boolean): ParsedMagnitude {
    fun malformed() = ParsedMagnitude(false,null,true)
    if(token.isEmpty()) return malformed()
    val decimalPositions = token.indices.filter { token[it] in DECIMAL }
    if(decimalPositions.size>1) return malformed()
    val decimal=decimalPositions.singleOrNull()
    val integer=if(decimal==null) token else token.substring(0,decimal)
    val fraction=if(decimal==null) null else token.substring(decimal+1)
    if(integer.isEmpty() || (fraction!=null && !fraction.onlyAsciiDigits())) return malformed()
    val separators=integer.filter { it in GROUP }.toSet()
    if(separators.size>1) return malformed()
    val digits=if(separators.isEmpty()) {
        if(!integer.onlyAsciiDigits()) return malformed()
        integer
    } else {
        val pieces=integer.split(separators.single())
        if(pieces.size<2 || pieces.first().length !in 1..3 ||
            pieces.drop(1).any { it.length!=3 } || pieces.any { !it.onlyAsciiDigits() }) return malformed()
        pieces.joinToString("")
    }
    val positive=digits.any { it!='0' } || fraction?.any { it!='0' }==true
    if(!positive) return ParsedMagnitude(false,null,false)
    // Numeric grammar proves positive magnitude independently of representability.
    // Avoid large arbitrary precision allocation for hostile-size digit strings.
    // Strip mathematically neutral zeros before the bound: a long padded
    // integer or .000 suffix may still be exactly representable.
    val integralDigits=digits.trimStart('0').ifEmpty { "0" }
    val fractionalDigits=fraction?.trimEnd('0').orEmpty()
    if(integralDigits.length+fractionalDigits.length>128) return ParsedMagnitude(true,null,false)
    val exact=try {
        val decimalValue=BigDecimal(if(fractionalDigits.isEmpty()) integralDigits else "$integralDigits.$fractionalDigits")
        (if(rial) decimalValue.movePointLeft(1) else decimalValue).longValueExact()
            .takeIf { it>0L }
    } catch(_: ArithmeticException) { null } catch(_: NumberFormatException) { null }
    return ParsedMagnitude(true,exact,false)
}

internal fun strictSmsAmount(body: String): SmsStrictAmount {
    if(body.length>MAX_OBSERVED_BODY_CHARS) return SmsStrictAmount(false,blocked=SmsReviewReason.UNPARSEABLE)
    val normalized=normalizeAmountDigits(body)
    val candidates=mutableListOf<ParsedMagnitude>()
    var examined=0
    for(unit in CURRENCY.findAll(normalized)) {
        if(++examined>64) return SmsStrictAmount(candidates.any { it.positive },blocked=SmsReviewReason.AMOUNT_AMBIGUOUS)
        val field=adjacentNumericField(normalized,unit.range.first)
        if(field==null) {
            // Another explicit currency occurrence without a provable adjacent
            // amount must not silently disappear beside a valid occurrence.
            candidates+=ParsedMagnitude(false,null,true)
            continue
        }
        if(isLabeledBalance(normalized,field.start)) continue
        candidates+=parseMagnitude(field.token,unit.value=="ریال")
    }
    val positive=candidates.any { it.positive }
    // More than one non-balance occurrence is not evidence that they denote
    // the same transaction, even if the numeric values happen to agree.
    if(candidates.size>1) return SmsStrictAmount(positive,blocked=SmsReviewReason.AMOUNT_AMBIGUOUS)
    val one=candidates.singleOrNull()
        ?: return SmsStrictAmount(false,blocked=SmsReviewReason.UNPARSEABLE)
    if(one.malformed) return SmsStrictAmount(false,blocked=SmsReviewReason.AMOUNT_MALFORMED)
    if(!one.positive) return SmsStrictAmount(false,blocked=SmsReviewReason.UNPARSEABLE)
    if(one.amount==null) return SmsStrictAmount(true,blocked=SmsReviewReason.AMOUNT_NOT_REPRESENTABLE)
    return SmsStrictAmount(true,one.amount)
}

private fun word(pattern: String)=Regex("(?<![\\p{L}\\p{M}])(?:$pattern)(?:ی)?(?![\\p{L}\\p{M}])")
private val EXPENSE = word("برداشت|کسر|خرید|پرداخت")
private val INCOME = word("واریز|دریافت")
private val TRANSFER = word("انتقال")
private val UNCLEAR_STATUS = Regex("نا[\\s\\u200c]*موفق|نامعتبر|لغو|ابطال|موفق\\s+نبود|موفقیت[\\s\\u200c]+آمیز\\s+نبود|نخواهد\\s+شد|(?<![\\p{L}\\p{M}])(?:عدم|نشد(?:ه)?|نگردید(?:ه)?|برگشت|رد\\s+شد)(?![\\p{L}\\p{M}])")

/** Configured direction only if a unique rule agrees with explicit body evidence. */
internal fun strictSmsDirection(body: String, configured: Boolean?): SmsStrictDirection {
    if(body.length>MAX_OBSERVED_BODY_CHARS) return SmsStrictDirection(false,blocked=SmsReviewReason.UNPARSEABLE)
    val outgoing=EXPENSE.containsMatchIn(body)
    val incoming=INCOME.containsMatchIn(body)
    val transfer=TRANSFER.containsMatchIn(body)
    val signal=configured!=null || outgoing || incoming || transfer
    if(!signal) return SmsStrictDirection(false,blocked=SmsReviewReason.UNPARSEABLE)
    if(UNCLEAR_STATUS.containsMatchIn(body))
        return SmsStrictDirection(true,blocked=SmsReviewReason.FINANCIAL_STATUS_UNCLEAR)
    if((outgoing && incoming) || (transfer && incoming))
        return SmsStrictDirection(true,blocked=SmsReviewReason.DIRECTION_AMBIGUOUS)
    val explicit=when {
        outgoing -> false
        incoming -> true
        else -> null
    }
    if(configured!=null && explicit!=null && configured!=explicit)
        return SmsStrictDirection(true,blocked=SmsReviewReason.DIRECTION_AMBIGUOUS)
    val resolved=configured ?: explicit
        ?: return SmsStrictDirection(true,blocked=SmsReviewReason.DIRECTION_AMBIGUOUS)
    return SmsStrictDirection(true,resolved)
}
