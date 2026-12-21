# Category 9 Device Scorecards

This directory is the publication location for **per-device-class Category 9 Phase 5 scorecards**.

**Current state:** headless Phase 5 tooling only. This folder contains no scorecard files and the
device gates remain unrun. Legacy `device_evidence/20261212-*` captures predate the Phase 1–4 fixes
and lack the P5.0 contract fields; they are **historical evidence and must never be published or
scored here**.

## Generating a scorecard

```bash
python tools/category9_scorecard.py \
  --bundle device_evidence/<bundle-dir> \
  --out device_evidence/<bundle-dir> \
  [--baseline <prior-scorecard.json>]
```

The evaluator is host-only (no `adb`). It writes `scorecard.json` and `scorecard.md`. A bundle
comes from `tools/run_phase5_matrix.py`; a single scenario directory can produce a partial
scorecard but is not publishable.

Each published scorecard must carry:

- **Device key:** `device_class` (`entry` | `mid` | `flagship`), model, fingerprint prefix.
- **Build identity:** APK SHA-256, APK mtime, git commit when recorded.
- **Date** and the input bundle path.
- **Conditions block:** pinned values from meta; any missing/varying condition or recorded
  precondition violation is flagged and never silently corrected.
- **Run matrix:** expected, present, completed, not-run scenarios and any failed step.
- **Gate table:** every gate ID with `PASS | FAIL | NOT RUN | BLOCKED`, measured value vs
  criterion, evidence reference and reason.
- **Limitations:** report-window frame source, limited scene control, partial named-target RT
  accounting, 10-minute soak window (not 45–50 min drift), uncalibrated thresholds, Category 8
  device-verification dependency and the §10.4 cautions.
- **Unresolved bugs and gaps** block (BUG-01–06, BUG-07/08 recorded as no repository record,
  BUG-09 with its 4 known `Category9Bug09CameraTransformUnitTest` failures retained unmasked,
  deferred S2-1/P98/P4.6b/RT accounting and blocked prerequisites), tracked without fixes.
- **Hardware validation prerequisites** block (satisfied/outstanding and affected gate statuses).

## Publication contract

1. **One scorecard per device key** (device class + model + fingerprint prefix):
   `docs/device_scorecards/<device_class>-<model-slug>-<fingerprint-prefix>.json` and `.md`.
2. Publish only from a **scoreable, complete matrix bundle** (`scoreable == true`;
   `run_matrix.completed == expected`; `unscored_reasons == []`). An `UNSCORED` or partial run is a
   diagnostic artefact, not a published scorecard.
3. **Three classes, not one:** a release claim must publish `entry`, `mid` and `flagship`
   scorecards together, each from its own non-interleaved device session. Publishing a single class
   in isolation is not a cross-device claim.
4. **No legacy promotion:** never copy or relabel the 2026-12-12 evidence into this directory.
5. **Status honesty:** `NOT RUN` and `BLOCKED` are never converted to `PASS`. `C9-PENDING-BUFFER`
   and `C9-INSTR-OVERHEAD` remain `BLOCKED` until their prerequisites exist; `C9-AA-SHED` requires
   the Category 8 device-verification prerequisite to be recorded as satisfied.
6. **Regression gate:** publish against the device key's prior baseline with `--baseline`; a
   PASS→non-PASS or >10% frame-metric regression makes the scorecard exit non-zero and the run
   fails.
7. **Tracked bugs stay listed:** the unresolved-bugs block is part of the published record; Phase 5
   does not fix or remove those entries.
