# Changelog

## [v0.181.0] - 2026-12-08

- Add `@Size(max = 1000000)` to the `text` field of `TextStatsRequest` and `TextHtmlEntitiesRequest` (REQ-01).
- Add an early `MAX_TEXT_CHARS` guard to `TextService.stats` and `TextService.htmlEntities` so oversized payloads are rejected before tokenizing or allocating an output builder (REQ-02).
- Document the 1,000,000-character cap and the `400 VALIDATION_ERROR` outcome in both `@Operation` summaries and the README endpoint table (REQ-03).
- Add boundary coverage: 1,000,000 characters accepted, 1,000,001 rejected by both the DTO validator and the direct service call (REQ-04).

