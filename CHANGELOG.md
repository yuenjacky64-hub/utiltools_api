# Changelog

## [v0.189.0] - 2026-12-08

- `POST /api/v1/utils/json/from-csv` gains optional `headerMapping` renaming (unknown key / blank value / collision rejected with 400).
- `JsonFromCsvResponse` now reports `sizeBytes` (UTF-8 byte length of `resultJson`).
- RFC 4180 quoting/escaping, duplicate-header and malformed-CSV rejection, and `fromCsv(toCsv(x))` round-trip locked by 165 tests (JsonServiceTest 104, JsonControllerTest 61).
- README route rows and request/response examples for `/json/to-csv` and `/json/from-csv`.

