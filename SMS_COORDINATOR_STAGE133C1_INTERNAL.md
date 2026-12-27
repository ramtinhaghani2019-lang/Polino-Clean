# Stage133C1 — isolated exact-source coordinator (not activated)

Baseline: accepted 133B R01 c97667033fd4ba61b4a67c4c70c3933d6b905fa3. No active receiver,
rescan, discovery, UI, preference, permission, manifest, migration or backup-format
changes. No production key access implementation, creation, deletion, reset or export.
Injected key access contract requires atomic create-if-absent and never replaces an
existing key. Only an explicitly authorized manual initialization on an empty
provenance table may invoke it; existence read and invocation are inside a primary
Room transaction. Live, review, apply never create; missing key plus ANY metadata
(including another namespace) fails closed. External KeyStore is not itself a
transactional Room resource; no claim of cross-resource atomic commit or recovery.
Future production implementation must enforce stable nonexportable alias, serialized
creation and no silent reset; user action and existing permission checked before use.

Exact provider source lookup uses bound `_id = ?` and strict projection, positive
requested ID, single matching row, nullable exact sent time, bounded typed content.
Missing is distinct from failure; no range/received-time fallback. Null cursor and
denied/malformed/error remain explicit unavailable. Existing address-only discovery
unchanged. Live envelope uses exact original sender across ordered fragments, exact
body and date_sent, requires complete unique provider selection then exact ID requery;
mixed/case-folded/trimmed sender, mismatch/partial/ambiguity unavailable. The older
pure normalization contract remains unused and unchanged for prior tests.

Scan uses bounded ordered pages and re-queries every source ID independently before
each transaction; a partial page itself cannot authorize writes. Per-transaction
atomic gate verifies authoritative data/proof; scan does not assert a global stable
provider snapshot or whole-scan atomicity. Counts report recorded/pending/handled/
nonfinancial/rejected plus explicit completion, bounded continuation or failure.
Prior safely committed rows retained on later errors; last fully processed row ID
returned. Soft monotonic deadline checked between operations, not a hard interruption
of a provider call; coroutine cancellation still propagates, future UI must refresh
from DB rather than falsely claim zero writes. No observed raw content stored/logged.
Pending review/apply reopen existing identity, fresh exact-ID query each time, compare
opaque proof and namespace; wrapper is one-use and delegates to Stage133B CAS review,
never old UUID attachment; missing/changed/denied blocks even dismissal.

Actual emulator-only test fixture extends same standalone read-only synthetic provider
with exact-ID validation, duplicate/wrong/missing/changed query, bounded large live
selection, later-page failure, nonfinancial rows. Three new actual methods each
API26/35: exact lookup and strict raw live envelope, two physical Room handles
concurrent explicit initialization/scan with disposable test-only AndroidKeyStore alias,
bounded scan counts/continuation/soft time and failure retention/nonfinancial no
metadata, exact review source requery including denied/missing/changed, no key
recreation with metadata, old ledger retained; all existing scenarios/gates maintained.
No user SMS or key, no release. C2 paired replacement of all old write/discovery paths
and review UI remains a separate reviewed stage.