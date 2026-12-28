# Stage 137A R00 — regression evidence only

Parent accepted experimental checkpoint: `d36bbae97e07f6f5ba066b0d483ef911bf85a96c`. This commit deliberately does not change application sources. Exact UI code previously assigns an implicit "main" account; a tap creates a different random transaction id and launches an unguarded REPLACE write. The regression uses actual MainActivity navigation, a disposable emulator with synthetic accounts/category, direct independent Room deletion after review, and two actual accessibility OnClick events before recomposition. It keeps all existing 42 strict Android jobs and adds two API-scoped jobs using exact method-name gating; no production data, account/settings changes, or release.

A red test is not a successful gate. Inspect actual XML and synthetic stage markers before product changes. The test accumulates observed failures only to measure all four cases; it must ultimately fail if any incorrect ledger write is observed.
