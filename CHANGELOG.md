# Changelog

## [v0.161.0] - 2026-12-07

- `GET /api/v1/utils/crypto/uuid/inspect` now reports `unixTimestampMillis` for UUIDv1 and UUIDv6, reconstructed from the 60-bit Gregorian 100 ns timestamp and converted with `Math.floorDiv`; UUIDv7 keeps its 48-bit millisecond prefix and v8 stays vendor-specific (null).
- Controller `@Operation` text and the README `uuid/inspect` row now name versions 1, 6 and 7.
- New service and MockMvc coverage pins v1 `f81d4fae-7dec-11d0-a765-00a0c91e6bf6` → 854991792216, v6 `1EC9414C-232A-6B00-B3C8-9F6BDECED846` → 1645557742000, v4/v8 null, the 0-15 version sweep and the pre-epoch `floorDiv` vectors.

