# Changelog

## [v0.166.0] - 2026-12-07

- Add `POST /api/v1/utils/json/escape` — turn arbitrary text into a complete quoted JSON string literal (`escaped`, `length`), journalled as deterministic `JSON_ESCAPE`.
- Add `POST /api/v1/utils/json/unescape` — decode exactly one JSON string token back into the original text, rejecting non-string values, malformed escapes and trailing tokens with 400 `BAD_REQUEST`, journalled as deterministic `JSON_UNESCAPE`.
- Both routes replay through `AuditReplayService` as `VERIFIED` without appending a journal entry; README endpoint table and capability summary updated.

