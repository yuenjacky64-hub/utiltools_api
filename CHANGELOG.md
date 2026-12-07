# Changelog

## [v0.159.0] - 2026-12-07

- `POST /api/v1/utils/text/lines` now requires `caseSensitive` and `POST /api/v1/utils/text/wrap` now requires `breakLongWords`: both DTO records carry `@NotNull`, so a null or absent flag answers `400 VALIDATION_ERROR` ("caseSensitive is required" / "breakLongWords is required") instead of silently defaulting to `false`; README contract rows, field tables and curl examples mark the flags required, and `TextControllerTest` gains two validation tests.

