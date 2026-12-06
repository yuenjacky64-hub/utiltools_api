# Changelog

## [v0.155.0] - 2026-12-06

### Added
- `POST /api/v1/utils/text/lines` applies one line-oriented operation (`TRIM`, `REMOVE_EMPTY`, `DEDUPE`, `SORT_ASC`, `SORT_DESC`) to a text block, normalising CRLF/CR to LF and preserving a trailing empty line.
- `TextLinesRequest` / `TextLinesResponse` DTOs: 1,000,000-code-point `text` bound, case-sensitive operation token, optional `caseSensitive` (default `false`) driving a `Locale.ROOT` lower-case fold for `DEDUPE`/`SORT_*`.
- Response reports `operation`, `result`, `inputLineCount`, `outputLineCount`, `removedEmptyLines`, `removedDuplicates`, `changed` and code-point `length`; a result over 1,000,000 characters answers `400 BAD_REQUEST` before allocation.
- New deterministic `OperationType.TEXT_LINES` journalled through `AuditedOperations.lines` and wired into `replayInvoke`, so a stored request replays `VERIFIED` without appending a second entry.
- `TextServiceTest` / `TextControllerTest` extended (164 tests in the two classes) and the README endpoint table, curl guide and journal prose updated.

