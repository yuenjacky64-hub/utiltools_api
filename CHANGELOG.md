# Changelog

## [v0.182.0] - 2026-12-08

- Add `POST /api/v1/utils/json/summary` reporting root type, max nesting depth (root = 1), total node count, per-node-type counts, leaf count and distinct object-key count for one JSON document.
- Refuse malformed JSON, nesting deeper than 64 levels and documents over 100,000 nodes with `400 BAD_REQUEST`.
- Journal the call as the new `JSON_SUMMARY` operation and replay it through `AuditedOperations` so a stored result is re-verified by re-running the traversal.

