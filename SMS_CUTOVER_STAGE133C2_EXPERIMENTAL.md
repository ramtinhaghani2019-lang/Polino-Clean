# Stage133C2 — paired experimental application cutover

Baseline b525c4ca7e5b6b419229cbc1a564c5b8371f189b (accepted 133C1). No application
manifest, permission, setting/preference, main/phase2 branch, schema migration,
backup version, signing or release change. No device/user data or key accessed.
Production nonexportable AndroidKeyStore HmacSHA256 alias code only, stable
`polino.sms.identity.v1`, serialized open/create-if-absent, never replaces, deletes,
exports or resets. Actual creation is invoked only by coordinator's explicit
existing manual scan (or continuation) after the existing READ_SMS grant check,
and only when the provenance table is empty. Source unavailable, lost key with
any metadata, other namespace and errors remain explicit. No startup or receiver
key create. Cross-resource KeyStore/Room atomicity not claimed.

## Exact paired call-site audit
Compared all Kotlin source in the baseline's public Git archive. Old rescan
calls: FinanceDashboard 195/211, ManagementScreen 257/295, SmsReadingScreen 132.
Old body-reading discovery: ManagementScreen 246/277, SettingsScreen 150/168.
They share a single safe workflow per screen now, preserving existing explicit
permission callbacks and switches. Management's previously unreachable rescan
function is connected to its explicit button and shared review panel. All three
scan screens have explicit continuation and the shared bounded review dialog.
No automatic permission requests. The existing sender discovery list displays
transient address-only labels for user selection of configured account/rule sender;
no SMS body fetched. Complete/partial/failure distinct, failed results clear stale
labels. No observed raw sender/body persisted or logged. Displayed preview fields
are parsed amount, direction/account name, date, candidate count and blocked
reason; no raw sender/body, proof or provider ID displayed.

The old SMS receiver's per-PDU fuzzy UUID/first-substring/REPLACE insertion and
rescan's identical fallback removed together. Pure historical helpers retained
for prior regression/self-test examples only. Receiver retains existing opt-in,
whole ordered multipart exact source verification and existing READ_SMS check,
existing-only key lookup. Missing/partial/ambiguous/changed source means no write;
explicit manual rescan is recovery. No raw queue. Receiver uses an eight-second
soft coroutine timeout; blocking provider call not guaranteed hard-cancellable.
Receiver-only owned database handle closed. No direct ledger fallback: active
writes are only Stage133B atomic gate.

Each scan status reports recorded / pending / handled / nonfinancial / rejected
counts, explicit completion vs bounded/failure and last verified processed row.
Earlier committed rows never called empty success. Continue explicit; no hidden
cursor setting. Refresh ledger following result/explicit review; navigating away
cancels the UI task and reloads current stored data on return. No whole-inbox
snapshot/transaction guarantee. Pending list bounded to first100; it is metadata
only. Read fresh exact provider source before preview and again before explicit
confirm; one-use wrapper and CAS. Unavailable/changed source blocks even dismissal.
Review never attaches old UUID. Dismissal creates/deletes no ledger. No silent
source inference or cross-device proof.

## Test and acceptance boundaries
Full existing API26/35 evidence gate maintained. New actual Compose shared review
dialog controls use same production shared component and real workflow with
injected isolated fixture provider, disposable Room file and test-only alias;
no actual Android permission changes or protected SMS broadcast even emulator.
Actual separate confirmation, no write before confirm, stale/changed and denied
apply, explicit dismissal with no ledger, continuation with committed counts,
old ledger intact; address-only discovery partial/denied no ledger/metadata/
configuration mutation. Prior real C1 coordinator tests exercise ordered exact
live envelope and no key recreation; the protected Android system delivery and
production key initialization on a real phone are **not tested**, not claimed.
No release, no user-data migration, no actual production key generation in CI.
