# Changelog

## [v0.145.0] - 2026-12-06

- Add `POST /api/v1/utils/text/matches` returning bounded match text with half-open code-point spans (`matches`, `totalMatches`, `truncated`, `caseSensitive`).
- Reuse `BudgetedCharSequence` for a hard regex deadline: an exhausted budget answers `422 REGEX_TIMEOUT` with `details.timeoutMs`.
- Journal the call as `TEXT_REGEX_MATCHES` so `/api/v1/utils/audit/entries/{id}/replay` verifies it.
- Document the route in the README endpoint table and the Text utility guide (limit, truncation, code-point offsets, zero-width skipping).

