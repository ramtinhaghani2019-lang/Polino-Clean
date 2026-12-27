# Stage 127 — internal V3 safe merge contract

V3 is still **not offered by the live app UI, import gate, manual export, or daily autosave**. This milestone implements reviewed merge scopes and real Room tests; a subsequent stage must pair actual V3 output and import screens with these scopes before enabling them.

## Review and apply

* Primary review uses an internally consistent snapshot of all 15 tables, validates the incoming V3 primary section through the strict codec, and builds per-table counts of new, identical and retained rows.
* An existing identical typed row (same key and all fields) is a no-op. An incoming key absent from current data is eligible for insert. A differing existing row, duplicate identity, malformed input or invalid merged reference rejects **the entire primary review**. Unrelated current rows are retained.
* Neither preview mutates its database nor seeds defaults. A plan is bound to the reviewed Room instance, defensively copies source and baseline rows, and can be consumed only once.
* Primary apply re-reads the exact authoritative baseline inside one Room transaction. Any changed row rejects the stale plan. It recalculates the proposal under the transaction and inserts only reviewed new rows through dedicated `OnConflictStrategy.ABORT` DAOs. A failed insert rolls back all primary inserts. No update, replace, delete, payment, settlement or SMS processing action is called.
* Account and category references are checked against the merged set. Category parents must exist, be roots, have matching type flags and not be self/nested parents. Goal category is a free-form label, not a financial-category FK. SMS sender links are checked for matching-logic ambiguity (trim/lowercase and overlapping substrings across accounts); stored strings are not rewritten. Oversized routing sets are rejected for review. Invalid historical links are not silently normalized.
* Both primary and budget plans reject stale or already-consumed requests. A write failure is reported as an unconfirmed scope, requiring a fresh authoritative review.

## Separate budget scope

Budget preview and commit are deliberately separate from primary commit. Review it after the primary scope is committed or explicitly skipped. Its baseline includes budgets and the actual category list. Budget apply holds the primary database transaction read-only for a stable category reference check while its **independent** budget transaction re-reads the budgets and inserts only missing values using ABORT. There are no primary writes during the budget scope. This is not a cross-database atomic restore: primary may already have committed even if budget fails or is not attempted. The progress model explicitly reports partial versus complete; budget retry requires a new reviewed plan and never replays primary.

On cancellation or an unconfirmed result, the UI must obtain a fresh authoritative review before retrying (do not assume a scope did or did not commit). If the budget transaction returns successfully but finalizing the primary read lock later fails, its result records the known budget commit with a warning rather than reporting a rollback. A future UI must display scope-specific counts, blockers and warnings and not advertise a complete restore until both scope results confirm success without warning.

## Verification

Android API26/API35 fixtures use new isolated Room files only. They exercise all 15 primary tables and the separate budget table, concurrent/stale and reused plans, exact-match no-op, conflict/reference/hierarchy/SMS routing rejection, retained unrelated data, SQLite-trigger late failure and rollback, historical debt/cheque/installment statuses without ledger side effects, and separate budget failure/review/retry. Prior Stage123–126 tests including actual payment/backup UI and V3 codec/schema/roundtrip remain in CI. Current V1/V2 exporter/importer and daily V2 backup policy/settings remain unchanged.
