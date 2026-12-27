# Stage134 — strict financial evidence for the experimental SMS path

Baseline d006222b81075ca36c8356624b2687ffaba2e7fd (C2 accepted engineering gate,
not a release). C2 active receiver/manual scan both use coordinator -> atomic
gate -> pure financialEvidence. Previously the parser could match a numeric
suffix (1.5 toman -> 5, -100 -> 100, 1 234 -> 234, malformed 1,23 -> 123),
integer-divide rial (101 rial -> 10 toman), pick first amount, or select
expense before mixed income words. This candidate fed atomic auto insertion.
Stage134 changes that actual evidence, not just unused helpers.

Whole adjacent numeric expression before explicit toman/rial unit, Persian/
Arabic digits normalized, only ASCII decimal digits thereafter, consistent
thousands grouping comma/٬/،, optional one decimal . or ٫ with complete
integer and fractional portions, no signed, negative, malformed, internal
space, exponent, partial-suffix, separator or hidden-format matching. Bounded
128 digits for BigDecimal (over-bound syntactically valid positive magnitude
still known unrepresentable), exact rial conversion movePointLeft(1) followed
by longValueExact >0; never round. All non-balance currency occurrences
considered; distinct or identical multiple amounts do not prove one transaction.
Only an immediately adjacent explicitly colon-labeled balance or clear
field-boundary balance (مانده/موجودی with account/card/you suffix) is ignored;
no 40-character heuristic. Conservative unknown formats not automatically
recorded. Bounded max 64 unit occurrences, no claim of complete natural language.

Direction: clear explicit standalone direction words, generic transfer alone
requires configured direction; mixed directions (including transfer+income),
contradiction with configured direction, explicit negative/failure/reversal
lexical markers or conflicting patterns block auto record. Existing user and
36 documented default patterns unchanged; explicit nonfinancial still respected,
unique financial configured direction accepted when body has no conflicting
direction/status. No inferred financial intent from amount alone. Ambiguous
recognized positive means mathematically proven positive nonbalance amount
AND recognized financial signal or configured financial rule; create only
PENDING opaque metadata, no ledger/candidate. All malformed/negative/no proven
positive or unknown/nonfinancial create no metadata; scan label acknowledges
unrecognized. Exact source/proof/authoritative recheck, prior linked identity,
tombstone and V4 semantics unchanged. No arbitrary amount override, no old UUID
attachment, no guessed rounding; unresolved review Record separately disabled,
explicit dismissal only or independent manual entry of exact representable amount.
Fresh corrected rule may allow exact candidate only if direction and amount
are now genuine unambiguous. No raw content/log/persistence.

Existing manual entry keypad produces integral input, amountText.toLongOrNull()
and >0; existing manual edit normalizeDigits preserves punctuation, toLongOrNull
and >0. Regression coverage only, no unrelated manual forms changed. Legacy pure
SmsParser tests still retained; no active auto parser call to parseBankSms or
parseSmsAmount. No existing ledger, schema, patterns, backup format, settings,
permission, key, user data or branch changes. Not release.

New pure tests cover exact Persian/Arabic grouping, valid decimals/rial exact,
boundary malformed/signed/space/negative/mixed separators/hidden characters,
overflow fractional remainder, multiple amounts, known labeled balance, mixed
directions/negation, configured conflict, all 36 existing default patterns,
manual positive integral validation. Actual isolated emulator provider with
26 synthetic rows covers valid/ambiguous/unrepresentable/unknown and real Room
atomic ledger/pending no wrong record, explicit fresh corrected synthetic rule,
dismiss no new ledger, repeat and V4 durable merge. Actual shared Compose dialog
checks nonrepresentable record disabled, no raw content displayed, explicit
dismiss confirmation. Test-only disposable aliases/DB/provider; no production
key, actual user SMS or protected Android broadcast/permission changes. All
prior tests and strict exact XML/API evidence gate retained.


R02 QA-only: R01 API35 SmsWorkflowUiTest attempt1 failed before tests on Gradle
compose plugin resolution (zero XML). Same-SHA attempt2 ran both methods; address
discovery passed, actual shared dialog timed out at line103 locating the first
pending row after opening (ComposeTimeoutException, no app crash/ANR evidence;
cause unproven). R02 adds exact underlying fixture pending readiness checks,
requires the actual dialog explanation, uses the same localized index label,
real scroll/click semantics with bounded readiness, and dumps actual Compose
roots/device hierarchy on timeout. No product file change, no skipped assertion,
no fake tap, no permissions/settings change. Full matrix rerun.
