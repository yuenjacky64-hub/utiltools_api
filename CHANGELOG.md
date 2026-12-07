# Changelog

## [v0.177.0] - 2026-12-07

- feat(text): add `POST /api/v1/utils/text/pad` — LEFT/RIGHT/CENTER alignment to a code-point width with a single-code-point `padCharacter` (default U+0020), 1,000,000-code-point input bound, pre-allocation result bound and unchanged-text short-circuit
- feat(audit): `OperationType.TEXT_PAD(true)`, `AuditedOperations.pad(...)` and a `TEXT_PAD` `replayInvoke` arm, so every padding call is journalled and replays deterministically
- docs: README endpoint row, text/pad guide section, replay list and test-count badge; design-spec route/DTO/contract rows
- test: 23 new pad tests (controller 8, request-validation 6, service 9); full suite 1319 tests green

