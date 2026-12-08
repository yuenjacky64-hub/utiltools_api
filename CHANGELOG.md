# Changelog

## [v0.178.0] - 2026-12-08

- `POST /api/v1/utils/datetime/parse` parses a real-world date-time string with a caller-supplied `java.time` pattern in an IANA timezone (UTC default). Date-time and date-only patterns are accepted (date-only resolves at midnight); time-only or offset/zone-bearing patterns are rejected with 400 `BAD_REQUEST` so the request `timeZone` stays authoritative. Malformed patterns, unparseable input and unknown zones map to 400 `BAD_REQUEST`; blank or oversized fields stay 400 `VALIDATION_ERROR`. Journalled as `DATETIME_PARSE` and replayable; documented in the README endpoint table.

