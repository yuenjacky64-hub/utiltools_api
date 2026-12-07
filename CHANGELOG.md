# Changelog

## [v0.158.0] - 2026-12-07

- Rewrite `docs/superpowers/specs/2026-10-31-utiltools-api-design.md` §3 package tree to list all 13 shipped package directories plus the root application file (was 5 packages).
- Add §4.3 contract table: exactly one row per shipped route (80) with real handler, mapping annotation and request/response DTO payload types (113).
- Add §4.4 `OperationType` catalogue: all 48 constants with determinism flags (REQ-03).
- Add `tools/check_design_spec.sh`: read-only, fail-closed spec↔code gate with package/route/DTO/operation/count modes plus a 16-fixture self-test that runs in 32 s against a 120 s budget.
- Refresh the GAP-04 `- output:` tail in the 2026-11-07 implementation plan so its own evidence command reproduces it.
