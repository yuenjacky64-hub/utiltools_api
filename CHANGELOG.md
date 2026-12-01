# Changelog

## [v0.142.0] - 2026-12-01

- `TextTruncateRequest`: replace the `@Size` bounds on `text` (1000000) and `ellipsis` (16) with null-safe `@AssertTrue` derived properties that count Unicode code points, matching the documented contract and `TextDiffRequest`; 500001 emoji (1000002 UTF-16 units) is now accepted and 1000001 code points is refused with `text must be at most 1000000 code points`.

