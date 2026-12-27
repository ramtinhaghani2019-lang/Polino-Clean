# Polino internal backup V3 contract — stage 126

This is a codec and snapshot contract only, not a released backup format. The existing user-facing V1/V2 import, V2 export and daily backup remain unchanged. V3 must not be written, shared, imported or offered in the application until a reviewed safe merge/restore coordinator is implemented.

## Structure and coverage

A flat UTF-8 JSON array begins with an exact header containing integer `backupVersion: 3` and a mandatory row count for each table, including zero. The decoder verifies the header schema, total and per-table counts, exact row field sets, stable primary keys, duplicate identities and numeric ranges. Rows carry a `type` tag; for assets the persisted `type` field is encoded as `assetType`. Required nullable fields are present as JSON null when absent; empty strings are distinct. Decoder does not normalize or replace account/category references from old records. Reference resolution and conflict review belong to the future merge stage.

| Primary database table | Fields carried (same semantics as Room) |
| --- | --- |
| transactions | id, title, amount, income, category, dateMillis, accountId, note, store |
| accounts | id, name, bankName |
| categories | name, isIncome, isInvestment, parentId, iconKey, colorArgb |
| recurring | id, title, amount, income, category, accountId, dayOfMonth, startYearMonth, lastAppliedYearMonth, active |
| goals | id, name, target, accountId, savedAmount, dueMillis, priority, category, note |
| installments | id, title, totalAmount, monthCount, paidCount, bankName, installmentAmount, startMillis, accountId |
| debts | id, personName, amount, isReceivable, settled, accountId, dueMillis |
| tasks | id, title, dueMillis, done |
| events | id, title, dateMillis, note |
| assets | id, name, assetType (Room type), unit, quantity, buyPrice, currentPrice, accountId, note |
| sms_patterns | id, sender, keywords, isFinancial, isIncome |
| cheque_reminders | id, title, amount, dueMillis, settled, note |
| account_sms_senders | accountId, sender |
| plans | id, title, note, dueMillis, done |
| notes | id, title, body, createdMillis, updatedMillis |

The separate budget database table `budgets` carries yearMonth, category and limitAmount.

V3 accepts finite JSON decimal numbers only in asset quantity and price fields, rejects nonfinite/underflowing values, invalid ranges, and overflowing asset values/portfolio totals. Integer fields remain exact and range checked. Encode refuses to return a document unless strict decode recovers the identical typed snapshot.

## Consistency and future restore

The primary database is read in one Room transaction, without repository methods that seed defaults, migrate, pay, settle, or otherwise mutate rows. Budgets are read in their own independent transaction. These sequential snapshots are NOT a cross-database atomic snapshot. In this stage, only controlled fixture code uses these functions; there is no production V3 export or restore path.

A future restore must preserve identities, explicitly review unresolved historical references and conflicts, never trigger settlement/payment actions or regenerate ledger rows, and handle each database's atomic section and cross-database recovery/journal separately. No production acceptance is established by the internal test-only round trip.

## Verification

The Android instrumentation fixture compares the actual SQLite table and column inventory against this contract, seeds all tables in isolated synthetic source files, snapshots, encodes, decodes, writes exact raw rows only to a newly created empty test database and reopens it to verify every row and ledger status. Existing V1/V2 and prior financial/UI regression suites remain part of CI.
