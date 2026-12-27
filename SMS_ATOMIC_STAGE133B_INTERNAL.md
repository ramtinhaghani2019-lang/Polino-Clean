# Stage 133B — internal atomic SMS ingestion gate (not activated)

Baseline: accepted Stage133A R03 c61dbb00a4a189e8739a6f1e80d600dd896cb3b2.

## Scope
No production caller, runtime SMS receiver/rescan/discovery/UI, preference, permission,
key creation, schema migration or backup format change. V24 metadata DAO adds an exact
PENDING compare-and-set statement; no extra table, column or persistent raw message/sender.
Existing Stage130 assessment shares its financial evidence routine with the gate.
No new metadata for ordinary/unknown/unparseable or explicitly nonfinancial messages.
A conflicting rule is only reviewable as financial if a matching configured financial
rule and positive amount exist; recognized positive route/category/history ambiguity
creates only PENDING metadata. No automatic dismissal or guessed history link.

The signer is supplied by a trusted future caller, not loaded/created in the gate.
This recomputes exact HMAC of the presented provider observation, including its namespace,
ID, timestamps and unnormalized sender/body. This is not a provider re-query or
cross-device identity proof. Stage133C must validate the current provider observation
and local key lifecycle before calling this gate, and cut over all old write/discovery
paths together. An old imported tombstone cannot prove equivalence of a new source in
another namespace; historical active ledger rows are reviewed, never attached or
silently deduplicated.

Every call re-reads raw Room data inside its transaction; no seed/fallback/default
replacement. Existing exact handled metadata stays handled after edit/delete.
New transaction uses existing generic bank title, exact positive parsed amount, date/account
and existing shared other category, empty note/store. Existing ABORT ledger insert and
ABORT metadata insert in same Room transaction. Category absent -> pending; no seeded
category. A failed operation never intentionally commits either half. Explicit pending
review uses a fresh verified same source, evaluates current rules/routes/accounts/category
and matching historical rows after excluding *only* its exact verified pending row.
Plan is instance-bound and single use; raw observed content not retained. Relevant
baseline/decision/history changes require a new review. Separate recording is possible
only with a positive unique current candidate, no old UUID attachment; metadata-only
dismissal explicit. Exact CAS status+all source fields+null linked ID, affected one row
required; zero affected throws and rolls back an earlier ledger insert. No claims of
global identity, live UI activation, final release or verification of actual user data.

Actual test scope: isolated disposable emulator DBs, synthetic provider, test-only
unique AndroidKeyStore fixture aliases destroyed on exit. Physical concurrent exact
provider source across two Room instances, distinct identical payload/time IDs, nullable
sent, edit/delete tombstone, V4 encode/decode and actual target DB merge; history/route/
proof/stale and duplicate reviews, other namespace, no nonfinancial metadata, explicit
dismissal, conflicting rules; deterministic SQLite late insert failure, ledger collision,
CAS ABORT and CAS zero-row rollback, unrelated row retention. Strict Android evidence
gate extended to the exact three methods on both API26 and API35. No user key or SMS.
