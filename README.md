# 🛠️ Util Tools REST API Server

[![Java](https://img.shields.io/badge/Java-21%20LTS-orange.svg?logo=openjdk)](https://openjdk.org/projects/jdk/21/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4%20(3.4.2)-brightgreen.svg?logo=springboot)](https://spring.io/projects/spring-boot)
[![Build & Tests](https://img.shields.io/badge/Tests-1973%20Passed%20(100%25)-success.svg)](https://junit.org/junit5/)
[![OpenAPI](https://img.shields.io/badge/OpenAPI-3.0%20%2F%20Swagger%20UI-blue.svg?logo=swagger)](http://localhost:8080/swagger-ui/index.html)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

A high-performance, lightweight, developer-focused utility REST API server built from scratch with **Java 21** and **Spring Boot 4**.

It packs the **3 most useful daily developer utility tools** into clean, predictable, production-grade HTTP APIs with interactive Swagger/OpenAPI 3 documentation, unified response envelopes, and comprehensive automated test coverage.

---

## 📑 Table of Contents

- [The 3 Core Utility Tools](#-the-3-core-utility-tools)
- [Architecture & Tech Stack](#-architecture--tech-stack)
- [Project Directory Structure](#-project-directory-structure)
- [API Endpoints Reference](#-api-endpoints-reference)
- [Detailed Endpoint Guides & Examples](#-detailed-endpoint-guides--examples)
  - [1. DateTime & Timezone Utility](#1-datetime--timezone-utility)
  - [2. Cryptography & Encoding Utility](#2-cryptography--encoding-utility)
  - [3. JSON & Data Processor Utility](#3-json--data-processor-utility)
  - [4. Text Transformation & Statistics Utility](#4-text-transformation--statistics-utility)
  - [5. Batch Hash Jobs (async)](#5-batch-hash-jobs-async)
  - [6. Contact Submissions (async)](#6-contact-submissions-async)
- [Rate Limiting](#-rate-limiting)
- [Maintenance Scheduler](#-maintenance-scheduler)
- [Circuit Breaker & Resilience (operator)](#-circuit-breaker--resilience-operator)
- [Operation Journal & Replay Verification](#-operation-journal--replay-verification)
- [Unified Response & Error Handling](#-unified-response--error-handling)
- [Interactive API Documentation (Swagger UI)](#-interactive-api-documentation-swagger-ui)
- [Quick Start Guide](#-quick-start-guide)
  - [Prerequisites](#prerequisites)
  - [Run with Maven Wrapper](#run-with-maven-wrapper)
  - [Run with Packaged JAR](#run-with-packaged-jar)
  - [Run with Docker](#run-with-docker)
- [Automated Testing](#-automated-testing)
- [Configuration Check (`python3 cli.py check`)](#-configuration-check-python3-clipy-check)
- [Maintainer Status (`python3 cli.py status [--json]`)](#-maintainer-status-python3-clipy-status---json)

---

## 🎯 The 3 Core Utility Tools

| Tool | Base Path | Core Capabilities |
| :--- | :--- | :--- |
| **🕒 DateTime & Timezone** | `/api/v1/utils/datetime` | Epoch seconds/millis ⇄ ISO-8601 conversion, IANA timezone shifts, DST-aware duration shift, duration shift with month-end clamping, duration diff calculation, interval overlap detection, cron next-run planning, custom-pattern parsing, current global time |
| **🔐 Crypto & Encoding** | `/api/v1/utils/crypto` | SHA-224, SHA-256, SHA-384, SHA-512, SHA-512/224, SHA-512/256, SHA3-256, SHA3-384, SHA3-512, MD5, SHA-1 digests, HMAC keyed signatures, fast non-cryptographic `CRC32` / `CRC32C` / `ADLER32` checksums (hex + unsigned decimal), Base64 & URL-safe Base64 encode/decode, RFC 4648 Base32, Bitcoin-alphabet Base58, RFC 1924 Base85 (85-character alphabet, `ceil(5n/4)` output, `'u'`-padded final group rounded to the nearest `256^r` boundary on decode) and RFC 4648 hexadecimal encode/decode, deterministic URL percent-encode/decode (`COMPONENT`, `PATH`, `FORM` modes), decode-only compact JWT inspection, constant-time HMAC signature verification (`/api/v1/utils/crypto/hmac/verify`), UUID v4 random batch generation, RFC 4122 UUID v1 / RFC 9562 UUID v6 time-based generation with a random per-service multicast node and time-ordered RFC 9562 UUID v7 / UUID v8 generation (`version=V1|V4|V6|V7|V8`), RFC 6238 TOTP and PBKDF2 key derivation, and AES-GCM authenticated encryption/decryption (`/aes/encrypt`, `/aes/decrypt` — `AES/GCM/NoPadding`, server-generated 12-byte IV, 128-bit tag, `AES-128-GCM`/`AES-192-GCM`/`AES-256-GCM` keys, `keyBase64` and `plaintext` redacted in the journal, non-replayable); `hash` `content` and `secretKey` are capped at 8192 characters |
| **📄 JSON Data Processor** | `/api/v1/utils/json` | JSON formatting/pretty-printing, minification, syntax validation with line/column error diagnostics, JSONPath query evaluation, atomic RFC 6902-style patch with rollback audit, and NDJSON / JSON Lines conversion (array <-> line-delimited records) |
| **🔤 Text Transformation** | `/api/v1/utils/text` | Deterministic case/format conversion (`UPPER`, `LOWER`, `TITLE`, `CAMEL`, `SNAKE`, `KEBAB`, `SLUG`, `SENTENCE_CASE`, `REVERSE`, `TOGGLE_CASE`), Unicode normalization (`NFC`, `NFD`, `NFKC`, `NFKD`), code-point accurate text statistics (characters, words, lines, sentences), bounded literal/regex find-and-replace, code-point padding/alignment, HTML entity encode/decode, deterministic word-frequency counting, and bounded Levenshtein similarity comparison (edit distance, normalized `similarity`, identical-input detection) with an optional `tokenizer` scheme (`letter` — the default letter/digit run tokenizer — `digit`, `alphanum`, `whitespace` or a custom `regex` `pattern`) |

---

## 🏗 Architecture & Tech Stack

```mermaid
flowchart TD
    Client["Client / Microservice / Webhook"] -->|HTTP / JSON| Controller["REST Controllers (@RestController)"]
    Controller --> Filter["Validation (@Valid) & GlobalExceptionHandler"]
    Controller --> DTO["Request / Response Records"]
    Controller --> Service["Service Layer (DateTime, Crypto, Json)"]
    Service --> Engines["Engines: java.time, MessageDigest/Mac, Jackson, Jayway JsonPath"]
    Service --> Response["Unified ApiResponse&lt;T&gt; Envelope"]
```

- **Language**: **Java 21 LTS** (Records, Pattern Matching, Modern `java.time`, Modern Stream APIs, `HexFormat`)
- **Framework**: **Spring Boot 4** (`spring-boot-starter-web`, `spring-boot-starter-validation`)
- **JSON Processing**: Jackson (`ObjectMapper`) & Jayway `json-path`
- **Documentation**: OpenAPI 3.0 & Swagger UI (`springdoc-openapi-starter-webmvc-ui`)
- **Testing**: JUnit 5, MockMvc, AssertJ (100% test pass rate across 1973 unit and integration tests)

---

## 📂 Project Directory Structure

```text
utiltools_api/
├── pom.xml                                    # Maven dependencies & build config
├── mvnw / mvnw.cmd                            # Embedded Maven Wrapper
├── Dockerfile                                 # Multi-stage production container build
├── docs/
│   └── superpowers/
│       ├── specs/                             # Design specification
│       └── plans/                             # TDD Implementation plan
└── src/
    ├── main/
    │   ├── java/com/example/utiltools/
    │   │   ├── UtiltoolsApiApplication.java   # Spring Boot Application entrypoint
    │   │   ├── common/                        # Shared infrastructure
    │   │   │   ├── ApiResponse.java           # Unified JSON envelope
    │   │   │   ├── ErrorResponse.java         # Standard error model
    │   │   │   ├── GlobalExceptionHandler.java# Centralized exception handling
    │   │   │   ├── RequestBodyLimitProperties.java# utiltools.http.max-request-body-bytes
    │   │   │   ├── RequestBodyLimitFilter.java# Servlet filter -> 413 PAYLOAD_TOO_LARGE
    │   │   │   └── RequestBodyLimitConfig.java# FilterRegistrationBean (after bulkhead)
    │   │   ├── config/
    │   │   │   └── OpenApiConfig.java         # Swagger UI & OpenAPI 3 metadata
    │   │   ├── datetime/                      # Tool 1: DateTime & Timezone
    │   │   │   ├── controller/DateTimeController.java
    │   │   │   ├── service/DateTimeService.java
    │   │   │   └── dto/
    │   │   ├── crypto/                        # Tool 2: Cryptography & Encoding
    │   │   │   ├── controller/CryptoController.java
    │   │   │   ├── service/CryptoService.java
    │   │   │   └── dto/
    │   │   ├── json/                          # Tool 3: JSON Data Processor
    │   │   │   ├── controller/JsonController.java
    │   │   │   ├── service/JsonService.java
    │   │   │   ├── exception/JsonPatchRollbackException.java
    │   │   │   └── dto/
    │   │   └── ratelimit/                     # Cross-cutting request budget
    │   │       ├── RateLimitProperties.java   # utiltools.ratelimit.* bindings
    │   │       ├── RateLimitCostProperties.java# utiltools.ratelimit.costs.* bindings
    │   │       ├── RouteCostResolver.java     # method + URI -> weighted cost
    │   │       ├── SlidingWindowRateLimiter.java# Clock-driven, thread-safe limiter
    │   │       ├── RateLimitFilter.java       # Servlet filter -> 429 RATE_LIMITED
    │   │       └── RateLimitConfig.java       # FilterRegistrationBean + scheduler
    │   └── resources/
    │       └── application.properties         # Server & Swagger configuration
    └── test/java/com/example/utiltools/
        ├── UtiltoolsApiApplicationTests.java
        ├── common/
        │   ├── GlobalExceptionHandlerTest.java
        │   ├── RequestBodyLimitFilterTest.java
        │   ├── RequestBodyLimitConfigTest.java
        │   ├── RequestBodyLimitBulkheadChainTest.java
        │   └── RequestBodyLimitSideEffectTest.java
        ├── datetime/
        │   ├── DateTimeControllerTest.java
        │   └── DateTimeServiceTest.java
        ├── crypto/
        │   ├── CryptoControllerTest.java
        │   └── CryptoServiceTest.java
        ├── json/
        │   ├── JsonControllerTest.java
        │   └── JsonServiceTest.java
        └── ratelimit/
            ├── SlidingWindowRateLimiterTest.java
            ├── RateLimitFilterTest.java
            └── RateLimitConfigTest.java
```

---

## ⚡ API Endpoints Reference

| Method | Endpoint | Description |
| :--- | :--- | :--- |
| `POST` | `/api/v1/utils/datetime/convert` | Convert epoch timestamp or ISO string to target timezone & pattern (caps: input 256, targetTimeZone 64, customPattern 128, inputFormat 32 chars; over-limit returns 400 VALIDATION_ERROR before journaling) |
| `POST` | `/api/v1/utils/datetime/diff` | Calculate duration & difference between two datetime points (caps: start 256, end 256 chars; over-limit returns 400 VALIDATION_ERROR before journaling) |
| `POST` | `/api/v1/utils/datetime/shift` | Add or subtract a duration in a target IANA timezone (DST- and month-end-aware) (caps: input 256, targetTimeZone 64, customPattern 128 chars; over-limit returns 400 VALIDATION_ERROR before journaling) |
| `POST` | `/api/v1/utils/datetime/duration` | Parse an ISO-8601 duration into components and total seconds, or format signed seconds/nanos back to canonical ISO-8601 text (caps: input 64 chars; over-limit returns 400 VALIDATION_ERROR before journaling) |
| `POST` | `/api/v1/utils/datetime/business-days` | Add or subtract a signed number of business days in a target IANA timezone, skipping weekends and an optional ISO `yyyy-MM-dd` holiday list (DST wall-clock preserving) (caps: input 256, targetTimeZone 64, customPattern 128 chars, holidays max 366 entries; over-limit returns 400 VALIDATION_ERROR before journaling) |
| `POST` | `/api/v1/utils/datetime/business-days/between` | Count `calendarDays`, `businessDays`, `weekendDays` and `holidayDays` over a `startDate`..`endDate` ISO range (`inclusive` defaults to `true`) using the `/datetime/business-days` rules — Saturdays and Sundays are weekends, and a holiday counts only when it falls on a weekday, so a weekend holiday is never double-counted; `businessDays = calendarDays - weekendDays - holidayDays`, holidays are deduped (max 366), the span is bounded at 40,000 days and a reversed range, malformed date or blank holiday entry is a `400 BAD_REQUEST`; journalled as `DATETIME_BUSINESS_DAYS_BETWEEN` |
| `POST` | `/api/v1/utils/datetime/range` | Enumerate a bounded, ordered list of `yyyy-MM-dd` dates between two dates with a `DAYS`/`WEEKS`/`MONTHS`/`YEARS` unit, positive `step` (1–1000) and inclusive/exclusive end (max 1000 points) |
| `POST` | `/api/v1/utils/datetime/overlap` | Report whether two half-open intervals `[startA, endA)` and `[startB, endB)` overlap and by how much: `overlap`, UTC `overlapStart`/`overlapEnd` (null when disjoint) and `overlapMillis` (0 when disjoint); bounds use the same auto-detect grammar as `diff` (caps: startA 256, endA 256, startB 256, endB 256 chars; over-limit returns 400 VALIDATION_ERROR before journaling) |
| `POST` | `/api/v1/utils/datetime/cron/next` | Expand a cron expression (5-field, 6-field with seconds, or a Spring `@` macro such as `@daily`) into exactly `count` (1–100, default 5) occurrences strictly after `from` in the requested IANA `timeZone` (default UTC); each run carries its UTC ISO instant, ISO-offset local date-time and `epochMillis`, ordered and DST-aware (caps: expression 128, from 256, timeZone 64 chars; over-limit returns 400 VALIDATION_ERROR before journaling, count stays 1–100) |
| `POST` | `/api/v1/utils/datetime/parse` | Parse an `input` date-time string with a caller-supplied `pattern` (`java.time` syntax, SMART resolver) in the requested IANA `timeZone` (default UTC); date-time and date-only patterns are accepted and a date-only pattern resolves at midnight, while time-only or offset/zone-bearing patterns are a `400 BAD_REQUEST` so `timeZone` stays authoritative. Returns `epochMillis`, `epochSeconds`, `isoUtc`, `timeZone`, ISO offset `localDateTime` (sub-second digits carried by the pattern are preserved) and `offset` (`+HH:MM`); journalled as `DATETIME_PARSE` (caps: input 256, pattern 128, timeZone 64 chars; over-limit returns 400 VALIDATION_ERROR before journaling) |
| `GET` | `/api/v1/utils/datetime/current` | Fetch current time in UTC and target timezone |
| `GET` | `/api/v1/utils/datetime/timezones` | List IANA timezones with current UTC offsets, optionally filtered by `prefix` |
| `GET` | `/api/v1/utils/datetime/week` | Resolve a yyyy-MM-dd date to ISO week-year, week, day of week, day of year and weekend flag (2024-12-30 is 2025-W01); read-only, not journalled |
| `GET` | `/api/v1/utils/datetime/week-date` | Resolve an ISO week (`year`, `week`, optional `day` = MONDAY..SUNDAY case-insensitive or 1..7, default MONDAY) back to its calendar date via `WeekFields.ISO`; rejects weeks that do not exist in that ISO week-year (e.g. 2021-W53). Read-only: not journalled |
| `GET` | `/api/v1/utils/datetime/leap-year` | Resolve a year (1..9999) to `leapYear`, `daysInYear` and `daysInFebruary` using `java.time.Year`, so Gregorian century rules apply (2000 is leap, 1900 is not); a missing or out-of-range `year` is a `400 BAD_REQUEST`. Read-only: not journalled |
| `POST` | `/api/v1/utils/crypto/hash` | Compute cryptographic digest (SHA-224, SHA-256, SHA-384, SHA-512, SHA-512/224, SHA-512/256, SHA3-256, SHA3-384, SHA3-512, MD5, SHA-1) or HMAC (content and secretKey capped at 8192 characters) |
| `POST` | `/api/v1/utils/crypto/base64` | Encode or decode standard / URL-safe Base64 strings (content capped at 8192 characters); a decode whose bytes are not valid UTF-8 is rejected with 400 BAD_REQUEST |
| `POST` | `/api/v1/utils/crypto/base32` | Encode or decode RFC 4648 Base32 strings (content capped at 8192 characters) |
| `POST` | `/api/v1/utils/crypto/base58` | Encode or decode Bitcoin-alphabet Base58 strings (leading-zero preserving) |
| `POST` | `/api/v1/utils/crypto/base85` | Encode or decode RFC 1924 Base85 strings (4-byte big-endian groups, `ceil(5n/4)` characters, 8192-character cap) |
| `POST` | `/api/v1/utils/crypto/base45` | Encode or decode RFC 9285 Base45 strings (3 characters per byte pair, least-significant digit first, 2 characters for a final single byte, 8192-character cap) |
| `POST` | `/api/v1/utils/crypto/hex` | Encode UTF-8 text to uppercase RFC 4648 hex or decode strict hex back to UTF-8 (content capped at 8192 characters) |
| `POST` | `/api/v1/utils/crypto/checksum` | Compute a fast non-cryptographic `CRC32` / `CRC32C` / `ADLER32` checksum over UTF-8 content (algorithm case-insensitive), returning eight uppercase zero-padded hex digits plus the unsigned 32-bit decimal value (content capped at 8192 characters) |
| `POST` | `/api/v1/utils/crypto/url` | Percent-encode or decode a URL component, path segment list or form value (`COMPONENT`, `PATH`, `FORM`); content capped at 8192 characters |
| `POST` | `/api/v1/utils/crypto/url/parse` | Decompose a URL into `scheme`, `userInfo`, `host`, `port`, `path`, raw `query`, `fragment` and an ordered, duplicate-preserving list of decoded query `parameters` (absent components are `null`) |
| `POST` | `/api/v1/utils/crypto/idn` | Convert an internationalized domain name between its Unicode and ASCII/Punycode (`xn--`) form (`ENCODE` / `DECODE`); the response always carries both `ascii` and `unicode` plus `changed` (domain capped at 1024 characters, ASCII form at 253) |
| `POST` | `/api/v1/utils/crypto/jwt/decode` | Decode a compact JWT into `algorithm`, `type`, `header` and `payload` without verifying the signature (`verified` is always `false`) |
| `POST` | `/api/v1/utils/crypto/jwt/verify` | Verify an HS256/HS384/HS512 compact JWT signature in constant time: strict three-segment base64url parse, `header.alg` allowlisted to `HS256`/`HS384`/`HS512`, `Mac` (`HmacSHA256`/`HmacSHA384`/`HmacSHA512`) over the exact ASCII `header.payload` signing input with the UTF-8 `secretKey`, compared with `MessageDigest.isEqual`; returns `algorithm`, `type`, `header`, `payload`, `valid` and `signatureBytes`, `valid=false` for a wrong or empty signature, `400 BAD_REQUEST` for malformed tokens or disallowed algorithms, `400 VALIDATION_ERROR` for blank or oversized fields, journalled as `CRYPTO_JWT_VERIFY` with `token` and `secretKey` redacted |
| `POST` | `/api/v1/utils/crypto/jwt/sign` | Sign a JSON-object `payload` into an HS256/HS384/HS512 compact JWT: `payload` is parsed and re-serialised compactly with member order preserved, `secretKey` is the raw UTF-8 HMAC key (never trimmed, never echoed), `algorithm` defaults to `HS256` (case-insensitive `HS256`/`HS384`/`HS512`), `type` defaults to `JWT`; the header is `{"alg":"<alg>","typ":"<type>"}`, both segments are unpadded base64url and `Mac` (`HmacSHA256`/`HmacSHA384`/`HmacSHA512`) runs over the exact ASCII `header.payload` signing input; deterministic (no clock, no randomness) and returns `token`, `algorithm`, `type`, `header`, `payload` and `signatureBytes` (32/48/64), `400 BAD_REQUEST` for a malformed or non-object payload / unsupported algorithm / blank or non-printable type, `400 VALIDATION_ERROR` for blank or oversized fields, journalled as `CRYPTO_JWT_SIGN` with `secretKey` redacted |
| `POST` | `/api/v1/utils/crypto/hmac/verify` | Verify a presented HMAC signature in constant time (`MessageDigest.isEqual`) and return the JCE `algorithm` (`HmacSHA256`, `HmacSHA3-256`, `HmacSHA512/224`, `HmacSHA512/256`, …) plus a deterministic `valid` flag; `signature` is even-length hex, case-insensitive, `400 BAD_REQUEST` for malformed hex and `400 VALIDATION_ERROR` for blank or oversized fields |
| `POST` | `/api/v1/utils/crypto/totp` | Generate or verify an RFC 6238 time-based one-time password (`GENERATE` / `VERIFY`); Base32 `secret` is the raw HMAC key, `algorithm` is `SHA1` (default), `SHA256` or `SHA512`, `digits` 6..8 (default 6), `periodSeconds` 1..300 (default 30) and `windowSteps` 0..10 (default 1); `400 BAD_REQUEST` for malformed Base32 or code, `400 VALIDATION_ERROR` for out-of-range fields; `secret` is never echoed and is journalled as `***` on a non-replayable `CRYPTO_TOTP` entry |
| `POST` | `/api/v1/utils/crypto/aes/encrypt` | Encrypt UTF-8 `plaintext` (at most 8192 bytes, the empty string is valid) with optional UTF-8 `aad` (at most 4096 bytes) using AES-GCM (`AES/GCM/NoPadding`, a fresh 12-byte IV from `SecureRandom` on every call, 128-bit tag); `keyBase64` is standard Base64 decoding to 16, 24 or 32 bytes and reports `AES-128-GCM` / `AES-192-GCM` / `AES-256-GCM` with `keyBits` 128/192/256; returns `ivBase64`, `ciphertextBase64` (ciphertext followed by the 16-byte tag), `algorithm`, `keyBits`, `tagBits` and `aadBytes`; a caller-supplied `ivBase64` is refused (`400 VALIDATION_ERROR` over HTTP, `400 BAD_REQUEST` for a direct service caller) so a nonce is never reused; the key is never echoed and is journalled as `***` alongside a `***` `plaintext` on a non-replayable `CRYPTO_AES_ENCRYPT` entry |
| `POST` | `/api/v1/utils/crypto/aes/decrypt` | Decrypt `ciphertextBase64` (16..8208 decoded bytes: ciphertext followed by the 16-byte GCM tag) with the same `keyBase64`, the matching 12-byte `ivBase64` and the optional `aad`, returning the strictly decoded UTF-8 `plaintext` plus `algorithm`, `keyBits`, `ivBase64` and `aadBytes`; malformed standard Base64, a key that does not decode to 16/24/32 bytes, an IV that does not decode to 12 bytes, a tampered ciphertext/tag/IV/AAD, a wrong key or decrypted bytes that are not valid UTF-8 answer `400 BAD_REQUEST`, with every authentication failure collapsed into the single message `AES-GCM authentication failed: ciphertext, tag, IV, AAD or key is incorrect`; the `CRYPTO_AES_DECRYPT` entry masks `keyBase64` and its result `plaintext` as `***` and is non-replayable (`409 REPLAY_CONFLICT`) |
| `GET` | `/api/v1/utils/crypto/uuid` | Generate UUIDs: random v4 (default), RFC 4122 v1 / RFC 9562 v6 time-based with a random per-service multicast node, or time-ordered RFC 9562 v7 / v8 (standard `8-4-4-4-12` or compact 32-hex); `version=V1|V4|V6|V7|V8` |
| `GET` | `/api/v1/utils/crypto/uuid/inspect` | Validate and inspect an existing UUID (`value` = canonical `8-4-4-4-12` or compact 32-hex, case-insensitive, trimmed) returning `canonical`, `compact`, `version`, `variant` (`RFC_4122` / `NCS` / `MICROSOFT` / `FUTURE`) and `unixTimestampMillis` for UUIDv1 and UUIDv6 (60-bit Gregorian 100 ns timestamp converted to unix milliseconds) and for UUIDv7 (48-bit millisecond prefix), while UUIDv8 stays vendor-specific and reports null; read-only — no journal entry |
| `GET` | `/api/v1/utils/crypto/random` | Generate `length` (1..1024, default `16`) cryptographically secure random bytes from a single `SecureRandom`, encoded as uppercase two-digit `HEX` (default), standard padded `BASE64`, or URL-safe unpadded `BASE64URL` (`encoding` is case-insensitive and a blank value defaults to `HEX`); read-only — no journal entry |
| `POST` | `/api/v1/utils/crypto/uuid/v5` | Derive a deterministic RFC 9562 UUIDv5 from a `namespace` UUID (canonical `8-4-4-4-12` or compact 32-hex, case-insensitive, trimmed) and a raw UTF-8 `name` with SHA-1, returning `canonical`, `compact` and `version` (`V5`); identical inputs always yield the same UUID, and the namespace is capped at 64 characters and the name at 8192 characters (`400 VALIDATION_ERROR` past either cap, before the operation is journalled, so no `CRYPTO_UUID_V5` entry is written) |
| `POST` | `/api/v1/utils/crypto/uuid/v3` | Derive a deterministic RFC 9562 UUIDv3 from a `namespace` UUID (canonical `8-4-4-4-12` or compact 32-hex, case-insensitive, trimmed) and a raw UTF-8 `name` with MD5, returning `canonical`, `compact` and `version` (`V3`); identical inputs always yield the same UUID, and the namespace is capped at 64 characters and the name at 8192 characters (`400 VALIDATION_ERROR` past either cap, before the operation is journalled, so no `CRYPTO_UUID_V3` entry is written) |
| `POST` | `/api/v1/utils/crypto/pbkdf2` | Derive a password-based key with PBKDF2-HMAC-SHA256 (default) or PBKDF2-HMAC-SHA512 from a `password`/`salt` pair (each up to 8192 chars), `iterations` (1..1000000) and `keyLengthBytes` (16..128), returning the lowercase hex `derivedKeyHex` plus the effective `algorithm`, `iterations` and `keyLengthBytes`; deterministic for identical inputs and journalled as `CRYPTO_PBKDF2` with the password redacted |
| `POST` | `/api/v1/utils/json/format` | Pretty-print or minify JSON strings; `json` is capped at 1,000,000 characters (`400 VALIDATION_ERROR` past it) |
| `POST` | `/api/v1/utils/json/validate` | Check JSON syntax validity and report exact syntax error line/col; `json` is capped at 1,000,000 characters (`400 VALIDATION_ERROR` past it) |
| `POST` | `/api/v1/utils/json/query` | Evaluate JSONPath queries and extract matching nodes; the optional `X-Client-Fingerprint` header (`[A-Za-z0-9_.:-]{1,64}`) selects the isolated circuit breaker machine and an absent, blank or malformed header uses the `default` machine (never a `400`), so one caller's `OPEN` machine fast-fails only that fingerprint; `json` is capped at 1,000,000 characters (`400 VALIDATION_ERROR` past it); `jsonPath` is capped at 4096 characters (`400 VALIDATION_ERROR` past it) |
| `POST` | `/api/v1/utils/json/patch` | Apply an ordered RFC 6902-style patch atomically, with reverse-order rollback and audit; `json` is capped at 1,000,000 characters (`400 VALIDATION_ERROR` past it) |
| `POST` | `/api/v1/utils/json/patch/generate` | Generate the deterministic RFC 6902 `add`/`remove`/`replace` operations that turn `jsonA` into `jsonB` (objects by member, arrays by index with highest-first trailing removals and ascending appends, `replace` for scalar/type changes including the `""` root, RFC 6901 `~0`/`~1` key escaping, 100-operation cap, both documents fenced at depth 64), returning `operations`, `operationCount` and `summary`, journalled as `JSON_PATCH_GENERATE`; `jsonA` and `jsonB` are capped at 1,000,000 characters (`400 VALIDATION_ERROR` past it) |
| `POST` | `/api/v1/utils/json/merge-patch` | Apply an RFC 7396 merge-patch document (`null` deletes, objects merge recursively, arrays/scalars replace) as a journalled `JSON_MERGE_PATCH`; `json` and `patch` are capped at 1,000,000 characters (`400 VALIDATION_ERROR` past it) |
| `POST` | `/api/v1/utils/json/merge-patch/generate` | Generate the deterministic RFC 7396 merge-patch document that turns `jsonA` into `jsonB` (both objects recurse: equal members omitted, added or changed members in `jsonB` order, `jsonA`-only members as `null` deletions in `jsonA` order, arrays and scalars replaced wholesale, non-object roots answered as a whole-document replacement), returning `patch` and `changed`, journalled as `JSON_MERGE_PATCH_GENERATE`; a `jsonB` needing a member created with JSON `null` is refused with `400 BAD_REQUEST` (RFC 7396 `null` means delete), both documents are fenced at depth 64, and `jsonA` and `jsonB` are capped at 1,000,000 characters (`400 VALIDATION_ERROR` past it) |
| `POST` | `/api/v1/utils/json/to-ndjson` | Export a JSON array as NDJSON / JSON Lines: one compact value per line, `lineCount` and `sizeBytes`, journalled as `JSON_TO_NDJSON` |
| `POST` | `/api/v1/utils/json/from-ndjson` | Import NDJSON / JSON Lines into a JSON array: blank lines and CRLF tolerated, errors name the 1-based line number, 10000-record bound, journalled as `JSON_FROM_NDJSON` |
| `POST` | `/api/v1/utils/json/csv-to-json` | Import CSV into a JSON array of objects with an optional `delimiter` and optional `headerMapping` header renames; first record supplies the keys, malformed CSV returns 400; journalled as `JSON_CSV_TO_JSON` |
| `POST` | `/api/v1/utils/json/to-csv` | Export a flat-object JSON array as RFC 4180 CSV/TSV: first-seen header union, CRLF-separated records and quoted cells; rejects nested values |
| `POST` | `/api/v1/utils/json/from-csv` | Import RFC 4180 CSV/TSV into a string-valued JSON array; hasHeader defaults to true, a UTF-8 BOM is tolerated and malformed text is rejected |
| `POST` | `/api/v1/utils/json/flatten` | Collapse a JSON object tree into separator-joined dot-path keys in insertion order; reports leaf count and depth, rejecting keys that already carry the separator; the optional `separator` defaults to `.`, is at most 8 characters, and a blank or over-8-character `separator` fails with `400 VALIDATION_ERROR` before the call is journalled; `json` is capped at 1,000,000 characters (`400 VALIDATION_ERROR` past it) |
| `POST` | `/api/v1/utils/json/unflatten` | Rebuild a nested object from separator-joined keys; rejects conflicting paths such as a with a.b, depth above 64 and more than 10000 keys; the optional `separator` defaults to `.`, is at most 8 characters, and a blank or over-8-character `separator` fails with `400 VALIDATION_ERROR` before the call is journalled; `json` is capped at 1,000,000 characters (`400 VALIDATION_ERROR` past it) |
| `POST` | `/api/v1/utils/json/diff` | Compare two JSON documents and report `added`, `removed` and `changed` paths (with old/new values and a pinned `summary`) at any nesting level, journalled as `JSON_DIFF`; `jsonA` and `jsonB` are capped at 1,000,000 characters (`400 VALIDATION_ERROR` past it) |
| `POST` | `/api/v1/utils/json/pointer` | Resolve one RFC 6901 JSON Pointer (`/a/b/0`, `~1` = `/`, `~0` = `~`, `""` = whole document) and report the addressed node with its `valueType`, journalled as `JSON_POINTER`; `json` is capped at 1,000,000 characters (`400 VALIDATION_ERROR` past it) |
| `POST` | `/api/v1/utils/json/escape` | Turn arbitrary text into a complete, quoted JSON string literal (`escaped` includes the surrounding quotes) with its code-point `length`, journalled as `JSON_ESCAPE` |
| `POST` | `/api/v1/utils/json/unescape` | Decode exactly one JSON string token back into the original text, rejecting non-string values, malformed escapes and trailing tokens with 400 `BAD_REQUEST`, journalled as `JSON_UNESCAPE` |
| `POST` | `/api/v1/utils/json/summary` | Report the structural shape of one document: `rootType`, `maxDepth` (root = 1), `totalNodes`, per-node-type counts, `leafCount` and `distinctKeys`; malformed JSON, depth above 64 or more than 100,000 nodes are rejected with 400 `BAD_REQUEST`, journalled as `JSON_SUMMARY` |
| `POST` | `/api/v1/utils/json/canonicalize` | Produce the RFC 8785 JSON Canonicalization Scheme representation of `json` as `canonicalJson` with its UTF-8 byte length `sizeBytes`; member names sorted by UTF-16 code units, array order preserved, no insignificant whitespace, minimal string escaping and ECMAScript number formatting; malformed JSON, trailing tokens, duplicate member names, unpaired UTF-16 surrogates, numbers that overflow binary64, depth above 64 or more than 100,000 nodes are rejected with 400 `BAD_REQUEST`, journalled as `JSON_CANONICALIZE`; `json` is capped at 1,000,000 characters (`400 VALIDATION_ERROR` past it) |
| `POST` | `/api/v1/utils/text/transform` | Apply a deterministic case/format operation (`UPPER`, `LOWER`, `TITLE`, `CAMEL`, `SNAKE`, `KEBAB`, `SLUG`, `SENTENCE_CASE`, `REVERSE`, `TOGGLE_CASE`) to a string; results over the 1,000,000-character bound (UTF-16 units) are rejected with `400 BAD_REQUEST`, message `transformed result exceeds 1000000 characters`; journalled as `TEXT_TRANSFORM` |
| `POST` | `/api/v1/utils/text/normalize` | Compose or decompose Unicode text with `java.text.Normalizer` in form `NFC`, `NFD`, `NFKC` or `NFKD` (matched case-insensitively), echoing the form, the result, `changed` and the code-point `length`; a result that would exceed the 1,000,000-character bound is rejected with `400 BAD_REQUEST`; journalled as `TEXT_NORMALIZE` |
| `POST` | `/api/v1/utils/text/stats` | Count characters, non-whitespace characters, words, lines and sentences (code-point aware); `text` is required, non-blank and bounded at 1,000,000 characters (`400 VALIDATION_ERROR` past it); journalled as `TEXT_STATS` |
| `POST` | `/api/v1/utils/text/truncate` | Bound text to maxLength code points, appending an ellipsis without splitting surrogate pairs; wordBoundary is required |
| `POST` | `/api/v1/utils/text/replace` | Replace every (or, with `all=false`, the first) occurrence of a literal or regex `pattern`, reporting `replacements`, `changed` and code-point `length`; the optional `timeoutMs` can only tighten the configured regex budget |
| `POST` | `/api/v1/utils/text/html-entities` | `ENCODE` a string for safe HTML embedding (`&`, `<`, `>`, `"`, `'`) or `DECODE` the five named entities plus decimal/hex numeric references, reporting `changed` and code-point `length`; `text` is required, non-blank and bounded at 1,000,000 characters (`400 VALIDATION_ERROR` past it), an encode/decode result over 1,000,000 characters answers `400 BAD_REQUEST`, and every call is journalled as `TEXT_HTML_ENTITIES` |
| `POST` | `/api/v1/utils/text/word-frequency` | Count `totalWords`, `distinctWords` and a bounded `topWords` list (`limit` defaults to `10`, `caseSensitive` defaults to `false`, optional `ignoreWords`) in deterministic count-desc/word-asc order, journalled as `TEXT_WORD_FREQUENCY` |
| `POST` | `/api/v1/utils/text/similarity` | Compare two texts (`left`, `right`) with a code-point-aware Levenshtein distance (two-row DP), reporting `distance`, `maxLength`, `similarity` (`1 - distance/maxLength` rounded to 6 decimals), `identical` and the effective `caseSensitive` flag (defaults to `false`, folded with `Locale.ROOT`, so `Hello`/`hello` is identical); either input over 2000 code points is rejected with `400 BAD_REQUEST` before any matrix allocation, and the call is journalled as `TEXT_SIMILARITY`; the optional `tokenizer` (`letter` — the default, the project's `Character.isLetterOrDigit` run tokenizer whose runs are joined by one space — `digit`, `alphanum`, `whitespace` or `regex` with a `pattern` of 1..512 characters for the `regex` scheme only — a longer `pattern` with `tokenizer=regex` is a `400 VALIDATION_ERROR` from bean validation and is not journalled, while a `pattern` sent with any other tokenizer is ignored whatever its length) selects which tokens are compared, and the stored `tokenizer`/`pattern` are re-applied on replay |
| `POST` | `/api/v1/utils/text/diff` | Report the token-level diff of `left` and `right`: `added` and `removed` `TextDiffDetail` lists (token plus half-open code-point span) and a `changed` map keyed by `path` (`line[L].token[T]`), with `summary`, `identical` and the effective `caseSensitive` flag; tokens come from the same `tokenizer` schemes as `similarity` (`letter` by default, `digit`, `alphanum`, `whitespace` or `regex` with an optional `pattern` of at most 512 characters and an optional `timeoutMs` that can only tighten the regex budget), each side is bounded at 2000 code points, the token-pair matrix at 1000000 cells and the reported changes at 1000, and the call is journalled as `TEXT_DIFF` |
| `POST` | `/api/v1/utils/text/matches` | Report the matches of `pattern` in `text` without replacing anything: `matches` is a list of `{value, startCodePoint, endCodePoint}` with half-open **code-point** spans into the unmodified input, plus `totalMatches` (every non-empty match), `truncated` and the effective `caseSensitive` flag (`caseInsensitive` defaults to `false` and folds with Unicode case folding, not the ASCII-only `/replace` fold); at most `limit` matches are returned (`limit` defaults to `100`, `1..1000`), zero-width matches are skipped and never counted, the optional `timeoutMs` can only tighten the configured regex budget, and the call is journalled as `TEXT_REGEX_MATCHES` |
| `POST` | `/api/v1/utils/text/wrap` | Reflow `text` into fixed-width lines at a **code-point** width: `Character.isWhitespace` code points separate words, separator runs collapse to one U+0020 between words and lines are joined with U+000A; with `breakLongWords` (required, no default) an overlong token is kept intact on a line of its own, while `true` hard-chunks it into pieces of at most `maxLineLength` code points without ever splitting a surrogate pair; `maxLineLength` is `1..1000000`, `text` is bounded at 1,000,000 code points (`400 VALIDATION_ERROR` past it) and a wrap whose result would exceed 1,000,000 characters answers `400 BAD_REQUEST` before allocating; reports `lineCount`, `longestLineLength`, `changed` and code-point `length`, and is journalled as `TEXT_WRAP` |
| `POST` | `/api/v1/utils/text/lines` | Operate on **lines** instead of the whole string: `operation` is one of `TRIM`, `REMOVE_EMPTY`, `DEDUPE`, `SORT_ASC`, `SORT_DESC`; `\r\n` and `\r` normalise to U+000A and the block is split with a `-1` limit, so a trailing newline stays a trailing empty line; `TRIM` strips each line, `REMOVE_EMPTY` drops lines whose stripped form is empty, `DEDUPE` keeps the first occurrence and `SORT_ASC`/`SORT_DESC` sort stably, both comparing a `Locale.ROOT` case-folded key unless `caseSensitive` (required, no default) is set and both emitting the original line text; `text` is bounded at 1,000,000 code points (`400 VALIDATION_ERROR` past it) and an LF-joined result over 1,000,000 characters answers `400 BAD_REQUEST`; reports `inputLineCount`, `outputLineCount`, `removedEmptyLines`, `removedDuplicates`, `changed` and code-point `length`, and is journalled as `TEXT_LINES` |
| `POST` | `/api/v1/utils/text/pad` | Align `text` to a fixed **code-point** width: `LEFT` appends padding, `RIGHT` prepends it and `CENTER` splits the pad count with the extra character on the right; `alignment` is required and matched case-insensitively (`LEFT`, `RIGHT`, `CENTER`, echoed upper-cased), `targetLength` is `1..1000000` and `padCharacter` is optional, defaults to U+0020 and must be exactly one well-formed code point; `text` is bounded at 1,000,000 code points (`400 VALIDATION_ERROR` past it), a text already at or past `targetLength` is returned unchanged with `paddingAdded = 0` and `changed = false`, and a padded result over 1,000,000 characters answers `400 BAD_REQUEST` before allocating; reports `result`, `alignment`, `paddingAdded`, `changed` and code-point `length`, and is journalled as `TEXT_PAD` |
| `POST` | `/api/v1/utils/jobs/hash` | Submit a bounded async batch-hash job; `202` with a job id, idempotent via `idempotencyKey`; idempotency keys are scoped to the resolved caller identity |
| `GET` | `/api/v1/utils/jobs/{jobId}` | Poll job status: `QUEUED` / `RUNNING` / `CANCELLING` / `COMPLETED` / `FAILED` / `CANCELLED` |
| `DELETE` | `/api/v1/utils/jobs/{jobId}` | Cancel a job: `QUEUED` → `CANCELLED` immediately, `RUNNING` → `CANCELLING` (`200`, idempotent, the worker stops at its next checkpoint); `409` `JOB_CANCELLATION_CONFLICT` for `COMPLETED`/`FAILED` |
| `POST` | `/api/v1/utils/jobs/{jobId}/retry` | Requeue a `FAILED` job (`202`); `409` `JOB_RETRY_CONFLICT` for any other status or once `attempt` reaches `maxAttempts` |
| `POST` | `/api/v1/utils/jobs/{jobId}/retry-failed` | Rehash the failed items of a `FAILED` job whose `error` is `BATCH_ITEM_HASH_FAILED` (`202`), body `{"expectedAttempt": n}`; clears only `failedItems`/`itemErrors`, keeps `checkpoint`, requeues `attempt+1`; `400` `VALIDATION_ERROR`, `404` `JOB_NOT_FOUND`, `409` `JOB_RETRY_CONFLICT` for a stale `expectedAttempt` or any ineligible state, `429` `QUEUE_FULL` / `JOB_QUOTA_EXCEEDED` with the `FAILED` snapshot restored |
| `POST` | `/api/v1/utils/jobs/{jobId}/redrive` | Operator-fenced redrive of an exhausted `FAILED` job (`202`), body `{"expectedAttempt": n}`; only `attempt == expectedAttempt`, `attempt >= maxAttempts` and `redrives < utiltools.jobs.max-redrives` are accepted, one attempt is bought (`maxAttempts = attempt + 1`, `attempt + 1`, `redrives + 1`), the checkpoint and `completedItems` are kept, `failedItems`/`itemErrors`/`results`/`error`/lease/deadline are cleared and the job is requeued; `400` `VALIDATION_ERROR`, `404` `JOB_NOT_FOUND`, `409` `JOB_RETRY_CONFLICT` for a stale `expectedAttempt` or any ineligible state, `429` `QUEUE_FULL` / `JOB_QUOTA_EXCEEDED` with the exact `FAILED` snapshot restored and neither an attempt nor a redrive consumed |
| `POST` | `/api/v1/utils/jobs/{jobId}/restart` | Operator-fenced restart of a `CANCELLED` job in place (`202`), body `{"expectedAttempt": n, "reason": "..."}`; only a `CANCELLED` job with `attempt == expectedAttempt` and `restarts < utiltools.jobs.max-restarts` is accepted, so an accidental or premature cancellation stays recoverable while the original idempotency key is still bound to the job; the winning restart keeps the `jobId`, idempotency mapping, stored request, `createdAt` and prior attempt-history rows, requeues the job as `QUEUED` at `expectedAttempt + 1` (the new generation fence), extends `maxAttempts` to `max(current maxAttempts, new attempt)`, increments `restarts` by one, clears the terminal and progress fields and re-enters the existing admission, quota and fair-lane paths, appending exactly one payload-free record to the restart log; `400` `VALIDATION_ERROR` for a missing/non-positive `expectedAttempt` or a missing, blank, over-200-character or control-bearing `reason`, `404` `JOB_NOT_FOUND` for an unknown or evicted id, `409` `JOB_RESTART_CONFLICT` for a stale `expectedAttempt`, a non-`CANCELLED` job, a spent restart budget or a disabled route, `409` `JOB_ADMISSION_SUSPENDED` while the global or the relevant per-client admission gate is closed (byte-identical snapshot, no record, no budget consumed, no reservation leaked), and `429` `QUEUE_FULL` / `JOB_QUOTA_EXCEEDED` with the exact pre-call `CANCELLED` snapshot restored and every reservation released exactly once, no attempt or restart consumed |
| `POST` | `/api/v1/utils/jobs/{jobId}/pause` | Operator-fenced pause of one job (`202`), body `{"expectedAttempt": n, "reason": "..."}`; a `QUEUED` job pauses immediately (`PAUSED`, lane entry withdrawn, capacity released) and a `RUNNING` job moves `PAUSING` and its worker stops at the next item boundary before hashing another item, upserts the existing attempt to `PAUSED` and releases the reserved-capacity unit and the client running slot exactly once without touching the per-client quota charge; the checkpoint prefix, per-item success/failure indices, `deadlineAt` and attempt-history row are preserved, the lease and heartbeat are cleared and `pausedAt` records the pause instant; terminal completion, failure, deadline expiry, cancellation and the shutdown drain may each still win from `PAUSING`; `400` `VALIDATION_ERROR` for a missing/non-positive `expectedAttempt` or a missing, blank, over-200-character or control-bearing `reason`, `404` `JOB_NOT_FOUND` for an unknown or evicted id, `409` `JOB_PAUSE_CONFLICT` for a stale `expectedAttempt` (checked first) or a job that is neither `QUEUED` nor `RUNNING`, and every refusal leaves the snapshot, checkpoint, quota counters and audit journal unchanged; an abandoned pause is closed by the `JOBS_REAP_EXPIRED_EXECUTIONS` sweep as `FAILED` `JOB_PAUSE_EXPIRED` once `utiltools.jobs.max-pause-seconds` (default `0`, disabled) elapses (`pausedAt + max-pause-seconds <= now`, inclusive) |
| `POST` | `/api/v1/utils/jobs/{jobId}/resume` | Operator-fenced resume of a `PAUSED` job (`202`), body `{"expectedAttempt": n, "reason": "..."}`; under the registry lock the global and per-client admission gates are re-checked and one reserved-capacity unit is reserved, then the same attempt (attempt number unchanged) is re-enqueued into the same client lane as `QUEUED`, `pausedAt` is cleared and `deadlineAt` is shifted by the paused duration; on refusal the job stays `PAUSED` with identical checkpoint, `pausedAt`, `deadlineAt`, quota and no leaked lane entry or capacity reservation; `400` `VALIDATION_ERROR`, `404` `JOB_NOT_FOUND`, `409` `JOB_PAUSE_CONFLICT` for a stale `expectedAttempt` (checked first) or a job that is not `PAUSED`, `409` `JOB_ADMISSION_SUSPENDED` while the global or the relevant per-client admission gate is closed, and `429` `QUEUE_FULL` when the reserved-capacity bound or the lane refuses the admission; at or past the inclusive pause boundary expiry wins over resume, so the boundary-losing resume answers the byte-identical `409` `JOB_PAUSE_CONFLICT` (`status` `FAILED`, `attempt` unchanged) and releases the reserved unit with no duplicate quota or journal effect |
| `POST` | `/api/v1/utils/jobs/{jobId}/heartbeat` | Renew a `RUNNING` job's execution lease (`200`); `404` `JOB_NOT_FOUND`, `409` `JOB_RETRY_CONFLICT` unless `RUNNING`, `400` `BAD_REQUEST` once the lease has expired |
| `GET` | `/api/v1/utils/jobs` | List job snapshots newest first; optional `status` filter and `limit` (default `20`, clamped to `1..100`) |
| `GET` | `/api/v1/utils/jobs/redrives` | Read-only operator view of the accepted redrive history, newest first; optional `limit` (default `20`, clamped to `1..100`). Each bounded record carries only `jobId`, `previousAttempt`, `newAttempt`, `previousMaxAttempts`, `newMaxAttempts`, `redrives` and `redrivenAt` - no item payloads, no secrets, no request bodies |
| `GET` | `/api/v1/utils/jobs/restarts` | Read-only operator view of the accepted restarts, newest first; optional `limit` (default `20`, clamped to `1..100`). Each bounded record carries only `jobId`, `previousAttempt`, `newAttempt`, `previousMaxAttempts`, `newMaxAttempts`, `restarts`, `reason` and `restartedAt` - no item payloads, no secrets, no request bodies |
| `GET` | `/api/v1/utils/jobs/quarantine-status` | Read-only operator view of the batch-hash failover budget: the configured `utiltools.jobs.max-auto-failovers`, whether automatic lease-expiry failover is enabled, the count of non-terminal jobs whose budget is spent, and the `FAILED` (`EXECUTION_LEASE_EXPIRED`) / `QUEUED` / retained counts; never submits, retries, cancels, evicts or reaps |
| `POST` | `/api/v1/utils/jobs/{jobId}/force-cancel` | Operator-fenced finalization of a job stuck in `CANCELLING` behind a live, renewed lease (`200` with the `CANCELLED` snapshot — the job is terminal on return, hence `200` not `202`), body `{"expectedAttempt": n, "reason": "..."}`; only a job that is `CANCELLING` at exactly `expectedAttempt` is finalized, through the same single-winner worker/reaper/drain writer, so the winner clears lease, `results` and `checkpoint`, records the `CANCELLED` attempt, closes the pending attempt's `BATCH_HASH` journal entry once and releases the per-client quota, the reserved capacity unit and the running slot exactly once, then appends one record to the force-cancel log; an already `CANCELLED` job at the same attempt answers `200` idempotently with no second record and no second release; `400` `VALIDATION_ERROR` for a missing/non-positive `expectedAttempt` or a missing, blank, over-200-character or control-bearing `reason`, `404` `JOB_NOT_FOUND` for an unknown or evicted id, `409` `JOB_CANCELLATION_CONFLICT` for a stale `expectedAttempt` or a `QUEUED`/`RUNNING`/`COMPLETED`/`FAILED` job, and every refusal leaves the snapshot, counters, audit journal and force-cancel log unchanged |
| `GET` | `/api/v1/utils/jobs/force-cancels` | Read-only operator view of the winning force-cancels, newest first; optional `limit` (default `20`, clamped to `1..100`). The bounded log keeps the newest 100 records in memory and dies with the process; each record carries only `jobId`, `attempt`, `previousStatus`, `status`, `redrives`, `autoFailovers`, `reason` and `forcedAt` - no items, results, idempotency keys, algorithm, secret or client key; an empty log answers `200` with an empty list, the literal path is matched before `GET /api/v1/utils/jobs/{jobId}`, and the read mutates nothing |
| `GET` | `/api/v1/utils/jobs/admission-gate` | Read-only operator view of the process-wide batch-hash job admission suspension gate: `suspended`, `suspensionId`, `suspendedAt` and `reason` (the last three are null while the gate is released); mutates nothing, gates nothing and writes no audit journal entry, and the literal path is matched before `GET /api/v1/utils/jobs/{jobId}` |
| `POST` | `/api/v1/utils/jobs/admission-gate/suspend` | Close the admission gate process-wide under the job registry lock (`200` with the closed snapshot and its release token), body `{"reason": "..."}`; while it is closed every new submit, `retry`, `retry-failed`, `redrive` and the reaper's automatic lease-expiry failover answer `409` `JOB_ADMISSION_SUSPENDED` and leave the job snapshot, idempotency index, quota count, `reservedCapacity`, running-slot count, attempt/redrives/autoFailovers counters, redrive log and audit journal unchanged, while already-admitted `QUEUED`/`RUNNING` jobs keep dispatching, hashing, heartbeating, completing, cancelling, being reaped and being evicted; a lapsed `RUNNING` lease is terminalized `FAILED` `EXECUTION_LEASE_EXPIRED` exactly once with no auto-failover and one quota/capacity/running-slot release; `400` `VALIDATION_ERROR` for a missing, blank, over-200-character or control-bearing `reason`, `409` `JOB_ADMISSION_GATE_CONFLICT` when the gate is already suspended, and no refusal mutates the gate; writes no audit journal entry and touches no job row |
| `POST` | `/api/v1/utils/jobs/admission-gate/resume` | Reopen the admission gate, body `{"suspensionId": "..."}`; `200` with the released snapshot (`suspended=false`, token dropped) only for the exact active token, after which admissions and automatic failover work again and the previously gated `FAILED` jobs are retryable; `400` `VALIDATION_ERROR` for a missing, blank, over-64-character or control-bearing `suspensionId`, `409` `JOB_ADMISSION_GATE_CONFLICT` with `details.kind` `TOKEN_MISMATCH` for a stale or foreign token or `NOT_SUSPENDED` when no gate is active - every refusal mutates nothing - and no job row is rewritten or terminalized job resurrected |
| `POST` | `/api/v1/utils/jobs/admission-gate/clients` | Open a per-client admission gate under the job registry lock (`200` with the closed snapshot `suspended`, `suspensionId`, selector `jobId`, `suspendedAt` and `reason`), body `{"jobId": "<selector>", "reason": "..."}`; the selector is the only client reference - the normalized client key resolved from it appears in no response, conflict detail or error message; while the gate is closed every `submit`, `retry`, `retry-failed`, `redrive` and reaper automatic lease-expiry failover belonging to that client answers `409` `JOB_ADMISSION_SUSPENDED` and leaves job snapshots, idempotency index, quota count, `reservedCapacity`, running slots, redrive log and audit journal unchanged, while every other client's admissions still succeed; already-admitted `QUEUED`/`RUNNING` jobs of the gated client keep dispatching, hashing, heartbeating, cancelling, completing, being reaped and being evicted, and a lapsed `RUNNING` lease is terminalized `FAILED` `EXECUTION_LEASE_EXPIRED` exactly once with no auto-failover, no attempt increment and one quota/capacity/running-slot release; `400` `VALIDATION_ERROR` for a missing, blank, over-64-character or control-bearing `jobId` or a missing, blank, over-200-character or control-bearing `reason`, `404` `JOB_NOT_FOUND` when the selector names no known or already-evicted job, and `409` `JOB_ADMISSION_GATE_CONFLICT` with `details.kind` `PROCESS_WIDE_GATE_ACTIVE` (the process-wide gate wins), `ALREADY_SUSPENDED` (duplicate gate for the same client) or `CLIENT_GATE_CAPACITY_EXCEEDED` (the bounded map `utiltools.jobs.max-client-admission-gates` is full; a live gate is never evicted) - every refusal mutates nothing; writes no audit journal entry and touches no job row |
| `GET` | `/api/v1/utils/jobs/admission-gate/clients` | Read-only operator view of the live per-client gates, oldest first, bounded by `utiltools.jobs.max-client-admission-gates` (default `100`); each entry carries `suspended`, `suspensionId`, selector `jobId`, `suspendedAt` and `reason` and no normalized client key; mutates nothing, gates nothing and writes no audit journal entry, and the literal path is matched before `GET /api/v1/utils/jobs/{jobId}` |
| `POST` | `/api/v1/utils/jobs/admission-gate/clients/{suspensionId}/resume` | Retire one per-client gate only for its exact live `suspensionId` (`200` with the released snapshot, token dropped), after which that client's admissions and automatic failover work again while every other client's gate stays closed; `400` `VALIDATION_ERROR` for a missing, blank, over-64-character or control-bearing `suspensionId`, `409` `JOB_ADMISSION_GATE_CONFLICT` with `details.kind` `TOKEN_MISMATCH` for a stale or foreign token or `NOT_SUSPENDED` when no per-client gate is open - no refusal mutates anything and no response names a client key; rewrites no job row and writes no audit journal entry |
| `GET` | `/api/v1/utils/audit/entries` | List journal entries (newest first) with optional `limit`, `state` & `operation` filters |
| `GET` | `/api/v1/utils/audit/entries/{id}` | Fetch a single journal entry (redacted request/result) |
| `POST` | `/api/v1/utils/audit/entries/{id}/replay` | Replay a deterministic SUCCEEDED entry and verify the outcome |
| `POST` | `/api/v1/utils/audit/entries/{id}/replay/abort` | Operator abort of a live or ownerless replay claim - a leased `IN_PROGRESS` claim, a resumed lease-less `IN_PROGRESS` claim (`leaseExpiresAt` null) or a `SUSPENDED` claim (`SUSPENDED -> ABORTED` clears the suspension fields, the lease and `nextRetryAt` while preserving `claimId`): `200` with the untouched entry and `replay.state` `ABORTED`; `400` `VALIDATION_ERROR` for a blank/oversized `claimId` or an oversized `reason`, `404` `NOT_FOUND` for an unknown entry, `409` `REPLAY_CONFLICT` for no live or ownerless claim, a stale `claimId`, an expired leased claim or a terminal replay; idempotent for the current `claimId` |
| `POST` | `/api/v1/utils/audit/entries/{id}/replay/suspend` | Operator suspend of a live `IN_PROGRESS` replay claim: the body is optional, but a present body requires a non-blank `reason` of at most 200 characters; `200` with the entry and `replay.state` `SUSPENDED` (entry stays `SUCCEEDED`, `suspensionId`/`suspendedAt`/`reason` set, lease cleared); `400` `VALIDATION_ERROR` for a blank or oversized `reason`, `400` `BAD_REQUEST` for an unreadable body, `404` `NOT_FOUND` for an unknown entry, `409` `REPLAY_CONFLICT` for no live claim, an already-suspended claim or an expired lease, and nothing is mutated on refusal |
| `POST` | `/api/v1/utils/audit/entries/{id}/replay/resume` | Operator resume of a `SUSPENDED` replay claim: accepts an optional `reason` of at most 200 characters; `200` with the entry and `replay.state` `IN_PROGRESS` (suspension fields cleared and a fresh `claimId` re-admitted, no lease); `400` `VALIDATION_ERROR` for an oversized `reason`, `400` `BAD_REQUEST` for an absent or unreadable body (the body itself is required), `404` `NOT_FOUND` for an unknown entry, `409` `REPLAY_CONFLICT` when there is no active suspension to resume, and nothing is mutated on refusal |
| `POST` | `/api/v1/utils/audit/entries/{id}/replay/reset` | Operator-fenced exit from replay-lease quarantine: `200` with the entry restored to `SUCCEEDED` (pre-quarantine `completedAt`, `result` and `replayable`, `errorCode` cleared) and `replay.state` left `FAILED` so a fresh claim is admitted; `400` `VALIDATION_ERROR` for a missing, non-positive or oversized `expectedExhaustionCount` or an oversized `reason`; `404` `NOT_FOUND` for an unknown or evicted entry; `409` `REPLAY_CONFLICT` for an entry that is not quarantined, is not `FAILED` with `REPLAY_LEASE_QUARANTINED`, carries a stale `expectedExhaustionCount` or holds a live claim; every refusal leaves the journal byte-identical |
| `GET` | `/api/v1/utils/audit/replay-aborts` | List operator replay-abort rows (newest first, payload-free, read-only) with optional `limit` (default `50`, clamped to `max-entries`) |
| `GET` | `/api/v1/utils/audit/replay-resets` | List operator replay-reset rows (newest first, payload-free, read-only) with optional `limit` (default `50`, clamped to `max-entries`) |
| `POST` | `/api/v1/utils/audit/entries/{id}/replay/backoff/reset` | Operator-fenced clear of a waiting replay backoff: the body carries the fence `expectedNextRetryAt` (required ISO-8601 instant, at most 64 characters) plus an optional `reason` of at most 200 characters; `200` with the entry whose `replay.nextRetryAt` is now `null` while `replay.state` stays `FAILED` and the exhaustion counter, quarantine state, `replayedAt`, detail, `claimId`, entry state, `result`, `completedAt` and `replayable` are all preserved, so a fresh `POST …/replay` is admitted immediately; `400` `VALIDATION_ERROR` for a missing, blank or malformed `expectedNextRetryAt` or an oversized `reason` (before any journal mutation), `404` `NOT_FOUND` for an unknown or evicted entry, `409` `REPLAY_CONFLICT` for an entry that was never claimed, is replay-lease quarantined, is not `SUCCEEDED`, is not `FAILED` in replay (including a live `IN_PROGRESS` or a `SUSPENDED` claim), has no pending deadline, whose deadline already elapsed or whose fence is stale; every refusal leaves the entry, the counters and both replay logs byte-identical |
| `GET` | `/api/v1/utils/audit/replay-backoffs` | List operator replay-backoff-clear rows (newest first, payload-free, read-only) with optional `limit` (default `50`, clamped to `max-entries`) |
| `POST` | `/api/v1/utils/audit/verify` | Sweep-verify up to `limit` (default `20`, clamped to `max-entries`) SUCCEEDED entries in one pass and report per-entry `VERIFIED` / `MISMATCH` / `FAILED` / `SKIPPED` |
| `POST` | `/api/v1/utils/audit/reaps` | Run one bounded reaper pass and report scanned, reaped and per-reason counts; dryRun mutates nothing and entryId targets one entry |
| `GET` | `/api/v1/utils/audit/reaps` | List reaper tombstones (newest first) with optional `limit` (default `50`, clamped to `max-entries`) and `reason` filter; read-only |
| `GET` | `/api/v1/utils/audit/quarantine-status` | Read the replay-lease quarantine threshold plus quarantined-tombstone, expired-lease and capacity-pressure counters; read-only counts only. `totalExpirationCount` sums the live per-entry exhaustion counters (an entry restored by `…/replay/reset` contributes `0`), while `quarantinedCount` keeps counting the append-only `REPLAY_LEASE_QUARANTINED` tombstones, so the two diverge after a reset. `protectedCount` counts the retained records capacity admission may not evict (live or suspended replay claims, and `REPLAY_LEASE_QUARANTINED` entries still holding their quarantine snapshot) and `capacityRefusals` counts admissions refused because every retained record was protected: a fully protected journal refuses new admissions instead of evicting a claim or a quarantine snapshot, and the exits are the existing `…/replay/resume`, `…/replay/abort` and `…/replay/reset` routes |
| `POST` | `/api/v1/utils/contact/submissions` | Admit a contact submission into the bounded dispatch pool; `202` with a snapshot whose `status` is `QUEUED`; `409` `CONTACT_IDEMPOTENCY_CONFLICT` on a reused-key payload mismatch, `429` `CONTACT_QUEUE_FULL` when the pool is saturated. An optional `deadlineSeconds` (`1..3600`, else `400` `VALIDATION_ERROR`) bounds the submission's total life; the snapshot echoes the frozen `deadlineAt` (omitted when no bound applies). Idempotency keys are scoped to the resolved caller identity |
| `GET` | `/api/v1/utils/contact/submissions/{id}` | Fetch one submission snapshot: `QUEUED` / `DISPATCHING` / `PAUSED` / `DELIVERED` / `FAILED` / `DEAD_LETTERED` / `CANCELLED`; `404` `CONTACT_SUBMISSION_NOT_FOUND` |
| `GET` | `/api/v1/utils/contact/submissions` | List submission snapshots newest first; optional `limit` (default `20`, clamped to `1..100`) |
| `GET` | `/api/v1/utils/contact/submissions/quarantine-status` | Read-only operator view of the redrive quarantine: the configured `utiltools.contact.max-redrives`, the `DEAD_LETTERED` count, how many of those rows have spent their redrive budget, the pending `QUEUED`/`DISPATCHING` count (a `PAUSED` row is neither pending nor terminal: it counts as retained and keeps its per-client active quota charge while owning no `pendingAttempts` slot or lane entry), the pending dispatch gate, the retained count, the effective `utiltools.contact.max-dispatching-per-client` ceiling as `maxDispatchingPerClient` (`0` = no per-client dispatch cap), the effective `utiltools.contact.max-pending-submissions-per-client` ceiling as `maxPendingSubmissionsPerClient` (`0` = no per-client pending budget), the effective `utiltools.contact.max-pause-seconds` pause window as `maxPauseSeconds` (`0` = no pause-expiry bound), and the `purgedCount` tombstone count of the same registry snapshot; never redrives, retries, purges, cancels or opens a `CONTACT_SUBMIT` journal entry |
| `POST` | `/api/v1/utils/contact/submissions/{id}/retry` | Requeue a `FAILED` attempt as `attempt+1` (`200`); `409` `CONTACT_TRANSITION_CONFLICT` for any illegal transition, including a `DEAD_LETTERED` row (use `/redrive`), an exhausted attempt budget or a submission past its `deadlineAt` |
| `POST` | `/api/v1/utils/contact/submissions/{id}/redrive` | The retrying exit from `DEAD_LETTERED`: extends `maxAttempts` to `attempt+1`, requeues `attempt+1` as `DISPATCHING` with a fresh lease and a new `CONTACT_SUBMIT` journal entry (`200`); `404` `CONTACT_SUBMISSION_NOT_FOUND`; `409` `CONTACT_TRANSITION_CONFLICT` when the row is not `DEAD_LETTERED`, the `utiltools.contact.max-redrives` budget is spent or the row is past its `deadlineAt`; `429` `CONTACT_QUEUE_FULL` restores the exact prior `DEAD_LETTERED` snapshot |
| `POST` | `/api/v1/utils/contact/submissions/{id}/purge` | The operator-only removal path for a quarantined row, distinct from `/redrive` (retry) and `DELETE` (pre-dispatch cancel): body `{ "attempt": n }` (`@NotNull`, `@Min(1)`) fences the purge to one generation; `200` with the payload-free `ContactPurgeRecord` tombstone (`submissionId`, `attempt`, `priorStatus`, `redrives`, `purgedAt`); `400` `VALIDATION_ERROR` for a missing or non-positive generation; `404` `CONTACT_SUBMISSION_NOT_FOUND` for an unknown id and for an already-purged one (no second tombstone); `409` `CONTACT_TRANSITION_CONFLICT` for any live status (`QUEUED`/`DISPATCHING`), a retryable `FAILED`, a terminal `DELIVERED`/`CANCELLED` row or a stale generation. A legal purge releases the submission's idempotency key and quota charge while appending exactly one tombstone that keeps no name, email, message or fingerprint |
| `GET` | `/api/v1/utils/contact/submissions/purges` | Read-only, payload-free listing of the bounded purge tombstone log newest first (capacity `utiltools.contact.purge-tombstone-capacity`, default `100`); optional `limit` (default `20`, clamped to `1..100`); returns the effective `capacity` plus the retained tombstones (`submissionId`, `attempt`, `priorStatus`, `redrives`, `purgedAt`) and never mutates the registry or appends a tombstone |
| `POST` | `/api/v1/utils/contact/submissions/{id}/abort` | Operator-fenced abort of one in-flight attempt: body `{ "attempt": n, "reason": "..." }` (`attempt` `@NotNull`, `@Min(1)`; `reason` `1..200` printable non-control characters) fences the abort to one generation; `200` with the `DEAD_LETTERED` snapshot carrying the bounded error `CONTACT_OPERATOR_ABORTED`; `400` `VALIDATION_ERROR` for a missing or non-positive generation or an invalid reason; `404` `CONTACT_SUBMISSION_NOT_FOUND`; `409` `CONTACT_TRANSITION_CONFLICT` for a stale generation or any row that is not a live `DISPATCHING` attempt (and is not an operator-aborted `DEAD_LETTERED` row at that attempt). A winning abort clears the lease and `nextRetryAt`, withdraws the lane entry, releases the client quota charge and the `pendingAttempts` slot exactly once, closes the attempt's `CONTACT_SUBMIT` entry exactly once with the `CONTACT_DEAD_LETTERED` detail, best-effort interrupts the captured worker without blocking under the registry lock, and appends exactly one payload-free `ContactAbortRecord` |
| `GET` | `/api/v1/utils/contact/submissions/aborts` | Read-only, payload-free listing of the bounded abort log newest first (capacity `100`, oldest record evicted first); optional `limit` (default `20`, clamped to `1..100`); returns the retained `ContactAbortRecord` rows (`submissionId`, `attempt`, `previousStatus`, `status`, `redrives`, `reason`, `abortedAt`) and never mutates the registry, appends a record or opens a journal entry |
| `POST` | `/api/v1/utils/contact/submissions/{id}/pause` | Operator-fenced pause of one queued or pre-dispatch row: body `{ "attempt": n, "reason": "..." }` (`attempt` `@NotNull`, `@Min(1)`; `reason` `1..200` printable non-control characters) fences the pause to one generation; `200` with the `PAUSED` snapshot carrying `pausedAt`/`pauseReason`, no `lastHeartbeatAt`, no `executionLeaseExpiresAt` and no lane entry; `400` `VALIDATION_ERROR` for a missing or non-positive generation or an invalid reason; `404` `CONTACT_SUBMISSION_NOT_FOUND`; `409` `CONTACT_TRANSITION_CONFLICT` for a stale generation or a row that is neither `QUEUED` nor a `DISPATCHING` row whose dispatch has not started. A winning pause releases the `pendingAttempts` slot exactly once, keeps the per-client active quota charge and the open `CONTACT_SUBMIT` journal entry, and fences every hand-off queued before it by bumping the row's dispatch epoch; pause releases the client's pending budget exactly once and resume re-takes it through the same per-client budget. A row left `PAUSED` past `pausedAt + utiltools.contact.max-pause-seconds` is expired by the guarded contact reaper as `FAILED` / `CONTACT_PAUSE_EXPIRED`, releasing the quota charge and closing the `CONTACT_SUBMIT` entry exactly once with `nextRetryAt` suppressed |
| `POST` | `/api/v1/utils/contact/submissions/{id}/resume` | Operator-fenced resume of a `PAUSED` row at the same attempt: body `{ "attempt": n }` (`@NotNull`, `@Min(1)`) fences the resume to one generation; `200` with the `DISPATCHING` snapshot at that attempt, `pausedAt`/`pauseReason` cleared and a fresh `lastHeartbeatAt`/`executionLeaseExpiresAt`; `400` `VALIDATION_ERROR` for a missing or non-positive generation; `404` `CONTACT_SUBMISSION_NOT_FOUND`; `409` `CONTACT_TRANSITION_CONFLICT` for a row that is not `PAUSED` or carries a stale generation, and for a resume arriving at or past `deadlineAt` (expiry wins: the row transitions `PAUSED` -> `FAILED` with `CONTACT_DEADLINE_EXCEEDED`, closing the journal entry and releasing the quota charge exactly once), and for a resume arriving at or past `pausedAt + utiltools.contact.max-pause-seconds` (expiry wins the same way: the row transitions `PAUSED` -> `FAILED` with `CONTACT_PAUSE_EXPIRED`, `pausedAt`/`pauseReason`/`nextRetryAt` cleared, the journal entry closed and the quota charge released exactly once, and the 409 carries that `FAILED` snapshot — it does so even while a dispatch gate is closed or the client is delivery-quarantined, so a closed gate can never pin an already-expired pause); `409` `CONTACT_DISPATCH_SUSPENDED` while the process-wide or per-client dispatch gate is closed and `429` `CONTACT_QUEUE_FULL` while the pending pool is saturated — both restore the exact prior `PAUSED` snapshot — while a client at its `utiltools.contact.max-pending-submissions-per-client` budget is `429` `CONTACT_PENDING_LIMIT_EXCEEDED` with bounded details `limit` and `pending` and the same byte-identical `PAUSED` snapshot. A winning resume re-takes exactly one `pendingAttempts` slot, bumps the dispatch epoch and never charges the client quota a second time |
| `POST` | `/api/v1/utils/contact/submissions/{id}/deadline/extend` | The operator exit from a deadline-failed submission: body `{ "attempt": n, "extensionSeconds": s, "reason": "..." }` (`attempt` `@NotNull`, `@Min(1)`; `extensionSeconds` `1..3600`; `reason` `1..200` printable non-control characters) fences the extension to one generation; atomically moves `deadlineAt` to `now + extensionSeconds`, extends `maxAttempts` to `attempt+1`, requeues `attempt+1` as `DISPATCHING` with a fresh lease and a new `CONTACT_SUBMIT` journal entry, increments the per-submission `deadlineExtensions` count bounded by `utiltools.contact.max-deadline-extensions` and appends exactly one payload-free `ContactDeadlineExtensionRecord` (`200`); `400` `VALIDATION_ERROR` before the service is entered; `404` `CONTACT_SUBMISSION_NOT_FOUND` for an unknown or already-purged id; `409` `CONTACT_TRANSITION_CONFLICT` when the row is not `FAILED` with `CONTACT_DEADLINE_EXCEEDED`, the generation is stale, the `deadlineAt` has not passed or the extension budget is spent; `409` `CONTACT_DISPATCH_SUSPENDED` while the process-wide or per-client dispatch gate is closed (no journal entry, no write); `429` `CONTACT_QUEUE_FULL`/`CONTACT_QUOTA_EXCEEDED` restores the exact prior `FAILED` snapshot, including the original `deadlineAt` and extension count |
| `GET` | `/api/v1/utils/contact/submissions/deadline-extensions` | Read-only, payload-free listing of the bounded deadline-extension log newest first (capacity `100`, oldest record evicted first); optional `limit` (default `20`, clamped to `1..100`); returns the retained `ContactDeadlineExtensionRecord` rows (`submissionId`, `previousAttempt`, `attempt`, `previousDeadlineAt`, `newDeadlineAt`, `deadlineExtensions`, `reason`, `extendedAt`) with the effective `limit` and `capacity`, never mutates the registry, appends a record or opens a journal entry, and is not captured by `GET /{id}` |
| `GET` | `/api/v1/utils/contact/submissions/delivery-quarantine` | Read-only, payload-free projection of the per-client delivery quarantine: effective `threshold`, `cooldownMs`, `maxTrackedClients`, the bounded aggregates (`trackedCount`, `openCount`, `halfOpenCount`, `probeInFlightCount`, `capacityRefusalCount`) and the entries keyed only by the opaque `quarantineId` (`state`, `consecutiveFailures`, `openedAt`, `nextProbeAt`, `halfOpen`, `probeInFlight`, `operatorResetCount`), oldest first and bounded by `utiltools.contact.delivery-quarantine-max-tracked-clients`; never exposes a client key or a submission payload, mutates nothing and opens no journal entry, and the literal `delivery-quarantine` segment resolves ahead of `GET /{id}` |
| `POST` | `/api/v1/utils/contact/submissions/delivery-quarantine/reset` | The operator exit from an open per-client delivery quarantine: body `{ "quarantineId": "...", "reason": "..." }` (`quarantineId` 1..64 printable characters, `reason` 1..200 printable non-control characters) is `400` `VALIDATION_ERROR` before any lookup, so the route is no existence oracle; `200` with the closed entry (`consecutiveFailures` reset to `0`, `operatorResetCount` incremented, no client key and no submission payload); `404` `CONTACT_DELIVERY_QUARANTINE_NOT_FOUND` for an unknown, evicted or disabled-feature id; `409` `CONTACT_DELIVERY_QUARANTINE_CONFLICT` with `details.kind` `PROBE_IN_FLIGHT` for a `HALF_OPEN` entry owned by an in-flight probe or `NOT_QUARANTINED` for a `CLOSED` entry, both leaving the entry byte-identical |

| `POST` | `/api/v1/utils/contact/submissions/{id}/heartbeat` | Renew a live `DISPATCHING` attempt's execution lease: body `{ "attempt": n }` (`@NotNull`, `@Min(1)`); `200` with the renewed `currentAttempt.lastHeartbeatAt` and `currentAttempt.executionLeaseExpiresAt`; `400` `BAD_REQUEST` for a missing or non-positive generation; `404` `CONTACT_SUBMISSION_NOT_FOUND`; `409` `CONTACT_TRANSITION_CONFLICT` when the row is not `DISPATCHING`, the generation is stale, the lease has already expired (a dead lease is never revived) or the submission is past its `deadlineAt`; journals one `CONTACT_HEARTBEAT` row |
| `DELETE` | `/api/v1/utils/contact/submissions/{id}` | Withdraw a submission before the dispatcher starts: `200` with the `CANCELLED` snapshot; `404` `CONTACT_SUBMISSION_NOT_FOUND`; `409` `CONTACT_TRANSITION_CONFLICT` while dispatch is in flight or the row is terminal (`DELIVERED` / `FAILED`). A repeat cancel of an already-`CANCELLED` row is idempotent and re-answers `200` with its `CANCELLED` snapshot |
| `GET` | `/api/v1/utils/contact/dispatch` | Read-only snapshot of the process-wide admission suspension gate: `suspended`, plus `suspensionId`, `suspendedAt` and `reason` while it is active (`suspended=false` and the gate fields omitted after a resume); never suspends, resumes, retries or mutates a submission row and writes no journal entry |
| `POST` | `/api/v1/utils/contact/dispatch/suspend` | Fence the gate with a caller-supplied `reason` of `1..200` printable characters: `200` with the active gate snapshot and a fresh `suspensionId`; `400` `VALIDATION_ERROR` for a missing, blank, oversize or control-character reason; `409` `CONTACT_DISPATCH_GATE_CONFLICT` (`details.kind` `ALREADY_SUSPENDED`) while a gate is already active, leaving the gate snapshot unchanged. Already-admitted `QUEUED`/`DISPATCHING` attempts keep dispatching, heartbeating, cancelling and being reaped; only new admissions are refused, and no row is rewritten |
| `POST` | `/api/v1/utils/contact/dispatch/resume` | Release the gate with the exact active `suspensionId`: `200` with `suspended=false` and the gate fields omitted; `400` `VALIDATION_ERROR` for a missing or blank token; `409` `CONTACT_DISPATCH_GATE_CONFLICT` with `details.kind` `TOKEN_MISMATCH` (a stale token) or `NOT_SUSPENDED` (no gate active), leaving the gate snapshot unchanged; after resume a due retry resumes at its `nextRetryAt` slot and no submission row is rewritten |
| `POST` | `/api/v1/utils/contact/dispatch/clients` | Suspend admissions for **one** client: body `{ "submissionId": "<selector>", "reason": "<1..200 printable chars>" }` resolves the selector submission to its normalized client key and answers `200` with `suspended=true`, the opaque `suspensionId`, the selector `submissionId`, `suspendedAt` and `reason` — never the client key; `400` `VALIDATION_ERROR` for a blank or oversize `submissionId` or a missing, blank, oversize or control-character `reason`; `404` `CONTACT_SUBMISSION_NOT_FOUND` for a missing or purged selector; `409` `CONTACT_DISPATCH_GATE_CONFLICT` with `details.kind` `PROCESS_WIDE_GATE_ACTIVE` (the process-wide gate is active), `ALREADY_SUSPENDED` (that client already has a gate) or `CLIENT_GATE_CAPACITY_EXCEEDED` (the bounded gate map is full — nothing is evicted). Drain-not-drop: already-admitted `QUEUED`/`DISPATCHING` attempts keep dispatching, heartbeating, cancelling and being reaped, other clients are unaffected, and no submission row or journal entry is written |
| `GET` | `/api/v1/utils/contact/dispatch/clients` | Read-only list of the active per-client gates, oldest first, bounded by `utiltools.contact.max-client-dispatch-gates` (default `100`): each element carries `suspensionId`, the selector `submissionId`, `suspendedAt` and `reason` and **never** the normalized client key; never suspends, resumes or rewrites a submission row |
| `POST` | `/api/v1/utils/contact/dispatch/clients/{suspensionId}/resume` | Release one client's gate with the exact live `suspensionId`: `200` with `suspended=false` and the retired gate echoed; `400` `VALIDATION_ERROR` for a blank token; `409` `CONTACT_DISPATCH_GATE_CONFLICT` with `details.kind` `TOKEN_MISMATCH` (a stale or retired token — a retired token can never release another client's gate) or `NOT_SUSPENDED` (no gate for that selector), leaving the gate map unchanged; a due retry for that client is admitted again at its `nextRetryAt` slot and no submission row is rewritten |
| `GET` | `/api/v1/utils/maintenance/scheduler` | Read-only scheduler status: configured `poolSize`, `threadNamePrefix`, `awaitTerminationSeconds`, plus live `activeThreadCount`, `completedTaskCount`, `queueDepth`; never schedules, cancels, or mutates a maintenance pass |
| `GET` | `/api/v1/utils/maintenance/passes` | Read-only per-pass quarantine status: one row per maintenance pass with `state` (`CLOSED` / `OPEN` / `HALF_OPEN`), `consecutiveFailures`, `lastOutcome`, `lastFailureAt`, `lastSuccessAt`, `nextProbeAt`, `succeeded`, `failed`, `skipped`, `suspended`, `lastSuspendedAt`, `abandonedAttemptId` (the wedged attempt, when one is alive), `detaches`, `lastDetachAt`, the per-pass gate view `passSuspended`, `passSuspensionId`, `passSuspendedAt`, `passSuspensionReason`, `passSuspendedTicks`, `lastPassSuspendedAt` (the pass's *own* gate, independent of the process-wide one), plus `auditSize`, `auditCapacity`, a bounded (`<= 20`) `recentTransitions` list of `at`, `pass`, `from`, `to`, `trigger`, and the process-wide `suspension` gate (`suspended`, `suspensionId`, `suspendedAt`, `reason`); never schedules, cancels, resets, suspends or mutates a maintenance pass |
| `POST` | `/api/v1/utils/maintenance/passes/{pass}/reset` | The only exit from a quarantined pass that has no probe in flight: one audited `OPEN` -> `CLOSED` transition (`200` with the updated pass row) gated on the operator's observed `expectedState` (`OPEN`) and `expectedConsecutiveFailures` (positive int); `400` `VALIDATION_ERROR` for a malformed body, `400` `BAD_REQUEST` for an unknown pass, `409` `PASS_RESET_CONFLICT` for a stale expectation, a live `HALF_OPEN` probe lease or a still-alive timed-out attempt |
| `POST` | `/api/v1/utils/maintenance/passes/{pass}/detach` | The fenced release of a timed-out attempt that ignores interruption: detaches the *named* abandoned attempt (`expectedAttemptId`, `1..64` printable characters, exactly as reported by `GET /passes`) from the pass slot exactly once with a `reason` of `1..200` printable characters (`200` with the updated pass row); `400` `VALIDATION_ERROR` for a malformed body, `400` `BAD_REQUEST` for an unknown pass, `409` `PASS_RESET_CONFLICT` with `details.reason` `NO_ABANDONED_ATTEMPT` / `ATTEMPT_ID_MISMATCH` and no state change; it is not a circuit transition and writes no audit row |
| `POST` | `/api/v1/utils/maintenance/suspend` | Operator fence around **all eight** passes: requires a `reason` of `1..200` printable characters (ISO control characters and blank values are `400` `VALIDATION_ERROR`) and returns the generated `suspensionId`, `suspendedAt` and `reason`; from then on every arriving tick is recorded as `SUSPENDED` without invoking a body or touching circuit state, failure counts, probe leases or success/failure counters; a second suspend while a gate is active is `409` `PASS_SUSPENSION_CONFLICT` and changes nothing |
| `POST` | `/api/v1/utils/maintenance/passes/{pass}/suspend` | Operator fence around **exactly one** pass: requires a `reason` of `1..200` printable characters (`400` `VALIDATION_ERROR` when blank, oversized or ISO-control-bearing, `400` `BAD_REQUEST` for an unknown pass) and returns that pass's own `pass`, `suspended`, `suspensionId`, `suspendedAt` and `reason`; from then on every arriving tick for that pass alone is recorded as `SUSPENDED` — the other seven passes, the circuit counters and the audit trail are untouched and the process-wide gate is neither read nor written. `409` `PASS_SUSPENSION_CONFLICT` with `details.kind` `PASS_ALREADY_SUSPENDED` (that pass already has its own gate), `PASS_ATTEMPT_ALIVE` (its timed-out attempt is still running, so the gate would hide it) or `PROCESS_WIDE_GATE_ACTIVE` (the global gate already governs all eight); a refusal changes nothing |
| `POST` | `/api/v1/utils/maintenance/passes/{pass}/resume` | The token-fenced release of **one** pass's own gate: requires the exact per-pass `suspensionId` that `POST /passes/{pass}/suspend` returned for that same pass (`400` `VALIDATION_ERROR` when blank, oversized or non-printable, `400` `BAD_REQUEST` for an unknown pass) and returns `suspended: false` with the interval it released; only that pass's map entry is removed — no circuit, cooldown, probe lease, counter, audit row or the process-wide gate moves, so a pass that was `OPEN` stays `OPEN`. `409` `PASS_SUSPENSION_CONFLICT` with `details.kind` `TOKEN_MISMATCH` (wrong or other pass's token), `NOT_SUSPENDED` (no per-pass gate is registered) or `PROCESS_WIDE_GATE_ACTIVE`; every pass row is left byte-identical |
| `POST` | `/api/v1/utils/maintenance/resume` | The token-fenced release of the gate: requires the exact active `suspensionId`; a missing, blank, oversized or stale token, or a resume with no gate active, is `409` `PASS_SUSPENSION_CONFLICT` and leaves the gate and every pass row byte-identical; resume resets no circuit, cooldown, probe lease or counter, so a pass that was `OPEN` stays `OPEN` |
| `GET` | `/api/v1/utils/resilience` | Inspect live circuit breaker state, failure/success counters, cooldown, probe claim, transitions, per-fingerprint state and fallback cache stats |
| `POST` | `/api/v1/utils/resilience/probe` | Drive one guarded JSONPath probe in the HALF_OPEN window for the X-Client-Fingerprint breaker; `json` is capped at 1,000,000 characters (`400 VALIDATION_ERROR` past it) and `jsonPath` is capped at 4096 characters (`400 VALIDATION_ERROR` past it), both refused before any JSONPath evaluation or breaker probe; an absent body or a blank field falls back to `{"probe":true}` / `$.probe` |
| `POST` | `/api/v1/utils/resilience/reset` | Operator reset of exactly one quarantined fingerprint: requires the `X-Client-Fingerprint` header (`[A-Za-z0-9_.:-]{1,64}`) and a body with `expectedState` = `OPEN` plus the live `expectedConsecutiveFailures` (positive int); closes that fingerprint `OPEN` -> `CLOSED`, writes exactly one `OPERATOR_RESET` transition row and returns the post-reset snapshot (`state` `CLOSED`, `consecutiveFailures` `0`, `consecutiveSuccesses` `0`, `resetAt` / `probeLeaseExpiresAt` `null`, `probeInFlight` `false`, `transition`) with that row; `400` `BAD_REQUEST` for a missing, blank or malformed header or for a body that cannot be decoded as JSON, `400` `VALIDATION_ERROR` for a decoded body that fails validation, `409` `PASS_RESET_CONFLICT` with `details.reason` `COUNT_MISMATCH` for a stale failure count, `STATE_MISMATCH` for a non-`OPEN` target, `UNKNOWN_PASS` for an unknown fingerprint or `LIVE_PROBE` for a live `HALF_OPEN` probe lease (nothing is mutated); an operator action, so no `OperationType` journal entry is written |
| `GET` | `/api/v1/utils/rate-limit/status` | Read the caller's sliding-window limit, remaining, resetAt and allowed without consuming rate limit budget |
| `GET` | `/api/v1/utils/bulkhead/status` | Read-only inspection of the process-wide inbound request bulkhead |
| `GET` | `/api/v1/utils/bulkhead/quarantine` | Read-only inspection of the per-client quarantine registry: the effective `threshold`/`cooldownMs`, the `quarantinedClients`/`halfOpenClients`/`trackedClients` aggregates, a bounded `entries` list keyed by opaque `quarantineId` (`state`, `consecutiveFailures`, `openedAt`, `nextProbeAt`, `halfOpen` — never the raw client key) and a bounded newest-first `transitions` log; reachable while the bulkhead is saturated |
| `POST` | `/api/v1/utils/bulkhead/quarantine/{quarantineId}/reset` | Operator reset of **exactly one** quarantined client: requires a body with `expectedState` (`OPEN`/`HALF_OPEN`/`CLOSED`) and the live `expectedConsecutiveFailures`, and is fenced on id, state, counter and any live `HALF_OPEN` probe; closes that entry to `CLOSED` and returns the reset `quarantineId`, `previousState`, `state` (`CLOSED`), `consecutiveFailures` (`0`), `operatorResetCount` and the reset instant `at`; `404` `BULKHEAD_QUARANTINE_NOT_FOUND` for an unknown id, `409` `BULKHEAD_QUARANTINE_CONFLICT` with `details.reason` `STATE_MISMATCH`/`COUNT_MISMATCH`/`LIVE_PROBE` when a fence refuses (nothing is mutated), and `400` `VALIDATION_ERROR` for a missing, `null` or negative `expectedConsecutiveFailures` — request validation precedes the `quarantineId` lookup, so a malformed body is never reported as `404`/`409`; reachable while the bulkhead is saturated |
| `GET` | `/api/v1/utils/bulkhead/drain` | Read the process-wide operator drain gate: `draining`, `drainId` (while closed), `drainedAt` (`ISO-8601`, while closed), `reason` (while closed) plus the live `active`, `waiting` and `maxConcurrent` counts; read-only, so it mutates nothing, consumes no permit and grants none |
| `POST` | `/api/v1/utils/bulkhead/drain/suspend` | Close the drain gate: requires a `reason` of `1..200` printable non-control characters (`400` `VALIDATION_ERROR` otherwise, mutating nothing); fails every parked waiter promptly with `DRAINING` without charging a quarantine failure, keeps the permits already granted valid, and returns the closed gate snapshot with its one-time `drainId`; `409` `BULKHEAD_DRAIN_CONFLICT` with `details.kind` `ALREADY_DRAINING` while a gate is already active |
| `POST` | `/api/v1/utils/bulkhead/drain/resume` | Reopen the drain gate: requires the exact live one-time `drainId` (`1..64` printable non-control characters, `400` `VALIDATION_ERROR` otherwise); clears the gate and token without touching active permits, quarantine state or counters and reopens admission immediately; `409` `BULKHEAD_DRAIN_CONFLICT` with `details.kind` `NOT_DRAINING` when no gate is active and `TOKEN_MISMATCH` for a wrong or retired token, mutating nothing |

---

## 📖 Detailed Endpoint Guides & Examples

### Standard Response Format
Every endpoint returns a unified JSON envelope:
```json
{
  "success": true,
  "message": "Operation successful",
  "data": { ... },
  "requestId": "9f3c1a7e-5b2d-4c8a-9e10-2f6d4b8a1c33",
  "timestamp": "2026-10-31T00:50:38.707903775Z"
}
```

Every response — success **and** error — carries the correlation id of the request in both
the `X-Request-Id` response header and the `requestId` envelope field. Send your own
`X-Request-Id` (8–64 chars of `A-Z a-z 0-9 _ -`) to keep your own trace id, otherwise the
server generates a UUID.

---

### 1. DateTime & Timezone Utility

#### A. Convert Datetime Across Timezones
Supports:
- Epoch milliseconds (e.g., `1730335200000`)
- Epoch seconds (e.g., `1730335200`)
- ISO-8601 strings (e.g., `2026-01-01T15:00:00Z`)
- Optional `inputFormat` request field to force the interpretation of `input` — one of `EPOCH_SECONDS`, `EPOCH_MILLIS`, `ISO_8601` (case-insensitive). Omit it, send `null`, or send a blank string to keep auto-detection (numeric values are treated as epoch millis when the digit count exceeds 11, otherwise as epoch seconds).
- Target IANA timezones (e.g., `Asia/Tokyo`, `America/New_York`, `Europe/London`, `UTC`)
- Optional custom formatting pattern (e.g., `yyyy-MM-dd HH:mm:ss`)
- **Bounds:** `input` is at most 256 characters, `targetTimeZone` at most 64, `customPattern` at most 128 and `inputFormat` at most 32. A value past its cap is rejected with HTTP `400` and `error` = `VALIDATION_ERROR` before the convert service runs, so no `DATETIME_CONVERT` entry is added to the audit journal.

```bash
curl -X POST http://localhost:8080/api/v1/utils/datetime/convert \
  -H "Content-Type: application/json" \
  -d '{
    "input": "1730335200000",
    "targetTimeZone": "Asia/Tokyo",
    "customPattern": "yyyy-MM-dd HH:mm:ss"
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "DateTime converted successfully",
  "data": {
    "epochMillis": 1730335200000,
    "epochSeconds": 1730335200,
    "isoUtc": "2024-10-31T00:40:00Z",
    "targetTimeZone": "Asia/Tokyo",
    "formattedTarget": "2024-10-31 09:40:00"
  },
  "timestamp": "2026-10-30T16:50:38.707903775Z"
}
```

**Force the input format (optional `inputFormat`):**

`inputFormat` pins the interpretation of `input` instead of relying on digit-count auto-detection. It is useful when the units are ambiguous — for example `1000000000` is auto-detected as epoch **seconds** (2001-09-09T01:46:40Z), while `"inputFormat": "EPOCH_MILLIS"` reads it as epoch millis (1970-01-12T13:46:40Z). Allowed values (case-insensitive) are `EPOCH_SECONDS`, `EPOCH_MILLIS` and `ISO_8601`.

```bash
# EPOCH_SECONDS: a 10-digit value is read as seconds
curl -X POST http://localhost:8080/api/v1/utils/datetime/convert \
  -H "Content-Type: application/json" \
  -d '{
    "input": "1730335200",
    "inputFormat": "EPOCH_SECONDS",
    "targetTimeZone": "Asia/Tokyo"
  }'

# EPOCH_MILLIS: a 13-digit value (or a pre-1973 value) is read as milliseconds
curl -X POST http://localhost:8080/api/v1/utils/datetime/convert \
  -H "Content-Type: application/json" \
  -d '{
    "input": "1730335200000",
    "inputFormat": "EPOCH_MILLIS",
    "targetTimeZone": "Asia/Tokyo"
  }'

# ISO_8601: numeric heuristics are bypassed entirely
curl -X POST http://localhost:8080/api/v1/utils/datetime/convert \
  -H "Content-Type: application/json" \
  -d '{
    "input": "2024-10-31T09:40:00+09:00",
    "inputFormat": "ISO_8601",
    "targetTimeZone": "Asia/Tokyo"
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "DateTime converted successfully",
  "data": {
    "epochMillis": 1730335200000,
    "epochSeconds": 1730335200,
    "isoUtc": "2024-10-31T00:40:00Z",
    "targetTimeZone": "Asia/Tokyo",
    "formattedTarget": "2024-10-31T09:40:00+09:00"
  },
  "timestamp": "2026-10-30T16:50:38.707903775Z"
}
```

If `input` does not match the forced `inputFormat` (an ISO-8601 string sent with `EPOCH_MILLIS`, a numeric value sent with `ISO_8601`, or a value outside the representable range, since the response also reports `epochMillis` and `EPOCH_SECONDS` therefore accepts at most `±9223372036854775`) the endpoint answers HTTP 400 with `error` = `BAD_REQUEST`. An unrecognised `inputFormat` answers HTTP 400 with `error` = `VALIDATION_ERROR` and the allowed values in `details`:

```bash
curl -X POST http://localhost:8080/api/v1/utils/datetime/convert \
  -H "Content-Type: application/json" \
  -d '{
    "input": "1730335200000",
    "inputFormat": "BOGUS"
  }'
```

```json
{
  "success": false,
  "message": "Validation failed",
  "error": "VALIDATION_ERROR",
  "details": [
    "inputFormat must be one of EPOCH_SECONDS, EPOCH_MILLIS, ISO_8601"
  ],
  "timestamp": "2026-10-30T16:50:38.707903775Z"
}
```

#### B. Calculate Difference Between Two Datetimes
Computes days, total hours, total minutes, total seconds, milliseconds, and human-readable text.

- **Bounds:** `start` and `end` are each at most 256 characters. A value past its cap is rejected with HTTP `400` and `error` = `VALIDATION_ERROR` before the diff service runs, so no `DATETIME_DIFF` entry is added to the audit journal.

```bash
curl -X POST http://localhost:8080/api/v1/utils/datetime/diff \
  -H "Content-Type: application/json" \
  -d '{
    "start": "2026-01-01T00:00:00Z",
    "end": "2026-01-03T12:30:00Z"
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "DateTime difference calculated successfully",
  "data": {
    "days": 2,
    "hours": 60,
    "minutes": 3630,
    "seconds": 217800,
    "millis": 217800000,
    "humanReadable": "2 days 12 hours 30 minutes 0 seconds"
  },
  "timestamp": "2026-10-30T16:50:38.765157734Z"
}
```

#### C. Get Current Global Time
```bash
curl "http://localhost:8080/api/v1/utils/datetime/current?timeZone=Asia/Taipei"
```

**Response:**
```json
{
  "success": true,
  "message": "Current time retrieved successfully",
  "data": {
    "epochMillis": 1793379038802,
    "epochSeconds": 1793379038,
    "utc": "2026-10-30T16:50:38.802177453Z",
    "local": "2026-10-31T00:50:38.802177453+08:00",
    "timeZone": "Asia/Taipei"
  },
  "timestamp": "2026-10-30T16:50:38.802324893Z"
}
```


#### D. Shift a Datetime (DST-aware)
Applies a signed `amount` of `unit` (`YEARS`, `MONTHS`, `WEEKS`, `DAYS`, `HOURS`, `MINUTES`, `SECONDS`) to `input`
using calendar arithmetic inside `targetTimeZone`, so month-end clamping and daylight-saving transitions are handled
for you. `amount = 0` is rejected; negative amounts subtract. Optional `customPattern` (e.g. `dd MMM yyyy HH:mm z`)
overrides the default ISO-8601 rendering of `formattedTarget`.

- **Bounds:** `input` is at most 256 characters, `targetTimeZone` at most 64 and `customPattern` at most 128. A value past its cap is rejected with HTTP `400` and `error` = `VALIDATION_ERROR` before the shift service runs, so no `DATETIME_SHIFT` entry is added to the audit journal.

```bash
curl -X POST http://localhost:8080/api/v1/utils/datetime/shift \
  -H "Content-Type: application/json" \
  -d '{
    "input": "2026-01-31T12:00:00Z",
    "targetTimeZone": "UTC",
    "amount": 1,
    "unit": "MONTHS"
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "DateTime shifted successfully",
  "data": {
    "epochMillis": 1772280000000,
    "epochSeconds": 1772280000,
    "isoUtc": "2026-02-28T12:00:00Z",
    "targetTimeZone": "UTC",
    "formattedTarget": "2026-02-28T12:00:00Z",
    "appliedAmount": 1,
    "appliedUnit": "MONTHS"
  },
  "timestamp": "2026-10-30T16:50:38.802324893Z"
}
```


January 31 + 1 month clamps to February 28. DST is applied in the target zone, so a spring-forward gap is skipped
rather than silently shifting an hour:

```bash
curl -X POST http://localhost:8080/api/v1/utils/datetime/shift \
  -H "Content-Type: application/json" \
  -d '{
    "input": "2026-03-08T01:30:00-05:00",
    "targetTimeZone": "America/New_York",
    "amount": 1,
    "unit": "HOURS"
  }'
```

```json
{
  "success": true,
  "message": "DateTime shifted successfully",
  "data": {
    "epochMillis": 1772955000000,
    "epochSeconds": 1772955000,
    "isoUtc": "2026-03-08T07:30:00Z",
    "targetTimeZone": "America/New_York",
    "formattedTarget": "2026-03-08T03:30:00-04:00",
    "appliedAmount": 1,
    "appliedUnit": "HOURS"
  },
  "timestamp": "2026-10-30T16:50:38.802324893Z"
}
```

#### E. List Timezones (IANA Catalog)
Discovers valid `timeZone` ids — and their current UTC offsets — before calling `/convert`, `/current`, or `/shift`.

| Query param | Required | Default | Notes |
| :---------- | :------- | :------ | :---- |
| `prefix` | no | *(none)* | Case-insensitive, trimmed prefix filter (e.g. `Asia`, `America/New`) |
| `limit` | no | `50` | Whole number `1`–`200`; out-of-range or non-numeric values return HTTP 400 |

Results are sorted lexicographically and all offsets are computed from a single captured instant.

```bash
curl "http://localhost:8080/api/v1/utils/datetime/timezones?prefix=Asia&limit=3"
```

**Response:**
```json
{
  "success": true,
  "message": "Timezones retrieved successfully",
  "data": {
    "prefix": "Asia",
    "limit": 3,
    "total": 99,
    "timeZones": [
      {
        "timeZone": "Asia/Aden",
        "offset": "+03:00",
        "offsetSeconds": 10800,
        "localDateTime": "2026-10-30T19:50:38+03:00"
      },
      {
        "timeZone": "Asia/Almaty",
        "offset": "+05:00",
        "offsetSeconds": 18000,
        "localDateTime": "2026-10-30T21:50:38+05:00"
      },
      {
        "timeZone": "Asia/Amman",
        "offset": "+03:00",
        "offsetSeconds": 10800,
        "localDateTime": "2026-10-30T19:50:38+03:00"
      }
    ]
  },
  "timestamp": "2026-10-30T16:50:38.802324893Z"
}
```

**Error example** (`limit=201`):
```json
{
  "success": false,
  "message": "Limit must be between 1 and 200, got: 201",
  "error": "BAD_REQUEST",
  "timestamp": "2026-10-30T16:50:38.802324893Z"
}
```

#### F. Parse / Format ISO-8601 Durations
Turns an ISO-8601 duration into components plus total seconds (`PARSE`), or turns signed seconds/nanos back into
canonical ISO-8601 text (`FORMAT`). Parsing accepts an optional leading `+`/`-` and the week, day, hour, minute and
second designators, including fractional seconds (`P2W`, `P1DT2H30M`, `PT1.5S`, `PT0S`); weeks are expanded into
days. `input` is capped at 64 characters by bean validation, so an over-limit `input` returns HTTP 400 with `error`
`VALIDATION_ERROR` and the detail `input must be at most 64 characters` before the call is journalled; malformed or
unsupported-unit input within the cap and calendar-dependent units (`P1Y`, `P1M`) or a bare `P` still return 400
`BAD_REQUEST` and are journalled as `FAILED`.
Every call is journalled as `DATETIME_DURATION` and replays deterministically.

```bash
curl -X POST http://localhost:8080/api/v1/utils/datetime/duration \
  -H "Content-Type: application/json" \
  -d '{
    "action": "PARSE",
    "input": "P1DT2H30M"
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "DateTime duration processed successfully",
  "data": {
    "action": "PARSE",
    "input": "P1DT2H30M",
    "iso": "P1DT2H30M",
    "negative": false,
    "days": 1,
    "hours": 2,
    "minutes": 30,
    "seconds": 0,
    "nanos": 0,
    "totalSeconds": 95400
  },
  "timestamp": "2026-10-30T16:50:38.802324893Z"
}
```

`FORMAT` goes the other way and keeps the sign, so `{"action": "FORMAT", "seconds": -5400}` answers
`"iso": "-PT1H30M"`, while `{"action": "FORMAT", "seconds": 1, "nanos": 500000000}` answers `"iso": "PT1.5S"`.


#### G. Generate a Calendar Date Range
Enumerates the calendar dates between two dates so clients no longer need to loop `/shift`. Both boundaries are
`yyyy-MM-dd` strings (`startDate` required, `endDate` required), and the result is a deterministic, ordered list of
`yyyy-MM-dd` dates.

| Field | Required | Default | Notes |
| :---- | :------- | :------ | :---- |
| `startDate` | yes | *(none)* | `yyyy-MM-dd` local date; point `0` of the range |
| `endDate` | yes | *(none)* | `yyyy-MM-dd` local date; must not be before `startDate` |
| `unit` | no | `DAYS` | Case-insensitive `DAYS`, `WEEKS`, `MONTHS` or `YEARS`; blank means `DAYS` |
| `step` | no | `1` | Whole number `1`–`1000`; point `i` = `startDate.plus(i * step, unit)` |
| `inclusive` | no | `true` | Only stepped points are emitted, so `endDate` is never appended: with `true` a stepped point equal to `endDate` is kept, with `false` it is dropped too |

Every point is computed from `startDate`, not from the previous point, so calendar clamping stays anchored to the
start: with `startDate=2026-01-31` and `unit=MONTHS` the points are `2026-01-31`, `2026-02-28`, `2026-03-31`, … A
leap-day start (`2024-02-29`, `unit=YEARS`) yields `2024-02-29`, `2025-02-28`, `2026-02-28`. The response is bounded at
**1000 points**; a request that would need a 1001st point is rejected with HTTP 400 rather than truncated. Each call is
journalled as `DATETIME_RANGE` and replays deterministically.

```bash
curl -X POST http://localhost:8080/api/v1/utils/datetime/range \
  -H "Content-Type: application/json" \
  -d '{
    "startDate": "2026-01-31",
    "endDate": "2026-04-30",
    "unit": "MONTHS"
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "Date range generated successfully",
  "data": {
    "startDate": "2026-01-31",
    "endDate": "2026-04-30",
    "unit": "MONTHS",
    "step": 1,
    "inclusive": true,
    "count": 4,
    "dates": [
      "2026-01-31",
      "2026-02-28",
      "2026-03-31",
      "2026-04-30"
    ]
  },
  "timestamp": "2026-10-30T16:50:38.802324893Z"
}
```

Only stepped points are ever emitted, so `endDate` is never appended: `startDate=2026-01-01`, `endDate=2026-01-05`,
`step=3` yields `2026-01-01` and `2026-01-04`, and `2026-01-05` is absent even when `inclusive=true`. A stepped
point that lands exactly on `endDate` is kept when `inclusive=true` and dropped when `inclusive=false`, so
`startDate == endDate` yields a single point (inclusive) or an empty list (exclusive). A reversed range, an
unparseable date, or a `step` outside `1`–`1000` returns HTTP 400.

#### H. Detect Overlap Between Two Datetime Intervals
Given two intervals `[startA, endA)` and `[startB, endB)`, `POST /api/v1/utils/datetime/overlap`
reports whether the half-open intersection is non-empty and, when it is, its UTC bounds and width in
milliseconds. Each bound accepts the same auto-detect grammar as `POST /api/v1/utils/datetime/diff`
(ISO-8601, epoch seconds, epoch millis), and each interval must satisfy `start < end`; a reversed or
zero-length interval returns HTTP 400. When the intervals are disjoint, the response carries
`overlap=false`, `null` `overlapStart`/`overlapEnd` and `overlapMillis=0` — an empty intersection is a
valid result, not an error. The intersection is `max(startA, startB)` to `min(endA, endB)`, so
touching boundaries (`endA == startB`) are disjoint. The operation is journalled as `DATETIME_OVERLAP`
and is deterministic, so audit replay of a succeeded entry reports `VERIFIED`.

- **Bounds:** `startA`, `endA`, `startB` and `endB` are each at most 256 characters. A value past its cap is rejected with HTTP `400` and `error` = `VALIDATION_ERROR` before the overlap service runs, so no `DATETIME_OVERLAP` entry is added to the audit journal.

```bash
curl -X POST https://localhost:8080/api/v1/utils/datetime/overlap \
  -H "Content-Type: application/json" \
  -d '{
        "startA": "2024-10-01T00:00:00Z",
        "endA":   "2024-10-05T00:00:00Z",
        "startB": "2024-10-03T00:00:00Z",
        "endB":   "2024-10-07T00:00:00Z"
      }'
```

```json
{
  "status": "SUCCESS",
  "message": "DateTime overlap calculated successfully",
  "data": {
    "overlap": true,
    "overlapStart": "2024-10-03T00:00:00Z",
    "overlapEnd": "2024-10-05T00:00:00Z",
    "overlapMillis": 172800000
  },
  "error": null
}
```

When the intervals do not overlap (for example `startB=2024-10-05T00:00:00Z`, `endB=2024-10-07T00:00:00Z`
against the interval above, which only touches at `2024-10-05T00:00:00Z`), the `data` object is
`{ "overlap": false, "overlapStart": null, "overlapEnd": null, "overlapMillis": 0 }`.

### Cron Next-Run Planning

Given a cron `expression` and an anchor `from`, `POST /api/v1/utils/datetime/cron/next` expands
the schedule into exactly `count` occurrences strictly after `from`, computed with Spring's
`CronExpression` in the requested IANA `timeZone`.

- **Expression forms:** 6-field (`seconds minutes hours day-of-month month day-of-week`, e.g.
  `0 0 12 * * *`), 5-field (the same without seconds; seconds default to `0`, e.g. `0 12 * * *`),
  and Spring macros such as `@daily`, `@hourly`, `@midnight`. Non-Spring dialects (Quartz 7-field,
  `L`, `#`, `?`) are rejected.
- **Bounds:** `expression` is non-blank and at most 128 characters; `from` uses the same
  auto-detect grammar as `diff` and is at most 256 characters; `timeZone` is optional, defaults to
  `UTC` and is at most 64 characters; `count` is optional, defaults to `5` and must be `1..100`.
  A value past its cap is rejected with HTTP `400` and `error` = `VALIDATION_ERROR` before the cron
  service runs, so no `DATETIME_CRON_NEXT` entry is added to the audit journal; invalid values
  within the caps return the standard `400 BAD_REQUEST` envelope.
- **DST-aware ordering:** each occurrence is resolved through `ZonedDateTime` in the requested
  zone, so a wall-clock hour survives DST transitions (the UTC instants drift, the local time
  does not). Runs are strictly increasing.

```bash
curl -X POST http://localhost:8080/api/v1/utils/datetime/cron/next \
  -H "Content-Type: application/json" \
  -d '{
    "expression": "0 0 12 * * *",
    "from":       "2026-01-01T00:00:00Z",
    "timeZone":   "UTC",
    "count":      3
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "Cron schedule expanded successfully",
  "data": {
    "expression": "0 0 12 * * *",
    "from": "2026-01-01T00:00:00Z",
    "timeZone": "UTC",
    "count": 3,
    "runs": [
      { "utcIsoInstant": "2026-01-01T12:00:00Z", "localDateTime": "2026-01-01T12:00:00Z", "epochMillis": 1767268800000 },
      { "utcIsoInstant": "2026-01-02T12:00:00Z", "localDateTime": "2026-01-02T12:00:00Z", "epochMillis": 1767355200000 },
      { "utcIsoInstant": "2026-01-03T12:00:00Z", "localDateTime": "2026-01-03T12:00:00Z", "epochMillis": 1767441600000 }
    ]
  }
}
```

---

### 2. Cryptography & Encoding Utility

#### A. Standard Hash Digest (SHA-256)
Supported algorithms: `SHA-224`, `SHA-256`, `SHA-384`, `SHA-512`, `SHA-512/224`, `SHA-512/256`, `SHA3-256`, `SHA3-384`, `SHA3-512`, `MD5`, `SHA-1` (case-insensitive).
The SHA-3 family is computed with the JDK 21 FIPS 202 `SHA3-256` / `SHA3-384` / `SHA3-512` digests, and their keyed variants are reported under the JCE HMAC names `HmacSHA3-256`, `HmacSHA3-384` and `HmacSHA3-512`.
The SHA-512 family additionally includes the standard truncated digests `SHA-512/224` (28-byte / 56-hex) and `SHA-512/256` (32-byte / 64-hex), computed with the JDK 21 `SHA-512/224` / `SHA-512/256` digests; the aliases `SHA512/224` and `SHA512/256` are accepted case-insensitively, and their keyed variants are reported as `HmacSHA512/224` and `HmacSHA512/256`.

```bash
curl -X POST http://localhost:8080/api/v1/utils/crypto/hash \
  -H "Content-Type: application/json" \
  -d '{
    "algorithm": "SHA-256",
    "content": "Hello World"
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "Hash generated successfully",
  "data": {
    "algorithm": "SHA-256",
    "digest": "a591a6d40bf420404a011733cfb7b190d62c65bf0bcda32b57b277d9ad9f146e",
    "isHmac": false
  },
  "timestamp": "2026-10-30T16:50:38.834878322Z"
}
```

#### B. HMAC-SHA256 Signature
Include `secretKey` to automatically compute a keyed HMAC signature:

```bash
curl -X POST http://localhost:8080/api/v1/utils/crypto/hash \
  -H "Content-Type: application/json" \
  -d '{
    "algorithm": "SHA-256",
    "content": "Hello World",
    "secretKey": "my-secret"
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "Hash generated successfully",
  "data": {
    "algorithm": "HmacSHA256",
    "digest": "820254804a971bc380e5f4d44177fdf729c70386997e8b901b7a83054d4043b9",
    "isHmac": true
  },
  "timestamp": "2026-10-30T16:50:38.870474141Z"
}
```

`content` and `secretKey` are capped at 8192 characters — enforced by bean validation (`VALIDATION_ERROR`, HTTP
`400`, before the service runs and before any journal entry is opened) and re-checked by the service guard
(`BAD_REQUEST`) so a direct, non-HTTP caller cannot bypass it. A `null` or blank `secretKey` still selects the
plain digest (`isHmac=false`); a non-blank one of at most 8192 characters selects the HMAC. The caps bound new
requests only — they are not retroactive to `CRYPTO_HASH` journal entries stored before they existed.

#### C. Base64 Encode / Decode
```bash
# Encode
curl -X POST http://localhost:8080/api/v1/utils/crypto/base64 \
  -H "Content-Type: application/json" \
  -d '{
    "action": "ENCODE",
    "content": "Hello World",
    "urlSafe": false
  }'

# Decode
curl -X POST http://localhost:8080/api/v1/utils/crypto/base64 \
  -H "Content-Type: application/json" \
  -d '{
    "action": "DECODE",
    "content": "SGVsbG8gV29ybGQ="
  }'
```

`content` is capped at 8192 characters — enforced by bean validation (`VALIDATION_ERROR`) and re-checked by
the service guard (`BAD_REQUEST`) so a direct, non-HTTP caller cannot bypass it. The same cap applies to
`POST /api/v1/utils/crypto/base32`, so all three codecs share one documented posture.

**Decoding rules:** `DECODE` trims `content` before Base64 decoding, applies the standard or the URL-safe
alphabet per `urlSafe`, and then requires the decoded bytes to be valid UTF-8; malformed UTF-8 (for example the
bytes `C3 28`, a lone `FF`, or a truncated multi-byte sequence) is rejected with HTTP `400` and error
`BAD_REQUEST` and message `Invalid Base64 content: decoded bytes are not valid UTF-8` — it never returns a
result containing the replacement character `U+FFFD`.

**Response:**
```json
{
  "success": true,
  "message": "Base64 operation completed successfully",
  "data": {
    "action": "ENCODE",
    "result": "SGVsbG8gV29ybGQ="
  },
  "timestamp": "2026-10-30T16:50:38.923723150Z"
}
```

#### D. Base58 Encode / Decode
`POST /api/v1/utils/crypto/base58` is the Bitcoin/IPFS/Solana alphabet
(`123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz`) over UTF-8 bytes: encoding emits one leading `1`
per leading `0x00` byte, and decoding restores those leading zero bytes. Any character outside the alphabet
(`0`, `O`, `I`, `l`, `+`, `/`, ...) or bytes that are not well-formed UTF-8 are rejected with
`400 BAD_REQUEST`.

`content` is capped at 8192 characters — enforced by bean validation (`VALIDATION_ERROR`) and re-checked by
the service guard (`BAD_REQUEST`) so a direct, non-HTTP caller cannot bypass it. Two documented limits: an
unpaired UTF-16 surrogate is substituted with `?` by the UTF-8 conversion rather than rejected (the
round-trip guarantee covers valid UTF-8 text), and content made *only* of NUL characters round-trips as `"1"`
in the service but is rejected over HTTP because `@NotBlank` is trim-based.

```bash
# Encode
curl -X POST http://localhost:8080/api/v1/utils/crypto/base58 \
  -H "Content-Type: application/json" \
  -d '{
    "action": "ENCODE",
    "content": "Hello World!"
  }'

# Decode
curl -X POST http://localhost:8080/api/v1/utils/crypto/base58 \
  -H "Content-Type: application/json" \
  -d '{
    "action": "DECODE",
    "content": "2NEpo7TZRRrLZSi2U"
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "Base58 operation completed successfully",
  "data": {
    "action": "ENCODE",
    "result": "2NEpo7TZRRrLZSi2U"
  },
  "timestamp": "2026-10-30T16:50:38.923723150Z"
}
```

#### D2. Base85 (RFC 1924) Encode / Decode
`POST /api/v1/utils/crypto/base85` is the RFC 1924 alphabet
(``0-9A-Za-z!#$%&()*+-;<=>?@^_`{|}~``, 85 characters, index `0` = `'0'` … index `56` = `'u'` … index `84` = `'~'`)
applied to UTF-8 bytes in **4-byte big-endian groups**: each group is read as an unsigned 32-bit integer and
emitted as exactly 5 base-85 digits (most significant first).

- **Encoding** a final partial group zero-pads it to 4 bytes and emits `ceil(5n/4)` characters, where `n` is the
  length of the content in bytes — so 1 byte → 2 characters, 2 bytes → 3, 3 bytes → 4 and 4 bytes → 5. The
  padding bytes are *not* transmitted, only the leading characters of the group, so `"foo"` (3 bytes) encodes to
  `W^Zo` (4 characters).
- **Decoding** re-pads a short final group with the brief-mandated pad digit `'u'` (index 56 — not `'~'`, which is
  the alphabet maximum) and then rounds the
  recovered integer to the **nearest multiple of `256^r`** (`r` = number of missing bytes) instead of truncating
  it. Rounding is what makes the round-trip exact: the `'u'` padding alone is only an approximation for about a
  third of partial final groups, so truncation would lose the low-order byte. Text of an impossible length
  (`5k+1` characters) and characters outside the alphabet (space, `:`, `[`, `]`, `"`, `'`, `\`, `/`, `@` …) are
  rejected with `400 BAD_REQUEST`, as are decoded bytes that are not well-formed UTF-8.

`content` is capped at 8192 characters — enforced by bean validation (`VALIDATION_ERROR`) and re-checked by the
service guard (`BAD_REQUEST`) so a direct, non-HTTP caller cannot bypass it. As with Base58, an unpaired UTF-16
surrogate is substituted with `?` by the UTF-8 conversion (the round-trip guarantee covers valid UTF-8 text). The
cap is on `content` in *characters* while the codec works on *bytes*, so there is **no separate cap on the encoded
result**: 8192 characters of 4-byte UTF-8 text is 32,768 bytes and encodes to 40,960 characters.

```bash
# Encode
curl -X POST http://localhost:8080/api/v1/utils/crypto/base85 \
  -H "Content-Type: application/json" \
  -d '{
    "action": "ENCODE",
    "content": "Hello"
  }'

# Decode
curl -X POST http://localhost:8080/api/v1/utils/crypto/base85 \
  -H "Content-Type: application/json" \
  -d '{
    "action": "DECODE",
    "content": "NM&qnZv"
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "Base85 operation completed successfully",
  "data": {
    "action": "ENCODE",
    "result": "NM&qnZv"
  },
  "timestamp": "2026-12-09T05:10:00.000000000Z"
}
```

#### D3. Base45 (RFC 9285) Encode / Decode
`POST /api/v1/utils/crypto/base45` is the RFC 9285 alphabet
(`0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:`, 45 characters, index `0` = `'0'` … index `36` = `' '` … index
`44` = `':'`) applied to UTF-8 bytes in **2-byte big-endian groups**, written **least-significant digit first**.

- **Encoding** emits three characters per full 2-byte group (`c + 45*b + 45*45*a` for the 16-bit value
  `a*256 + b`) and two characters for a final single byte, so the output is `3 * (n / 2) + 2 * (n % 2)`
  characters — `"Hello!!"` → `%69 VD92EX0`, `"base-45"` → `UJCLQE7W581`, `"ietf!"` → `QED8WEX0`.
- **Decoding** folds each 3-character group back to 2 bytes and a final 2-character group to 1 byte. Text of an
  impossible length (`3k+1` characters), a 3-character group above `0xFFFF`, a 2-character tail above `0xFF`,
  characters outside the alphabet (**lowercase included** — the alphabet is case-sensitive and `' '` is a legal
  digit, so content is never trimmed) and decoded byte sequences that are not well-formed UTF-8 are rejected
  with `400 BAD_REQUEST`.

`content` is capped at 8192 characters — enforced by bean validation (`VALIDATION_ERROR`) and re-checked by the
service guard (`BAD_REQUEST`) so a direct, non-HTTP caller cannot bypass it. As with Base58 and Base85, an
unpaired UTF-16 surrogate is substituted with `?` by the UTF-8 conversion (the round-trip guarantee covers valid
UTF-8 text). The cap is on `content` in *characters* while the codec works on *bytes*, so there is **no separate
cap on the encoded result**: 8192 characters of 4-byte UTF-8 text is 32,768 bytes and encodes to 49,152
characters.

```bash
# Encode
curl -X POST http://localhost:8080/api/v1/utils/crypto/base45 \
  -H "Content-Type: application/json" \
  -d '{
    "action": "ENCODE",
    "content": "Hello!!"
  }'

# Decode
curl -X POST http://localhost:8080/api/v1/utils/crypto/base45 \
  -H "Content-Type: application/json" \
  -d '{
    "action": "DECODE",
    "content": "%69 VD92EX0"
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "Base45 operation completed successfully",
  "data": {
    "action": "ENCODE",
    "result": "%69 VD92EX0"
  },
  "timestamp": "2026-12-09T05:10:00.000000000Z"
}
```

#### E. UUID Generator
Query parameters:
- `count` (optional, default `1`, max `100`)
- `compact` (optional, default `false`; when `true`, removes hyphens into 32-hex chars)
- `version` (optional, default `V4`; values `V1|V4|V6|V7|V8`, case-insensitive). `V4` is random; `V1` is
  RFC 4122 UUIDv1 — 60-bit Gregorian 100-ns timestamp, version nibble `1`, RFC 4122 variant bits, a 14-bit
  clock sequence and a random 48-bit node with the multicast bit set (never the host MAC address); V1
  canonical strings do **not** sort by creation time — `time_low` occupies the most-significant bits, so
  order V1 ids by their decoded timestamp instead; `V6` is RFC 9562 UUIDv6 — the reordered 60-bit timestamp
  with version nibble `6` and the same random multicast node, so V6 canonical strings sort lexicographically
  by creation time; `V7` is
  time-ordered RFC 9562 UUIDv7 — 48-bit unix-millisecond prefix plus a per-process monotonic counter,
  so ids sort lexicographically and stay unique under concurrent generation. `V8` is a time-ordered
  RFC 9562 UUIDv8 with the same 48-bit unix-millisecond prefix and version nibble `8`, and the last 16
  bits are the shared per-process monotonic counter — so V8 ids also sort lexicographically within the
  same millisecond. V8 carries no entropy and must not be used as a secret or capability token. Any
  other value returns `400 BAD_REQUEST` with `Invalid version:`.

```bash
# random v4 (default), compact
curl "http://localhost:8080/api/v1/utils/crypto/uuid?count=2&compact=true"

# time-ordered v7
curl "http://localhost:8080/api/v1/utils/crypto/uuid?version=V7&count=2"

# time-ordered v8
curl "http://localhost:8080/api/v1/utils/crypto/uuid?version=V8&count=2"

# RFC 4122 time-based v1 (random multicast node)
curl "http://localhost:8080/api/v1/utils/crypto/uuid?version=V1&count=2"

# RFC 9562 time-ordered v6, compact 32-hex
curl "http://localhost:8080/api/v1/utils/crypto/uuid?version=V6&count=2&compact=true"
```

**Deterministic UUIDv5 (RFC 9562 name-based, SHA-1):**

```bash
curl -X POST "http://localhost:8080/api/v1/utils/crypto/uuid/v5" \
  -H "Content-Type: application/json" \
  -d '{"namespace":"6ba7b810-9dad-11d1-80b4-00c04fd430c8","name":"www.example.com"}'
```

Returns `canonical` `2ed6657d-e927-568b-95e1-2665a8aea6a2`, `compact` `2ed6657de927568b95e12665a8aea6a2` and `version` `V5`; identical inputs always yield the same UUID, and the request is journalled as `CRYPTO_UUID_V5` for byte-identical replay.

**Deterministic UUIDv3 (RFC 9562 name-based, MD5):**

```bash
curl -X POST "http://localhost:8080/api/v1/utils/crypto/uuid/v3" \
  -H "Content-Type: application/json" \
  -d '{"namespace":"6ba7b810-9dad-11d1-80b4-00c04fd430c8","name":"www.example.com"}'
```

`namespace` and `name` are required and must not be blank: the namespace accepts the canonical `8-4-4-4-12`
form or the compact 32-hex form, case-insensitively after trimming surrounding whitespace, while `name` is
capped at 8192 characters and hashed as received (never trimmed, never Unicode-normalised). MD5 is fed with the
16 big-endian namespace bytes followed by the raw UTF-8 name bytes, then the version nibble is forced to `3` and
the RFC 4122/9562 `10xx` variant bits are applied — no clock and no randomness, so identical inputs always
yield the same UUID. The RFC 9562 v3 DNS vector above returns `canonical`
`5df41881-3aed-3515-88a7-2f4a814cf09e`, `compact` `5df418813aed351588a72f4a814cf09e` and `version` `V3`. A
malformed namespace returns `400 BAD_REQUEST`, a blank or oversized field returns `400 VALIDATION_ERROR`, and
no refused call leaves a `SUCCEEDED` journal entry behind. Successful calls are journalled as the deterministic
`CRYPTO_UUID_V3` operation carrying only `namespace` and `name`; replay re-derives the UUID from that request
instead of trusting the stored response, so a tampered result is reported `MISMATCH`. UUIDv3 exists for RFC 9562
interoperability only — MD5 is collision-broken, so prefer the UUIDv5 route wherever collisions matter.

**Response (v4 default, `compact=true`):**
```json
{
  "success": true,
  "message": "UUIDs generated successfully",
  "data": {
    "count": 2,
    "uuids": [
      "3776d0fbdbf94a999a7b029b588ecb47",
      "cb0151c680c24c63a26d1f5a013ad079"
    ],
    "version": "V4"
  },
  "timestamp": "2026-10-30T16:50:38.954060989Z"
}
```

**Response (`version=V7`):** values are ascending in string order and the 12 leading hex chars are the
unix-millisecond timestamp, the 13th hex char is the version nibble `7`:

```json
{
  "success": true,
  "message": "UUIDs generated successfully",
  "data": {
    "count": 2,
    "uuids": [
      "017f22e2-79b0-7c4a-9a1d-2f5b6c7d8e9f",
      "017f22e2-79b0-7c4b-8b2e-4d6f7a8b9c0d"
    ],
    "version": "V7"
  },
  "timestamp": "2026-10-30T16:50:38.954060989Z"
}
```

**Response (`version=V8`):** values are ascending in string order, the 12 leading hex chars are the
unix-millisecond timestamp, the 13th hex char is the version nibble `8` and the last 16 bits are the
per-process monotonic counter:

```json
{
  "success": true,
  "message": "UUIDs generated successfully",
  "data": {
    "count": 2,
    "uuids": [
      "017f22e2-79b0-8000-8000-000000000001",
      "017f22e2-79b0-8000-8000-000000000002"
    ],
    "version": "V8"
  },
  "timestamp": "2026-10-30T16:50:38.954060989Z"
}
```

**Response (`version=V1`):** the 17th hex char (start of the timestamp-mid field) is the version nibble `1`
and the 20th hex char is an RFC 4122 variant digit (`8`, `9`, `a` or `b`); the trailing 48 bits are the
random multicast node, so `/uuid/inspect` recovers the same unix-millisecond timestamp from both halves:

```json
{
  "success": true,
  "message": "UUIDs generated successfully",
  "data": {
    "count": 2,
    "uuids": [
      "01f2e2a4-79b0-13a2-9a1d-2f5b6c7d8e9f",
      "01f2e2a4-79b0-13a2-a4c1-2d8e9f0a1b2c"
    ],
    "version": "V1"
  },
  "timestamp": "2026-10-30T16:50:38.954060989Z"
}
```

**Response (`version=V6&compact=true`):** 32-hex values with the 13th hex char as the version nibble `6` and
the 17th as an RFC 4122 variant digit; inspecting each value recovers the same `unixTimestampMillis` as the
time-ordered UUIDv7 minted in the same window:

```json
{
  "success": true,
  "message": "UUIDs generated successfully",
  "data": {
    "count": 2,
    "uuids": [
      "017f22e279b061a29a1d2f5b6c7d8e9f",
      "017f22e279b061a38b2e4d6f7a8b9c0d"
    ],
    "version": "V6"
  },
  "timestamp": "2026-10-30T16:50:38.954060989Z"
}
```

#### F. URL Percent-Encode / Decode
`POST /api/v1/utils/crypto/url` is the deterministic, journalled counterpart of `base64` for URL text:
same `ApiResponse` envelope, same validation, same replay guarantees, no client-side library needed.

| Field | Required | Values |
| :--- | :--- | :--- |
| `action` | yes | `ENCODE` \| `DECODE` (case-insensitive) |
| `content` | yes | non-blank text, at most 8192 characters |
| `mode` | no, default `COMPONENT` | `COMPONENT` \| `PATH` \| `FORM` (case-insensitive) |

`content` is capped at 8192 characters — enforced by bean validation (`VALIDATION_ERROR`, checked before the
request is journalled, so an oversized call records no audit entry) and re-checked by the service guard
(`BAD_REQUEST`) so a direct, non-HTTP caller cannot bypass it. The same cap applies to
`/api/v1/utils/crypto/base64`, `/base32`, `/base58`, `/base45`, `/hex` and `/url/parse`, so every crypto codec shares one
documented posture. The bound matters most here because percent-encoding expands every UTF-8 byte to as much
as three characters (`%XX`).

Only UTF-8 is supported, and the transformation is pure: byte-for-byte percent-encoding with uppercase hex,
nothing locale- or clock-dependent.

| Mode | Preserved characters | Space | Notes |
| :--- | :--- | :--- | :--- |
| `COMPONENT` | `A-Z a-z 0-9 - . _ ~` (RFC 3986 unreserved) | `%20` | strictest; `/`, `?`, `&`, `=` and `+` are escaped |
| `PATH` | `A-Z a-z 0-9 - . _ ~` and `/` | `%20` | for path segments kept as a path |
| `FORM` | `A-Z a-z 0-9 - . _ ~` | `+` | `application/x-www-form-urlencoded` |

```bash
# ENCODE a query component
curl -X POST http://localhost:8080/api/v1/utils/crypto/url \
  -H "Content-Type: application/json" \
  -d '{
    "action": "ENCODE",
    "content": "a b/c?d=é",
    "mode": "COMPONENT"
  }'

# DECODE a form value (+ means space)
curl -X POST http://localhost:8080/api/v1/utils/crypto/url \
  -H "Content-Type: application/json" \
  -d '{
    "action": "DECODE",
    "content": "a+b%2Fc%3Fd%3D%C3%A9",
    "mode": "FORM"
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "URL operation completed successfully",
  "data": {
    "action": "ENCODE",
    "mode": "COMPONENT",
    "result": "a%20b%2Fc%3Fd%3D%C3%A9"
  },
  "timestamp": "2026-10-30T16:50:38.954060989Z"
}
```

The same input encodes as `a%20b/c%3Fd%3D%C3%A9` in `PATH` and `a+b%2Fc%3Fd%3D%C3%A9` in `FORM`.

**Decoding rules:** `+` becomes a space **only** in `FORM`; in `COMPONENT` and `PATH` it stays a literal `+`,
while `%2B` decodes to `+` in every mode. A truncated (`%2`) or non-hex (`%ZZ`) escape, and a percent-escape
sequence that is not valid UTF-8 (for example `%E9` or the overlong `%C0%AF`), are rejected with HTTP `400` and
error `BAD_REQUEST` — they never decode to a replacement character. An unknown `action` or `mode` fails bean
validation first and returns HTTP `400` with error `VALIDATION_ERROR`.

**Journal & replay:** each call is recorded as a `CRYPTO_URL` entry that moves `PENDING` →
`SUCCEEDED`/`FAILED`, exactly like `crypto/base64`. Because `action`, `mode` and `result` are pure functions of the
request, the entry is replayable: `POST /api/v1/utils/audit/entries/{id}/replay` re-runs the same encoding and
answers `replay.state = VERIFIED` without rewriting the entry's original `state`, `result` or `completedAt`, and
without appending a second journal entry.

#### G. URL Decompose & Query Parse
`POST /api/v1/utils/crypto/url/parse` is the decomposition counterpart of the percent-encode/decode endpoint: it
splits a URL into its components and decodes its query string into an ordered parameter list.

```json
{
  "url": "https://alice:s3cr3t@example.com:8443/a/b?tag=one&tag=two&empty=&q=a+b#frag"
}
```

```json
{
  "success": true,
  "message": "URL parse completed successfully",
  "data": {
    "scheme": "https",
    "userInfo": "alice:s3cr3t",
    "host": "example.com",
    "port": 8443,
    "path": "/a/b",
    "query": "tag=one&tag=two&empty=&q=a+b",
    "fragment": "frag",
    "parameters": [
      {"name": "tag", "value": "one"},
      {"name": "tag", "value": "two"},
      {"name": "empty", "value": ""},
      {"name": "q", "value": "a b"}
    ]
  },
  "timestamp": "2026-11-12T20:15:32.981204112Z"
}
```

**Component rules:** absent components are `null` — `scheme`, `userInfo`, `port`, `query` and `fragment` are often
`null`, and `path` is `null` when the URL has no path (`https://example.com`). Relative hierarchical URLs work and
return `null` for `scheme`, `userInfo`, `host` and `port` (`/api/v1/items?page=2` → `path = "/api/v1/items"`).
Every component is returned **raw**: `userInfo`, `path`, `query` and `fragment` are still percent-encoded exactly as
they appeared in `url` (`/a%20b?q=a%2Bb` → `path = "/a%20b"`, `query = "q=a%2Bb"`). Only the `parameters` list is
decoded, and re-encoding a decoded name or value before comparing it with `query` is the caller's job.

**Parameter rules:** `parameters` preserves duplicate keys and encounter order, decoding as `FORM` does — `+`
becomes a space and `%2B` becomes `+`, so `?q=a+b` yields `a b` while `?q=a%2Bb` yields `a+b`. A key without an
`=` keeps an empty-string value (`?flag` → `{"name": "flag", "value": ""}`), `?q=` keeps `""`, and a URL with no
query returns an empty list. Empty pairs (`?a=1&&b=2`, a trailing `&`) are separators, not parameters, and never
consume the budget. At most 128 query parameters are accepted; a URL with a 129th is rejected rather than
truncated, so the response and its journal entry are always the whole query string or nothing.

**Rejections:** opaque URIs (`mailto:alice@example.com`, `urn:isbn:...`), malformed syntax, ports outside
`0..65535`, truncated (`%2`) or non-hex (`%ZZ`) escapes and percent sequences that are not valid UTF-8 are all
rejected with HTTP `400` and error `BAD_REQUEST` — never a partial result. A blank `url` or one longer than `8192`
characters fails bean validation first with error `VALIDATION_ERROR`; more than 128 query parameters is a
`BAD_REQUEST` too.

**Security note:** `url` is **journalled verbatim** — the request, and therefore any credential in the `userInfo`
component (`https://alice:s3cr3t@example.com/…`), is stored in the in-memory journal row for that call and is
visible through the audit read endpoints (`GET /api/v1/utils/audit/entries`). The journal's redaction is
key-name-based and cannot recognise a secret embedded in a URL string, so strip or replace `userInfo` before
calling this endpoint if the credential must not be recorded.

**Journal & replay:** each call is recorded as a `CRYPTO_URL_PARSE` entry that moves `PENDING` →
`SUCCEEDED`/`FAILED`. Because the response is a pure function of `url`, the entry is replayable:
`POST /api/v1/utils/audit/entries/{id}/replay` re-runs the same parse and answers `replay.state = VERIFIED` with an
identical response, without rewriting the entry's original `state`, `result` or `completedAt` and without appending
a second journal entry. Because the request is bounded (8192 characters, 128 parameters) the journalled response is
bounded too: no new truncation path is involved, since over-cap input is rejected up front instead of being stored
short.

#### H. JWT Decode (decode-only)
`POST /api/v1/utils/crypto/jwt/decode` turns a compact JWS/JWT into its header and claims, so you can inspect
a token while debugging without pulling a JWT library into the client. It is **decode-only**: the signature is
never verified, no key is ever supplied, and `verified` is always `false`. Never use the decoded claims for an
authorization decision without verifying the signature elsewhere.

| Field | Required | Constraints |
| :--- | :--- | :--- |
| `token` | yes | non-blank compact token of at most 16384 characters |

Strictness — anything else is HTTP `400` with error `BAD_REQUEST`:

| Rule | Rejected example |
| :--- | :--- |
| exactly three dot-separated segments | `header.payload` or `header.payload.signature.extra` |
| non-empty header and payload segments | `.payload.signature` |
| unpadded base64url in every segment (`-`/`_` alphabet, no `=` padding, no `+` or `/`) | `eyJhbGciOiJIUzI1NiJ9=` |
| strict UTF-8 decoding of the header and payload bytes | byte sequence `C3 28` |
| header and payload parse as JSON **objects**, with no trailing content | `[1,2]` or `"text"` |
| `header.alg` present and a non-blank string; `header.typ` a string when present | `{"typ":"JWT"}` or `{"alg":256}` |

An empty third segment (`header.payload.`) is legal and reports `signaturePresent: false` with
`signatureBytes: 0` — that is the `alg: none` shape, not an error.

```bash
curl -X POST http://localhost:8080/api/v1/utils/crypto/jwt/decode \
  -H "Content-Type: application/json" \
  -d '{
    "token": "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4gRG9lIiwiaWF0IjoxNTE2MjM5MDIyfQ.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "JWT decoded successfully (signature not verified)",
  "data": {
    "algorithm": "HS256",
    "type": "JWT",
    "header": { "alg": "HS256", "typ": "JWT" },
    "payload": { "sub": "1234567890", "name": "John Doe", "iat": 1516239022 },
    "signaturePresent": true,
    "signatureBytes": 32,
    "verified": false
  },
  "timestamp": "2026-10-30T16:50:38.954060989Z"
}
```

`header` and `payload` are returned as raw JSON trees, so claims keep their JSON types (`iat` stays a number).
The response never echoes the raw token or the raw signature segment, and the journal redacts `token` as `"***"`.

**Journal & replay:** each call is recorded as a `CRYPTO_JWT_DECODE` entry that moves `PENDING` →
`SUCCEEDED`/`FAILED`; the entry is replayable and `POST /api/v1/utils/audit/entries/{id}/replay` re-runs the
decode and answers `replay.state = VERIFIED` without appending a second journal entry.

#### H2. HMAC JWT Sign
`POST /api/v1/utils/crypto/jwt/sign` mints a compact three-segment JWT from a JSON object and a shared secret —
the inverse of `H. JWT Decode (decode-only)` and the natural input for `crypto/jwt/verify`.

| Field | Required | Rule |
| :--- | :--- | :--- |
| `payload` | yes | JSON **object** text, non-blank and at most 10000 characters; parsed and re-serialised compactly with member order preserved |
| `secretKey` | yes | raw UTF-8 HMAC key, non-blank and at most 8192 characters; never trimmed, never echoed back |
| `algorithm` | no | `HS256` (default), `HS384` or `HS512`, accepted case-insensitively |
| `type` | no | `header.typ`, default `JWT`; printable non-space ASCII (`0x21`–`0x7E`), at most 256 characters |

The header is always built as `{"alg":"<HS256|HS384|HS512>","typ":"<type>"}` in that key order, the header and
payload segments are unpadded base64url, and `HmacSHA256`/`HmacSHA384`/`HmacSHA512` runs over the exact ASCII
`header.payload` signing input with the raw `secretKey` bytes. No clock and no randomness enter the answer, so
the same request always returns the byte-identical token.

Strictness — anything else is HTTP `400` with error `BAD_REQUEST`:

| Rule | Rejected example |
| :--- | :--- |
| `payload` parses as JSON with no trailing content | `{` or `{"a":1} {"b":2}` |
| the parsed payload is a JSON **object** | `[1,2]`, `"text"`, `123`, `null` |
| `algorithm` is non-blank and one of `HS256`/`HS384`/`HS512` | `RS256`, `none` |
| `type` is non-blank printable ASCII | `J\nT`, `JWT\u0001` |

Missing, blank or oversized `payload`, `secretKey`, `type` or `algorithm` are rejected by Bean Validation as
HTTP `400` `VALIDATION_ERROR` before the operation runs, so they never create a journal entry.

```bash
curl -X POST http://localhost:8080/api/v1/utils/crypto/jwt/sign \
  -H "Content-Type: application/json" \
  -d '{
    "payload": "{\"sub\":\"1234567890\",\"name\":\"John Doe\",\"iat\":1516239022}",
    "secretKey": "your-256-bit-secret"
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "JWT signed successfully",
  "data": {
    "token": "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4gRG9lIiwiaWF0IjoxNTE2MjM5MDIyfQ.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c",
    "algorithm": "HS256",
    "type": "JWT",
    "header": { "alg": "HS256", "typ": "JWT" },
    "payload": { "sub": "1234567890", "name": "John Doe", "iat": 1516239022 },
    "signatureBytes": 32
  },
  "timestamp": "2026-10-30T16:50:38.954060989Z"
}
```

`payload` is returned as the signed claims object (member order preserved) and `signatureBytes` is the MAC
length (`32`, `48` or `64`). The response never contains `secretKey` or the raw signature bytes.

**Journal & replay:** each call is recorded as a replayable `CRYPTO_JWT_SIGN` entry whose served request masks
`secretKey` as `"***"` while retaining `payload`; `POST /api/v1/utils/audit/entries/{id}/replay` re-signs the
retained request and answers `replay.state = VERIFIED` with the identical token, without appending a second
journal entry.

#### I. CRC32 / CRC32C / Adler32 Checksum
`POST /api/v1/utils/crypto/checksum` computes a **fast non-cryptographic** checksum over the UTF-8 bytes of
`content` and returns it twice: as eight uppercase zero-padded hex digits (`checksum`) and as the matching
unsigned 32-bit decimal value (`value`, `0`–`4294967295`). Use it for download/file integrity, cache keys and
protocol validation — never as a signature or password digest, since anyone can forge a checksum.

| `algorithm` | Polynomial / standard | Reach for it when |
| :--- | :--- | :--- |
| `CRC32` | IEEE 802.3 (zlib, gzip, PNG, ZIP) | interoperating with the most common checksum in the wild |
| `CRC32C` | Castagnoli (iSCSI, ext4, Btrfs, SCTP) | you want hardware-accelerated CRC32C strength (SSE4.2) as used by storage stacks |
| `ADLER32` | zlib rolling checksum | you want the cheapest possible additive checksum for short payloads |

`algorithm` is matched **case-insensitively** and the response always echoes the normalised uppercase form.
`content` is required, non-blank and capped at **8192 characters**.

```bash
# CRC32 — the classic "123456789" check vector
curl -X POST http://localhost:8080/api/v1/utils/crypto/checksum \
  -H "Content-Type: application/json" \
  -d '{"algorithm": "CRC32", "content": "123456789"}'

# CRC32C (Castagnoli)
curl -X POST http://localhost:8080/api/v1/utils/crypto/checksum \
  -H "Content-Type: application/json" \
  -d '{"algorithm": "CRC32C", "content": "123456789"}'

# Adler32 — lowercase algorithm demonstrates case-insensitive normalisation
curl -X POST http://localhost:8080/api/v1/utils/crypto/checksum \
  -H "Content-Type: application/json" \
  -d '{"algorithm": "adler32", "content": "123456789"}'
```

**Response** (`adler32` request above):
```json
{
  "success": true,
  "message": "Checksum operation completed successfully",
  "data": {
    "algorithm": "ADLER32",
    "checksum": "091E01DE",
    "value": 152961502
  },
  "timestamp": "2026-10-31T00:50:00Z"
}
```

`checksum` is **always** eight digits, so leading zeros survive (`091E01DE`, not `91E01DE`), and
`value == Long.parseLong(checksum, 16)` always holds.

Known vectors for the canonical `"123456789"` payload:

| `algorithm` | `checksum` | `value` |
| :--- | :--- | :--- |
| `CRC32` | `CBF43926` | `3421780262` |
| `CRC32C` | `E3069283` | `3808858755` |
| `ADLER32` | `091E01DE` | `152961502` |

**Validation & limits:** blank content, content longer than 8192 characters and a malformed `algorithm`
(anything outside `CRC32` / `CRC32C` / `ADLER32`, including whitespace-padded spellings such as `" crc32 "`)
are rejected with HTTP `400` and error `VALIDATION_ERROR` **before** any checksum runs, so a rejected call
never reaches the journal. Empty content is not accepted over HTTP; a direct `CryptoService.checksum` call
with `""` checksums zero bytes and an unknown algorithm raises `IllegalArgumentException` naming the three
allowed values.

**Journal & replay:** each call is recorded as a `CRYPTO_CHECKSUM` entry that moves `PENDING` →
`SUCCEEDED`/`FAILED`. Because the checksum is a pure function of `(algorithm, content)`, the entry is
replayable: `POST /api/v1/utils/audit/entries/{id}/replay` re-runs the same computation and answers
`replay.state = VERIFIED` with an identical `checksum` / `value`, without rewriting the stored entry and
without appending a second journal entry.

#### J. IDN Unicode <-> Punycode conversion
`POST /api/v1/utils/crypto/idn` converts an internationalized domain name with the JDK's `java.net.IDN`, so a
hostname arrives as `münchen.de` and leaves as the DNS-safe `xn--mnchen-3ya.de` (and back). Use it to normalise
names before DNS lookups, certificate checks or URL building.

| field | meaning |
| :--- | :--- |
| `action` | `ENCODE` (Unicode -> Punycode) or `DECODE` (Punycode -> Unicode), case-insensitive, echoed uppercase |
| `input` | the domain as supplied, after whitespace trimming |
| `result` | the form the action selected: `ascii` for `ENCODE`, `unicode` for `DECODE` |
| `ascii` | always `IDN.toASCII(domain, IDN.USE_STD3_ASCII_RULES)` |
| `unicode` | always `IDN.toUnicode(domain)` |
| `changed` | `true` when `input` differs from `result` |

Both representations are returned on every call, so a round trip never needs a second request: an `ENCODE`
response already shows what `DECODE` would return in its `unicode` field, and vice versa.
`domain` is required, non-blank and capped at **1024 characters**; the ASCII form is capped at **253**.

```bash
# ENCODE — Unicode hostname to its Punycode form
curl -X POST http://localhost:8080/api/v1/utils/crypto/idn \
  -H "Content-Type: application/json" \
  -d '{"action": "ENCODE", "domain": "münchen.de"}'

# DECODE — Punycode back to Unicode (action is case-insensitive)
curl -X POST http://localhost:8080/api/v1/utils/crypto/idn \
  -H "Content-Type: application/json" \
  -d '{"action": "decode", "domain": "xn--mnchen-3ya.de"}'
```

**Response** (`ENCODE` request above):
```json
{
  "success": true,
  "message": "IDN conversion completed successfully",
  "data": {
    "action": "ENCODE",
    "input": "münchen.de",
    "result": "xn--mnchen-3ya.de",
    "ascii": "xn--mnchen-3ya.de",
    "unicode": "münchen.de",
    "changed": true
  },
  "timestamp": "2026-12-07T00:00:00Z"
}
```

The `DECODE` request answers the mirror image: `action` is `DECODE`, `input` stays `xn--mnchen-3ya.de`,
`result` and `unicode` become `münchen.de`, `ascii` stays `xn--mnchen-3ya.de` and `changed` is `true`.
An already-ASCII name (`example.com`) is reported unchanged — `ascii`, `unicode` and `result` all equal the
input and `changed` is `false`. Only the label that becomes an A-label is case-folded by `IDN.toASCII`, so
`MÜNCHEN.DE` encodes to `xn--mnchen-3ya.DE`: the Punycode label is lowercase while the ASCII labels keep the
case the caller sent (and `DECODE` normalises the case of the decoded labels).

**Validation & limits:** a whitespace-only or missing `domain`, a `domain` over 1024 characters and an `action`
other than `ENCODE`/`DECODE` are rejected with HTTP `400` and error `VALIDATION_ERROR` **before** the service
runs. A domain the JDK cannot convert — an empty label (`a..b`), a label over 63 octets, a label longer than 1000
UTF-16 code units (the Punycode encoder's limit, reached before `@Size` rejects anything), an empty name, a
name whose ASCII form exceeds 253 characters, or a non-LDH ASCII name such as `a_b.example` — returns HTTP
`400` with error `BAD_REQUEST`.

**Journal & replay:** each call is recorded as a `CRYPTO_IDN` entry marked deterministic that moves `PENDING`
-> `SUCCEEDED`/`FAILED`. `POST /api/v1/utils/audit/entries/{id}/replay` re-runs the conversion and answers
`replay.state = VERIFIED` with an identical `result` / `ascii` / `unicode`, without rewriting the stored entry
and without appending a second journal entry.

#### K. HMAC Signature Verification
`POST /api/v1/utils/crypto/hmac/verify` answers the question `crypto/hash` leaves open: does a presented HMAC
signature actually match this content and secret? It recomputes the HMAC and compares the two byte arrays with
**`MessageDigest.isEqual`** — a constant-time comparison — never with `String.equals`, so the verdict cannot leak
how many leading bytes matched.

| field | meaning |
| :--- | :--- |
| `algorithm` | the requested hash algorithm (case-insensitive, same set and aliases as `crypto/hash`), echoed in the response as the JCE name actually used (`HmacSHA256`, `HmacSHA512`, `HmacSHA512/224`, `HmacSHA512/256`, `HmacSHA3-256`, `HmacSHA3-512`, `HmacSHA1`, `HmacMD5`, …) |
| `content` | the UTF-8 text the signature was computed over, capped at **8192 characters** |
| `secretKey` | the UTF-8 HMAC key, capped at **8192 characters**; never echoed back and redacted in the journal |
| `signature` | the presented signature as **even-length hex**, trimmed before decoding, at most **128 characters** (128 hex digits = the 64-byte SHA-512 MAC ceiling) |
| `valid` | `true` only for an exact match; a well-formed signature that simply does not match is `false`, not an error |

Produce the signature with the `secretKey` variant of `crypto/hash` (see **B. HMAC-SHA256 Signature**) and pass
its `hash` field here as `signature`.

```bash
# Verify the RFC 4231 test-case-2 HMAC-SHA256 signature of "what do ya want for nothing?" under key "Jefe"
curl -X POST http://localhost:8080/api/v1/utils/crypto/hmac/verify \
  -H "Content-Type: application/json" \
  -d '{"algorithm": "SHA-256",
       "content": "what do ya want for nothing?",
       "secretKey": "Jefe",
       "signature": "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843"}'
```

**Response:**
```json
{
  "success": true,
  "message": "HMAC verification complete",
  "data": {
    "algorithm": "HmacSHA256",
    "valid": true
  },
  "timestamp": "2026-12-07T00:00:00Z"
}
```

Hex decoding is case-insensitive, so `5BDC…` and `5bdc…` verify identically, and a lower-case `algorithm`
(`sha-256`, `md5`) is normalised the same way `crypto/hash` normalises it. Change one character of `content`,
`secretKey` or `signature` and the same request answers `"valid": false` inside a `200` envelope — a mismatch is a
verdict, not a failure. Only a signature that is not valid hex or has an odd length is a client error: HTTP `400`
with error `BAD_REQUEST`. A blank `algorithm`, `content`, `secretKey` or `signature`, a `content` or `secretKey`
over 8192 characters, a `signature` over 128 characters and an unsupported `algorithm` are rejected with HTTP
`400` and error `VALIDATION_ERROR` **before** the service runs, so they never reach the journal. The response
carries only `algorithm` and `valid` — neither the secret key nor the raw signature is ever echoed.
`crypto/hash` applies the same **8192-character** `content` and `secretKey` caps documented here, at both the
bean-validation and the service layer.

**Journal & replay:** each call is recorded as a `CRYPTO_HMAC_VERIFY` entry marked deterministic that moves
`PENDING` -> `SUCCEEDED`/`FAILED`. The stored request redacts `secretKey` as `"***"` while `signature` stays
visible (it is a public digest and a mismatch diagnosis needs it). `POST /api/v1/utils/audit/entries/{id}/replay`
re-runs the comparison and answers `replay.state = VERIFIED` with the same `valid` value, without rewriting the
stored entry and without appending a second journal entry.

#### L. Time-Based One-Time Passwords (RFC 6238)
`POST /api/v1/utils/crypto/totp` is the one-time-password companion of `crypto/hmac/verify`: instead of comparing a
signature the caller minted, it computes — or checks — the **RFC 6238** code for the current time step, so two
parties sharing one Base32 secret agree on a fresh 6-to-8-digit code every `periodSeconds`.

| field | meaning |
| :--- | :--- |
| `action` | required: `GENERATE` or `VERIFY`, case-insensitive |
| `secret` | the shared **Base32** key (RFC 4648, case-insensitive, optional `=` padding), trimmed before decoding, capped at **512 characters**; decoded to **raw bytes** as the HMAC key and never echoed back |
| `algorithm` | `SHA1` (default), `SHA256` or `SHA512`, case-insensitive; echoed in the response as the JCE name actually used (`HmacSHA1`, `HmacSHA256`, `HmacSHA512`) |
| `digits` | code length **6..8**, default `6` |
| `periodSeconds` | time-step length **1..300**, default `30` |
| `windowSteps` | how many neighbouring steps a `VERIFY` may accept, **0..10**, default `1` |
| `timestampEpochSeconds` | optional non-negative epoch second; when absent the service reads its injected clock |
| `code` | required for `VERIFY`: an exactly-`digits`-long ASCII decimal string (leading zeros significant); a wrong but well-formed code is a verdict, not an error |

The counter is `floor(epochSeconds / periodSeconds)`, hashed as a **8-byte big-endian** integer with HMAC over the
raw secret bytes, then **dynamically truncated**: the low nibble of the last digest byte selects the 4-byte window,
the top bit of that window is masked off, and the resulting 31-bit integer is reduced modulo `10^digits` and
zero-padded. `windowSteps` widens a `VERIFY` symmetrically — offsets `0, -1, +1, -2, +2, …` up to `windowSteps`
are tried, and the first hit reports its `matchedOffsetStep` (`0` = the current step) and `matchedCounter`. Every
candidate is compared with `MessageDigest.isEqual` on equal-length ASCII bytes, so the verdict leaks nothing about
how many leading digits were right.

```bash
# RFC 6238 Appendix B: SHA-1, 8 digits, the ASCII key "12345678901234567890" at T=59
curl -X POST http://localhost:8080/api/v1/utils/crypto/totp \
  -H "Content-Type: application/json" \
  -d '{"action": "GENERATE",
       "secret": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ",
       "digits": 8,
       "timestampEpochSeconds": 59}'
```

**Response:**
```json
{
  "success": true,
  "message": "TOTP operation completed successfully",
  "data": {
    "action": "GENERATE",
    "algorithm": "HmacSHA1",
    "digits": 8,
    "periodSeconds": 30,
    "timestampEpochSeconds": 59,
    "counter": 1,
    "code": "94287082",
    "valid": true,
    "matchedOffsetStep": null,
    "matchedCounter": null
  },
  "timestamp": "2026-12-07T00:00:00Z"
}
```

`VERIFY` takes the same fields plus `code` and returns the same envelope with `code` empty and either
`"valid": true` with `matchedOffsetStep` / `matchedCounter`, or `"valid": false` with both of those `null` — a
mismatch is a verdict inside a `200`, never a failure. Tune `algorithm`, `digits` and `periodSeconds` to match the
authenticator app: those values are echoed on every response so the client can confirm what was actually used. A
`secret` that is not valid Base32 (or an unpadded length that no Base32 string can have), a `VERIFY` without `code`
and a `code` that is not exactly `digits` decimal digits are rejected with HTTP `400` and error `BAD_REQUEST`. A blank
`secret`, a `secret` over 512 characters, an unsupported `algorithm`, `digits` outside 6..8, `periodSeconds`
outside 1..300, `windowSteps` outside 0..10, a negative `timestampEpochSeconds` or an unknown `action` are rejected
with HTTP `400` and error `VALIDATION_ERROR` **before** the service runs, so they never reach the journal.

**Journal & replay:** each call is recorded as a `CRYPTO_TOTP` entry that moves `PENDING` ->
`SUCCEEDED`/`FAILED`. The stored request redacts `secret` as `"***"` and the stored result never contains it, so the
shared key is not observable through `/api/v1/utils/audit/entries`. The entry is marked **non-deterministic** because
an omitted `timestampEpochSeconds` resolves from the wall clock, so `POST /api/v1/utils/audit/entries/{id}/replay`
refuses it with HTTP `409` and error `REPLAY_CONFLICT` ("non-deterministic") instead of fabricating a second code.

---


#### M. PBKDF2 Key Derivation (HMAC-SHA256 / HMAC-SHA512)
The deterministic, journalled way to turn a password into key material: `password` and `salt` are
non-blank and at most 8192 characters, `iterations` is required in `1..1000000`, `keyLengthBytes` is
required in `16..128`, and the optional case-insensitive `algorithm` (`SHA-256` — the default — or
`SHA-512`) selects the PRF.

```bash
curl -X POST "http://localhost:8080/api/v1/utils/crypto/pbkdf2" \
  -H "Content-Type: application/json" \
  -d '{"password":"password","salt":"salt","iterations":1,"keyLengthBytes":32}'
```

**Response:**
```json
{
  "success": true,
  "message": "Operation successful",
  "data": {
    "derivedKeyHex": "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
    "algorithm": "PBKDF2WithHmacSHA256",
    "iterations": 1,
    "keyLengthBytes": 32
  },
  "timestamp": "2026-10-30T16:50:38.954060989Z"
}
```

`derivedKeyHex` is lowercase hex and always twice `keyLengthBytes` characters long; identical requests
reproduce identical output, and `"algorithm":"sha-512"` selects `PBKDF2WithHmacSHA512` (32-byte key over
the same inputs yields `867f70cf1ade02cff3752599a3a53dc4af34c7a669815ae5d513554e1c8cf252`).

A blank `password` or `salt`, a value longer than 8192 characters, a missing `iterations` or
`keyLengthBytes`, an `iterations` outside `1..1000000`, a `keyLengthBytes` outside `16..128`, or an
`algorithm` other than `SHA-256`/`SHA-512` answers HTTP `400` with error `VALIDATION_ERROR` **before** any
derivation runs, so a rejected call never reaches `SecretKeyFactory` and never reaches the journal. The
service re-checks the same bounds, so a direct service call cannot bypass them.

The call is journalled as `CRYPTO_PBKDF2`: the stored request has `password` masked, and the stored
result keeps `algorithm`, `iterations` and `keyLengthBytes` with `derivedKeyHex` masked, so the derived key
(a password verifier) is returned only in the HTTP response and never from the audit read API. Replay
re-derives the key from the retained request and reports `VERIFIED` without appending a second entry.

#### N. AES-GCM Authenticated Encryption / Decryption
`POST /api/v1/utils/crypto/aes/encrypt` turns UTF-8 `plaintext` (at most 8192 bytes; the empty string is valid)
into an authenticated ciphertext. `keyBase64` is a standard-Base64 AES key decoding to exactly 16, 24 or 32 bytes
and is reported back only as `algorithm` (`AES-128-GCM` / `AES-192-GCM` / `AES-256-GCM`) and `keyBits`
(128 / 192 / 256); the optional `aad` is UTF-8 of at most 4096 bytes and is authenticated but never encrypted. The
12-byte IV is drawn fresh from `SecureRandom` on every call and returned as `ivBase64`, so two encryptions of the
same plaintext always differ in both `ivBase64` and `ciphertextBase64` — a caller-supplied `ivBase64` on encrypt is
refused (`400 VALIDATION_ERROR` over HTTP, `400 BAD_REQUEST` for a direct service call) rather than allowing nonce
reuse, which would break GCM outright.

```bash
curl -X POST http://localhost:8080/api/v1/utils/crypto/aes/encrypt \
  -H "Content-Type: application/json" \
  -d '{
    "plaintext": "attack at dawn",
    "keyBase64": "MDEyMzQ1Njc4OWFiY2RlZg==",
    "aad": "order-42"
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "AES-GCM encryption completed successfully",
  "data": {
    "ivBase64": "UADNfa1EBsvIrk7j",
    "ciphertextBase64": "u4bNwCT+vsQ3AtSviTM4vA0YCQnzgp2uWnZjXbNe",
    "algorithm": "AES-128-GCM",
    "keyBits": 128,
    "tagBits": 128,
    "aadBytes": 8
  },
  "timestamp": "2026-10-30T16:50:38.954060989Z"
}
```

`ciphertextBase64` is the ciphertext followed by the 16-byte authentication tag; `ivBase64` and
`ciphertextBase64` differ on every call, so the values above are one observed pair, not a fixed vector.
Feeding the response back into `POST /api/v1/utils/crypto/aes/decrypt` with the same key and AAD returns:

```bash
curl -X POST http://localhost:8080/api/v1/utils/crypto/aes/decrypt \
  -H "Content-Type: application/json" \
  -d '{
    "ciphertextBase64": "u4bNwCT+vsQ3AtSviTM4vA0YCQnzgp2uWnZjXbNe",
    "keyBase64": "MDEyMzQ1Njc4OWFiY2RlZg==",
    "ivBase64": "UADNfa1EBsvIrk7j",
    "aad": "order-42"
  }'
```

```json
{
  "success": true,
  "message": "AES-GCM decryption completed successfully",
  "data": {
    "plaintext": "attack at dawn",
    "algorithm": "AES-128-GCM",
    "keyBits": 128,
    "ivBase64": "UADNfa1EBsvIrk7j",
    "aadBytes": 8
  },
  "timestamp": "2026-10-30T16:50:38.954060989Z"
}
```

**Status contract.**

- `200` — `AES-GCM encryption completed successfully` / `AES-GCM decryption completed successfully` with the
  fields above. Neither body ever carries `keyBase64`, and the decrypt body never carries `ivBase64` it was not
  given.
- `400 VALIDATION_ERROR` — bean validation runs first and opens no journal entry: a missing or blank `plaintext`,
  `keyBase64`, `ciphertextBase64` or `ivBase64`, an `ivBase64` supplied on `encrypt`, or a `plaintext` above 8192
  characters, an `aad` above 4096 characters or a `ciphertextBase64` above 16384 characters.
- `400 BAD_REQUEST` — service-side checks: malformed standard Base64 (`is not valid standard Base64`), a key not
  decoding to 16, 24 or 32 bytes (`keyBase64 must decode to 16, 24 or 32 bytes`), an IV not decoding to 12 bytes
  (`ivBase64 must decode to exactly 12 bytes`), a plaintext above 8192 bytes (`plaintext must be at most 8192
  bytes`) or an AAD above 4096 bytes on encrypt, a ciphertext payload outside 16..8208 bytes, decrypted bytes that
  are not valid UTF-8, and every authentication failure — tampered ciphertext, tag, IV or AAD, or a wrong key —
  which all collapse into the one message `AES-GCM authentication failed: ciphertext, tag, IV, AAD or key is
  incorrect` so the response never says which input was wrong.
- `409 REPLAY_CONFLICT` — a `CRYPTO_AES_ENCRYPT` or `CRYPTO_AES_DECRYPT` entry is flagged `replayable=false`
  (a fresh IV makes encrypt non-deterministic), so `POST /api/v1/utils/audit/entries/{id}/replay` answers `409`
  `REPLAY_CONFLICT` and appends no second journal entry.

The call is journalled as `CRYPTO_AES_ENCRYPT` / `CRYPTO_AES_DECRYPT`: the stored request shows `keyBase64` as
`***`, the encrypt request additionally shows `plaintext` as `***`, and the decrypt result keeps `algorithm`,
`keyBits`, `ivBase64` and `aadBytes` with `plaintext` masked as `***`. Ciphertext, IV and AAD length stay readable
for auditability, while the key and the plaintext never reach the audit read API or any error body.

### 3. JSON & Data Processor Utility

Covers formatting and minification, syntax validation, JSONPath querying, atomic RFC 6902-style patching,
declarative RFC 7396 merge-patch, NDJSON / JSON Lines conversion (array <-> line-delimited records), and string-literal
escape/unescape: `json/escape` turns arbitrary text into a complete quoted JSON string literal and `json/unescape`
recovers the original text from exactly one JSON string token.

#### A. Format / Pretty-Print or Minify JSON
`indent` is optional: it must be an integer in **1-8**, defaults to **2** spaces per nesting level when omitted, and is ignored when `minify` is `true`. Values outside 1-8 are rejected with HTTP 400 and `error` `VALIDATION_ERROR`.

`sortKeys` is optional and defaults to `false`. When `true`, every object's field names are recursively ordered in ascending `String.compareTo` order before serialisation, including nested objects and objects inside arrays. Array element order and all scalar values are preserved, and sorting applies to both pretty-printed and minified output, so `indent` still controls the layout. This is useful for diffing, snapshot tests and stable cache keys.

```bash
curl -X POST http://localhost:8080/api/v1/utils/json/format \
  -H "Content-Type: application/json" \
  -d '{
    "json": "{\"user\":{\"id\":101,\"name\":\"Alice\"}}",
    "minify": false,
    "indent": 4
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "JSON formatted successfully",
  "data": {
    "formattedJson": "{\n    \"user\" : {\n        \"id\" : 101,\n        \"name\" : \"Alice\"\n    }\n}",
    "sizeBytes": 69
  },
  "timestamp": "2026-10-30T16:50:38.987061888Z"
}
```

**Sorted output (`sortKeys: true`)** — `{"z":1,"a":{"d":4,"b":2},"list":[{"y":1,"x":2}]}` minifies to `{"a":{"b":2,"d":4},"list":[{"x":2,"y":1}],"z":1}`:
```bash
curl -X POST http://localhost:8080/api/v1/utils/json/format \
  -H "Content-Type: application/json" \
  -d '{
    "json": "{\"z\":1,\"a\":{\"d\":4,\"b\":2},\"list\":[{\"y\":1,\"x\":2}]}",
    "minify": true,
    "sortKeys": true
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "JSON formatted successfully",
  "data": {
    "formattedJson": "{\"a\":{\"b\":2,\"d\":4},\"list\":[{\"x\":2,\"y\":1}],\"z\":1}",
    "sizeBytes": 45
  },
  "timestamp": "2026-10-30T16:50:38.987061888Z"
}
```

#### B. Validate JSON Syntax
Accurately detects structural issues and pinpoint exact line & column errors:

```bash
curl -X POST http://localhost:8080/api/v1/utils/json/validate \
  -H "Content-Type: application/json" \
  -d '{
    "json": "{\"user\": 123"
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "JSON syntax is invalid",
  "data": {
    "valid": false,
    "error": "Unexpected end-of-input: expected close marker for Object",
    "line": 1,
    "column": 13,
    "type": null
  },
  "timestamp": "2026-10-30T16:50:39.009667747Z"
}
```

#### C. Query with JSONPath
```bash
curl -X POST http://localhost:8080/api/v1/utils/json/query \
  -H "Content-Type: application/json" \
  -d '{
    "json": "{\"users\":[{\"name\":\"Alice\"},{\"name\":\"Bob\"}]}",
    "jsonPath": "$.users[*].name"
  }'
```

**Response:**
```json
{
  "success": true,
  "message": "JSONPath executed successfully",
  "data": {
    "jsonPath": "$.users[*].name",
    "result": [
      "Alice",
      "Bob"
    ]
  },
  "timestamp": "2026-10-30T16:50:39.127057574Z"
}
```

#### D. Atomic Patch with Rollback Audit
```bash
curl -X POST http://localhost:8080/api/v1/utils/json/patch \
  -H "Content-Type: application/json" \
  -d '{
    "json": "{\"name\":\"Alice\",\"age\":30,\"tags\":[\"a\",\"b\"],\"temp\":{\"x\":1}}",
    "operations": [
      { "op": "replace", "path": "/name", "value": "Bob" },
      { "op": "add", "path": "/email", "value": "bob@example.com" },
      { "op": "test", "path": "/age", "value": 30 },
      { "op": "move", "from": "/temp/x", "path": "/temp/y" },
      { "op": "copy", "from": "/tags/0", "path": "/tags/-" },
      { "op": "remove", "path": "/tags/1" }
    ]
  }'
```

**Response (200):**

```json
{
  "success": true,
  "message": "JSON Patch applied successfully",
  "data": {
    "resultJson": { "name": "Bob", "age": 30, "email": "bob@example.com", "tags": ["a", "a"], "temp": { "y": 1 } },
    "operationsApplied": 6,
    "operationsRolledBack": 0,
    "dryRun": false,
    "audit": [
      { "index": 0, "op": "replace", "path": "/name", "status": "APPLIED", "beforeValue": "Alice", "afterValue": "Bob" }
    ]
  },
  "timestamp": "2026-10-30T16:50:39.127057574Z"
}
```

`resultJson` and `audit[].beforeValue` / `audit[].afterValue` are abbreviated above; the real audit contains one
entry per operation, with `index` 0..N-1 in the submitted order. The `audit` also echoes `from`, `value`, and `error`.

**Supported operations:** `add`, `remove`, `replace`, `test`, `move`, `copy` over RFC 6901 JSON Pointers
(`~0` -> `~`, `~1` -> `/`, `-` appends to an array). Unknown operations, malformed pointers, missing paths, and
array index bounds violations are rejected.

**Rollback semantics (all-or-nothing):** every operation starts `PENDING` and moves to `APPLIED` on success or
`FAILED` on the first error. When an operation fails, all previously `APPLIED` operations are reverted in reverse
order and marked `ROLLED_BACK`, then the request fails with **HTTP 422** — the caller-supplied JSON is never
mutated and no partially patched document is returned.

```bash
curl -X POST http://localhost:8080/api/v1/utils/json/patch \
  -H "Content-Type: application/json" \
  -d '{
    "json": "{\"name\":\"Alice\"}",
    "operations": [
      { "op": "replace", "path": "/name", "value": "Bob" },
      { "op": "remove", "path": "/missing" }
    ]
  }'
```

**Response (422):**

```json
{
  "success": false,
  "message": "JSON Patch failed at operation 1 (remove /missing): Missing path: /missing; 1 previously applied operation(s) were rolled back",
  "error": "PATCH_ROLLBACK",
  "details": {
    "failedOperationIndex": 1,
    "failedOperation": "remove",
    "failedPath": "/missing",
    "operationsRolledBack": 1,
    "reason": "Missing path: /missing",
    "audit": [
      { "index": 0, "op": "replace", "path": "/name", "status": "ROLLED_BACK", "beforeValue": "Alice", "afterValue": "Alice" },
      { "index": 1, "op": "remove", "path": "/missing", "status": "FAILED", "error": "Missing path: /missing" }
    ]
  },
  "timestamp": "2026-10-30T16:50:39.127057574Z"
}
```

**Dry run:** send `"dryRun": true` to validate the whole list without returning a document. Successful entries are
marked `VALIDATED`, `resultJson` is `null`, and failures still produce `FAILED` + `ROLLED_BACK` audit entries and a
422 — useful as a pre-flight check over the exact same code path.

```json
{ "json": "{\"name\":\"Alice\"}", "operations": [{ "op": "test", "path": "/name", "value": "Alice" }], "dryRun": true }
```

**Operation-count limit:** a single request may carry at most **100** operations. The cap is checked by bean
validation on the request body *before* any patching runs, so an oversized list is rejected with **HTTP 400**,
`error` `VALIDATION_ERROR`, and `details` containing `operations must contain at most 100 entries` — no
`resultJson` and no patch audit are produced. The same limit applies to `"dryRun": true`; an empty list still fails
with `operations list is required`.

Oversized request (101 operations, list abbreviated):

```bash
curl -X POST http://localhost:8080/api/v1/utils/json/patch \
  -H "Content-Type: application/json" \
  -d '{
    "json": "{\"name\":\"Alice\"}",
    "operations": [
      { "op": "add", "path": "/k0", "value": 0 },
      { "op": "add", "path": "/k1", "value": 1 },
      "... 98 more ...",
      { "op": "add", "path": "/k100", "value": 100 }
    ]
  }'
```

**Response (400):**

```json
{
  "success": false,
  "message": "Validation failed",
  "error": "VALIDATION_ERROR",
  "details": [
    "operations must contain at most 100 entries"
  ],
  "timestamp": "2026-10-30T16:50:39.127057574Z"
}
```

#### D2. Generate an RFC 6902 Patch from Two Documents

`POST /api/v1/utils/json/patch/generate` is the inverse of `/json/patch`: instead of applying a caller-authored
operation list it emits the deterministic RFC 6902 operations that turn `jsonA` (old side) into `jsonB` (new side).
Both fields are required JSON documents parsed with the same depth fence (`MAX_DEPTH = 64`) the other JSON routes use.

```bash
curl -X POST http://localhost:8080/api/v1/utils/json/patch/generate \
  -H "Content-Type: application/json" \
  -d '{"jsonA": "{\"a/b\":1,\"list\":[1,2,3]}", "jsonB": "{\"a/b\":9,\"list\":[1]}"}'
```

**Response (200):**

```json
{
  "success": true,
  "message": "JSON patch generated successfully",
  "data": {
    "operations": [
      { "op": "replace", "path": "/a~1b", "value": 9 },
      { "op": "remove", "path": "/list/2" },
      { "op": "remove", "path": "/list/1" }
    ],
    "operationCount": 3,
    "summary": "3 operations: 0 add, 3 remove, 1 replace"
  }
}
```

Generation rules:

- **Objects** are compared by member: a `jsonB`-only member becomes an `add`, a `jsonA`-only member a `remove`, and a
  common member recurses.
- **Arrays** are compared by common index; surplus trailing `jsonA` indices are removed **highest-first** so earlier
  indices stay valid, and missing `jsonB` elements are appended **ascending**.
- A **scalar or type change** (including the whole-root `""` case, e.g. `1` → `2` or `{"a":1}` → `[1,2]`) becomes a
  `replace`, the only operation that may carry the empty pointer.
- Object keys are escaped per RFC 6901 (`~` → `~0`, `/` → `~1`); `value` is present for `add`/`replace` only.
- Identical documents produce an empty `operations` list and the summary `0 operations: identical documents`.
- Malformed `jsonA`/`jsonB`, a document deeper than 64 levels or a patch requiring more than **100 operations** is a
  `400 BAD_REQUEST` (`VALIDATION_ERROR` for a blank field) rather than an invalid or unapplicable patch.

The call is journalled as `JSON_PATCH_GENERATE`, so it replays to the identical response through the audit replay path.

#### E. Declarative Merge Patch (RFC 7396)

`POST /api/v1/utils/json/merge-patch` applies a *merge-patch document* instead of an ordered operation list:
a `null` member removes that key, objects merge recursively, and arrays/scalars replace the target value
wholesale. A non-object patch (`7`, `[1,2]`, `"x"`, `null`) replaces the whole target. The journalled operation
is `json/merge-patch` (`JSON_MERGE_PATCH`), so the call appears in the audit journal and replays like the other
JSON utilities.

```bash
curl -X POST http://localhost:8080/api/v1/utils/json/merge-patch \
  -H "Content-Type: application/json" \
  -d '{
    "json": "{\"a\":1,\"b\":{\"c\":2,\"d\":3}}",
    "patch": "{\"b\":{\"c\":null,\"e\":4},\"f\":[1,2]}"
  }'
```

**Response (200):**

```json
{
  "success": true,
  "message": "JSON merge patch applied successfully",
  "data": {
    "resultJson": { "a": 1, "b": { "d": 3, "e": 4 }, "f": [1, 2] },
    "sizeBytes": 35,
    "changed": true,
    "removedKeys": 1
  },
  "timestamp": "2026-10-30T16:50:39.127057574Z"
}
```

`removedKeys` counts the members deleted by a `null` in the patch, `sizeBytes` is the UTF-8 byte length of the
compact `resultJson`, and `changed` is `false` when the patch leaves the document byte-identical. Both inputs are
parsed and never mutated, so the same request is replay-stable.

**Errors:** malformed `json` or `patch` returns **HTTP 400** `BAD_REQUEST` (`Invalid JSON content ...`); blank
fields return **HTTP 400** `VALIDATION_ERROR`; a patch nested deeper than 64 object levels is rejected with
**HTTP 400** instead of overflowing the stack.

#### F. Structural Diff (added / removed / changed)

`POST /api/v1/utils/json/diff` compares two documents and reports what differs. `jsonA` is the *old* side and
`jsonB` the *new* side; both are strings holding JSON. The journalled operation is `json/diff` (`JSON_DIFF`), so
the call appears in the audit journal with `SUCCEEDED` state and replays as `VERIFIED`.

```bash
curl -X POST http://localhost:8080/api/v1/utils/json/diff \
  -H "Content-Type: application/json" \
  -d '{
    "jsonA": "{\"a\":1,\"b\":{\"c\":2,\"e\":{\"x\":1}},\"g\":\"keep\"}",
    "jsonB": "{\"a\":1,\"b\":{\"c\":5},\"f\":true}"
  }'
```

**Response (200):**

```json
{
  "success": true,
  "message": "JSON documents diffed successfully",
  "data": {
    "added": ["f"],
    "removed": ["b.e", "g"],
    "changed": {
      "b.c":       { "path": "b.c",       "oldValue": "2",       "newValue": "5",      "changeType": "CHANGED" },
      "b.e":       { "path": "b.e",       "oldValue": "{\"x\":1}", "newValue": null,     "changeType": "REMOVED" },
      "g":         { "path": "g",         "oldValue": "\"keep\"", "newValue": null,     "changeType": "REMOVED" },
      "f":         { "path": "f",         "oldValue": null,        "newValue": "true",   "changeType": "ADDED" }
    },
    "summary": "1 added, 2 removed, 1 changed"
  },
  "timestamp": "2026-10-30T16:50:39.127057574Z"
}
```

Objects are compared member by member in first-seen order (member order alone is not a change), arrays position by
position, so out-of-range elements are reported at `path[i]`; a scalar or type mismatch is a single `CHANGED` detail
carrying both compact JSON values, and a whole-root mismatch is reported at the sentinel path `$`. Every change -
added, removed and changed - also appears in `changed`, keyed by its rendered path, which is why `JsonDiffDetail`
carries `changeType` (`ADDED`, `REMOVED`, `CHANGED`). `oldValue`/`newValue` are compact JSON text and the missing side
is `null`. `summary` reads `<n> added, <n> removed, <n> changed`, or `No differences found` when the documents are
byte-equal after parsing. A member name containing `.`, `[`, `]`, `'`, `\` or `$` renders as `['a.b']` (with `\` and
`'` escaped), so distinct structural paths can never collide in `changed`. Nothing is mutated, and the ordering is
deterministic, so the same request is replay-stable.

**Errors:** malformed `jsonA` or `jsonB` returns **HTTP 400** `BAD_REQUEST` naming that field
(`Invalid JSON content in jsonA: ...`); blank fields return **HTTP 400** `VALIDATION_ERROR` (`jsonA content is
required` / `jsonB content is required`); a document nested deeper than 64 object levels is rejected with
`jsonA depth must not exceed 64`, and more than 10000 changes is rejected as well - both **HTTP 400**.

#### G. Resolve an RFC 6901 JSON Pointer

`POST /api/v1/utils/json/pointer` dereferences a single JSON Pointer against a document string. The pointer grammar
is the RFC 6901 one that `json/patch` already uses: tokens are split on `/`, `~1` decodes to `/` **before** `~0` to
`~`, and the empty pointer `""` addresses the whole document. The journalled operation is `json/pointer`
(`JSON_POINTER`), so the call appears in the audit journal with `SUCCEEDED` state and replays as `VERIFIED`.

```bash
curl -X POST http://localhost:8080/api/v1/utils/json/pointer \
  -H "Content-Type: application/json" \
  -d '{
    "json": "{\"a/b\":{\"~key\":[1,2,3]}}",
    "pointer": "/a~1b/~0key/1"
  }'
```

**Response (200):**

```json
{
  "success": true,
  "message": "JSON pointer resolved successfully",
  "data": {
    "pointer": "/a~1b/~0key/1",
    "found": true,
    "value": 2,
    "valueType": "NUMBER"
  },
  "timestamp": "2026-11-09T05:20:11.412885Z",
  "requestId": "5d0f1c8a-4b12-4c6d-9a37-1f2b0f6f1c33"
}
```

`valueType` is one of `OBJECT`, `ARRAY`, `STRING`, `NUMBER`, `BOOLEAN`, `NULL` - the same naming as `json/validate`.
`pointer` is echoed back verbatim, including `""` for a whole-document lookup. When the addressed member or in-range
index does not exist the call still succeeds with `found: false`, `value: null` and `valueType: null`.

**Errors:** `json` that is not parseable returns **HTTP 400** `BAD_REQUEST` (`Invalid JSON content ...`); a blank
`json` or a missing `pointer` returns **HTTP 400** `VALIDATION_ERROR`; a pointer that does not start with `/`, that
carries a malformed escape (`~2`, trailing `~`), or whose array token is not an RFC 6901 index (`abc`, `-`, `01`)
returns **HTTP 400** `BAD_REQUEST` (`Malformed JSON Pointer ...` / `Invalid array index ...`). The lookup is bounded:
a pointer longer than 1024 characters is rejected with `JSON pointer must not exceed 1024 characters`, more than 64
segments with `JSON pointer must not exceed 64 segments`, and walking *through* a scalar (`/s/x` where `/s` is a
string) is a **HTTP 400** `Cannot traverse through a scalar value at '/s'` rather than a misleading `found: false`.

#### H. CSV to JSON (header-driven import)

`POST /api/v1/utils/json/csv-to-json` imports CSV text into a JSON array of objects. `csvContent` is the CSV text,
`delimiter` is optional and defaults to comma (a single character, `\t` or a literal tab for TSV), and
`headerMapping` optionally renames a header to a different JSON property name. The first record supplies the object
keys (blank header names become `columnN`), values stay strings, and the journalled operation is `JSON_CSV_TO_JSON`.

```bash
curl -X POST http://localhost:8080/api/v1/utils/json/csv-to-json \
  -H "Content-Type: application/json" \
  -d '{"csvContent":"name,age\nAlice,30\nBob,25"}'
```

**Response (200):**

```json
{
  "success": true,
  "message": "CSV converted to JSON successfully",
  "data": {
    "resultJson": [
      { "name": "Alice", "age": "30" },
      { "name": "Bob",   "age": "25" }
    ],
    "rowCount": 2,
    "columnCount": 2,
    "headers": ["name", "age"]
  },
  "timestamp": "2026-11-08T22:51:42.003114Z"
}
```

Quoted fields may carry the delimiter, LF, CRLF or CR, doubled quotes and a UTF-8 BOM are tolerated, and a short row
is padded with empty cells. `headerMapping` must reference existing headers, its values must be non-blank, and no two
columns may end up sharing a key.

**Errors:** an unterminated quoted field, text after a closing quote, duplicate header names, an unresolvable
`headerMapping` key or value, a row wider than the header, and more than 10000 rows or columns (or 1000000 cells)
all return **HTTP 400** `BAD_REQUEST` with the parser message; blank `csvContent` returns **HTTP 400**
`VALIDATION_ERROR` (`csvContent is required`) and any other multi-character delimiter returns
`delimiter must be a single character`.

#### H2. CSV / TSV ⇄ JSON (RFC 4180 export and import)

The pair `POST /api/v1/utils/json/to-csv` and `POST /api/v1/utils/json/from-csv` is the RFC 4180 scratch
pad for flat tables: export writes the header row from the union of object keys in first-seen order and
import reads it back, so `from-csv(to-csv(x))` round-trips for string-valued cells.

```bash
curl -X POST http://localhost:8080/api/v1/utils/json/to-csv \
  -H "Content-Type: application/json" \
  -d '{"json":"[{\"name\":\"Ada, Lovelace\",\"note\":\"line1\\nline2\"}]"}'
```

**Response (200):**

```json
{
  "success": true,
  "message": "JSON converted to CSV successfully",
  "data": {
    "csv": "name,note\r\n\"Ada, Lovelace\",\"line1\nline2\"",
    "rowCount": 1,
    "columnCount": 2,
    "headers": ["name", "note"],
    "sizeBytes": 40
  },
  "timestamp": "2026-12-08T22:51:42.003114Z"
}
```

`delimiter` is optional and defaults to comma (a single character, `\t` or a literal tab for TSV); records are
separated by CRLF, and any cell carrying the delimiter, a quote, CR or LF is quoted with doubled quotes. Nested
objects or arrays, a non-array document and more than 10000 rows or columns are rejected with **HTTP 400**
`BAD_REQUEST`.

Import mirrors it. `hasHeader` defaults to `true`, the first record names the properties (blank names become
`columnN`), every cell stays a JSON string, and `headerMapping` renames a resolved column to a different
property name — the same rule the legacy `csv-to-json` route uses:

```bash
curl -X POST http://localhost:8080/api/v1/utils/json/from-csv \
  -H "Content-Type: application/json" \
  -d '{"csv":"name,age\r\nAda,36","headerMapping":{"name":"full_name"}}'
```

**Response (200):**

```json
{
  "success": true,
  "message": "CSV converted to JSON successfully",
  "data": {
    "resultJson": [ { "full_name": "Ada", "age": "36" } ],
    "rowCount": 1,
    "columnCount": 2,
    "columns": ["full_name", "age"],
    "sizeBytes": 32
  },
  "timestamp": "2026-12-08T22:51:42.003114Z"
}
```

`columns` reports the *post-mapping* names and `sizeBytes` is the UTF-8 length of the serialized
`resultJson`, so callers can budget downstream storage without re-serializing. Every `headerMapping` key must
match a resolved column (a blank header counts as `columnN`), its value must be non-blank and the renamed set
must stay unique.

**Errors:** nested values on export, a non-array document, an unterminated quote, text after a closing quote,
duplicate header names, an unresolvable or colliding `headerMapping`, a row wider than the header, and more
than 10000 rows or columns (or 1000000 cells) all return **HTTP 400** `BAD_REQUEST` with the service message;
blank `csv` returns **HTTP 400** `VALIDATION_ERROR` (`csv content is required`). Both directions are journalled
as `JSON_TO_CSV` / `JSON_FROM_CSV` and replay as `VERIFIED`.

#### I. Circuit breaker & probe lease recovery

The JSONPath query path runs behind a per-caller `CLOSED` / `OPEN` / `HALF_OPEN` circuit breaker, exposed
read-only by `GET /api/v1/utils/resilience` and driven by hand with `POST /api/v1/utils/resilience/probe`.

`POST /api/v1/utils/json/query` selects its machine from the optional `X-Client-Fingerprint` header
(`[A-Za-z0-9_.:-]{1,64}`, caller-declared and not authenticated). An absent, blank or malformed header
normalises to `default` — exactly like `/resilience/probe`, so a bad header is never a `400` — and the query
then runs on that machine alone. Repeated failing or expensive JSONPath queries under one fingerprint trip only
that fingerprint: its own calls get `503` `CIRCUIT_OPEN` while every other fingerprint and the `default`
machine keep serving, which is the machine the operator reset and probe endpoints act on:

```bash
curl -X POST http://localhost:8080/api/v1/utils/json/query \
  -H 'Content-Type: application/json' \
  -H 'X-Client-Fingerprint: fp-a' \
  -d '{"json": "{\"users\":[{\"name\":\"Alice\"}]}", "jsonPath": "$.users[*].name"}'
```

The fingerprint never travels in the body: `JsonQueryRequest` still accepts only `json`, `jsonPath` and
`allowStaleFallback`. The effective normalised fingerprint is journalled with the `JSON_QUERY` /
`JSON_QUERY_FALLBACK` entry (see the audit journal section), and a journalled `JSON_QUERY` replays through the
query engine directly — an `OPEN` fingerprint at replay time cannot rewrite a `SUCCEEDED` entry to `FAILED`,
and a replay moves no breaker counter and populates no fallback cache entry.

```json
{
  "success": true,
  "data": {
    "name": "json-query",
    "state": "HALF_OPEN",
    "consecutiveFailures": 0,
    "consecutiveSuccesses": 0,
    "resetAt": "2026-01-01T00:00:30Z",
    "probeInFlight": true,
    "probeLeaseExpiresAt": "2026-01-01T00:00:40Z",
    "auditCapacity": 1024,
    "audit": [],
    "fingerprints": [],
    "maxFingerprints": 256,
    "evictedClosed": 0,
    "rejectedAdmissions": 0,
    "fallbackCache": {
      "hits": 0,
      "misses": 3,
      "expired": 0,
      "evictions": 0,
      "size": 1,
      "ttlMillis": 60000,
      "maxEntries": 256
    }
  },
  "message": "Resilience state retrieved",
  "timestamp": "2026-01-01T00:00:31Z"
}
```

| Field | Meaning |
| :--- | :--- |
| `probeInFlight` | `true` while a `HALF_OPEN` probe claim is held and its lease has not expired |
| `probeLeaseExpiresAt` | Deadline of that claim (`null` when the breaker holds no claim) |
| `fingerprints` | Per-fingerprint breakdown, sorted by `fingerprint`: `fingerprint` (normalised), `state`, `consecutiveFailures`, `consecutiveSuccesses`, `resetAt`, `probeInFlight`, `probeLeaseExpiresAt` and `quarantined` (`true` unless the state is `CLOSED`) |
| `maxFingerprints` | Configured bound on tracked fingerprints (`utiltools.resilience.max-fingerprints`) |
| `evictedClosed` | Count of `CLOSED` machines evicted by capacity pressure (only `CLOSED` machines are ever victims) |
| `rejectedAdmissions` | Count of new-fingerprint admissions refused because every tracked machine was `OPEN` / `HALF_OPEN` |
| `fallbackCache` | Last-known-good cache snapshot: `hits`, `misses`, `expired`, `evictions`, live `size`, and the configured `ttlMillis` / `maxEntries`. `misses` counts every opt-in lookup that found nothing usable, including expired entries |

Capacity: the breaker keeps one machine per normalised fingerprint, bounded by `maxFingerprints`. When the map is
full, the least-recently-used **`CLOSED`** machine is evicted and counted in `evictedClosed`; an `OPEN` or
`HALF_OPEN` quarantine is never a victim, so capacity pressure can never clear a quarantine or its counters. If
every tracked machine is `OPEN` / `HALF_OPEN`, the new fingerprint is refused instead: the guarded call fails
closed with `503` `CIRCUIT_OPEN` and a bounded reason (`fingerprint capacity exhausted: maxFingerprints=256`),
the delegate is never invoked, no machine is created or mutated, and exactly one `CAPACITY_EXHAUSTED` audit row
naming the fingerprint and the bound is written. `rejectedAdmissions` counts those refusals, so sustained
pressure is visible rather than silent. Read-only lookups (`state`, `consecutiveFailures`,
`consecutiveSuccesses`, `resetAt`, `probeInFlight`, `probeLeaseExpiresAt`, `fingerprints`) never reorder the
access-ordered machine map, so status polling cannot change which `CLOSED` machine is evicted next.

Recovery: while a probe lease is live a concurrent caller is refused with `503` `CIRCUIT_OPEN` and reason
`probe already in flight`. Once the lease expires the claim is superseded — the superseded generation can no
longer change counters, state or the audit trail, so a probe that hung inside the delegate and returns late is
ignored — and the next admitted caller claims a fresh generation. The scheduled reaper records exactly one
`PROBE_LEASE_EXPIRED` audit row per expired generation, so the breaker recovers even with no further traffic.

| Property | Default | Purpose |
| :--- | :--- | :--- |
| `utiltools.resilience.probe-lease-seconds` | `10` | Lifetime of a `HALF_OPEN` probe claim before it may be superseded |
| `utiltools.resilience.max-fingerprints` | `256` | Hard bound on tracked fingerprints (minimum `1`); capacity pressure may only evict a `CLOSED` machine |
| `utiltools.resilience.probe-reaper-interval-ms` | `5000` | Fixed delay between scheduled sweeps that release expired leases |
| `utiltools.resilience.fallback-cache-ttl-ms` | `60000` | Age after which a last-known-good fallback entry is expired and no longer served |
| `utiltools.resilience.fallback-cache-max-entries` | `256` | Hard cap on cached fallback entries; the oldest entry is evicted first |
| `utiltools.resilience.fallback-cache-sweep-interval-ms` | `30000` | Fixed delay between scheduled sweeps that drop expired fallback entries |

#### J. Last-known-good fallback for circuit-broken JSON queries

`POST /api/v1/utils/json/query` fails closed with `503` `CIRCUIT_OPEN` while the breaker is `OPEN`. The
`OPEN` machine is the one selected by the request's `X-Client-Fingerprint` header (`default` when the header
is absent, blank or malformed), so a fallback only ever fires for the caller whose own machine is open. A
caller that would rather receive a clearly marked stale answer can opt in:

```bash
curl -X POST http://localhost:8080/api/v1/utils/json/query \
  -H 'Content-Type: application/json' \
  -d '{"json": "{\"items\": [10, 20, 30]}", "jsonPath": "$.items[1]", "allowStaleFallback": true}'
```
```json
{
  "success": true,
  "message": "JSON query executed successfully",
  "data": {
    "jsonPath": "$.items[1]",
    "result": 20,
    "staleFallback": true,
    "cachedAt": "2026-01-01T00:00:05Z",
    "cacheAgeMillis": 1500
  },
  "timestamp": "2026-01-01T00:00:06.5Z"
}
```

`allowStaleFallback` is absent/false by default, and a **live** result keeps the exact pre-existing
shape apart from the three additive `null` fields (`staleFallback`, `cachedAt`, `cacheAgeMillis` are
populated only when a cached result is served).

**Contract:**

| Case | Result |
| :--- | :--- |
| Breaker `CLOSED` | Live evaluation; the successful result is cached before it is returned |
| Breaker `OPEN`, `allowStaleFallback: true`, fresh entry for the same `json` + `jsonPath` | `200` with the cached payload plus `staleFallback: true`, the original `cachedAt` and the computed `cacheAgeMillis` |
| Breaker `OPEN`, no entry (never seen, or a different `json`/`jsonPath` pair) | `503` `CIRCUIT_OPEN` — the original exception, unchanged |
| Breaker `OPEN`, entry older than `utiltools.resilience.fallback-cache-ttl-ms` | `503` `CIRCUIT_OPEN`; the expired entry is dropped and counted as `expired` |
| Breaker `OPEN`, `allowStaleFallback` absent/false | `503` `CIRCUIT_OPEN`; the cache is not even consulted |

**Properties:**

| Property | Default | Purpose |
| :--- | :--- | :--- |
| `utiltools.resilience.fallback-cache-ttl-ms` | `60000` | Age after which a cached answer is stale and no longer served |
| `utiltools.resilience.fallback-cache-max-entries` | `256` | Hard entry cap; the oldest entry is evicted first |
| `utiltools.resilience.fallback-cache-sweep-interval-ms` | `30000` | Fixed delay between scheduled sweeps that drop expired entries |

**Guarantees and limits:**

- **Keys are content-derived.** An entry is keyed by the SHA-256 digest of the normalized `json` +
  `jsonPath` pair, so only a byte-identical request can read it. A different caller therefore sees
  another caller's *body* only when it submitted the identical deterministic query — but the cache
  is not caller-partitioned, so treat it as a shared, content-addressed cache, not a per-tenant one.
  The `X-Client-Fingerprint` header selects the breaker machine only; it never enters the cache key.
- **The fallback never touches the breaker.** Serving a stale answer makes no breaker call, changes
  no counter, does not extend or shorten the cooldown, and does not claim or release the `HALF_OPEN`
  probe lease — the `GET /api/v1/utils/resilience` snapshot is identical before and after, except for
  the `fallbackCache` counters.
- **Only live successes are cached.** A failed live query leaves the previously cached value intact,
  and a fallback response is never written back, so a stale answer can never become the new
  last-known-good.
- **Best effort.** A cache write or lookup fault is swallowed: it never turns a successful live query
  into an error and never masks the original `CIRCUIT_OPEN` exception.
- **Non-replayable audit.** An opt-in call is journalled as `JSON_QUERY_FALLBACK`, which is
  non-deterministic: replaying it answers `409` `REPLAY_CONFLICT` (`NON_DETERMINISTIC`). A journalled
  `JSON_QUERY` entry replays with the opt-in flag stripped and through the query engine directly — never
  through the live breaker — so a replay can never serve stale data, never moves a breaker counter and never
  fails because the entry's fingerprint is `OPEN` at replay time.
- **Bounded by count, not bytes.** The entry cap bounds the number of cached answers, not their size;
  size `fallback-cache-max-entries` against the largest result slices you query.
- **In-process.** The cache dies with the JVM: no restart persistence, no cross-instance sharing.

#### K. Document Shape Summary (root type, depth and node counts)

`POST /api/v1/utils/json/summary` parses one document and reports its structural shape: the root type, the
maximum nesting depth, the total node count, one counter per node type, the leaf count and the number of
distinct object field names. `json` is a string holding the document and is parsed exactly once by the shared
Jackson `ObjectMapper`, so the answer depends only on the text and the call is replay-stable. The journalled
operation is `json/summary` (`JSON_SUMMARY`), so a successful call appears in the audit journal with `SUCCEEDED`
state and replays as `VERIFIED`.

```bash
curl -X POST http://localhost:8080/api/v1/utils/json/summary \
  -H "Content-Type: application/json" \
  -d '{"json":"{\"a\":[1,true,null],\"b\":{\"a\":\"x\"}}"}'
```

**Response (200):**

```json
{
  "success": true,
  "message": "JSON summarised successfully",
  "data": {
    "rootType": "OBJECT",
    "maxDepth": 3,
    "totalNodes": 7,
    "objectCount": 2,
    "arrayCount": 1,
    "stringCount": 1,
    "numberCount": 1,
    "booleanCount": 1,
    "nullCount": 1,
    "leafCount": 4,
    "distinctKeys": 2
  },
  "timestamp": "2026-12-08T03:50:57.379Z"
}
```

- **Depth.** The root counts as depth 1, so an empty object or a scalar root reports `maxDepth: 1`; every
  nested value adds one level.
- **Nodes and leaves.** Every visited value is a node — the root included — and `totalNodes` is the sum of the
  five type counters. Strings, numbers, booleans and `null` are leaves; objects and arrays are containers, so
  `leafCount` is `stringCount + numberCount + booleanCount + nullCount` and is never counted separately.
  `{"json":"42"}` therefore reports `rootType: NUMBER`, `maxDepth: 1`, `totalNodes: 1`, `numberCount: 1` and
  `leafCount: 1`, while `{"json":"{}"}` reports `rootType: OBJECT`, `maxDepth: 1` and `leafCount: 0`.
- **Distinct keys.** Field names are collected across every object in the document, at every level, so a name
  repeated at two depths counts once (`distinctKeys` is a set size, not a key total).
- **Bounds.** Malformed `json` returns **HTTP 400** `BAD_REQUEST`; a document nested deeper than 64 levels or
  carrying more than 100,000 nodes is rejected with **HTTP 400** `BAD_REQUEST` instead of being traversed
  without limit; a blank or over-long field returns **HTTP 400** `VALIDATION_ERROR`. The three service-level
  refusals are raised inside the journalling seam, so each of them leaves a `JSON_SUMMARY` entry with
  `state = FAILED` and `errorCode = BAD_REQUEST` and appends no `SUCCEEDED` entry, which also means a refused
  call is never replayed. Only a blank or over-long body (`VALIDATION_ERROR`, raised while Spring MVC resolves
  the `@Valid` argument) opens no journal entry at all.

---

## 🧾 Operation Journal & Replay Verification

All fifty-seven journalled utility operations — `datetime/convert`, `datetime/diff`, `datetime/current`,
`datetime/shift`, `datetime/duration`, `datetime/business-days`, `datetime/business-days/between`, `datetime/range`,
`datetime/overlap`, `datetime/cron-next`, `datetime/parse`, `crypto/hash`, `crypto/hmac/verify`,
`crypto/base64`, `crypto/base32`, `crypto/base58`, `crypto/base85`, `crypto/base45`, `crypto/hex`, `crypto/checksum`, `crypto/url`, `crypto/url/parse`, `crypto/jwt/decode`, `crypto/jwt/verify`, `crypto/jwt/sign`, `crypto/uuid`, `crypto/uuid/v3`, `crypto/uuid/v5`, `json/format`,
`json/validate`, `json/query`, `json/flatten`, `json/unflatten`, `json/merge-patch`, `json/pointer`,
`json/escape`, `json/unescape`,
`json/to-csv`, `json/from-csv`, `json/csv-to-json`, `json/to-ndjson`, `json/from-ndjson`, `json/diff`,
`json/patch/generate`, `json/summary`, `json/canonicalize`,
`text/transform`, `text/stats`, `text/replace`, `text/html-entities`, `text/word-frequency`, `text/similarity`,
`text/diff`, `text/matches`, `text/wrap`, `text/lines`, `text/pad` — are recorded in a **bounded
in-memory journal** so a failed
hash, JSON query, datetime conversion or text operation leaves a trace of what actually executed, and a retry
can be verified against the original outcome without ever mutating the original entry.
`GET /api/v1/utils/datetime/timezones`, `GET /api/v1/utils/datetime/week-date` and
`GET /api/v1/utils/datetime/leap-year` are read-only
catalogue/calendar metadata and are not journalled.
An opt-in JSON query (`allowStaleFallback: true`) is journalled as `JSON_QUERY_FALLBACK` rather than
`JSON_QUERY`: that type is non-deterministic, because the stored answer may be a cached last-known-good
result, so it is rejected for replay with `NON_DETERMINISTIC`.

**Lifecycle:** `PENDING` on entry → `SUCCEEDED` with the response DTO, or `FAILED` with an
`errorCode` (`BAD_REQUEST` / `INTERNAL_SERVER_ERROR`). Only `PENDING → SUCCEEDED` and
`PENDING → FAILED` are legal; late or duplicate transitions throw `IllegalStateException`.

**Bounds:** the journal keeps at most `utiltools.audit.max-entries` entries (default `200`,
oldest evicted first).

**Redaction:** in every response the request view replaces the *values* of the secret fields
`secretKey`, `secret`, `password`, `token` and `authorization` (matched case-insensitively, at any
depth) with `"***"`. Field names are preserved and every other field — including `content`,
`json`, `input` and `timeZone` — is echoed verbatim, so avoid putting secrets in non-secret fields.
The raw request is stored privately for replay and is never serialized by `list`, `find` or
`replay`.

**Oversized payloads:** a request whose JSON exceeds `utiltools.audit.max-replay-bytes` (default
`65536`) is **not retained** — the entry keeps only an `omitted` marker instead of the payload and
is flagged `"replayable": false`, so replaying it answers `409 REPLAY_CONFLICT`.

### A. List journal entries

```bash
curl "http://localhost:8080/api/v1/utils/audit/entries?limit=5&state=FAILED"
```
```json
{
  "success": true,
  "message": "Audit entries retrieved successfully",
  "data": [
    {
      "id": "0f4f1f0e9c8b4d7e",
      "requestId": "corr-crypto5678",
      "operation": "CRYPTO_HASH",
      "state": "FAILED",
      "createdAt": "2026-10-31T00:51:02.114Z",
      "completedAt": "2026-10-31T00:51:02.119Z",
      "request": { "algorithm": "NOPE-1", "content": "Hello World", "secretKey": "***" },
      "result": null,
      "errorCode": "BAD_REQUEST",
      "replayable": true,
      "replay": null
    }
  ],
  "requestId": "corr-crypto5678",
  "timestamp": "2026-10-31T00:51:02.121Z"
}
```

`state` accepts `PENDING`, `SUCCEEDED`, `FAILED` (omit for all); `limit` is clamped to the
configured bound. Any other `state` value or a non-numeric `limit` answers `400 BAD_REQUEST` in the
standard envelope rather than `500`.

### B. Fetch a single entry

```bash
curl "http://localhost:8080/api/v1/utils/audit/entries/0f4f1f0e9c8b4d7e"
```

Unknown ids return `404 NOT_FOUND`.

### C. Replay & verify an entry

```bash
curl -X POST "http://localhost:8080/api/v1/utils/audit/entries/3b7d9f2a1c5e4a60/replay"
```
```json
{
  "success": true,
  "message": "Replay verification completed",
  "data": {
    "id": "3b7d9f2a1c5e4a60",
    "operation": "CRYPTO_HASH",
    "state": "SUCCEEDED",
    "completedAt": "2026-10-31T00:51:02.119Z",
    "result": { "algorithm": "SHA-256", "digest": "a591a6d40bf420404a011733cfb7b190d62c65bf0bcda32b57b277d9ad9f146e", "isHmac": false },
    "replay": {
      "state": "VERIFIED",
      "replayedAt": "2026-10-31T00:52:10.004Z",
      "detail": "results match"
    }
  },
  "requestId": "corr-audit12345",
  "timestamp": "2026-10-31T00:52:10.007Z"
}
```

Replay re-invokes the original service with the privately stored request, compares the JSON of
the new result against the stored result, and records `VERIFIED` or `MISMATCH`. Only
`SUCCEEDED` **deterministic** entries (all operations except `DATETIME_CURRENT` and
`CRYPTO_UUID`) of replayable size can be replayed. The original `state`, `result`, and
`completedAt` are never rewritten — only the attached `replay` record is added. Any other case
returns `409 REPLAY_CONFLICT`.

**Replay is a single-winner operation.** Before the operation runs, the journal *claims* the entry
under the same lock that owns every journal transition, so only one replay per entry can execute:

```
claim:  (no replay | expired IN_PROGRESS) -> IN_PROGRESS   (writes replay.state, replayedAt, leaseExpiresAt, claimId)
result: IN_PROGRESS -> VERIFIED | MISMATCH | FAILED         (by the owning claim only)
        IN_PROGRESS -> FAILED                               (by the lease reaper: REPLAY_LEASE_EXPIRED / REPLAY_LEASE_QUARANTINED)
        IN_PROGRESS -> ABORTED                              (by the operator abort, fenced by claimId, for a leased claim
                                                             or a resumed lease-less claim whose leaseExpiresAt is null)
        IN_PROGRESS -> SUSPENDED                             (by the operator suspend, needs a live unexpired claim)
        SUSPENDED -> IN_PROGRESS                             (by the operator resume, re-admits a fresh claimId, no lease)
        SUSPENDED -> ABORTED                                 (by the operator abort, fenced by claimId, no lease check)
```

Those are the **only five exits** from `IN_PROGRESS`, and `SUSPENDED` has exactly two: resume
(`SUSPENDED -> IN_PROGRESS`, fresh `claimId`, no lease) and abort (`SUSPENDED -> ABORTED`, no lease
check, suspension fields cleared, `claimId` preserved). While a record is `SUSPENDED` the journal entry stays `SUCCEEDED`, the lease is cleared, and a fresh `POST /api/v1/utils/audit/entries/{id}/replay` is refused with `409` `REPLAY_CONFLICT`. A live claim ends by its owning replay
(`VERIFIED` / `MISMATCH` / `FAILED`), by the lease reaper rolling back an expired claim (`FAILED`),
by an operator abort (`ABORTED`, from a leased `IN_PROGRESS` claim, a resumed lease-less `IN_PROGRESS`
claim, or a `SUSPENDED` claim), or by an operator suspend (`SUSPENDED`, which clears the lease and
is continued under a fresh `claimId` by the operator resume); heartbeat renewal is not an exit, it
only extends the lease.
A replay record is never rewritten by anyone except the winner of the lock, and `ABORTED` is
terminal for that claim. `ABORTED` is a **claim outcome, not an entry state** — the entry stays
`SUCCEEDED` with its `result` and `completedAt` untouched, so it remains replayable under a fresh
claim. A replay record is `IN_PROGRESS` only
while a claim is live, so a `GET` showing `IN_PROGRESS` means another replay of the same entry is
in flight:

```json
"replay": {
  "state": "IN_PROGRESS",
  "replayedAt": "2026-10-31T00:52:09.988Z",
  "detail": "replay in progress",
  "leaseExpiresAt": "2026-10-31T00:52:39.988Z"
}
```

**Claim conflicts:** a second replay while a claim is live answers `409 REPLAY_CONFLICT` and leaves
the in-flight record untouched. The claim lease is `utiltools.audit.replay-lease-seconds` (default
`30`).

**The live owner renews its own lease.** A replay that runs longer than the lease is not abandoned:
while `replayInvoke` executes, the owning replay renews its claim every
`utiltools.audit.replay-heartbeat-seconds` (default half of `replay-lease-seconds`, minimum `1`,
validated positive at startup). Renewal is **owner-fenced** — it runs under the same journal lock as
every other transition and only extends `leaseExpiresAt` when the entry still exists, its replay is
`IN_PROGRESS`, the presented owner token is the one currently issued for that claim, and the lease
has not already lapsed. A stale token, missing entry, terminal replay or expired claim is refused
with no mutation at all, so a forgotten or superseded owner can never buy itself more time. The
schedule is cancelled in a `finally` block as soon as the operation finishes, so nothing is renewed
after completion; a renewal that fails is logged and never replaces the operation's own outcome.

Consequences: `completeReplay` accepts the latest renewed expiry, so a long replay finishes
`VERIFIED`/`MISMATCH` instead of failing with `409 REPLAY_CONFLICT`; the reaper's
`REPLAY_LEASE_EXPIRED` rollback reads the same renewed `leaseExpiresAt`, so a renewed claim never
produces a `REAPED` tombstone; and a renewal racing a reap resolves under the journal lock, so
exactly one of *renewed claim* or *reaped claim* wins. Renewal stops being possible the moment the
operation ends — a claim left `IN_PROGRESS` after that is still rolled back to `FAILED` exactly once
with reason `REPLAY_LEASE_EXPIRED`. Renewal exposes nothing new: owner tokens remain private to the
journal and only `leaseExpiresAt` (already part of the `replay` record) plus `nextRetryAt` while a
bounded retry is still pending are returned by `list`, `find` and `replay`.

| Property | Default | Meaning |
| :------- | :------ | :------ |
| `utiltools.audit.replay-lease-seconds` | `30` | Lifetime of a replay claim before it may be taken over or reaped |
| `utiltools.audit.replay-heartbeat-seconds` | half of the lease (`15`) | Cadence at which a running replay's owner renews its claim; minimum `1`, must be positive |
| `utiltools.audit.replay-lease-quarantine-threshold` | `3` | How many times one entry's replay claim may expire and be rolled back before the reaper fails the entry for good with `REPLAY_LEASE_QUARANTINED`; clamped to `>= 1` |
| `utiltools.audit.replay-retry-backoff-base-ms` | `1000` | First bounded-retry delay after a lapsed claim is rolled back; doubles per attempt; `0` means "retry immediately"; clamped to `>= 0` |
| `utiltools.audit.replay-retry-backoff-max-ms` | `60000` | Cap on the bounded-retry delay, so the retry budget is bounded; raised to the base when configured lower |

**A lapsed claim is retried with bounded backoff, then quarantined.** When the reaper finds an
`IN_PROGRESS` claim whose `leaseExpiresAt` has passed it admits exactly **one** retry: the entry's
`replayLeaseExhaustionCount` is incremented, the owner token is cleared, and the rollback publishes
a wait deadline on the entry's `replay.nextRetryAt` field of
`delay = min(replay-retry-backoff-max-ms, base * 2^(attempt - 1))` milliseconds. The entry itself
stays `SUCCEEDED` with its `result` and `completedAt` untouched, so a replay before `nextRetryAt`
answers `409 REPLAY_CONFLICT` ("replay backoff in effect until ...") **without mutating anything**,
while a replay at or after it claims the entry through the ordinary path and clears the schedule.
The delay therefore grows `base`, `2*base`, `4*base`, ... up to the cap, so a burst of expired
claims cannot all retry at once and no entry can retry forever:

```json
"replay": {
  "state": "FAILED",
  "replayedAt": "2026-10-31T00:53:12.004Z",
  "detail": "replay claim lease expired at 2026-10-31T00:52:42.004Z; retry 1 of 3 at 2026-10-31T00:53:13.004Z",
  "nextRetryAt": "2026-10-31T00:53:13.004Z"
}
```

The retry budget is the quarantine budget: the same counter that schedules the retry is the one
counted against `replay-lease-quarantine-threshold`, so an entry gets at most `threshold - 1`
automatic retries. On the attempt that reaches the threshold the reaper upgrades the rollback to
`REPLAY_LEASE_QUARANTINED` — the entry becomes terminal `FAILED` with `errorCode =
REPLAY_LEASE_QUARANTINED`, one `REAPED` tombstone is written with detail `replay lease expired 3
times; entry quarantined`, the schedule is cleared and the flag makes every later pass skip it. From
then on replay answers `409 REPLAY_CONFLICT` ("entry is FAILED (REPLAY_LEASE_QUARANTINED) and cannot
be replayed"); only the reaper ever sets that state, and nothing redrives it. Every admission,
backoff reschedule and quarantine rides the ordinary tombstone path, so the decision stays
replayable and visible through `GET /api/v1/utils/audit/reaps?reason=REPLAY_LEASE_EXPIRED` /
`?reason=REPLAY_LEASE_QUARANTINED` and verifiable through `POST /api/v1/utils/audit/verify`.

**Failed replays are audited.** If `replayInvoke` throws (for example the stored payload is no
longer accepted by the service), the replay is recorded as `FAILED` with a bounded
`detail` before the claim is released, then `409 REPLAY_CONFLICT` is returned. The entry's
original `state`, `result` and `completedAt` are unchanged, so the entry stays replayable and a
later replay can still produce `VERIFIED`:

```json
"replay": {
  "state": "FAILED",
  "replayedAt": "2026-10-31T00:52:10.004Z",
  "detail": "replay failed: unknown algorithm"
}
```

**Crash recovery via lease expiry:** claims live in the JVM heap only. If the JVM dies (or a replay
never completes) the entry is left `IN_PROGRESS`; once `leaseExpiresAt` has passed a later replay
*claims it over* — the stale owner's write is rejected, a new owner token is issued, and the new
owner's `VERIFIED`/`MISMATCH`/`FAILED` is the outcome that is retained. Expiry is evaluated lazily
at claim time; there is no background sweeper. The owner token itself is stored privately and never
serialized by `list`, `find` or `replay`, so a client can never forge or complete another caller's
claim.

#### Operator abort: `POST /api/v1/utils/audit/entries/{id}/replay/abort`

A live **or ownerless** claim can also be ended **deliberately**, so a wedged replay no longer has
to be waited out until its lease lapses and a `SUSPENDED` claim no longer has to be resumed and
re-claimed merely to be cancelled. Abort accepts three sources, all fenced on the same `claimId`:
a leased `IN_PROGRESS` claim with an unexpired lease, a resumed `IN_PROGRESS` claim whose
`leaseExpiresAt` is `null` (re-admitted by resume with no owner token), and a `SUSPENDED` claim —
which holds no lease at all, so no lease check applies to it. Abort is an operator control, not an
authentication boundary: the body
carries the claim's non-secret `claimId` — a **generation token**, not a secret and not proof of
identity — plus an optional `reason`:

```json
{ "claimId": "6f1d0f5a-9c31-4a3e-9b0e-5f7f1f2b8d44", "reason": "output queue wedged" }
```

`claimId` is required (blank, or longer than 64 characters, answers `400 VALIDATION_ERROR`) and
`reason` is optional and bounded to 200 characters. `claimReplay` mints a fresh `claimId` for every
claim, heartbeat renewal preserves it, completion and lease rollback clear it, and abort preserves
it — so the value an operator holds identifies exactly one generation of one claim and a stale
`claimId` can never abort a newer claim. `claimId` is exposed by `list`, `find` and `replay`; it is a
generation fence, never a credential.

Abort runs under the same journal lock as completion, heartbeat renewal, claiming, reaping and
eviction, so **exactly one transition wins**:

* **success** — `200` with the entry, whose `replay.state` is now `ABORTED`. The entry's own
  `state`, `result` and `completedAt` are untouched (it stays `SUCCEEDED`), the replay-lease
  exhaustion/quarantine counters do not move, the `claimId` is preserved, the suspension fields
  (`suspensionId`, `suspendedAt`, `reason`), the lease (`leaseExpiresAt`) and `nextRetryAt` are
  cleared, and the aborted entry remains replayable under a fresh `claimId`;
* **the owning replay loses the race** — after an abort its `completeReplay` returns `false`, so a
  late `VERIFIED`/`MISMATCH`/`FAILED` is discarded and can never overwrite `ABORTED`; its heartbeat
  renewal returns empty, and a late replay attempt surfaces as `CLAIM_LOST` / `409
  REPLAY_CONFLICT`;
* **refusals mutate nothing** — `404 NOT_FOUND` for an unknown entry, `409 REPLAY_CONFLICT` when the
  entry has no replay, no live or ownerless claim, an expired lease on a leased `IN_PROGRESS` claim
  (the reaper owns that lapse) or an already-terminal replay, and `409 REPLAY_CONFLICT` for a blank
  or stale `claimId`;
* **idempotent repeat** — aborting again with the claim's current `claimId` answers `200` and writes
  no second abort row, including a repeat of an abort that started from `SUSPENDED` or from a
  lease-less `IN_PROGRESS` claim (abort preserves `claimId`, so the fence still matches). After an
  abort the resume route answers `409 REPLAY_CONFLICT` ("entry has no active suspension to resume")
  and a later `POST …/replay` mints a fresh `claimId`.

**Every successful abort leaves exactly one payload-free row** in a separate in-memory abort log
that sits beside the entry journal and the reap tombstones:

```json
{
  "status": "ABORTED",
  "entryId": "3b7d9f2a1c5e4a60",
  "operation": "CRYPTO_HASH",
  "claimId": "6f1d0f5a-9c31-4a3e-9b0e-5f7f1f2b8d44",
  "reason": "output queue wedged",
  "abortedAt": "2026-10-31T00:52:31.775Z"
}
```

The row carries no stored request, result, owner token, `leaseExpiresAt` or `nextRetryAt` — it has no
field that could hold one. The log is capped at `utiltools.audit.max-entries` with oldest-first
eviction and read newest-first through `GET /api/v1/utils/audit/replay-aborts`. An `ABORTED` claim is
ignored by the reaper (`classify`/`reap` never tombstone it), so an operator abort can never produce
a `REPLAY_LEASE_EXPIRED` tombstone. Nothing is persisted: a restart empties the log.

#### Sweep verification: `POST /api/v1/utils/audit/verify`

`POST /api/v1/utils/audit/verify?limit=N` verifies the journal in one bounded pass instead of one
call per entry. It snapshots up to `limit` `SUCCEEDED` entries newest-first (`limit` defaults to
`20`, is clamped to `utiltools.audit.max-entries`, and answers `400 BAD_REQUEST` when it is `< 1`
or non-numeric) and replays each candidate through **exactly the same** attempt path as
`POST /entries/{id}/replay`, so the two endpoints can never disagree about eligibility or outcome.

```bash
curl -X POST "http://localhost:8080/api/v1/utils/audit/verify?limit=50"
```

```json
{
  "success": true,
  "message": "Journal verification sweep completed",
  "data": {
    "limit": 50,
    "scanned": 3,
    "verified": 1,
    "mismatch": 1,
    "failed": 1,
    "skipped": 0,
    "results": [
      { "entryId": "3b7d9f2a1c5e4a60", "operation": "CRYPTO_HASH", "outcome": "VERIFIED", "detail": "result matches" },
      { "entryId": "9f1c0d7b2e4a5531", "operation": "CRYPTO_HASH", "outcome": "MISMATCH", "detail": "first mismatch at /digest" },
      { "entryId": "1a2b3c4d5e6f7081", "operation": "TEXT_STATS", "outcome": "FAILED", "detail": "replay failed: unknown field" }
    ]
  },
  "timestamp": "2026-10-31T00:52:11.120Z"
}
```

The sweep is **bounded**: one call inspects at most `limit` entries and never more than
`utiltools.audit.max-entries`, so an operator can always size the work. Aggregates are counted from
the rows themselves, so `verified + mismatch + failed + skipped == scanned == results.length`.

The sweep is **single-winner per entry**, exactly like a single replay: every candidate is claimed
through the same `claimReplay` lease. An entry whose claim is live is reported `SKIPPED` with
`skipReason = "LIVE_CLAIM"` and its `replay.state` / `leaseExpiresAt` are **not** touched — the
in-flight owner can still complete its own replay. Non-replayable (`NOT_REPLAYABLE`),
non-deterministic (`NON_DETERMINISTIC`), no-longer-`SUCCEEDED` (`NOT_SUCCEEDED`), evicted
(`EVICTED`) and bounded-retry-pending (`BACKOFF_PENDING`, `replay.nextRetryAt` not yet reached)
entries are likewise `SKIPPED` with an explicit `skipReason` instead of failing the call.

**Failure isolation:** an invocation that throws is recorded as `FAILED` with a bounded `detail`
(≤ 200 characters) and the sweep **continues** with the remaining candidates — one bad entry never
aborts the batch. Rows carry only `entryId`, `operation`, `outcome` / `skipReason` and `detail`;
the stored request and result payloads, owner tokens and lease tokens are never returned.

The sweep is **safe alongside the reaper and eviction**: it holds no journal lock while an
operation runs, so a concurrent reaper pass or an eviction (the journal is bounded by
`utiltools.audit.max-entries`) can interleave without deadlock, and an entry evicted mid-sweep is
reported `SKIPPED` / `EVICTED`. Every original `state`, `result`, `completedAt`, `request` and
`replayable` value is left exactly as it was — only the attached `replay` record changes. There is
no background sweep: verification runs only when an operator calls the endpoint.

### D. Inspect the reaper tombstone log

Every entry the background reaper reclaims leaves a bounded `ReapRecord` tombstone behind, so an
operator can see *why* it was reclaimed. The log is newest-first and read-only.

```bash
curl "http://localhost:8080/api/v1/utils/audit/reaps?limit=2&reason=STALE_PENDING"
```
```json
{
  "success": true,
  "message": "Reap tombstones retrieved successfully",
  "data": [
    {
      "status": "REAPED",
      "entryId": "9d2a5f7c1e0b3a41",
      "operation": "JSON_QUERY",
      "reason": "STALE_PENDING",
      "detail": "PENDING entry exceeded the reap threshold",
      "reapedAt": "2026-10-31T00:56:12.003Z"
    }
  ],
  "requestId": "corr-crypto5678",
  "timestamp": "2026-10-31T00:56:12.008Z"
}
```

`reason` accepts `REPLAY_LEASE_EXPIRED`, `REPLAY_LEASE_QUARANTINED`, `MANUALLY_REAPED`,
`STALE_PENDING` and `OVERSIZE_PAYLOAD` (omit for all); `limit` defaults to `50` and is clamped to `[1, max-entries]`. An unknown `reason`
value or a non-numeric `limit` answers `400 BAD_REQUEST` in the standard envelope. The route never
triggers a reap pass, never mutates an entry and never writes a journal record — polling it cannot
reclaim anything, and the log is in-process, so it is empty again after a restart.

---

### E. Abort a wedged live claim & inspect the abort log

`POST /api/v1/utils/audit/entries/{id}/replay/abort` is the operator exit from `IN_PROGRESS` **and**
from `SUSPENDED`: it takes the claim's non-secret `claimId` (a generation token, not an
authentication secret) and an optional bounded `reason`, and the entry comes back untouched apart
from `replay.state = ABORTED` (a `SUSPENDED` claim also loses `suspensionId`, `suspendedAt` and
`reason`, and a resumed lease-less `IN_PROGRESS` claim is accepted on the same terms as a leased
one). Resume does not apply to an aborted claim — `POST …/replay/resume` answers `409
REPLAY_CONFLICT` — so a cancelled claim is re-claimed with `POST …/replay` under a fresh `claimId`.

```bash
curl -X POST "http://localhost:8080/api/v1/utils/audit/entries/3b7d9f2a1c5e4a60/replay/abort" \
  -H "Content-Type: application/json" \
  -d '{"claimId":"6f1d0f5a-9c31-4a3e-9b0e-5f7f1f2b8d44","reason":"output queue wedged"}'
```
```json
{
  "success": true,
  "message": "Replay claim aborted",
  "data": {
    "id": "3b7d9f2a1c5e4a60",
    "operation": "CRYPTO_HASH",
    "state": "SUCCEEDED",
    "completedAt": "2026-10-31T00:51:02.119Z",
    "result": { "algorithm": "SHA-256", "digest": "a591a6d4…f146e", "isHmac": false },
    "replay": {
      "state": "ABORTED",
      "replayedAt": "2026-10-31T00:52:09.988Z",
      "claimId": "6f1d0f5a-9c31-4a3e-9b0e-5f7f1f2b8d44",
      "detail": "replay aborted by operator: output queue wedged"
    }
  },
  "requestId": "corr-audit12345",
  "timestamp": "2026-10-31T00:52:31.780Z"
}
```

`GET /api/v1/utils/audit/replay-aborts` reads the bounded abort log newest-first; `limit` defaults
to `50` and is clamped to `[1, max-entries]`. The log keeps at most `utiltools.audit.max-entries`
rows (oldest evicted first), every row is payload-free (`status`, `entryId`, `operation`, `claimId`,
bounded `reason`, `abortedAt`), and the route is read-only — polling it aborts, completes, renews or
reaps nothing.

```bash
curl "http://localhost:8080/api/v1/utils/audit/replay-aborts?limit=1"
```

An aborted entry is not dead: once the abort wins, a later `POST …/replay` claims it again with a
fresh `claimId` and can still end `VERIFIED` or `MISMATCH`.

#### Operator reset: `POST /api/v1/utils/audit/entries/{id}/replay/reset`

Replay-lease quarantine used to be an absorbing state: once the reaper recorded the
`utiltools.audit.replay-lease-quarantine-threshold`-th expired claim the entry became `FAILED` with
`errorCode` `REPLAY_LEASE_QUARANTINED`, its `result` was dropped and every later replay claim answered
`409 REPLAY_CONFLICT` — with no way back. The fenced reset is that way back. It is an operator control
on the same trust footing as `…/replay/abort` and `POST /reaps`.

The request carries the fence the operator observed, plus an optional bounded reason:

```bash
curl -X POST "http://localhost:8080/api/v1/utils/audit/entries/3b7d9f2a1c5e4a60/replay/reset" \
  -H "Content-Type: application/json" \
  -d '{"expectedExhaustionCount":3,"reason":"stuck worker retired"}'
```

```json
{
  "success": true,
  "message": "Replay quarantine reset",
  "data": {
    "id": "3b7d9f2a1c5e4a60",
    "operation": "CRYPTO_HASH",
    "state": "SUCCEEDED",
    "completedAt": "2026-10-31T00:51:02.119Z",
    "result": { "algorithm": "SHA-256", "digest": "a591a6d4…f146e", "isHmac": false },
    "replayable": true,
    "replay": { "state": "FAILED", "detail": "replay rejected: output mismatch" }
  },
  "requestId": "corr-audit12345",
  "timestamp": "2026-10-31T00:54:11.004Z"
}
```

Guards, evaluated in this order inside one journal-lock critical section: unknown or evicted id →
`404 NOT_FOUND`; an entry that is not `replayLeaseQuarantined`, or is not `FAILED` with `errorCode`
`REPLAY_LEASE_QUARANTINED` → `409 REPLAY_CONFLICT`; a stale `expectedExhaustionCount` (it must equal
the entry's live counter) → `409`; a live `IN_PROGRESS` claim → `409`. A `POST /reaps` pass that is
quarantining the same entry concurrently cannot interleave either: exactly one transition wins.
Every refusal leaves the entry, the reap log and the reset log byte-identical.

A successful reset restores the `SUCCEEDED` snapshot captured at quarantine time (`state`,
`completedAt`, `result`, `errorCode`, `replayable`), clears `replayLeaseQuarantined`, zeroes the live
exhaustion counter and drops the owner token. The terminal `FAILED` replay record
(`claimId`/`leaseExpiresAt`/`nextRetryAt` all `null`) is left alone, so a fresh `POST …/replay` is
admitted immediately and can end `VERIFIED` again.

Audit honesty is preserved: the `REAPED` `REPLAY_LEASE_QUARANTINED` tombstone is never removed or
rewritten, and exactly one payload-free reset row (`status` `RESET`, `entryId`, `operation`,
`previousExhaustionCount`, `threshold`, bounded `reason`, `resetAt`) is appended to
`GET /api/v1/utils/audit/replay-resets` (newest first, `limit` defaults to `50` and is clamped to
`[1, max-entries]`, oldest evicted first). No request, result, owner token, lease deadline or retry
deadline is ever carried by a reset row.

Because the reap log is append-only, `GET /api/v1/utils/audit/quarantine-status` keeps counting the
reset entry's tombstone in `quarantinedCount` while `totalExpirationCount` — the sum of the live
per-entry exhaustion counters — drops it to `0`.

#### Operator backoff clear: `POST /api/v1/utils/audit/entries/{id}/replay/backoff/reset`

When a replay claim's lease expires, the reaper rolls the claim back to a `FAILED` replay record and
publishes a capped exponential deadline on `replay.nextRetryAt`; `POST …/replay` refuses the entry
with `409 REPLAY_CONFLICT` until that instant. The fenced backoff clear is the operator control that
skips only the remaining wait, leaving the retry/quarantine accounting that produced it untouched.

The request carries the deadline the operator actually observed as the fence, plus an optional
bounded reason:

```bash
curl -X POST "http://localhost:8080/api/v1/utils/audit/entries/3b7d9f2a1c5e4a60/replay/backoff/reset" \
  -H "Content-Type: application/json" \
  -d '{"expectedNextRetryAt":"2026-10-31T00:54:41.004Z","reason":"operator retry window"}'
```

```json
{
  "success": true,
  "message": "Replay backoff cleared",
  "data": {
    "id": "3b7d9f2a1c5e4a60",
    "operation": "CRYPTO_HASH",
    "state": "SUCCEEDED",
    "completedAt": "2026-10-31T00:51:02.119Z",
    "result": { "algorithm": "SHA-256", "digest": "a591a6d4…f146e", "isHmac": false },
    "replayable": true,
    "replay": { "state": "FAILED", "detail": "replay lease expired", "replayedAt": "2026-10-31T00:51:11.004Z" }
  },
  "requestId": "corr-audit12345",
  "timestamp": "2026-10-31T00:51:12.004Z"
}
```

Guards, evaluated in this order inside one journal-lock critical section: unknown or evicted id →
`404 NOT_FOUND`; an entry that was never claimed (`replay == null`) → `409 REPLAY_CONFLICT`; a
replay-lease quarantined entry → `409`; an entry that is not `SUCCEEDED` → `409`; a replay that is
not `FAILED` (which covers `VERIFIED`, `ABORTED`, a live `IN_PROGRESS` claim and a `SUSPENDED`
claim) → `409`; no pending `nextRetryAt` → `409`; a deadline the clock has already passed → `409`
(the wait is over, so there is nothing to skip); a stale `expectedNextRetryAt` → `409`. Claim,
completion, lease renewal, abort, suspend, resume, quarantine reset, reap and capacity eviction all
serialize on the same lock, so exactly one transition wins. Every refusal leaves the entry, the
exhaustion counter, the reset/abort/reap logs and the backoff-reset log byte-identical.

A successful clear drops only `replay.nextRetryAt`. `ReplayState.FAILED`, `replayedAt`, the replay
detail, `claimId`, the replay-lease exhaustion counter, the quarantine state and snapshot, the
`REAPED` tombstone counts, and the entry's `state`, `result`, `completedAt` and `replayable` are all
preserved, so a fresh `POST …/replay` is admitted immediately. Because the counter is unchanged, a
later lease expiry still increments it and still reaches
`utiltools.audit.replay-lease-quarantine-threshold` — the clear buys time, it does not weaken the
quarantine rule.

Exactly one payload-free row (`status` `BACKOFF_RESET`, `entryId`, `operation`,
`previousNextRetryAt`, `exhaustionCount`, `threshold`, bounded `reason`, `resetAt`) is appended per
successful clear to `GET /api/v1/utils/audit/replay-backoffs` (newest first, `limit` defaults to `50`
and is clamped to `[1, max-entries]`, oldest evicted first). No request, result, owner token,
`claimId` or lease deadline is ever carried by a row, and a refused clear appends nothing.

---

### 4. Text Transformation & Statistics Utility

Deterministic, locale-independent (`Locale.ROOT`) text helpers. Every endpoint here is a pure function of
its request body, so every call is journalled and replayable.

#### Allowed operations

Word tokenization splits the input on every run of `Character.isLetterOrDigit` code points, so
punctuation and whitespace are separators. With tokenizer output `w1..wn`:

| Operation | Rule | `"Hello, World!"` |
| :--- | :--- | :--- |
| `UPPER` | whole input upper-cased | `HELLO, WORLD!` |
| `LOWER` | whole input lower-cased | `hello, world!` |
| `TITLE` | per token: first code point upper-cased, rest lower-cased; joined with a space | `Hello World` |
| `CAMEL` | `w1` lower-cased; later tokens lower-cased then first code point upper-cased; joined with nothing | `helloWorld` |
| `SNAKE` | tokens lower-cased; joined with `_` | `hello_world` |
| `KEBAB` | tokens lower-cased; joined with `-` | `hello-world` |
| `SLUG` | tokens lower-cased, NFD-normalised with combining marks stripped, emptied tokens dropped; joined with `-` | `hello-world` |
| `SENTENCE_CASE` | first letter of each `[.!?]`-delimited sentence upper-cased, remaining letters lower-cased, all other characters copied through in place | `Hello world. Bye.` |
| `REVERSE` | input reversed code point by code point (no other normalisation; multi-byte characters such as emoji stay intact) | `!dlroW ,olleH` |
| `TOGGLE_CASE` | each letter's case inverted in place; digits, punctuation and symbols copied through | `hELLO` |

`operation` is case-insensitive on input and echoed back upper-case; surrounding whitespace is **not**
tolerated. An unknown operation, a whitespace-padded operation and a blank `operation` all fail bean
validation before the service is reached, answering HTTP `400` with error `VALIDATION_ERROR`, message
`Validation failed` and the supported operation list in `details`; blank `text` likewise answers
`400 VALIDATION_ERROR`.

#### Transform

```bash
curl -X POST http://localhost:8080/api/v1/utils/text/transform \
  -H 'Content-Type: application/json' \
  -d '{"text": "Café déjà vu!", "operation": "slug"}'
```

```json
{
  "success": true,
  "message": "Text transformed successfully",
  "data": {
    "operation": "SLUG",
    "result": "cafe-deja-vu",
    "changed": true,
    "length": 12
  },
  "timestamp": "2026-01-01T00:00:00Z",
  "requestId": "b1f0c4d2-6d4f-4a1f-8b2c-2f0f3a9d1e77"
}
```

`length` is the **Unicode code-point count of `result`** (an emoji counts once), and `changed` is
`true` when `result` differs from the supplied `text`.

A result of up to `1000000` UTF-16 units is accepted. A longer result is rejected with `400`
`BAD_REQUEST` and message `transformed result exceeds 1000000 characters`, journalled as
`TEXT_TRANSFORM` with state `FAILED`. The bound applies to the *result*, not only to the input,
because case mapping can expand text: `UPPER` on 500,001 U+00DF characters (`ß`) yields 1,000,002
UTF-16 units and is rejected, while 500,000 of them yield exactly 1,000,000 and are accepted.

#### Normalize

Unicode normalization (composition / decomposition / compatibility conversion) via
`java.text.Normalizer`, in one of the four forms `NFC`, `NFD`, `NFKC` or `NFKD`. `form` is matched
case-insensitively, echoed back upper-case; `changed` is `true` when the result differs from the
supplied `text` and `length` is the code-point count of the result. A normalized result that would
exceed the 1,000,000-character bound (decomposition can expand the text) is rejected with `400`
`BAD_REQUEST`, message `normalized result exceeds 1000000 characters`. Blank `text`, an unknown
form and a whitespace-padded form answer `400 VALIDATION_ERROR`. Every call is journalled as
`TEXT_NORMALIZE` and can be replayed.

```bash
curl -X POST http://localhost:8080/api/v1/utils/text/normalize \
  -H 'Content-Type: application/json' \
  -d '{"text": "\uFB01le caf\u00E9", "form": "nfkc"}'
```

```json
{
  "success": true,
  "message": "Text normalized successfully",
  "data": {
    "form": "NFKC",
    "result": "file caf\u00E9",
    "changed": true,
    "length": 9
  },
  "timestamp": "2026-01-01T00:00:00Z",
  "requestId": "b1f0c4d2-6d4f-4a1f-8b2c-2f0f3a9d1e77"
}
```

| Form | Effect | Example |
| :--- | :--- | :--- |
| `NFC` | canonical composition: base letter + combining marks → single precomposed code point | `e\u0301` → `é` (1 code point) |
| `NFD` | canonical decomposition: precomposed characters → base + combining marks | `é` → `e\u0301` (2 code points) |
| `NFKC` | compatibility composition: ligatures, full-width and other compatibility characters → canonical form | `\uFB01le` → `file` |
| `NFKD` | compatibility decomposition: compatibility characters decomposed (and precomposed characters decomposed) | `ＡＢ` (full-width) → `AB` |

#### Statistics

```bash
curl -X POST http://localhost:8080/api/v1/utils/text/stats \
  -H 'Content-Type: application/json' \
  -d '{"text": "Line one.\nTwo 😀 lines! Bye?"}'
```

```json
{
  "success": true,
  "message": "Text statistics computed successfully",
  "data": {
    "characters": 27,
    "charactersNoWhitespace": 22,
    "words": 5,
    "lines": 2,
    "sentences": 3
  },
  "timestamp": "2026-01-01T00:00:00Z",
  "requestId": "0a5c8f31-2b7e-4c66-9d0b-7f1c3e5a9b44"
}
```

| Field | Definition |
| :--- | :--- |
| `characters` | Unicode code points in `text`, whitespace included (a surrogate pair counts once) |
| `charactersNoWhitespace` | code points where `Character.isWhitespace` is false |
| `words` | number of letter/digit runs (the transform tokenizer) |
| `lines` | newline-separated segments; `\r\n` and `\r` are normalised to `\n`, so a trailing newline yields a final empty segment |
| `sentences` | non-blank segments produced by splitting on runs of `.`, `!` and `?` |

#### Replace

```bash
curl -X POST http://localhost:8080/api/v1/utils/text/replace \
  -H 'Content-Type: application/json' \
  -d '{"text": "a1 b2", "pattern": "(\\w)(\\d)", "replacement": "$2$1"}'
```

```json
{
  "success": true,
  "message": "Text replaced successfully",
  "data": {
    "result": "1a 2b",
    "replacements": 2,
    "changed": true,
    "length": 5
  },
  "timestamp": "2026-01-01T00:00:00Z",
  "requestId": "3d9b7e10-4c2a-4f6b-8e51-9a0c1d2b3e44"
}
```

| Field | Type | Required | Default | Meaning |
| :--- | :--- | :--- | :--- | :--- |
| `text` | string | yes | — | Input text, at most 100000 characters |
| `pattern` | string | yes | — | Literal or regular-expression pattern, at most 512 characters |
| `replacement` | string | yes | — | Replacement text, at most 100000 characters |
| `all` | boolean | no | `true` | `true` replaces every match, `false` replaces only the first |
| `literal` | boolean | no | `false` | `true` treats `pattern` and `replacement` verbatim, `false` treats `pattern` as a regex |
| `caseInsensitive` | boolean | no | `false` | `true` matches regardless of case, folding **ASCII letters only** (`Pattern.CASE_INSENSITIVE` without `UNICODE_CASE`) |
| `timeoutMs` | integer | no | configured ceiling | Regex budget in ms, `0..60000`; it can only **tighten** `utiltools.text.regex-timeout-ms`, never raise it. `0` means "use the configured ceiling". |

| Response field | Definition |
| :--- | :--- |
| `result` | the text after replacement |
| `replacements` | number of matches actually replaced (`0` when the pattern does not match) |
| `changed` | `true` when `result` differs from the supplied `text` |
| `length` | **Unicode code-point count of `result`** (an emoji counts once) |

**Literal vs regex.**

* `literal=false` (default) compiles `pattern` as a `java.util.regex` pattern, so metacharacters are
  special and `$n` / `${name}` group references expand in `replacement`. For example
  `{"text": "2026-01-02", "pattern": "(\\d{4})-(\\d{2})-(\\d{2})", "replacement": "$3/$2/$1"}`
  returns `"02/01/2026"`.
* `literal=true` quotes both the pattern (`Pattern.quote`) and the replacement
  (`Matcher.quoteReplacement`), so `{"text": "a.b", "pattern": ".", "replacement": "X", "literal": true}`
  returns `"aXb"` with `replacements: 1`, and a `$` or `\\` in `replacement` stays a literal character.
* `all=false` replaces only the first match: `{"text": "aaa", "pattern": "a", "replacement": "b", "all": false}`
  returns `"baa"` with `replacements: 1`.
* `caseInsensitive=true`: `{"text": "Hello HELLO", "pattern": "hello", "replacement": "bye", "caseInsensitive": true}`
  returns `"bye bye"` with `replacements: 2`. Folding is ASCII-only — the pattern is compiled with
  `Pattern.CASE_INSENSITIVE` and no `UNICODE_CASE`, so `É`/`é` do **not** match each other; spell both cases
  in the pattern (e.g. `[Éé]`) when you need non-ASCII folding.

**Errors and bounds.** Blank `text`/`pattern`, an absent `replacement` or an over-limit `text`/`pattern`/
`replacement` answer `400 VALIDATION_ERROR` with the offending constraint messages. An invalid regex (or an
out-of-range `$n` group reference) answers `400 BAD_REQUEST` with `Invalid regex pattern '<pattern>'`. Because a
100000-character text with 100000 one-character matches and a 100000-character replacement would allocate 10^10
characters, the result is bounded to **1000000 characters**. The bound is enforced *before* the result is
materialised: `replace` accumulates the output match by match with `Matcher.appendReplacement` and checks each
append against the exact expanded length of that match's replacement (so `$n`/`${name}` group references cannot
smuggle an oversized expansion past the check), and the trailing unmatched text is checked too. A request that
would exceed the bound answers `400 BAD_REQUEST` with `replacement result exceeds 1000000 characters` instead of
allocating, and only the matches actually replaced count — `all=false` is bounded by its single replacement, not
by every match. Regex evaluation is bounded by a request-scoped wall-clock budget, `utiltools.text.regex-timeout-ms`
(default `200`, accepted range `1`..`60000`; out-of-range values fail application startup): one deadline is
computed when the request starts and the **count pass and the replacement pass share it** — the combined regex
work of a request never exceeds the budget, a timed-out call returns no partial replacement, and the single
journalled `TEXT_REPLACE` entry fails as `REGEX_TIMEOUT`. The optional `timeoutMs` request field overrides that
budget for one request only, and it can only **tighten** it: the effective budget is
`min(timeoutMs, configured)` when a positive `timeoutMs` is supplied, while `null`, absent and `0` all use the
configured `utiltools.text.regex-timeout-ms` value, so a request can never raise the budget. A pattern that
exhausts the budget answers `422` `REGEX_TIMEOUT` (`success: false`) with bounded details carrying the
**effective** `timeoutMs` (the tightened value when one was supplied) — the caller text is never echoed back. The budget bounds the regex engine cooperatively (a bounded `charAt` cadence against the deadline); the
route still sits behind the standard `/api/v1/utils/**` rate limit, so keep untrusted patterns simple.

#### Matches

```bash
curl -X POST http://localhost:8080/api/v1/utils/text/matches \
  -H 'Content-Type: application/json' \
  -d '{"text": "due 2026-12-31, also 2027-01-15", "pattern": "\\d{4}-\\d{2}-\\d{2}"}'
```

```json
{
  "success": true,
  "message": "Text matches extracted successfully",
  "data": {
    "matches": [
      { "value": "2026-12-31", "startCodePoint": 4, "endCodePoint": 14 },
      { "value": "2027-01-15", "startCodePoint": 22, "endCodePoint": 32 }
    ],
    "totalMatches": 2,
    "truncated": false,
    "caseSensitive": true
  },
  "timestamp": "2026-01-01T00:00:00Z"
}
```

`POST /api/v1/utils/text/matches` reports what a regex matches without replacing anything.

| Request field | Type | Required | Default | Meaning |
| :------------ | :--- | :------- | :------ | :------ |
| `text` | string | yes | — | Input text, at most 100000 characters (`@NotBlank`, `@Size(max=100000)`). |
| `pattern` | string | yes | — | Java regex, at most 512 characters (`@NotBlank`, `@Size(max=512)`). |
| `caseInsensitive` | boolean | no | `false` | `true` matches with `CASE_INSENSITIVE` + `UNICODE_CASE`. |
| `limit` | integer | no | `100` | Maximum reported matches, `1..1000`. Only the reported list is bounded, never the scan. |
| `timeoutMs` | integer | no | configured ceiling | Regex budget in ms, `0..60000`; it can only **tighten** `utiltools.text.regex-timeout-ms`, never raise it. `0` means "use the configured ceiling". |

| Response field | Type | Meaning |
| :------------- | :--- | :------ |
| `matches` | array | Up to `limit` `{value, startCodePoint, endCodePoint}` entries in input order. |
| `totalMatches` | integer | Every non-empty match in the text, regardless of `limit`. |
| `truncated` | boolean | `true` exactly when `totalMatches` exceeds the reported `matches` size. |
| `caseSensitive` | boolean | The effective flag: `true` unless `caseInsensitive` was `true`. |

- **Truncation.** `limit` bounds the *reported* list only: the scan always runs to the end of `text`, so
  `limit = 1` over five matches answers one entry with `totalMatches = 5` and `truncated = true`.
- **Half-open code-point offsets.** `startCodePoint` is inclusive and `endCodePoint` exclusive, counted in
  Unicode **code points**, not `char`s. Slicing the original `text` by the span reproduces `value` exactly,
  including text with supplementary (astral) characters, because the input is never folded or normalised first.
- **Empty-match skipping.** Zero-width matches (`^`, `$`, `a*` over `"bbb"`, ...) are skipped before they are
  counted: they never appear in `matches` and never inflate `totalMatches`. `a*` over `"bbb"` answers
  `matches: []`, `totalMatches: 0`, `truncated: false`.
- **Case folding differs from `/replace`.** `caseInsensitive: true` folds with Unicode case folding inside the
  matcher (locale-independent, indices still address the original characters), whereas `text/replace` folds
  ASCII letters only. The same pattern can therefore match more here than it would there.
- **Budget and errors.** The scan is bounded cooperatively by the wall clock, exactly like `/replace`: a pattern
  that exhausts the budget (for example `(a+)+$` against a long run of `a`s) answers `422` `REGEX_TIMEOUT`
  with `details.timeoutMs` equal to the effective budget. A pattern that does not compile answers `400` with
  `Invalid regex pattern ...`, and blank or oversized fields answer `400 VALIDATION_ERROR`. Both error bands are
  journalled as `TEXT_REGEX_MATCHES` with `state = FAILED` (the validation rejection is not journalled, because it
  is raised while Spring MVC resolves the `@Valid` argument).

#### HTML entities

```bash
curl -X POST http://localhost:8080/api/v1/utils/text/html-entities \
  -H 'Content-Type: application/json' \
  -d '{"action": "ENCODE", "text": "Fish & chips <b>today</b>"}'
```

```json
{
  "success": true,
  "message": "HTML entities processed successfully",
  "data": {
    "action": "ENCODE",
    "result": "Fish &amp; chips &lt;b&gt;today&lt;/b&gt;",
    "changed": true,
    "length": 41
  },
  "timestamp": "2026-01-01T00:00:00Z",
  "requestId": "3d9b7e10-4c2a-4f6b-8e51-9a0c1d2b3e44"
}
```

| Field | Type | Required | Default | Meaning |
| :--- | :--- | :--- | :--- | :--- |
| `action` | string | yes | — | `ENCODE` or `DECODE`, matched **case-insensitively** (`encode` works); anything else is a validation error |
| `text` | string | yes | — | Input text, non-blank; there is no request-size cap, only the 1000000-character bound on `result` (see **Errors and bounds**) |

| Response field | Definition |
| :--- | :--- |
| `action` | the caller's `action` echoed back verbatim (`encode` stays `encode`, like `/transform`) |
| `result` | the escaped (ENCODE) or unescaped (DECODE) text |
| `changed` | `true` when `result` differs from the supplied `text` |
| `length` | **Unicode code-point count of `result`** (an emoji counts once) |

**ENCODE.** Exactly five characters are escaped, ampersand **first** so no double-encoding or
re-escaping of earlier replacements can happen: `&` → `&amp;`, `<` → `&lt;`, `>` → `&gt;`, `"` → `&quot;`,
`'` → `&#39;`. Apostrophes use the numeric form `&#39;` because `&apos;` is not defined in HTML 4. Text
without any of the five characters is returned unchanged with `changed: false`. This is a **codec, not a
sanitiser**: tags, attributes and scripts are escaped, never removed — render the result as HTML text, and
sanitise elsewhere if you need a security boundary.

**DECODE.** Resolves the five named entities (`&amp;`, `&lt;`, `&gt;`, `&quot;`, `&#39;`), decimal numeric
references (`&#NN;`, e.g. `&#65;` → `A`) and hexadecimal numeric references (`&#xHH;` / `&#XHH;`, e.g.
`&#x41;` → `A`). A single decode pass runs left to right, so `&amp;lt;` becomes `&lt;` (not `<`). Everything
else is preserved **verbatim**, character for character: unknown named entities (`&nbsp;`, `&copy;`),
malformed references (`&`, `&#;`, `&#x;`, `&#99999999;`, a missing semicolon such as `&#65`), and references
to code points that are not valid Unicode scalar values (`&#0;`, surrogate halves such as `&#xD800;`, values
above `U+10FFFF`) — no error, no substitution, no data loss. Numeric bodies are length-capped, not
normalised: decimal bodies carry at most 7 digits and hexadecimal bodies at most 6, so `&#00065;` → `A`
and `&#x000041;` → `A` decode, while a longer body such as `&#00000065;` is preserved verbatim.
**DECODE inverts escaping; it does not sanitise.** The output is plain text with references resolved and
is *less* safe to render than its input — `&lt;script&gt;` becomes `<script>`. Never use `DECODE` to
clean untrusted markup; sanitise with a dedicated HTML sanitiser and treat the result as untrusted.

**Round-trip.** `DECODE(ENCODE(text))` reproduces `text` exactly for any text, because every character the
encoder emits is one the decoder understands.

**Errors and bounds.** Blank `text`, an absent `text`, or an `action` other than `ENCODE`/`DECODE` answers
`400 VALIDATION_ERROR` (through `GlobalExceptionHandler`) and is not journalled. The output is bounded by the
existing `MAX_RESULT_CHARS` (1000000 code points): a text whose encoding would exceed it answers
`400 BAD_REQUEST` with `html-entity result exceeds 1000000 characters`, raised before the result is
materialised beyond the bound.

#### Word frequency

```bash
curl -X POST http://localhost:8080/api/v1/utils/text/word-frequency \
  -H 'Content-Type: application/json' \
  -d '{
    "text": "the cat and the dog and the cat and the tree",
    "limit": 3,
    "ignoreWords": ["the"]
  }'
```

```json
{
  "success": true,
  "message": "Word frequency calculated successfully",
  "data": {
    "totalWords": 7,
    "distinctWords": 4,
    "topWords": [
      { "word": "and", "count": 3 },
      { "word": "cat", "count": 2 },
      { "word": "dog", "count": 1 }
    ]
  },
  "timestamp": "2026-01-01T00:00:00Z",
  "requestId": "9f2c4d60-5e1b-4a83-9c77-1a2b3c4d5e6f"
}
```

| Field | Type | Required | Default | Meaning |
| :--- | :--- | :--- | :--- | :--- |
| `text` | string | yes | — | Input text, non-blank, at most 1000000 characters |
| `limit` | integer | no | `10` | Max number of `topWords` entries, `1..100` |
| `caseSensitive` | boolean | no | `false` | `false` folds tokens and `ignoreWords` to lower case (Locale.ROOT) before matching; `true` keeps each spelling distinct |
| `ignoreWords` | string array | no | — | Up to 1000 non-blank entries of at most 100 characters; matching tokens are excluded from the totals and `topWords` |

| Response field | Definition |
| :--- | :--- |
| `totalWords` | number of analysed (non-ignored) tokens |
| `distinctWords` | number of distinct analysed (non-ignored) tokens |
| `topWords` | at most `limit` `{word, count}` entries, ordered by count descending, then word ascending — deterministic, so replays match exactly |

Words are tokenised with the same rules as `/stats` (whitespace-split, code-point aware). A token that
appears in `ignoreWords` (after the same case folding) is dropped before counting, so `totalWords` and
`distinctWords` count analysed tokens only. No clock or random source is read, so every journalled
`TEXT_WORD_FREQUENCY` entry replays to the identical data and answers `replay.state = VERIFIED`.

#### Wrap

```bash
curl -X POST http://localhost:8080/api/v1/utils/text/wrap \
  -H 'Content-Type: application/json' \
  -d '{
    "text": "the quick brown fox jumps over the lazy dog",
    "maxLineLength": 10,
    "breakLongWords": false
  }'
```

```json
{
  "success": true,
  "message": "Text wrapped successfully",
  "data": {
    "result": "the quick\nbrown fox\njumps over\nthe lazy\ndog",
    "lineCount": 5,
    "longestLineLength": 10,
    "changed": true,
    "length": 43
  },
  "timestamp": "2026-01-01T00:00:00Z",
  "requestId": "b7d1e2f3-4a5b-4c6d-8e9f-0a1b2c3d4e5f"
}
```

| Field | Type | Required | Default | Meaning |
| :--- | :--- | :--- | :--- | :--- |
| `text` | string | yes | — | Input text, non-blank, at most 1000000 code points |
| `maxLineLength` | integer | yes | — | Maximum line width in **code points**, `1..1000000` |
| `breakLongWords` | boolean | yes | — | `false` keeps a token longer than `maxLineLength` intact on its own line; `true` hard-chunks it into pieces of at most `maxLineLength` code points; no default, a null or absent value is `400 VALIDATION_ERROR` |

| Response field | Definition |
| :--- | :--- |
| `result` | the wrapped text: lines joined with U+000A, words inside a line separated by exactly one U+0020 |
| `lineCount` | number of emitted lines |
| `longestLineLength` | longest emitted line, measured in code points |
| `changed` | `true` when `result` differs from the submitted `text` |
| `length` | code-point length of `result` |

Wrapping is a single deterministic pass over the input's code points: no clock, locale, regex or random
source is read, so `result` is identical on every JVM and every journalled `TEXT_WRAP` entry replays to the
same data.

**Separators and newline normalisation.** Words are split on `Character.isWhitespace` code points (space, tab,
`\n`, `\r`, form feed, vertical tab and the Unicode space separators that `isWhitespace` accepts). A run of
separators is *discarded*, not preserved: words inside a line are re-joined with exactly one U+0020, lines are
joined with exactly one U+000A, and the result never starts or ends with whitespace. Existing newlines are
therefore normalised — a `\r\n` becomes the single space between two words, and a blank line can never
survive — so the output is a reflow, not a layout-preserving reformat. U+00A0 NO-BREAK SPACE and U+2007
FIGURE SPACE are **not** `Character.isWhitespace`, so they stay *inside* a token and are never used as a
break; `wrap` also does not share the `/stats` tokenisation or the `similarity`/`diff`/`matches` tokenizers.

**Long words.** With `breakLongWords: false`, a token longer than `maxLineLength` is emitted intact
on a line of its own: the line may be wider than `maxLineLength`, but no character is dropped or duplicated.
With `breakLongWords: true`, such a token is split greedily into `ceil(tokenLength / maxLineLength)` chunks of
at most `maxLineLength` code points, the previous line is flushed first, and the final (shorter) chunk may
still accept following words. Chunking is done over the input's **code points**, so a supplementary character
(an emoji, or any U+10000..U+10FFFF code point) is never split across two lines — `maxLineLength: 1` on a
two-code-point emoji yields exactly one line holding the whole emoji.

**Bounds.** `text` is bounded at 1,000,000 code points and `maxLineLength` at `1..1000000`; both are bean
constraints, so a violation answers `400 VALIDATION_ERROR` and is never journalled. The wrapped result is
bounded at 1,000,000 characters too: `breakLongWords: true` can insert up to one U+000A per chunk, so a legal
input can still project an oversized result — in that case the length is checked *before* each append and the
call answers `400 BAD_REQUEST` with `wrapped result exceeds 1000000 characters` instead of allocating past the
bound.

**Journal and replay.** `POST /api/v1/utils/text/wrap` is journalled as `TEXT_WRAP`, transitioning
`PENDING → SUCCEEDED` like every other utility call, with the request and result stored in
`GET /api/v1/utils/audit/entries`. `POST /api/v1/utils/audit/entries/{id}/replay` re-executes `wrap` from the
stored request and reports `VERIFIED`; the replay appends no new journal entry and never mutates the original
one. A failed wrap (for example the oversized-result `400 BAD_REQUEST`) is journalled as `TEXT_WRAP`
`FAILED`. Very large text can exceed `utiltools.audit.max-replay-bytes`, in which case the pre-existing audit
guard refuses the replay.

#### Lines

```bash
curl -X POST http://localhost:8080/api/v1/utils/text/lines \
  -H 'Content-Type: application/json' \
  -d '{
    "text": "b\r\nA\na\nB",
    "operation": "SORT_ASC",
    "caseSensitive": false
  }'
```

```json
{
  "success": true,
  "message": "Text lines processed successfully",
  "data": {
    "operation": "SORT_ASC",
    "result": "A\na\nb\nB",
    "inputLineCount": 4,
    "outputLineCount": 4,
    "removedEmptyLines": 0,
    "removedDuplicates": 0,
    "changed": true,
    "length": 7
  },
  "timestamp": "2026-01-01T00:00:00Z",
  "requestId": "b7d1e2f3-4a5b-4c6d-8e9f-0a1b2c3d4e5f"
}
```

| Field | Type | Required | Default | Meaning |
| :--- | :--- | :--- | :--- | :--- |
| `text` | string | yes | — | Input text, non-blank, at most 1000000 code points |
| `operation` | string | yes | — | One of `TRIM`, `REMOVE_EMPTY`, `DEDUPE`, `SORT_ASC`, `SORT_DESC`, matched **case-sensitively** (unlike the other text routes, `sort_asc` is a `400 VALIDATION_ERROR`) and echoed upper-cased |
| `caseSensitive` | boolean | yes | — | `false` folds `DEDUPE`/`SORT_*` comparisons with `Locale.ROOT`; `TRIM` and `REMOVE_EMPTY` ignore it; no default, a null or absent value is `400 VALIDATION_ERROR` |

| Response field | Definition |
| :--- | :--- |
| `operation` | the canonical (upper-cased) operation that ran |
| `result` | the processed lines joined with U+000A |
| `inputLineCount` | lines produced by splitting the normalised text with a `-1` limit |
| `outputLineCount` | lines actually emitted |
| `removedEmptyLines` | lines dropped by `REMOVE_EMPTY` (zero for every other operation) |
| `removedDuplicates` | lines dropped by `DEDUPE` (zero for every other operation) |
| `changed` | `true` when `result` differs from the submitted `text` |
| `length` | code-point length of `result` |

**Line breaks and the trailing empty line.** `\r\n` and a lone `\r` are normalised to U+000A before the
split, so a mixed CRLF/CR/LF block produces the same result as an LF-only one. The split uses a `-1` limit, so
a trailing newline is a trailing **empty line**, not a terminator: `"a\nb\n"` is three input lines and
`TRIM` returns `"a\nb\n"` with `outputLineCount = 3`. `TRIM` strips each line with `String.strip()` and
`REMOVE_EMPTY` drops every line whose stripped form is empty (including the trailing empty line), while both
`DEDUPE` and the sort operations emit the original, untrimmed line text.

**Folding and stability.** With `caseSensitive: false`, `DEDUPE` keys lines by their `Locale.ROOT`
lower-cased form — the fold the code actually applies, not the upper-cased one, so `ß` and `ss` stay distinct
even though `ß` upper-cases to `SS` — and keeps the **first** occurrence verbatim, so `Apple`/`apple`/`APPLE`
collapse to `Apple`; `SORT_ASC`/`SORT_DESC` sort by the same folded key with a stable sort, so equal keys keep
their input order (`"b\nA\na\nB"` sorts to `"A\na\nb\nB"`). `caseSensitive: true` compares the raw lines, which
for `SORT_ASC` is plain code-point order (`"A\nB\na\nb"`). No locale-sensitive collator is used, so the order
is identical on every JVM.

**Bounds and journal.** `text` is bounded at 1,000,000 code points by bean validation, so a violation answers
`400 VALIDATION_ERROR` and is never journalled; a request whose LF-joined result would exceed 1,000,000
characters answers `400 BAD_REQUEST` with `text-lines result exceeds 1000000 characters` before the result is
built. `POST /api/v1/utils/text/lines` is journalled as `TEXT_LINES` and
`POST /api/v1/utils/audit/entries/{id}/replay` re-executes `lines` from the stored request, reporting
`VERIFIED` without appending a new entry or mutating the original one.

#### Pad

```bash
curl -X POST http://localhost:8080/api/v1/utils/text/pad \
  -H 'Content-Type: application/json' \
  -d '{ "text": "7", "targetLength": 4, "alignment": "right" }'
```

```json
{
  "success": true,
  "message": "Text padded successfully",
  "data": {
    "result": "   7",
    "alignment": "RIGHT",
    "paddingAdded": 3,
    "changed": true,
    "length": 4
  },
  "timestamp": "2026-01-01T00:00:00Z",
  "requestId": "b7d1e2f3-4a5b-4c6d-8e9f-0a1b2c3d4e5f"
}
```

| Field | Type | Required | Default | Meaning |
| :--- | :--- | :--- | :--- | :--- |
| `text` | string | yes | — | Input text, non-blank, at most 1000000 code points |
| `targetLength` | integer | yes | — | Target width in code points, `1..1000000` |
| `alignment` | string | yes | — | One of `LEFT`, `RIGHT`, `CENTER`, matched **case-insensitively** and echoed upper-cased |
| `padCharacter` | string | no | U+0020 | Exactly one well-formed Unicode code point (an astral character is allowed, a lone surrogate is not) |

| Response field | Definition |
| :--- | :--- |
| `result` | the padded (or unchanged) text |
| `alignment` | the canonical (upper-cased) alignment that ran |
| `paddingAdded` | pad characters inserted, counted in code points; `0` when the text was already wide enough |
| `changed` | `true` when `result` differs from the submitted `text` |
| `length` | code-point length of `result` |

**Alignment.** `LEFT` appends the pad character (`"7"` becomes `"7   "`), `RIGHT` prepends it (`"   7"`) and
`CENTER` splits the pad count so the extra pad character — when the count is odd — always lands on the
**right**: `"ab"` at `targetLength = 5` is `"-ab--"`, never `"--ab-"`. The whole operation counts code points,
so an astral `padCharacter` such as U+1F642 adds one to `paddingAdded` and one to `length` while contributing
two UTF-16 units, and surrogate pairs are never split. A `text` already at or past `targetLength` is returned
verbatim with `paddingAdded = 0` and `changed = false`.

**Bounds and journal.** `text` is bounded at 1,000,000 code points by bean validation, so a violation answers
`400 VALIDATION_ERROR` and is never journalled; so do a missing `targetLength` or `alignment`, an out-of-range
`targetLength`, and an empty or multi-code-point `padCharacter`. A padded result over 1,000,000 characters
answers `400 BAD_REQUEST` with `padded result exceeds 1000000 characters` before the result is built, while the
unchanged short-circuit is not subject to that result bound. `POST /api/v1/utils/text/pad` is journalled as
`TEXT_PAD`, and `POST /api/v1/utils/audit/entries/{id}/replay` re-executes `pad` from the stored request —
including the stored `padCharacter`, or the U+0020 default when the field was absent — reporting `VERIFIED`
without appending a new entry or mutating the original one.

#### Journal & replay

All four endpoints call `AuditedOperations`, so every call is recorded as `TEXT_TRANSFORM`,
`TEXT_NORMALIZE`, `TEXT_STATS`, `TEXT_REPLACE`, `TEXT_HTML_ENTITIES`, `TEXT_SIMILARITY`, `TEXT_DIFF` or `TEXT_REGEX_MATCHES` in `GET /api/v1/utils/audit/entries`, with the request (redacted like every other
operation) and the response. A replace that compiles and reaches `TextService` but then fails — invalid regex,
an out-of-range `$n` group reference, or the output bound — is recorded as `TEXT_REPLACE` with `state = FAILED`
and `errorCode = BAD_REQUEST`. A *bean-validation* rejection (blank `text`/`pattern`, absent `replacement`,
over-limit fields) is raised while Spring MVC resolves the `@Valid` argument, before the controller body runs, so
— exactly like `/transform` and `/stats` — it answers `400 VALIDATION_ERROR` and is **not** journalled. All four
are deterministic, so
`POST /api/v1/utils/audit/entries/{id}/replay` re-runs the stored request and answers
`replay.state = VERIFIED` with `detail = results match` without mutating the entry's original `state`, `result`
or `completedAt`.
A body larger than `utiltools.audit.max-replay-bytes` is still processed but stored as
non-replayable, so its replay answers the existing `409 REPLAY_CONFLICT` (a replace request with a 100000-character
`text` and `replacement` is large enough to hit this).

---

### 5. Batch Hash Jobs (async)

Hash up to **1000 items** in the background instead of blocking one HTTP request per item. Submission is
accepted immediately with **202** and a `jobId`; you then poll `GET /api/v1/utils/jobs/{jobId}` until the job
reaches `COMPLETED` or `FAILED`, or withdraw it with `DELETE /api/v1/utils/jobs/{jobId}` while it is still
`QUEUED`, or requeue a `FAILED` job with `POST /api/v1/utils/jobs/{jobId}/retry` while it still has an attempt
left. Every item is hashed with the same `CryptoService.hash` used by
`POST /api/v1/utils/crypto/hash`, and results are returned in **input order**. That shared service enforces the
same **8192-character** `content` and `secretKey` caps documented for `crypto/hash`: each `items` entry is the
service's `content` and the job's `secretKey` is its HMAC key, so an item or a `secretKey` longer than 8192
characters is a per-item execution failure rather than a submission error — this route's bean validation caps
neither, so the request is still accepted with `202` and the over-cap index fails while the rest of the batch is
hashed (see §F, `BATCH_ITEM_HASH_FAILED`).

Jobs live in the JVM heap only: this API is **single-instance and in-memory**, so a restart (or a revert)
discards all jobs and idempotency keys — clients then get `404 JOB_NOT_FOUND` and must resubmit.

#### A. Submit a batch (202 Accepted)

`idempotencyKey` is optional. When present, duplicate **or concurrent** submissions with the same key return the
same `jobId` and cause exactly one execution. A *first* submission always reports `"status": "QUEUED"` (the state
it was accepted in, captured before enqueue); a *duplicate* submission returns the current live snapshot of the
existing job instead, so its `status` may already be `RUNNING`, `COMPLETED` or `FAILED`.

An `idempotencyKey` is scoped to the resolved caller identity (the same client identity the per-client quota is
charged to, with `null`/blank folding to `unknown`): deduplication, the conflict check and the index entry all key
on the pair *(caller identity, idempotencyKey)*. A key is therefore reusable by a **different** client while it is
still held by the first one, and the same raw key from another caller never replays, conflicts with or overwrites
another caller's job. Within one caller the contract is unchanged.

An `idempotencyKey` identifies exactly **one canonical request payload** — the `algorithm` (after trim,
upper-case and `SHA256`/`SHA-256` alias normalisation), the **ordered** `items` list, and the `secretKey` (where
`null` and blank are equivalent). An identical retry therefore returns the same `jobId` with no second execution,
while reusing the key with a **changed** payload is rejected with `409 IDEMPOTENCY_CONFLICT` **instead of**
returning the cached job. The conflict is detected before registration, so the rejected submission creates no job
row, hashes nothing and leaves no idempotency residue; the first job is untouched and keeps running.

```bash
curl -i -X POST http://localhost:8080/api/v1/utils/jobs/hash \
  -H "Content-Type: application/json" \
  -d '{
    "algorithm": "SHA-256",
    "items": ["Hello World", "Second payload", "Third payload"],
    "idempotencyKey": "batch-2026-10-31-001"
  }'
```

**Response — `202 Accepted`:**
```json
{
  "success": true,
  "message": "Batch hash job accepted",
  "data": {
    "jobId": "3f6b0c2e-9a54-4f01-8d47-5b2da1f0e8c3",
    "idempotencyKey": "batch-2026-10-31-001",
    "status": "QUEUED",
    "itemCount": 3,
    "createdAt": "2026-10-31T19:12:04.418273Z"
  },
  "timestamp": "2026-10-31T19:12:04.418503Z"
}
```

**Response — `409 Conflict` (same key, different payload):**
```json
{
  "success": false,
  "message": "Idempotency key 'batch-2026-10-31-001' was already used with a different request payload",
  "error": "IDEMPOTENCY_CONFLICT",
  "details": {
    "idempotencyKey": "batch-2026-10-31-001",
    "existingJobId": "3f6b0c2e-9a54-4f01-8d47-5b2da1f0e8c3"
  },
  "timestamp": "2026-10-31T19:13:11.204880Z"
}
```

The payload never echoes `items` or `secretKey`; only the key and the existing job id are returned.

#### B. Poll the job snapshot

```bash
curl http://localhost:8080/api/v1/utils/jobs/3f6b0c2e-9a54-4f01-8d47-5b2da1f0e8c3
```

**Response — `200 OK`, `COMPLETED` (results in input order):**
```json
{
  "success": true,
  "message": "Job status retrieved",
  "data": {
    "jobId": "3f6b0c2e-9a54-4f01-8d47-5b2da1f0e8c3",
    "idempotencyKey": "batch-2026-10-31-001",
    "status": "COMPLETED",
    "itemCount": 3,
    "results": [
      { "algorithm": "SHA-256", "digest": "a591a6d40bf420404a011733cfb7b190d62c65bf0bcda32b57b277d9ad9f146e", "isHmac": false },
      { "algorithm": "SHA-256", "digest": "75dd82daf219f04c6ea282151162b52f9ddd41437aac1b8e6d09133232504797", "isHmac": false },
      { "algorithm": "SHA-256", "digest": "a5e019350fd755cb21a23f61f05f85b4e55aa6acc987436084fed97db11da5ad", "isHmac": false }
    ],
    "createdAt": "2026-10-31T19:12:04.418273Z",
    "startedAt": "2026-10-31T19:12:04.420118Z",
    "completedAt": "2026-10-31T19:12:04.421907Z",
    "completedItems": 3,
    "succeededItems": [0, 1, 2],
    "failedItems": []
  },
  "timestamp": "2026-10-31T19:12:05.012775Z"
}
```

The state machine is `QUEUED → RUNNING → COMPLETED | FAILED` plus `QUEUED → CANCELLED`, the in-flight
`RUNNING → CANCELLING → CANCELLED` cancellation (see [C](#c-cancel-a-job-200-ok-idempotent)) and the bounded
`FAILED → QUEUED` retry transition (see [D](#d-retry-a-failed-job-202-accepted)); `COMPLETED`, `CANCELLED` and
`FAILED`-at-`maxAttempts` are terminal, while `QUEUED`, `RUNNING` and `CANCELLING` are not. A `FAILED` job carries a non-null `error` and a `completedAt`, and never
blocks later jobs.

Every snapshot also carries the attempt bookkeeping: `attempt` (1-based, `1` for a first submission and
incremented by each accepted retry), `maxAttempts` (the configured ceiling) and `attempts`, a bounded history
where each entry is `{ "attempt", "status", "startedAt", "completedAt", "error", "auditEntryId",
"resumedFrom", "succeededItems", "failedItems" }`, with `resumedFrom` the 0-based input index the execution
started at (`0` for a first attempt and for a retry that inherited no progress), `auditEntryId` the `BATCH_HASH`
journal entry this attempt wrote (absent when the attempt never started or no journal is wired), and
`succeededItems` / `failedItems` the ascending item indices **that attempt** hashed and that threw (empty lists
when it has none, so both are present on a `RUNNING` row too). Note the scope distinction: an attempt row reports
its own indices, while the job-level `succeededItems` / `failedItems` described below are job-wide and therefore
also include the progress a resumed attempt inherited. The history holds at most one entry per attempt, so it can
never exceed `maxAttempts`. All of these fields are additive: existing fields keep their names and meaning.

Hashing is **checkpointed per item** and **isolated per item**: an item whose hash throws is recorded as failed
and the worker carries on with the remaining items, so one bad item never aborts the whole batch. `completedItems`
(additive, `0..itemCount`) reports **how many items are durably hashed** — it is the size of the per-item
checkpoint (`checkpoint.size()`), not a contiguous leading prefix, so a partially failed batch can report `2`
while an item at an index below that count failed. It advances one item at a time as the worker commits each
digest, so a `RUNNING` job shows real progress and a `FAILED` one shows how much survived. `succeededItems` and
`failedItems` (additive, ascending input indices, always present, empty when the set is empty) are the per-item
projections: `succeededItems` lists every index whose digest is durably retained and `failedItems` every index
whose hash threw — so a partially failed batch reads as "these indices hashed, those threw" instead of a
whole-job failure. Both carry **indices only, never a digest or item content**. The checkpoint is private to the
job — `results` stays absent until the job `COMPLETES`, and a `CANCELLING` or `CANCELLED` job withdrew its
progress, so it reports `completedItems: 0` with both index lists empty — so a poller can watch progress without
ever seeing a partial digest. The checkpoint lives in memory with the rest of the job registry: eviction, expiry
and restart discard it.

#### C. Cancel a job (200 OK, idempotent)

`DELETE /api/v1/utils/jobs/{jobId}` cancels a job that is still `QUEUED` **or** already `RUNNING`.
Cancellation is cooperative: the request is recorded immediately and honoured at the worker's next checkpoint,
so a poll may briefly show `CANCELLING` before the job becomes `CANCELLED`.

- A `QUEUED` job moves `QUEUED → CANCELLED` exactly once and **nothing is hashed**: `startedAt` and `results`
  stay absent, and `completedAt` is set to the instant the cancellation was accepted.
- A `RUNNING` job moves `RUNNING → CANCELLING` and answers `200` with `status: CANCELLING`. The per-client quota
  slot stays held and the execution lease stays in place while the cancellation is in flight — the job is still
  non-terminal, so it keeps occupying its slot and stays in listings. The worker notices `CANCELLING` at its next
  checkpoint (before the next item, or as soon as a blocked `hash` for the current item returns), discards the
  private checkpoint prefix, and writes `CANCELLED` exactly once; only that terminal write releases the quota.
- If the worker never returns, the lease reaper terminalizes a `CANCELLING` job whose execution lease has lapsed
  to `CANCELLED`, and the drain that runs when the application stops does the same, so a cancellation can never
  leave a job non-terminal forever.

A `CANCELLING` job reports `completedItems: 0` and no `results`, so a partial digest is never disclosed, and it
is never evicted (it has no `completedAt` yet). A repeated `DELETE` on a `CANCELLING` (or `CANCELLED`) job is
idempotent and returns the current snapshot; a `COMPLETED` or `FAILED` job answers
`409 JOB_CANCELLATION_CONFLICT`, because there is nothing left to cancel.

```bash
curl -i -X DELETE http://localhost:8080/api/v1/utils/jobs/3f6b0c2e-9a54-4f01-8d47-5b2da1f0e8c3
```

**Response — `200 OK`, `CANCELLED` (the job was still `QUEUED`):**
```json
{
  "success": true,
  "message": "Job cancelled",
  "data": {
    "jobId": "3f6b0c2e-9a54-4f01-8d47-5b2da1f0e8c3",
    "idempotencyKey": "batch-2026-10-31-001",
    "status": "CANCELLED",
    "itemCount": 3,
    "completedItems": 0,
    "succeededItems": [],
    "failedItems": [],
    "createdAt": "2026-10-31T19:12:04.418273Z",
    "completedAt": "2026-10-31T19:12:04.502114Z"
  },
  "timestamp": "2026-10-31T19:12:04.502381Z"
}
```

**Response — `200 OK`, `CANCELLING` (the job was already `RUNNING`):**
```json
{
  "success": true,
  "message": "Job cancelled",
  "data": {
    "jobId": "3f6b0c2e-9a54-4f01-8d47-5b2da1f0e8c3",
    "idempotencyKey": "batch-2026-10-31-001",
    "status": "CANCELLING",
    "itemCount": 3,
    "completedItems": 0,
    "succeededItems": [],
    "failedItems": [],
    "createdAt": "2026-10-31T19:12:04.418273Z",
    "startedAt": "2026-10-31T19:12:04.420118Z"
  },
  "timestamp": "2026-10-31T19:12:04.502381Z"
}
```

`completedAt` is absent while the job is `CANCELLING` (the retention clock starts at the terminal write) and
`results` is always absent until the job `COMPLETES`. Polling the same id afterwards shows `CANCELLED` with
`completedAt` set, `results` absent and `completedItems: 0`.

#### D. Retry a failed job (202 Accepted)

`POST /api/v1/utils/jobs/{jobId}/retry` requeues a `FAILED` job for one more attempt. Only the
`FAILED → QUEUED` transition is allowed, and it happens in one step under the job's monitor: the status check,
the `attempt` increment and the fresh execution are atomic, so two concurrent retries cannot both be admitted
and no worker can complete the job between the check and the requeue. The `jobId` and its `idempotencyKey`
mapping are preserved — a retry reuses the original job, which is exactly what a transient failure needs.

```bash
curl -i -X POST http://localhost:8080/api/v1/utils/jobs/3f6b0c2e-9a54-4f01-8d47-5b2da1f0e8c3/retry
```

**Response — `202 Accepted`, requeued as attempt 2:**
```json
{
  "success": true,
  "message": "Job retried",
  "data": {
    "jobId": "3f6b0c2e-9a54-4f01-8d47-5b2da1f0e8c3",
    "idempotencyKey": "batch-2026-10-31-001",
    "status": "QUEUED",
    "itemCount": 3,
    "attempt": 2,
    "maxAttempts": 3,
    "attempts": [
      { "attempt": 1, "status": "FAILED", "startedAt": "2026-10-31T19:12:04.420118Z",
        "completedAt": "2026-10-31T19:12:04.421907Z", "error": "BATCH_ITEM_HASH_FAILED",
        "auditEntryId": "6d1c2a1e-7b52-4d3f-9a3c-4c1a2b7e5d90", "resumedFrom": 0,
        "succeededItems": [0, 2], "failedItems": [1] }
    ],
    "createdAt": "2026-10-31T19:12:04.418273Z",
    "completedItems": 2,
    "succeededItems": [0, 2],
    "failedItems": [1]
  },
  "timestamp": "2026-10-31T19:12:09.004112Z"
}
```

`startedAt`, `completedAt`, `results` and `error` are cleared by the requeue, so the retried attempt's outcome is
written fresh on the next poll. A retry does **not** rehash from item `0`: the checkpoint survives the
`FAILED → QUEUED` transition, `completedItems`, `succeededItems` and `failedItems` keep reporting it (still
without publishing `results`), and the retried attempt resumes at the first **unprocessed** index. That equals
`completedItems` only when no item failed mid-batch: indices that already succeeded **and** indices already
recorded as failed are both skipped, so the retried attempt hashes only what is still unprocessed — a failed index
stays failed and is not retried by the same job, and a success is never rehashed. That applies to interruptions too:
a `JOB_DEADLINE_EXCEEDED`, or a reaped `EXECUTION_LEASE_EXPIRED` that left the tail of the batch unvisited, retries
only the unvisited suffix — for a batch of up to 1000 items that is a suffix-sized retry instead of a full re-run.
This example has no such suffix: every index is already recorded (`2` succeeded, `1` failed), so its retried
attempt has nothing left to hash and re-enters `FAILED` with `BATCH_ITEM_HASH_FAILED` on the next poll as `attempt` 2,
without re-hashing `0`, `1` or `2`. Workers are fenced by generation: each execution captures the
`attempt` it was admitted under and commits an item, or writes `RUNNING`, `COMPLETED` or `FAILED`, **only** if
that generation is still current. A late worker from attempt 1 therefore cannot append to the checkpoint or
overwrite the retried attempt's status, results or error — and the attempt history shows where each execution
started via `resumedFrom`.

A batch with mixed outcomes ends `FAILED` with `error: BATCH_ITEM_HASH_FAILED` once the worker has walked the
whole batch: it fails only when at least one item threw **and** not every item ended up durably hashed, never
because of an individual item on its own. `results` stays absent, the per-item causes (throwable type and message,
bounded) ride the closing `BATCH_HASH` journal entry together with `checkpointItems`, `itemSuccesses` and
`itemFailures`, and the snapshot's `succeededItems` / `failedItems` disclose **indices only** — never a digest or
item content. A batch whose every item hashed `COMPLETES` normally, reporting `succeededItems: [0..itemCount-1]`
and `failedItems: []`. Partial failure does not disturb the lease: the worker renews its execution lease before
each item it hashes, so an intermittently failing batch keeps the lease alive across items, and a lease nobody
renews still lapses into `EXECUTION_LEASE_EXPIRED` through the reaper exactly as before.

That reaper can also **redrive** such a job instead of failing it. With
`utiltools.jobs.max-auto-failovers=N` (`N > 0`; the default `0` disables it) an expired execution lease on a
`RUNNING` job whose `attempt < maxAttempts`, whose `deadlineAt` has not been reached and whose status is not
`CANCELLING` is closed as `FAILED` / `EXECUTION_LEASE_EXPIRED` in its attempt history and its audit entry, and the
job moves to `QUEUED` at `attempt + 1` in the same reaper pass. The failover keeps the job's `checkpoint`,
`failedItems`, `itemErrors` and `deadlineAt` - so the redriven attempt resumes at the first unprocessed index and
the total-life bound is not extended - and it keeps the per-client quota and global-capacity reservation without a
second increment, so no capacity is leaked or double-counted. The snapshot's additive `autoFailovers` field reports
how many redrives succeeded; a manual `POST …/retry` neither increments nor resets it. The budget is bounded
twice over: at most `N` auto-failovers per job and never beyond `maxAttempts`. A job that exhausts either budget
still ends `FAILED` / `EXECUTION_LEASE_EXPIRED` with its reservation released exactly once, a deadline-expired job
still ends `JOB_DEADLINE_EXCEEDED` without a failover, a `CANCELLING` job still terminalises `CANCELLED`, and a
failover whose lane hand-off is refused during drain or teardown rolls back to the exact pre-reap `FAILED`
snapshot, attempt number and error without consuming the budget. Journal accounting stays exactly-once per attempt:
the lapsed attempt's `BATCH_HASH` entry closes `FAILED` once and is never reopened, and the failover attempt opens
its own entry only when a worker admits it.

A `RUNNING` worker may also **renew its execution lease** with
`POST /api/v1/utils/jobs/{jobId}/heartbeat` (no request body). Each successful renewal sets
`executionLeaseExpiresAt` to `Instant.now(clock)` plus `utiltools.jobs.execution-lease-seconds` (default `30`),
stamps `lastHeartbeatAt` with that same instant and writes one closed `BATCH_HASH` journal row marked
`HEARTBEAT` with the bounded detail `lease renewed via heartbeat`; nothing else in the snapshot changes —
`status`, `results`, `error`, `completedAt`, `startedAt`, `checkpoint` and `attemptHistory` are untouched. Only
the attempt that is currently `RUNNING` can renew: an unknown or already-evicted `jobId` is `404 JOB_NOT_FOUND`,
a `QUEUED`, `CANCELLING`, `COMPLETED` or `CANCELLED` job is `409 JOB_RETRY_CONFLICT`, and a lease that has
**already expired** is `400 BAD_REQUEST` rather than being revived, so a late worker from a superseded attempt
cannot buy its generation more time. A lease that is never renewed still lapses on schedule,
`reapExpiredExecutions` marks the job `FAILED` exactly as before, and the retry path then starts
`attempt + 1`.

A job that `DELETE` moved `RUNNING` → `CANCELLING` keeps its per-client quota charge, its global reserved
capacity unit and its per-client running slot until a worker reaches a checkpoint, the reaper fails it or the
shutdown drain settles it - so a worker wedged in a stalled hash behind a live, renewed lease holds a client's
ceilings indefinitely. `POST` `/api/v1/utils/jobs/{jobId}/force-cancel` is the operator's immediate exit: read
the job's current `attempt` from `GET /api/v1/utils/jobs/{jobId}` and submit it as `expectedAttempt` together
with a short printable `reason`. The route reuses the *same* single-winner `CANCELLING` → `CANCELLED` writer as
the worker checkpoint, the lease reaper and the shutdown drain, so exactly one of them can win and only the
winner clears the lease, `results` and `checkpoint`, records the `CANCELLED` attempt, closes the pending
attempt's `BATCH_HASH` journal entry once and releases the quota, the reserved capacity unit and the running
slot once. A stale `expectedAttempt`, or a job that is `QUEUED`, `RUNNING`, `COMPLETED` or `FAILED`, is
`409 JOB_CANCELLATION_CONFLICT` and changes nothing; a repeat call against the `CANCELLED` job at the same
attempt is an idempotent `200` that writes no second record and releases nothing twice. Each winning transition
appends one payload-free record (`jobId`, `attempt`, `previousStatus`, `status`, `redrives`, `autoFailovers`,
`reason`, `forcedAt`) to a bounded in-memory log of the newest 100, readable newest-first through
`GET` `/api/v1/utils/jobs/force-cancels` (`limit` clamped to `1..100`, default `20`, empty list when nothing has
been force-cancelled) - so an operator can see which force-cancels actually won.

Ineligible retries are rejected **without mutating state**: an unknown or already-evicted `jobId` is
`404 JOB_NOT_FOUND`; a `QUEUED`, `RUNNING`, `CANCELLING`, `COMPLETED` or `CANCELLED` job is
`409 JOB_RETRY_CONFLICT`; and a
`FAILED` job whose `attempt` already equals `maxAttempts` answers the same `409` with `attempt` and
`maxAttempts` in `details`. If the queue is saturated the requeue is rolled back — the previous `FAILED`
snapshot is restored, checkpoint and `completedItems` included, the attempt is **not** consumed, and the caller
gets the same `429 QUEUE_FULL` as on submission, so the retry can simply be repeated once capacity frees.

Cancellation is idempotent: repeating the same `DELETE` on an already-`CANCELLED` job returns **`200`** with the
identical snapshot (`jobId`, `status`, `completedAt` unchanged) rather than a conflict, and repeating it on a
`CANCELLING` job returns **`200`** with the same `CANCELLING` snapshot (the request is already recorded). A
`COMPLETED` or `FAILED` job returns `409 JOB_CANCELLATION_CONFLICT` (see [F](#f-failure-modes)), and an unknown or
already-evicted `jobId` returns `404 JOB_NOT_FOUND`. The cancelled snapshot — and its `idempotencyKey` mapping —
stays pollable for `utiltools.jobs.retention-seconds` and is then evicted like any other terminal job, so a
duplicate submission with the same key observes the `CANCELLED` snapshot until the retention cutoff elapses.

#### E. Rehash only the failed items (202 Accepted)

`POST /api/v1/utils/jobs/{jobId}/retry-failed` is the recovery path for a job that finished `FAILED` with
`error: BATCH_ITEM_HASH_FAILED`. A plain `POST …/retry` cannot help there: both the worker (`isProcessed`,
INV-PI-3) and the retry path deliberately skip every index already recorded as succeeded **or** failed, so the
retried attempt has nothing left to hash and re-enters `FAILED` with the same code. The rehash route makes exactly
the previously failed indices eligible again, without discarding the completed work.

The body carries the generation the operator observed, so a stale view cannot clear the evidence of a generation
it never saw:

```bash
curl -i -X POST http://localhost:8080/api/v1/utils/jobs/3f6b0c2e-9a54-4f01-8d47-5b2da1f0e8c3/retry-failed \
  -H 'Content-Type: application/json' \
  -d '{"expectedAttempt": 1}'
```

**Response — `202 Accepted`, requeued as attempt 2:**
```json
{
  "success": true,
  "message": "Job failed items requeued",
  "data": {
    "jobId": "3f6b0c2e-9a54-4f01-8d47-5b2da1f0e8c3",
    "status": "QUEUED",
    "itemCount": 3,
    "attempt": 2,
    "maxAttempts": 3,
    "attempts": [
      { "attempt": 1, "status": "FAILED", "error": "BATCH_ITEM_HASH_FAILED",
        "succeededItems": [0, 2], "failedItems": [1] }
    ],
    "completedItems": 2,
    "succeededItems": [0, 2],
    "failedItems": []
  },
  "timestamp": "2026-10-31T19:12:09.004112Z"
}
```

Admission is atomic under the job's monitor and mirrors `retry` in every guarantee: the same client's quota is
reserved before any field is touched, the requeued attempt re-enters the same per-client lane at its tail, it
captures the caller's request id as its generation, and its `BATCH_HASH` journal entry is opened only when a
worker admits it and closed exactly once on `COMPLETED`/`FAILED`. The **only** state cleared is `failedItems` and
its paired `itemErrors`; the `checkpoint` survives, so `completedItems`, `succeededItems` and every earlier digest
are untouched and the new attempt hashes **only** the previously failed indices, publishing `results` in input
order once every index is durably hashed. `attempt` advances by one, `status` becomes `QUEUED`, the
`startedAt`/`completedAt`/`error`/`results`/lease stamps are cleared, any configured `deadlineSeconds` restarts
from the rehash instant, and the attempt-1 history row is preserved unchanged — the generation fence still keeps
the replaced worker (or any late worker) from writing into the new attempt.

| Situation | HTTP | `error` | Notes |
| :--- | :--- | :--- | :--- |
| `FAILED` / `BATCH_ITEM_HASH_FAILED` job with failed items, `expectedAttempt` = current `attempt`, `attempt` < `maxAttempts` | `202 ACCEPTED` | — | Requeued as `QUEUED` attempt+1; only `failedItems`/`itemErrors` cleared, `checkpoint` preserved |
| `expectedAttempt` missing, `null` or below `1` | `400 BAD_REQUEST` | `VALIDATION_ERROR` | `expectedAttempt` is required and 1-based; the job is untouched |
| Unknown or already-evicted `jobId` | `404 NOT_FOUND` | `JOB_NOT_FOUND` | Resubmit the batch |
| Stale `expectedAttempt`, a non-`FAILED` job, a `FAILED` job with no failed items, a `FAILED` job with another `error` code, or `attempt` already at `maxAttempts` | `409 CONFLICT` | `JOB_RETRY_CONFLICT` | Nothing is mutated: the snapshot stays byte-identical. Resubmit if the attempt budget is spent |
| Queue saturated | `429 TOO_MANY_REQUESTS` | `QUEUE_FULL` | The exact pre-call `FAILED` snapshot is restored (including `attempt`, `completedAt`, `error`, `deadlineAt`, `checkpoint`, `failedItems`, `itemErrors`), the request-id mapping is dropped, the reservation is released once and **no** attempt is consumed — repeat once capacity frees |
| Client already holds `utiltools.jobs.max-active-jobs-per-client` non-terminal jobs | `429 TOO_MANY_REQUESTS` | `JOB_QUOTA_EXCEEDED` | Same restoration guarantee as `QUEUE_FULL`; retry once one of your own jobs finishes |

**Restarting a cancelled job** (`POST /api/v1/utils/jobs/{jobId}/restart`). `CANCELLED` is terminal for `retry`,
`retry-failed`, `redrive`, `pause`, `resume` and `heartbeat`, so the restart route is the **only** legal
`CANCELLED -> QUEUED` edge: it recovers an accidental or premature cancellation in place — the same `jobId`,
idempotency key, stored request, `createdAt` and prior attempt-history rows — while the original key is still
bound to the job. The body carries `{"expectedAttempt": n, "reason": "..."}`: `expectedAttempt` is the 1-based
generation the operator observed and must equal the job's current `attempt`, and `reason` is 1..200 printable
non-control characters. An accepted restart answers `202` with the requeued snapshot: `status` `QUEUED`,
`attempt` equal to `expectedAttempt + 1` (the new generation fence), `maxAttempts` extended to
`max(current maxAttempts, new attempt)`, `restarts` incremented by one, the terminal and progress fields
cleared, and the attempt back in the same per-client lane through the existing admission, quota and
fair-lane paths - a closed global or per-client admission gate is refused `409 JOB_ADMISSION_SUSPENDED`
with the snapshot unchanged and no reservation leaked, while a stale `expectedAttempt`, a non-`CANCELLED`
job, a spent `utiltools.jobs.max-restarts` budget or a `0` that disables the route answers `409
JOB_RESTART_CONFLICT` with the snapshot byte-identical: no restart record is appended, no budget is consumed
and the `restarts` counter is untouched. A `429 QUEUE_FULL` /
`JOB_QUOTA_EXCEEDED` admission or enqueue refusal restores the exact pre-call `CANCELLED` snapshot, releases
every reservation exactly once and consumes neither an attempt nor a restart. Each accepted restart appends
exactly one payload-free record to a bounded in-memory log (newest 100 retained, dies with the process),
readable newest-first through `GET /api/v1/utils/jobs/restarts` (`limit` clamped to `1..100`), each record
carrying only `jobId`, `previousAttempt`, `newAttempt`, `previousMaxAttempts`, `newMaxAttempts`, `restarts`,
`reason` and `restartedAt` - no item payloads, no secrets, no request bodies. Simultaneous restarts from one
`CANCELLED` generation serialize on the registry lock so exactly one caller wins, and after a successful
restart a same-idempotency-key submission resolves to the restarted job's live snapshot, never to a second
job or the old `CANCELLED` state.

#### F. Failure modes

| Situation | HTTP | `error` | What to do |
| :--- | :--- | :--- | :--- |
| Bounded executor queue is saturated | `429 TOO_MANY_REQUESTS` | `QUEUE_FULL` | Retry with the **same** `idempotencyKey` once capacity frees. The rejected submission is rolled back atomically — its job row **and** its idempotency mapping are both removed, so it leaves no residue and the retry with that key starts a brand-new job |
| Unknown or already-evicted `jobId` | `404 NOT_FOUND` | `JOB_NOT_FOUND` | Resubmit the batch |
| Cancelling a job that is `COMPLETED` or `FAILED` | `409 CONFLICT` | `JOB_CANCELLATION_CONFLICT` | Stop cancelling; poll `GET` for the terminal snapshot. A `QUEUED` or `RUNNING` job is cancelled instead: `DELETE` answers `200` with `CANCELLED` or `CANCELLING`, and a repeat `DELETE` on a `CANCELLING` or `CANCELLED` job is `200`, not a conflict |
| Retrying a `QUEUED`, `RUNNING`, `CANCELLING`, `COMPLETED` or `CANCELLED` job, or a `FAILED` job at `maxAttempts` | `409 CONFLICT` | `JOB_RETRY_CONFLICT` | Only a `FAILED` job below `maxAttempts` can be retried. The job snapshot is unchanged by the rejection; resubmit if the attempt budget is spent |
| Retry rejected because the bounded queue is saturated | `429 TOO_MANY_REQUESTS` | `QUEUE_FULL` | Retry `POST …/retry` again once capacity frees: the previous `FAILED` snapshot and its `attempt` are restored, so nothing is consumed |
| The client already holds `utiltools.jobs.max-active-jobs-per-client` non-terminal jobs | `429 TOO_MANY_REQUESTS` | `JOB_QUOTA_EXCEEDED` | Retry once one of your **own** jobs finishes — the quota is per client identity, so other callers are unaffected. `details.limit` is the ceiling and `details.activeJobs` is your current count. Nothing is registered on a rejected submission (no job row, no `idempotencyKey` mapping, no consumed slot), and a rejected `POST …/retry` restores the previous `FAILED` snapshot with its `attempt` unchanged. A resubmission that repeats the same `idempotencyKey` **and** payload is a duplicate, not a new job: it returns the existing snapshot instead of a quota error |
| Same `idempotencyKey` reused by the **same caller** with a different `algorithm`, `items` or `secretKey` | `409 CONFLICT` | `IDEMPOTENCY_CONFLICT` | The first job is untouched and keeps running; the conflicting submission is discarded before registration (no job, no execution, no key residue). Pick a new `idempotencyKey` for a genuinely new payload. Keys are scoped to the resolved caller identity, so another caller reusing this key never conflicts — it gets its own job |
| The job's total-life bound (`deadlineSeconds`, or the configured `utiltools.jobs.default-deadline-seconds`) is reached — in the queue or mid-execution | `202`, then `FAILED` on poll | — (`data.error` = `JOB_DEADLINE_EXCEEDED`) | The bound covers queue wait plus execution and fires even while the execution lease is live; it is distinct from `EXECUTION_LEASE_EXPIRED` (a stalled worker). `completedItems`, `succeededItems` and `failedItems` report the retained progress and `results` stays `null` — no partial digest is published — so `POST …/retry` starts `attempt + 1` with a fresh deadline and resumes at the first unprocessed index |
| A job stays `PAUSED` longer than `utiltools.jobs.max-pause-seconds` (default `0`, disabled) | `202`, then `FAILED` on poll | — (`data.error` = `JOB_PAUSE_EXPIRED`) | The `JOBS_REAP_EXPIRED_EXECUTIONS` sweep expires the abandoned pause at the inclusive boundary `pausedAt + max-pause-seconds <= now` - a `PAUSING` job is never expired by pause age - and writes exactly one terminal row: `pausedAt`, the lease and the heartbeat are cleared, `results` stays `null`, the per-client quota charge is released once and the attempt's `BATCH_HASH` journal entry is closed once, while the checkpoint, the per-item indices and the attempt number are kept so `POST …/retry` resumes at the first unprocessed index. No capacity unit or running slot is released (both were returned at pause time). `POST …/resume` then answers `409` `JOB_PAUSE_CONFLICT` (or the same byte-identical `409` when it arrives at the boundary before the sweep) and a later `DELETE` answers `409` `JOB_CANCELLATION_CONFLICT`, because a `FAILED` row is terminal |
| One item's hash throws during execution (`REQ-01`) | `202`, then `FAILED` on poll | — (`data.error` = `BATCH_ITEM_HASH_FAILED`) | Don't resubmit: the batch is not aborted, the failing index is recorded `FAILED`, every remaining item is still hashed, and the job ends `FAILED` only when not every item is durably hashed. The per-item causes are journalled (content-free), `results` stays `null`, and `succeededItems` / `failedItems` expose indices only. `POST …/retry` resumes at the first unprocessed index, skipping both succeeded and failed indices |
| Unsupported `algorithm` | `202`, then `FAILED` on poll | — (`data.error` = `BATCH_ITEM_HASH_FAILED`) | The rejection is per item like any other item-level failure: every index throws `Unsupported hash algorithm: …`, so `failedItems` is `0..itemCount-1`, `completedItems` stays `0`, `results` stays `null` and the job ends `FAILED`. Fix the algorithm and resubmit with a **new** `idempotencyKey` (or none) — `POST …/retry` re-runs the same rejected algorithm, and since every index is already recorded failed it has nothing left to hash and re-enters `FAILED` with this same code. Reusing the failed job's key replays its cached `FAILED` snapshot instead of re-executing |
| An `items` entry or the `secretKey` is longer than 8192 characters | `202`, then `FAILED` on poll | — (`data.error` = `BATCH_ITEM_HASH_FAILED`) | The cap is the `CryptoService.hash` guard shared with `POST /api/v1/utils/crypto/hash`, not a submission-time constraint of this route (`BatchHashRequest` caps neither), so the batch is accepted and the cap bites per item at execution: that index is recorded `FAILED` with `content must be at most 8192 characters` (an over-cap `secretKey` fails every index with `secretKey must be at most 8192 characters`), the remaining items are still hashed, `results` stays `null` and the job ends `FAILED`. Shorten the entry or key and resubmit with a **new** `idempotencyKey` — `POST …/retry` skips succeeded **and** failed indices, so an already-recorded over-cap item leaves nothing left to hash and the job re-enters `FAILED` with this same code |
| Blank/empty `items` | `400 BAD_REQUEST` | `VALIDATION_ERROR` | Send a non-empty list of non-blank strings (max 1000) |

#### G. Batch job configuration

```properties
# Batch hash jobs (bounded async execution)
utiltools.jobs.worker-count=2
utiltools.jobs.queue-capacity=100
utiltools.jobs.retention-seconds=300
utiltools.jobs.cleanup-interval-ms=60000
utiltools.jobs.max-attempts=3
utiltools.jobs.max-active-jobs-per-client=20
utiltools.jobs.max-running-jobs-per-client=0
utiltools.jobs.default-deadline-seconds=0
utiltools.jobs.max-retained-jobs=1000
utiltools.jobs.max-auto-failovers=0
utiltools.jobs.max-pause-seconds=0
```

| Property | Default | Meaning |
| :--- | :--- | :--- |
| `utiltools.jobs.worker-count` | `2` | Worker threads hashing batches; bounds CPU-wide concurrency |
| `utiltools.jobs.queue-capacity` | `100` | `ArrayBlockingQueue` slots for accepted-but-not-started jobs; full queue ⇒ `429 QUEUE_FULL` (`AbortPolicy`) |
| `utiltools.jobs.retention-seconds` | `300` | How long a `COMPLETED`/`FAILED`/`CANCELLED` job (plus its idempotency key) is kept before eviction |
| `utiltools.jobs.cleanup-interval-ms` | `60000` | Interval of the scheduled eviction pass (`@EnableScheduling`); `QUEUED`/`RUNNING`/`CANCELLING` jobs are never evicted, and `CANCELLED` jobs are evicted on the same retention cutoff as `COMPLETED`/`FAILED` |
| `utiltools.jobs.max-attempts` | `3` | Ceiling on execution attempts per job, where the first submission is attempt `1`; a `FAILED` job at this count answers `409 JOB_RETRY_CONFLICT`. Values below `1` are clamped to `1`. Global — it is not settable per request |
| `utiltools.jobs.default-deadline-seconds` | `0` | Server default total-life bound (seconds) applied when a request omits `deadlineSeconds`; it covers **queue wait plus execution** and, once `deadlineAt` passes, moves the job to `FAILED` with `JOB_DEADLINE_EXCEEDED` while keeping the checkpoint prefix for a retry. `0` disables the default, so a deploy that never sets it behaves exactly as before. Anything outside `0..3600` fails startup |
| `utiltools.jobs.max-active-jobs-per-client` | `20` | Ceiling on one client's concurrent **non-terminal** jobs (`QUEUED`, `RUNNING` or `CANCELLING`), keyed by the same identity the rate limiter resolves (see [I](#i-rate-limiting-interaction-explicit-decision)); one more submission answers `429 JOB_QUOTA_EXCEEDED` with `limit` and `activeJobs` in `details`. A slot is released as each job reaches `COMPLETED`, `FAILED` or `CANCELLED` — a `DELETE` on a `RUNNING` job records the cancellation without releasing the slot, which is released once by the terminal `CANCELLED` write. Values below `1` fail startup. Set it at or above `worker-count + queue-capacity` to restore pre-quota (unbounded per client) admission |
| `utiltools.jobs.max-running-jobs-per-client` | `0` | Ceiling on one client's concurrent **executing** attempts — the number of worker lanes a single caller may occupy. `0` disables the ceiling, so the dispatcher fills every worker from the round-robin lanes exactly as before. Accepts `0` or `1..max-active-jobs-per-client`; a negative value or one above `max-active-jobs-per-client` fails startup naming this property. A slot is acquired only when an attempt is actually handed to a worker and released exactly once when that attempt reaches `COMPLETED`, `FAILED` or `CANCELLED`; `QUEUED` attempts, requeued attempts awaiting retry, retry-failed, redrive or automatic failover, and a `RUNNING -> CANCELLING` transition hold or release nothing |
| `utiltools.jobs.max-retained-jobs` | `1000` | Hard cap on retained **terminal** rows (`COMPLETED`, `FAILED`, `CANCELLED`) in the in-memory registry, enforced together with `retention-seconds`: once the cap is exceeded the oldest terminal job by `completedAt` is unregistered (with its idempotency key) so a fast submit/complete churn cannot grow the registry without bound. `QUEUED`, `RUNNING` and `CANCELLING` rows are never evicted, so the registry stays at or below `max-retained-jobs + worker-count + queue-capacity` rows. Values below `1` fail startup |

| `utiltools.jobs.max-auto-failovers` | `0` | Bounded automatic recovery from a lapsed execution lease: `0` keeps today's behaviour (a reaped `RUNNING` job ends `FAILED` / `EXECUTION_LEASE_EXPIRED` and needs `POST …/retry`), `N` lets the reaper redrive such a job as `attempt + 1` from its checkpoint at most `N` times per job. Negative values fail startup. Global - it is not settable per request |
| `utiltools.jobs.max-client-admission-gates` | `100` | Ceiling on the number of live **per-client** admission gates (`POST /api/v1/utils/jobs/admission-gate/clients`): at capacity a new per-client suspend answers `409` `JOB_ADMISSION_GATE_CONFLICT` with `details.kind` `CLIENT_GATE_CAPACITY_EXCEEDED` and never evicts a live gate; a non-positive value fails startup with the property name in the error. Global - one noisy client can be refused without blocking every client's submissions and failovers |
| `utiltools.jobs.max-pause-seconds` | `0` | Bound on how long a job may stay `PAUSED`: `0` disables the bound and leaves today's default-deny behaviour unchanged (a `PAUSED` job is never expired at any age), while a positive value lets the `JOBS_REAP_EXPIRED_EXECUTIONS` sweep (`reapExpiredExecutions`) close an abandoned pause as `FAILED` with `data.error` = `JOB_PAUSE_EXPIRED`. The boundary is inclusive - `pausedAt + max-pause-seconds <= now` - and only an actual `PAUSED` row is eligible, so a `PAUSING` job is never expired by pause age and the frozen `deadlineAt`, the lease and the heartbeat stay untouched. Expiry releases the per-client quota charge exactly once and closes the attempt's open `BATCH_HASH` journal entry exactly once (no entry is opened, and no orphan row created, for a job paused from `QUEUED`), keeps `results` `null` and retains the checkpoint, the per-item indices and the attempt number so `POST …/retry` resumes at the first unprocessed index, and releases no capacity unit or running slot (a `PAUSED` job already gave both back at pause time). Negative values fail startup with `utiltools.jobs.max-pause-seconds must not be negative`. Global - it is not settable per request |
| `utiltools.jobs.max-redrives` | `3` | Bounded operator redrive budget for an exhausted `FAILED` job (`POST .../{jobId}/redrive`). Each accepted redrive extends `maxAttempts` by one, so a job can buy at most `N` extra attempts on top of `max-attempts`; `0` disables redrive entirely (an otherwise eligible job answers `409 JOB_RETRY_CONFLICT`), negative values fail startup. Global - it is not settable per request. Redrive is the only exit from an exhausted-attempt `FAILED` job, and it never widens `POST .../retry` (still limited to `attempt < maxAttempts`) or `POST .../retry-failed` (still limited to `BATCH_ITEM_HASH_FAILED`) |
| `utiltools.jobs.max-restarts` | `3` | Bounded operator restart budget for a `CANCELLED` job (`POST .../{jobId}/restart`). Each accepted restart advances the attempt to `expectedAttempt + 1`, extends `maxAttempts` to `max(current maxAttempts, new attempt)` only when the new attempt would otherwise exceed it, and increments the per-job `restarts` counter; `0` disables the route entirely (an otherwise eligible job answers `409 JOB_RESTART_CONFLICT`), negative values fail startup. Global - it is not settable per request. Restart is the only exit from a `CANCELLED` job, and it never widens any other terminal-state route |

#### H. Fair per-client queue admission (bounded starvation)

Accepted jobs are **not** handed straight to the worker pool. Each submission first joins a
per-client FIFO *lane* keyed by the same normalized client identity the rate limiter and the
per-client quota resolve, and a single dispatcher thread drains the lanes in **round-robin**
order, admitting one queued attempt at a time to the bounded executor
(`worker-count` running + `queue-capacity` slots). Two guarantees follow:

- **Bounded starvation (round barrier).** The dispatcher keeps the set of clients it has
  already served in the *current round*. A client is eligible only while its key is **absent**
  from that set, so each client is admitted at most once per round; as soon as no still-queued
  client is eligible the dispatcher closes the round by clearing the set, and every queued
  client becomes eligible again. Consequence, stated exactly: while two or more clients hold
  runnable queued work, no client is admitted a second time before every other queued client
  has been admitted once, however deep its own lane is and however long it has been waiting —
  a client that fills its quota cannot drain its own lane ahead of others. A queued client
  waits behind at most `clients-with-queued-work - 1` dispatches, never behind a lane's depth,
  and the bound does not depend on per-client service history: nothing is accumulated across
  rounds, so a client served heavily in earlier rounds starts each new round on equal footing.
  The set has exactly one reset, the round close, and a round closes both when every queued
  client has been served and when the ring runs empty (nothing is queued at all); because that
  second close fires as soon as the lanes drain, a long job holding a worker busy cannot
  accumulate one retained key per dispatch. A ring that never empties (one client keeps a lane
  non-empty while new clients stream in) is capped in the same spirit: once the set reaches
  `worker-count + queue-capacity` keys the round is closed too, restarting selection at the ring
  head — the longest-waiting client — so the extra dispatch a served client may get there never
  overtakes a client that has been queued longer. The set therefore never holds more keys than
  there are units of global capacity, whatever the client population or churn. A lane
  that re-enqueues work it already had (retry, duplicate) does not become eligible a second
  time in the same round, so it cannot jump ahead either. One lane draining completely at a
  time still happens only when all other lanes are empty.
- **Global bounds unchanged.** The dispatcher admits nothing while `running + in-flight
  lanes == worker-count + queue-capacity`; nothing is pre-admitted, and the executor's
  `AbortPolicy` remains only a backstop — the capacity check itself is what rejects.
- **Execution fairness (per-client running ceiling).** Round-robin bounds admission *order*,
  and `utiltools.jobs.max-running-jobs-per-client` bounds the *execution share* that order
  buys: with a positive cap, the number of attempts a client owns in the `RUNNING` state
  never exceeds the cap, so one caller with long batches can no longer occupy every worker
  while other callers' queued work waits. The invariant, stated exactly: while the cap is
  positive, a client whose counted `RUNNING` attempts have reached the cap is never handed
  another attempt; its lane stays **parked** in order — nothing is dropped, reordered or
  marked served — and the dispatcher keeps filling free workers from the other eligible
  clients; when every still-queued client is capped the dispatcher blocks on the release
  notification rather than spinning, and the next terminal transition wakes it. A running
  slot is acquired only at the actual hand-off to a worker and released exactly once on
  every terminal path (worker completion or failure, cooperative cancellation, deadline
  expiry, execution-lease expiry, automatic failover, drain sweep, and a rejected executor
  hand-off, which also restores the lane entry), and a worker fenced by generation never
  releases a newer attempt's slot. `QUEUED` work — including attempts requeued by retry,
  retry-failed, redrive or automatic failover — holds no running slot until the dispatcher
  admits it, and a quota or queue-full refusal leaves the running count, quota count and
  capacity reservation untouched. With the default `0` the accounting short-circuits: one
  client may still use every worker, and capacity, quota, lease, deadline, retry, redrive,
  cancellation and drain behaviour are unchanged.

Queue-full rollback is unchanged in shape: a submission that cannot hold a slot throws
`JobQueueFullException` (`429 JOB_QUEUE_FULL`), and the rejection is one atomic no-op to
world state — the job row and its idempotency mapping are removed, the attempt correlation
and client-quota reservation are released exactly once, and the rejected idempotency key
can be reused immediately. Removing a queued job (cancellation, deadline expiry, eviction)
releases its one global slot exactly once; a job removed from its lane is never executed.

Retries and duplicates stay fair and single-counted: a retried `FAILED` attempt re-enters
the **submitting client's own lane at its tail** (it never jumps ahead of other clients'
queued work and never escapes to another quota bucket), and a duplicate idempotency key
returns the existing snapshot without consuming a second slot or a second lane entry.

Termination follows the same gate. The drain closes the dispatcher first — it sets the stop
flag and drops every pending lane entry — so no attempt queued in a lane is ever executed
afterwards; the sweep fails those `QUEUED` jobs with `JOB_SHUTDOWN` (attempt number and
checkpoint preserved for a retry). Only the attempts already handed off (at most
`worker-count`) get the grace window, and what is still running at its end is interrupted.
`submit` and `retry` after the drain are refused by the closed lanes through the very same
queue-full rollback described above (`429 JOB_QUEUE_FULL`, no residue), so the executor's
`RejectedExecutionException` stays an unreachable backstop rather than an error path.

The fairness state stays observable through the existing surface without new response fields:
the per-client counter map `activeJobsByClient` (in-flight slots held by every known client —
queued or running) already feeds the `429 JOB_QUOTA_EXCEEDED` details, the service tracks each
client's queued lane depth (`queuedJobsForClient`), and the `dispatchedInFlight` admission
counter serializes round-robin order in the dispatcher. No `BatchHashJobResponse` field or
controller endpoint changed.

#### I. Rate limiting interaction (explicit decision)

All six jobs endpoints live under `/api/v1/utils/**`, so they are **not exempt** from `RateLimitFilter`
(see [Rate Limiting](#-rate-limiting)): every `POST /api/v1/utils/jobs/hash`, every
`GET /api/v1/utils/jobs/{jobId}` poll, every `DELETE /api/v1/utils/jobs/{jobId}` cancellation, every
`POST /api/v1/utils/jobs/{jobId}/retry`, every `POST /api/v1/utils/jobs/{jobId}/heartbeat` renewal **and** every
`GET /api/v1/utils/jobs` listing consumes one slot of the
caller's window budget, because polling, cancelling, retrying, heartbeating or listing a job is a normal API
call. Being jobs,
they are **not** additionally exempted — no entry was added to `RateLimitFilter.shouldNotFilter` for the retry
route either. Consequences:

- A caller that submits a batch and then polls aggressively can exhaust its own budget and receive
  `429 RATE_LIMITED` (error `RATE_LIMITED`) *before* the job finishes. This is a client-throttling
  response, not a job failure: the job keeps running and is still retrievable once `Retry-After` elapses.
- The three `429` classes are distinguishable by the `error` field: `RATE_LIMITED` (too many calls —
  honour `Retry-After`) vs `QUEUE_FULL` (executor saturated — retry the **same** `idempotencyKey`, or repeat the
  same `POST …/retry`, since a rejected requeue leaves the job `FAILED` with its attempt count intact) vs
  `JOB_QUOTA_EXCEEDED` (you already hold `utiltools.jobs.max-active-jobs-per-client` non-terminal jobs — wait for
  one of yours to reach `COMPLETED`, `FAILED` or `CANCELLED`; the exhausted gauge is in `details.limit` /
  `details.activeJobs` and no job is registered by the rejected call).
- Recommended polling: a batch completes in milliseconds to a few seconds on the default
  `worker-count=2`, so a small number of polls is enough — **poll no faster than the default rate-limit
  budget** of `utiltools.ratelimit.requests-per-window=60` per `utiltools.ratelimit.window-ms=60000`
  (≈ 1 request/second). Polling every `250 ms` would exhaust that budget after ~15 s and then return
  exactly the `429 RATE_LIMITED` above, so start at ~1 poll/second and back off from there.
- `Retry-After` is sent **only** on a rejection, never on a successful poll, so honour it after a `429`
  rather than using it as a cadence. Treat `429 RATE_LIMITED` as "slow down", never as "job gone".
- The job itself is unaffected by rate limiting and stays retrievable for `utiltools.jobs.retention-seconds`
  after it becomes terminal — `COMPLETED`, `FAILED` **or** `CANCELLED` (the scheduled eviction pass runs every
  `utiltools.jobs.cleanup-interval-ms`).

#### J. List jobs (200 OK, bounded & newest first)

`GET /api/v1/utils/jobs` enumerates the jobs the in-memory registry currently holds, so a client that lost a
`jobId` — or an operator inspecting the live `QUEUED` / `RUNNING` workload — can recover without guessing ids.
Two optional query parameters bound the response:

| Parameter | Default | Bound | Behaviour |
| :-------- | :------ | :---- | :-------- |
| `status`  | *(none)* | `JobStatus` | Exact-match filter: `QUEUED`, `RUNNING`, `CANCELLING`, `COMPLETED`, `FAILED` or `CANCELLED`. Omitted ⇒ every status |
| `limit`   | `20` | clamped to `1..100` | Maximum number of entries returned; `0`, negative or `>100` values are clamped rather than rejected |

```bash
# newest 20 jobs, any status
curl http://localhost:8080/api/v1/utils/jobs

# only the jobs still waiting for a worker, capped at 5
curl 'http://localhost:8080/api/v1/utils/jobs?status=QUEUED&limit=5'
```

Each element is the **same point-in-time projection** as a poll response — `snapshot(job)` is reused — so
`secretKey` and the raw input items are never exposed, and the `RUNNING` lease fields (`startedAt`,
`executionLeaseExpiresAt`, `lastHeartbeatAt`) appear only while the job is `RUNNING`, exactly as on
`GET /api/v1/utils/jobs/{jobId}`. The array is ordered newest first by `createdAt` with `jobId` as a
deterministic tie-breaker, so two jobs created in the same instant always keep the same relative order.

```json
{
  "success": true,
  "message": "Job list retrieved",
  "data": [
    {
      "jobId": "9a1f0b7c-2f4d-4a51-8f0b-2c6d8e1a7b33",
      "status": "RUNNING",
      "itemCount": 2,
      "attempt": 1,
      "maxAttempts": 3,
      "attempts": [
        { "attempt": 1, "status": "RUNNING", "startedAt": "2026-11-07T13:41:02.113004Z",
          "auditEntryId": "0b7f4c33-51a2-4e0a-9c18-2f7d6a3e91b4", "resumedFrom": 0,
          "succeededItems": [0], "failedItems": [] }
      ],
      "completedItems": 1,
      "succeededItems": [0],
      "failedItems": [],
      "createdAt": "2026-11-07T13:41:02.108621Z",
      "startedAt": "2026-11-07T13:41:02.113004Z",
      "executionLeaseExpiresAt": "2026-11-07T13:41:32.113004Z",
      "lastHeartbeatAt": "2026-11-07T13:41:02.113004Z"
    },
    {
      "jobId": "1c7e5d40-6b29-4f88-9d0e-77ab1f3c5e88",
      "idempotencyKey": "batch-2026-11-07-002",
      "status": "COMPLETED",
      "itemCount": 1,
      "results": [
        { "algorithm": "SHA-512", "digest": "a5e019350fd755cb21a23f61f05f85b4e55aa6acc987436084fed97db11da5ad", "isHmac": false }
      ],
      "attempt": 1,
      "maxAttempts": 3,
      "attempts": [
        { "attempt": 1, "status": "COMPLETED", "startedAt": "2026-11-07T13:40:58.004117Z",
          "completedAt": "2026-11-07T13:40:58.006902Z",
          "auditEntryId": "8e2a6b15-3c47-4f90-b2d5-7a1e9c40f682", "resumedFrom": 0,
          "succeededItems": [0], "failedItems": [] }
      ],
      "completedItems": 1,
      "succeededItems": [0],
      "failedItems": [],
      "createdAt": "2026-11-07T13:40:58.001550Z",
      "startedAt": "2026-11-07T13:40:58.004117Z",
      "completedAt": "2026-11-07T13:40:58.006902Z"
    }
  ],
  "timestamp": "2026-11-07T13:41:03.500210Z"
}
```

The endpoint is **read-only and total**: it never mutates a job, never reorders or evicts the registry, and
returns **`200` with `"data": []`** when nothing matches — an empty registry is an empty success, never a `404`.
`status` is bound to the `JobStatus` enum, so an unknown value such as `?status=BOGUS` is a **`400`**
(`error: BAD_REQUEST`, message `Invalid value 'BOGUS' for parameter 'status'`) raised by the existing
`MethodArgumentTypeMismatchException` handler before the service is called — the same contract as any other
enum-typed query parameter in this API.

As with polling, listing reflects only what the registry still holds: `COMPLETED`, `FAILED` and `CANCELLED`
jobs disappear once `utiltools.jobs.retention-seconds` elapses, so the list is a live view, not a history log.
It is deliberately bounded (default `20`, ceiling `100`) and not paginated — for the full history use
`GET /api/v1/utils/audit/entries`.

---

### 6. Contact Submissions (async)

Contact submissions are admitted into a bounded dispatch pool and delivered by an in-JVM executor pool.
A submission's lifecycle is `QUEUED` → `DISPATCHING` → `DELIVERED` / `FAILED` / `DEAD_LETTERED` (with
bounded automatic retries up to `maxAttempts`), plus the terminal `CANCELLED` state. `FAILED` is the
retryable terminal: the automatic scanner and `POST .../retry` can still move it back to `QUEUED`.
`DEAD_LETTERED` is the quarantine: a retryable failure (`CONTACT_DISPATCH_FAILED` or
`CONTACT_DELIVERY_LEASE_EXPIRED`) that has already reached `maxAttempts` is committed as
`DEAD_LETTERED` in the same registry-lock critical section that terminalizes the attempt, keeping the
original bounded error and `completedAt`, clearing `nextRetryAt`, and closing the attempt's
`CONTACT_SUBMIT` journal entry **exactly once** with the `CONTACT_DEAD_LETTERED` detail. A
third origin is the operator abort below: a live `DISPATCHING` attempt an operator explicitly
quarantines with the bounded error `CONTACT_OPERATOR_ABORTED`. That origin is distinct from the
attempt-ceiling upgrade (which keeps the original `CONTACT_DISPATCH_FAILED` /
`CONTACT_DELIVERY_LEASE_EXPIRED` error) and it never reuses `DELETE`, which still owns pre-dispatch
cancellation, while batch-job force-cancel is untouched and covers a different resource. A
dead-lettered row is *permanently* failed: `retry()` and `DELETE` are both `409`
`CONTACT_TRANSITION_CONFLICT`, and only an explicit operator action leaves the state - either a
redrive (retry) or a purge (removal).

The process-wide **dispatch gate** (`GET` / `POST /api/v1/utils/contact/dispatch/suspend` /
`POST /api/v1/utils/contact/dispatch/resume`) is token-fenced in-memory state that
`ContactSubmissionService` owns under its `registryLock`: an operator suspends with a `1..200`
character printable `reason` and releases only with the exact active `suspensionId`, and while the
gate is active every new admission — submit, retry, redrive and the automatic retry scan — is refused
`409` `CONTACT_DISPATCH_SUSPENDED` before any capacity is reserved, leaving `pendingAttempts`, the
quota charge, the redrive budget, the idempotency index and the journal untouched (a due automatic
retry only defers itself to the next backoff slot). The gate **drains, it never drops**:
already-admitted `QUEUED` / `DISPATCHING` attempts keep dispatching, heartbeating, cancelling and
being reaped, deadline expiry and lease reaping continue, and neither suspend nor resume rewrites a
submission row. It is process-wide in-memory state, so a process restart releases the gate.

**Per-client dispatch gates** (`POST` / `GET /api/v1/utils/contact/dispatch/clients` and
`POST /api/v1/utils/contact/dispatch/clients/{suspensionId}/resume`) narrow that refusal to a single
client without changing the admission path. A suspend names an existing submission as its selector,
which is resolved to the normalized client key under `registryLock`, and answers with an opaque
`suspensionId` plus the selector — the client key itself is never returned in a response or in a
conflict detail, so operators can identify a gate without being handed raw client identifiers. The
gate map is bounded by `utiltools.contact.max-client-dispatch-gates` (default `100`, must be
positive at startup): when it is full a suspend is refused `409`
`CONTACT_DISPATCH_GATE_CONFLICT` (`details.kind` `CLIENT_GATE_CAPACITY_EXCEEDED`) and nothing is
evicted. Precedence is explicit: while the **process-wide** gate is active a per-client suspend is
refused `409` `PROCESS_WIDE_GATE_ACTIVE`, whereas a process-wide suspend may overlay existing
per-client gates and its resume leaves them intact. Once a per-client suspend returns, no later
admission for that client can reserve capacity — submit, retry, redrive and the automatic retry scan
all answer `409` `CONTACT_DISPATCH_SUSPENDED` (a due automatic retry defers itself) with no quota,
attempt, redrive, idempotency or journal mutation — while a different client, and every
already-admitted `QUEUED` / `DISPATCHING` attempt of the suspended client, keeps running. These gates
are also in-memory state, so a process restart releases them.

Lease expiry reclaims the **worker**, not just the registry row. `ContactDispatcher.dispatch` is
allowed to block, and the attempt's execution lease (`utiltools.contact.execution-lease-seconds`)
keeps running while it does. When the reaper terminalizes a `DISPATCHING` attempt as `FAILED`
`CONTACT_DELIVERY_LEASE_EXPIRED`, it captures that generation's dispatch thread and interrupts it
**exactly once**, in the same registry-lock critical section, so the bounded delivery lane is freed
and the next submission is dispatched. The reaper never waits on the call — reclamation is
**best-effort**:

- An *interrupt-responsive* dispatcher observes `InterruptedException` (or the interrupt status
  after returning) and is released as soon as its lease lapses. The service treats that as a
  dispatch failure, fences the late completion out through the existing `attempt` / `DISPATCHING`
  checks, and clears both the thread reference and the interrupt status in a `finally` before the
  worker returns to the pool — so the next task on that executor thread starts clean. The reaped row
  keeps its `FAILED` / `CONTACT_DELIVERY_LEASE_EXPIRED` (or `DEAD_LETTERED`) snapshot, its journal
  entry closes exactly once, and `pendingAttempts` is released exactly once.
- A dispatcher that *ignores interrupts* cannot be forcibly stopped in-process: the reaper still
  returns promptly and the row is still terminal, but that lane stays occupied until the call
  returns. The pool size (`utiltools.contact.worker-count`, default `2`) bounds how many lanes an
  interrupt-hostile dispatcher can hold, so a dispatcher that ignores interrupts should be treated
  as a defect in the dispatcher, not in the reaper.

- `POST /api/v1/utils/contact/submissions` admits a submission with `202`; `409`
  `CONTACT_IDEMPOTENCY_CONFLICT` on a reused-key payload mismatch, `429` `CONTACT_QUEUE_FULL` when the
  pool is saturated, and `429` `CONTACT_QUOTA_EXCEEDED` (details: bounded `limit` /
  `activeSubmissions` integers) when the caller already holds
  `utiltools.contact.max-active-submissions-per-client` non-terminal submissions. An `idempotencyKey`
  is scoped to the resolved caller identity (the identity the quota, gate and charge accounting
  use, with `null` folding to `unknown`), so the same key with the same payload from the same
  caller replays while the same key from a **different** caller is independent and
  `CONTACT_IDEMPOTENCY_CONFLICT` only ever refers to the caller's own key. Queued attempts
  wait on per-client FIFO lanes that a single daemon dispatcher serves round-robin, keeping at most
  `worker-count` attempts in flight, so one caller's backlog cannot head-of-line-block another's.
  `utiltools.contact.max-dispatching-per-client` (default `0`, no cap) narrows that share further:
  the dispatcher skips a lane whose client already holds the configured number of in-flight
  `DISPATCHING` attempts, keeping its queued rows and its round-robin turn, so a capped client
  neither occupies the pool nor loses its place, and the dispatcher parks until a worker slot is
  released or new work arrives.
  `utiltools.contact.max-pending-submissions-per-client` (default `0`, no cap) narrows the *pending
  pool* the same way: the per-client count is derived from the rows that currently hold a pending
  slot, so the budget can never drift from `pendingHeld`, and every admission path that takes a slot
  - submit, manual retry, redrive, deadline extension, resume and the automatic retry scan - checks
  it before its first mutation. A caller at the cap is refused `429`
  `CONTACT_PENDING_LIMIT_EXCEEDED` with bounded `details` carrying only `limit` and `pending` (never
  the client key), and the refusal writes nothing: no audit entry, no row, no idempotency mapping, no
  counter and no index moves, so one caller can no longer consume every pending slot before the fair
  round-robin lane scheduler sees another caller's work. Pause releases the client's pending budget
  exactly once while keeping its per-client active quota charge and the open `CONTACT_SUBMIT` journal
  entry, and resume re-takes that budget through the same per-client check - a refused resume restores
  the exact prior `PAUSED` snapshot. The automatic retry scan treats the cap like a client-scoped
  quota refusal: it defers the attempted row without burning an attempt or opening a journal entry,
  skips that client's remaining candidates for the scan, keeps admitting other clients and advances
  the rotation cursor so a capped client cannot pin the head of the round-robin schedule.
- The automatic-retry scanner (`utiltools.contact.retry-scan-interval-ms`, the scheduled
  `CONTACT_RETRY_SCHEDULED` pass) admits **client-fair**: the due `FAILED` snapshot is grouped by
  the normalized caller key above in registry insertion order and the candidates are admitted in
  per-client round-robin rounds, so while capacity remains
  no client receives a second automatic-retry admission before every other client with a due
  eligible retry has had one turn.
  The rotation cursor is one in-memory key that persists across scans, so a scanner with capacity
  for a single admission alternates callers instead of always re-serving the oldest insertion, and
  a caller that disappears or is no longer due is a non-event. A caller refused by its dispatch
  gate or by `max-active-submissions-per-client` (`CONTACT_QUOTA_EXCEEDED`) is skipped for the rest
  of that scan — only its actually attempted row is deferred to the next backoff slot
  (`utiltools.contact.retry-backoff-base-ms` / `-max-ms`), so it burns no attempt and is not
  redelivered — while the other callers keep being admitted; a `CONTACT_QUEUE_FULL` refusal ends
  the scan, leaving every other caller's due row with its schedule untouched. No route, response
  field or property changes.
- `GET /api/v1/utils/contact/submissions` lists snapshots newest first (optional `limit`, default `20`,
  clamped to `1..100`); `GET .../submissions/{id}` fetches one snapshot, `404`
  `CONTACT_SUBMISSION_NOT_FOUND` for unknown ids.
- `POST .../submissions/{id}/retry` requeues a `FAILED` attempt as `attempt+1`; `409`
  `CONTACT_TRANSITION_CONFLICT` for any illegal transition.
- `POST .../submissions/{id}/redrive` is the *retrying* transition out of `DEAD_LETTERED` (`DEAD_LETTERED` →
  `QUEUED`): it atomically extends `maxAttempts` to the prior `attempt + 1`, re-queues the row as
  `attempt+1` / `DISPATCHING` with a fresh execution lease, and opens a **new** `CONTACT_SUBMIT` journal
  entry, so the attempt that died is audited once and its redrive is audited once. Illegal from
  `FAILED` / `QUEUED` / `DELIVERED` / `CANCELLED` (`409` `CONTACT_TRANSITION_CONFLICT`). Each submission
  carries a redrive count bounded by `utiltools.contact.max-redrives` (default `3`, non-negative);
  once the budget is spent, every further redrive is `409` `CONTACT_TRANSITION_CONFLICT`.
- `POST .../submissions/{id}/purge` is the operator-only removal path for a quarantined row: it
  deletes the `DEAD_LETTERED` submission from the registry, releases its `idempotencyIndex` entry (only
  while that entry still maps to this submission id, so a key re-registered by a newer submission
  survives; the entry is scoped to this row's caller identity, so another caller's mapping for the
  same raw key is never touched), withdraws its lane entry and quota charge, and appends exactly **one** payload-free
  `ContactPurgeRecord` tombstone. The body is a generation fence - `{"attempt": n}` (`attempt`
  `@NotNull`, `@Min(1)`) - and both gates are evaluated under the registry lock before the first
  write: an unknown id is `404` `CONTACT_SUBMISSION_NOT_FOUND`, and a missing or non-positive attempt is
  `400` `VALIDATION_ERROR` in the MVC layer. Every exit blocked while refused: a `QUEUED` /
  `DISPATCHING` row (live work), a retryable `FAILED` row, a terminal `DELIVERED` / `CANCELLED` row and
  a stale generation left behind by a redrive all answer `409` `CONTACT_TRANSITION_CONFLICT` and leave
  the row, its idempotency mapping and the tombstone log byte-identical. Purge is not a substitute for
  `/redrive` (which retries the delivery) or `DELETE` (which withdraws a row before dispatch), and a
  second purge of the same id answers `404` with no second tombstone.
- The tombstone keeps only what an operator needs to reconcile the removal - `submissionId`, `attempt`,
  `priorStatus`, `redrives` and `purgedAt` - and holds **no** name, email, message body or payload
  fingerprint. Tombstones live in a bounded newest-first log
  (`utiltools.contact.purge-tombstone-capacity`, default `100`) that evicts the oldest record first, so
  the audit trail can never grow without bound. `GET /api/v1/utils/contact/submissions/purges`
  (`limit` default `20`, clamped to `1..100`) reads that log back - together with the effective
  `capacity` - and is a pure read: repeated polling neither mutates the registry nor appends a
  tombstone. `GET .../submissions/quarantine-status` reports the same snapshot's `purgedCount`, so a
  `DEAD_LETTERED` row that was purged leaves the quarantine count and shows up in the tombstone log.
- `POST .../submissions/{id}/heartbeat` renews the execution lease of a live attempt, so a
  legitimately long delivery is not reaped as dead. The body is the caller's generation fence -
  `{"attempt": n}` (`attempt` `@NotNull`, `@Min(1)`) - and the renewal is accepted only for an existing
  row that is `DISPATCHING`, whose `attempt` equals `expectedAttempt`, and whose
  `executionLeaseExpiresAt` is **strictly after** the clock instant; it then sets `lastHeartbeatAt` to
  that instant and `executionLeaseExpiresAt` to `instant + utiltools.contact.execution-lease-seconds`,
  leaving every other snapshot field untouched. Refusals happen before any mutation: `404`
  `CONTACT_SUBMISSION_NOT_FOUND` for an unknown id, and `409` `CONTACT_TRANSITION_CONFLICT` (bounded
  reason) for a non-`DISPATCHING` row, a stale generation left behind by retry or redrive, or an
  already-expired/absent lease - a heartbeat at the exact expiry instant is refused rather than
  reviving a dead lease. Each successful renewal writes exactly **one** `CONTACT_HEARTBEAT` journal row
  (bounded detail: submission id, attempt, new expiry; non-replayable like `CONTACT_SUBMIT`) and never
  opens or closes the attempt's own `CONTACT_SUBMIT` entry, which still closes exactly once when the
  attempt terminalizes.
- `POST .../submissions/{id}/abort` is the operator escape for a submission stuck in `DISPATCHING`
  behind a live, heartbeated lease - the case `DELETE` refuses (dispatch already started), the lease
  reaper never reaches (the lease is alive) and `/redrive` / `/purge` reject (the row is not
  `DEAD_LETTERED`). The body is a generation fence plus an operator reason -
  `{"attempt": n, "reason": "..."}`, where `attempt` is `@NotNull` `@Min(1)` and `reason` is `1..200`
  printable non-control characters - and the whole transition runs under the registry lock, so only a
  `DISPATCHING` row whose `attempt` equals the requested generation can win. A missing, non-positive
  generation or an invalid reason is a `400` `VALIDATION_ERROR` before the service is entered, an
  unknown id is `404` `CONTACT_SUBMISSION_NOT_FOUND`, and every refusal (stale generation, `QUEUED`,
  `FAILED`, `DELIVERED`, `CANCELLED`, a non-operator `DEAD_LETTERED` row) is a `409`
  `CONTACT_TRANSITION_CONFLICT` that leaves the snapshot, the counters, the lane ring, the journal and
  the abort log byte-identical.
- A winning abort moves exactly that one attempt to `DEAD_LETTERED` through the same terminalization
  funnel the other terminal states use, with the bounded error `CONTACT_OPERATOR_ABORTED`: it clears
  `lastHeartbeatAt`, `executionLeaseExpiresAt`, the captured worker handle, `dispatchStarted` and any
  `nextRetryAt`, stamps `completedAt`, withdraws the lane entry, releases the client quota charge and
  the `pendingAttempts` slot **exactly once**, closes that generation's `CONTACT_SUBMIT` journal entry
  **exactly once** with the `CONTACT_DEAD_LETTERED` detail, and best-effort interrupts the captured
  worker exactly once - a non-blocking `interrupt()` that never joins or sleeps under the registry
  lock. It opens no new `OperationType` and writes no journal entry of its own. The generation fence
  then makes the late worker harmless: a completion, deadline sweep or lease reap from the aborted
  generation cannot overwrite the `DEAD_LETTERED` status, its error, `completedAt`, the counters or
  the journal, even after a redrive has created `attempt+1`. A repeat abort of an operator-aborted
  `DEAD_LETTERED` row at the same attempt is idempotent and re-answers `200` with the existing
  snapshot, appending no second record.
- Each winning abort appends exactly **one** payload-free `ContactAbortRecord` - `submissionId`,
  `attempt`, `previousStatus`, `status`, `redrives`, `reason` and `abortedAt`, with **no** name, email,
  message, idempotency key or client key - to an in-memory log capped at `100` records that evicts the
  oldest first; refusals and idempotent repeats append nothing.
  `GET /api/v1/utils/contact/submissions/aborts` (`limit` default `20`, clamped to `1..100`) reads that
  log newest first, with the effective `capacity`, and is a pure read: repeated polling neither
  mutates the registry nor appends a record. The literal `/aborts` path resolves before
  `GET .../submissions/{id}`, so the operator view is never swallowed by the id lookup.
- An operator-aborted row is an ordinary `DEAD_LETTERED` row for every downstream exit: it is counted
  by `GET .../submissions/quarantine-status`, redrivable under the existing
  `utiltools.contact.max-redrives` budget and `deadlineAt` gate, and purgeable with exactly one
  payload-free `ContactPurgeRecord` tombstone.
- `POST .../submissions/{id}/deadline/extend` is the **only** exit from a `FAILED` row carrying
  `CONTACT_DEADLINE_EXCEEDED`, whose bound has already passed: retry, redrive and heartbeat all
  refuse it and purge accepts only `DEAD_LETTERED` rows. The body
  `{ "attempt": n, "extensionSeconds": s, "reason": "..." }` (`attempt` `@NotNull` `@Min(1)`;
  `extensionSeconds` `1..3600`; `reason` `1..200` printable non-control characters) is validated
  before the service is entered (`400` `VALIDATION_ERROR`), and an unknown or already-purged id is
  `404` `CONTACT_SUBMISSION_NOT_FOUND`. A winning call is a single `registryLock` transition that
  moves `deadlineAt` to `now + extensionSeconds`, extends `maxAttempts` to `attempt + 1`,
  re-queues the row as `attempt + 1` / `DISPATCHING` with a fresh execution lease and a **new**
  `CONTACT_SUBMIT` journal entry (no new `OperationType`), and increments the per-submission
  `deadlineExtensions` count bounded by `utiltools.contact.max-deadline-extensions` (default `1`,
  `0` disables the route). It refuses with `409` `CONTACT_TRANSITION_CONFLICT` when the row is not
  `FAILED` with `CONTACT_DEADLINE_EXCEEDED`, when the `attempt` generation is stale, when the
  `deadlineAt` has not passed or when the budget is spent; with `409` `CONTACT_DISPATCH_SUSPENDED`
  while the process-wide or per-client dispatch gate is closed (no journal entry, no write at
  all); and with `429` `CONTACT_QUEUE_FULL` / `CONTACT_QUOTA_EXCEEDED` when the admission slot
  cannot be reserved, in which case the exact prior `FAILED` snapshot — including the original
  `deadlineAt` and extension count — is restored and the reserved slot released exactly once.
- Each winning extension appends exactly **one** payload-free `ContactDeadlineExtensionRecord` -
  `submissionId`, `previousAttempt`, `attempt`, `previousDeadlineAt`, `newDeadlineAt`,
  `deadlineExtensions`, `reason` and `extendedAt`, with **no** name, email, message, idempotency
  key or client key - to an in-memory log capped at `100` records that evicts the oldest first;
  refusals append nothing. `GET /api/v1/utils/contact/submissions/deadline-extensions` (`limit`
  default `20`, clamped to `1..100`) reads that log newest first with the effective `capacity`,
  is a pure read (repeated polling mutates nothing) and resolves before
  `GET .../submissions/{id}`, so the operator view is never swallowed by the id lookup.
- `DELETE .../submissions/{id}` withdraws a submission **before dispatch**: a successful (or repeated)
  cancel returns `200` with the `CANCELLED` snapshot — the attempt's error is
  `CONTACT_SUBMISSION_CANCELLED`, `nextRetryAt` is cleared, and the `CONTACT_SUBMIT` journal entry is
  closed **exactly once**. Cancellation and the worker's execution start race under the same registry
  lock; exactly one side wins, so a fenced worker never invokes the dispatcher after a withdrawal.
- `409` `CONTACT_TRANSITION_CONFLICT` answers a cancel while the dispatcher is running or against a
  terminal row (`DELIVERED`, `FAILED`, `DEAD_LETTERED`); an in-flight attempt still terminalizes
  `DELIVERED` or `FAILED` when the dispatcher returns. A repeat cancel of an already-`CANCELLED` row is
  idempotent and re-answers `200` with its snapshot. `CANCELLED` is terminal and can never retry.

A submission's **total life** is bounded separately from its per-attempt lease. `deadlineSeconds`
on `POST .../submissions` (`1..3600`; omitted falls back to
`utiltools.contact.default-deadline-seconds`, `0` = unbounded) is resolved **once**, at admission, and
stamped on the row as `deadlineAt = admittedAt + effectiveSeconds`. Retry, redrive and heartbeat can
never move it - only the operator deadline extension
(`POST .../submissions/{id}/deadline/extend`) may, once the bound has passed, and then only
strictly forward - and `ContactSubmissionResponse.deadlineAt` projects it (`null`-omitted when no bound
applies), so the bound is observable on every read route. The effective seconds are part of the
idempotency fingerprint: the same key with the same payload **and** the same effective deadline
replays the existing snapshot with no second dispatch, while the same key with a different deadline
is `409` `CONTACT_IDEMPOTENCY_CONFLICT` before any row or quota change.

The same guarded `reapScheduled` pass that reclaims lapsed leases now sweeps deadlines **first**, so a
row whose lease and bound have both lapsed is failed as `CONTACT_DEADLINE_EXCEEDED` rather than as a
lease expiry. A non-terminal row at or after `deadlineAt` transitions exactly once to `FAILED` with
that bounded code, clears `lastHeartbeatAt`, `executionLeaseExpiresAt` and any `nextRetryAt`, closes
its `CONTACT_SUBMIT` journal entry exactly once, releases its client quota and global dispatch slot
and interrupts the captured worker — the existing generation fence then discards that worker's late
completion, so the snapshot keeps its `FAILED` / `CONTACT_DEADLINE_EXCEEDED` status, error,
timestamps and accounting. Retry, redrive and heartbeat answer their existing `409`
`CONTACT_TRANSITION_CONFLICT` at or after the bound and mutate nothing, while the automatic retry scan
neither queues a past-deadline row nor writes a `nextRetryAt` at or after it; a `FAILED` deadline row
therefore carries no `nextRetryAt` and is never redispatched.

A `PAUSED` row is bounded the same way by `utiltools.contact.max-pause-seconds` (`0`, the default,
disables the bound and leaves a `PAUSED` row untouched at any age; negative values fail startup naming
the property). The same guarded `reapScheduled` pass sweeps pause ages **second** — after the deadline
sweep and before stale-dispatch reaping — so a row past both its `deadlineAt` and its pause window is
failed as `CONTACT_DEADLINE_EXCEEDED` (deadline precedence). Only a row that is actually `PAUSED`
with a non-null `pausedAt` is eligible, and the boundary is inclusive:
`pausedAt + max-pause-seconds <= now` expires, one tick before it does not. A winning expiry
transitions the row exactly once to `FAILED` with the bounded error `CONTACT_PAUSE_EXPIRED`, clears
`pausedAt`, `pauseReason` and `nextRetryAt`, closes the generation's `CONTACT_SUBMIT` journal entry
exactly once and releases the per-client active quota charge exactly once (a `PAUSED` row owns no
pending slot, lane entry or worker handle, so nothing else has to be returned and no delivery
quarantine probe is wedged). The automatic retry scanner never requeues a pause-expired row — it
carries no `nextRetryAt` and `attempt` is unchanged — while a manual `POST .../retry` remains governed
by the existing retry rules. A resume that arrives at or past the pause boundary loses the race
exactly like a past-deadline resume: expiry wins, the row ends `FAILED` / `CONTACT_PAUSE_EXPIRED`,
and the route answers `409` `CONTACT_TRANSITION_CONFLICT` carrying that snapshot — even while the
process-wide or per-client dispatch gate is closed or the client is delivery-quarantined — so a
closed gate can never pin an already-expired pause. When a resume and the reaper meet at the
boundary, both take the registry lock and both go through the single terminalization funnel, so
exactly one terminal write, one quota release and one journal close happen and the loser observes a
terminal row. A disabled or not-yet-due sweep, and every refusal, mutates nothing.

Both `POST .../retry` and `POST .../redrive` reserve a dispatch slot before touching the row. When the
bounded pool rejects that reservation (`429` `CONTACT_QUEUE_FULL`), a row-preserving rollback restores
the exact pre-admission snapshot — status, `attempt`, `maxAttempts`, `error`, `completedAt`,
`startedAt`, the lease fields, `nextRetryAt` **and** the redrive count — releases only the admission
reservation, and leaves the submission row plus its idempotency mapping in place. A rejected redrive
therefore keeps the row `DEAD_LETTERED` byte-for-byte and opens no orphaned journal entry, so the
operator can simply repeat the call once capacity frees.

**Per-client delivery quarantine.** Repeated delivery failures isolate one failing delivery identity
instead of letting it consume its own attempts and retry-scanner turns. Consecutive
current-generation dispatcher failures — `CONTACT_DISPATCH_FAILED` and
`CONTACT_DELIVERY_LEASE_EXPIRED` only, never a refusal, an operator abort, a cancel or a stale
completion — increment the client's `consecutiveFailures` under the existing `registryLock` and open
its entry (`CLOSED` -> `OPEN`, whose opaque `quarantineId` is re-minted) at
`utiltools.contact.delivery-quarantine-threshold` (default `0` = disabled: nothing tracked, nothing
refused). While the entry is `OPEN` — and while a `HALF_OPEN` probe is already in flight — every
non-idempotent admission path (submit, manual retry, redrive, deadline extension and the automatic
retry scan) is refused side-effect free with `429` `CONTACT_DELIVERY_QUARANTINED` carrying
`Retry-After` and the bounded `details` `quarantineId`, `retryAfterSeconds` and `threshold` — never a
client key and never a submission payload — leaving the row, the idempotency mapping, the quota
charge, the pending budget, the retry budget and the journal untouched. At or after `nextProbeAt`
exactly one admission wins the `HALF_OPEN` probe and owns it with its
`(submissionId, generation, epoch)` token; every concurrent admission for that client stays refused.
Probe success closes the entry with `consecutiveFailures` reset to zero, probe failure reopens it with
a fresh cooldown, and a rollback (quota, queue, pending or dispatch-gate refusal), a cancel, a pause
or a deadline expiry each release the probe exactly once so a client can never be wedged. A late
completion from a reaped, superseded or post-probe attempt matches neither the generation nor the
probe token and therefore mutates nothing. The map is bounded by
`utiltools.contact.delivery-quarantine-max-tracked-clients`; only `CLOSED` entries are evicted, and an
excess failure for an untracked client is dropped and counted in `capacityRefusalCount` rather than
evicting live `OPEN`/`HALF_OPEN` state. Operators read the state through
`GET /api/v1/utils/contact/submissions/delivery-quarantine` and release one client through
`POST /api/v1/utils/contact/submissions/delivery-quarantine/reset`; both are payload-free, keyed only
by the opaque `quarantineId`, and open no journal entry.

| Property | Default | Meaning |
| :------- | :------ | :------ |
| `utiltools.contact.retry-backoff-base-ms` / `-max-ms` | `1000` / `60000` | Capped exponential backoff for the automatic re-queue of a retryable `FAILED` attempt |
| `utiltools.contact.retry-scan-interval-ms` | `1000` | Delay between automatic-retry scan passes; the scanner only ever scans `FAILED` rows, never `DEAD_LETTERED` |
| `utiltools.contact.max-redrives` | `3` | Per-submission operator redrive budget from `DEAD_LETTERED`. `0` disables redrive entirely; negative values fail startup |
| `utiltools.contact.max-active-submissions-per-client` | `20` | Per-client ceiling on non-terminal (`QUEUED`/`DISPATCHING`) contact submissions; a caller over it gets `429` `CONTACT_QUOTA_EXCEEDED`; must be positive (startup fails otherwise) |
| `utiltools.contact.max-dispatching-per-client` | `0` | Per-client ceiling on in-flight `DISPATCHING` contact submissions, enforced at the dispatcher handoff; a lane whose client is at the cap keeps its queued rows and its round-robin turn while other clients keep dispatching. `0` disables the cap; must be `0` or within `1..utiltools.contact.max-active-submissions-per-client` (startup fails otherwise) |
| `utiltools.contact.max-pending-submissions-per-client` | `0` | Per-client ceiling on contact submissions holding a pending dispatch slot, enforced before the first mutation on submit, retry, redrive, resume, deadline extension and automatic retry; a capped client gets `429` `CONTACT_PENDING_LIMIT_EXCEEDED` with bounded details `limit` and `pending`. `0` disables the budget; must be `0` or within `1..utiltools.contact.max-active-submissions-per-client` (startup fails otherwise); a `PAUSED` row releases its pending budget and keeps its active quota charge, and the automatic-retry scan defers a capped client and rotates away from it |
| `utiltools.contact.purge-tombstone-capacity` | `100` | Capacity of the newest-first purge tombstone log written by `POST .../submissions/{id}/purge`; the oldest record is evicted first. Must be positive (startup fails otherwise) |
| `utiltools.contact.default-deadline-seconds` | `0` | Server-side total-life bound applied when a request sends no `deadlineSeconds`. `0` disables the bound; a non-terminal row at `admittedAt + N` seconds fails with `CONTACT_DEADLINE_EXCEEDED`. Values outside `0..3600` fail startup |
| `utiltools.contact.max-deadline-extensions` | `1` | Per-submission operator deadline-extension budget (`POST .../submissions/{id}/deadline/extend`). `0` disables the route (every call is `409` with no log record); negative values fail startup |
| `utiltools.contact.max-pause-seconds` | `0` | Bound on how long a submission may stay `PAUSED` before the guarded contact reaper closes the abandoned pause as `FAILED` / `CONTACT_PAUSE_EXPIRED` (quota released once, `CONTACT_SUBMIT` entry closed once, `nextRetryAt` suppressed). `0` disables the bound and leaves every `PAUSED` row untouched at any age; the boundary is inclusive (`pausedAt + max-pause-seconds <= now`) and only an actual `PAUSED` row is eligible; negative values fail startup naming the property |
| `utiltools.contact.delivery-quarantine-threshold` | `0` | Consecutive current-generation dispatcher failures (`CONTACT_DISPATCH_FAILED`, `CONTACT_DELIVERY_LEASE_EXPIRED`) that open one client's delivery quarantine; a quarantined client is refused with `429` `CONTACT_DELIVERY_QUARANTINED` plus `Retry-After`. `0` disables the feature (nothing tracked, nothing refused); must be `0` or within `1..100` (startup fails naming the property) |
| `utiltools.contact.delivery-quarantine-cooldown-ms` | `30000` | Cooldown before an `OPEN` delivery quarantine becomes eligible for its single `HALF_OPEN` probe admission; must be within `0..3600000` (startup fails naming the property) |
| `utiltools.contact.delivery-quarantine-max-tracked-clients` | `1024` | Capacity of the per-client delivery quarantine map; only `CLOSED` entries are evicted, a live `OPEN`/`HALF_OPEN` entry is never a victim, and an excess failure is dropped and counted in `capacityRefusalCount` instead of failing a delivery. Must be within `1..100000` (startup fails naming the property) |

---

## 🚦 Rate Limiting

Every `/api/v1/utils/**` request passes through `RateLimitFilter` before Spring MVC. A
`SlidingWindowRateLimiter` keeps a fixed-size per-client ring buffer (`long[requests-per-window]`) of
admitted timestamps, each paired with the weighted cost it charged, and admits a call only while the
sum of the costs still inside the trailing `window-ms` window plus the request's own cost stays
within `requests-per-window`. Admission is atomic per client, so concurrent requests can never
exceed the budget, whichever costs they carry.

Admission is weighted rather than unit-valued: `RouteCostResolver` maps the request method plus URI
to a positive integer cost, resolved **once** per request, so the endpoints that buy disproportionate
worker or CPU capacity are charged accordingly.

| Route | Cost |
| :--- | :--- |
| `POST /api/v1/utils/audit/verify` | `5` (`utiltools.ratelimit.costs.audit-verify`) |
| `POST /api/v1/utils/jobs/hash` | `3` (`utiltools.ratelimit.costs.job-submit`) |
| `POST /api/v1/utils/json/query` | `2` (`utiltools.ratelimit.costs.json-query`) |
| every other route (job polling, retry, cancel, audit reads, …) | `1` (`utiltools.ratelimit.costs.default`) |

The approximate spelling of a costed route is normalised before the lookup (percent-decoded, matrix
parameters and query string stripped, one trailing slash dropped), so a costed route cannot be
reached for the default cost by writing it differently.

Rejected requests receive HTTP `429` with the unified envelope and never reach a controller:

```json
{
  "success": false,
  "message": "Rate limit exceeded",
  "error": "RATE_LIMITED",
  "details": { "cost": 5, "retryAfterSeconds": 42, "limit": 60, "windowMs": 60000 },
  "timestamp": "2026-10-31T00:50:00Z"
}
```

Response headers on every `/api/v1/utils/*` call (allowed or rejected):

| Header | Meaning |
| :--- | :--- |
| `Retry-After` | Seconds until a slot frees (rejections only) |
| `X-RateLimit-Limit` | Configured `requests-per-window` (the weighted budget) |
| `X-RateLimit-Remaining` | Weighted units left to this client in the current window (`0` on denial) |
| `X-RateLimit-Reset` | Seconds until the oldest admitted event leaves the window |
| `X-RateLimit-Cost` | Weighted units this request charged (admitted and rejected) |

A rejected request consumes no capacity, so a retry when `Retry-After` elapses succeeds. Idle
client buckets are evicted by a `@Scheduled` cleanup pass, and `max-tracked-clients` bounds the map:
the oldest idle bucket is dropped first, and once every tracked bucket is active an unseen client is
rejected with the same `429 RATE_LIMITED` response instead of being inserted.

`GET /api/v1/utils/rate-limit/status` reports the same weighted `limit`/`remaining`/`resetAt` values
the filter would use, but its peek path never inserts a bucket and never consumes a second
admission: the response body's `remaining` is therefore the value after the request's own charge.

### Configuration (`application.properties`)

| Property | Default | Purpose |
| :--- | :--- | :--- |
| `utiltools.ratelimit.enabled` | `true` | Master switch; `false` passes everything through with no headers |
| `utiltools.ratelimit.requests-per-window` | `60` | Admitted requests per client per window |
| `utiltools.ratelimit.window-ms` | `60000` | Sliding window length in milliseconds |
| `utiltools.ratelimit.cleanup-interval-ms` | `30000` | Fixed delay between idle-bucket cleanup passes |
| `utiltools.ratelimit.max-tracked-clients` | `10000` | Hard cap on tracked client keys (bounds memory) |
| `utiltools.ratelimit.trust-forwarded-header` | `false` | Use the first well-formed `X-Forwarded-For` entry as the client key |
| `utiltools.ratelimit.costs.default` | `1` | Weighted cost of any route without a specific entry (must be `>= 1`) |
| `utiltools.ratelimit.costs.audit-verify` | `5` | Weighted cost of `POST /api/v1/utils/audit/verify` |
| `utiltools.ratelimit.costs.job-submit` | `3` | Weighted cost of `POST /api/v1/utils/jobs/hash` |
| `utiltools.ratelimit.costs.json-query` | `2` | Weighted cost of `POST /api/v1/utils/json/query` |

Setting all four `utiltools.ratelimit.costs.*` values to `1` restores unit-valued accounting.

> **Scope note:** state is in-process only. `N` replicas of this service provide `N ×
> requests-per-window` aggregate capacity, and limits are not shared across instances. Distributed
> limiting (Redis/Bucket4j/gateway) is out of scope. Excluded from limiting: `/actuator`,
> `/v3/api-docs`, `/swagger-ui`.

### Bulkhead Configuration (`application.properties`)

`RequestBulkheadFilter` is the sibling admission gate on the same `/api/v1/utils/**` requests: it
admits at most `max-concurrent` in-flight requests, parks a caller for at most `max-wait-ms`, and
keys its per-client quarantine on the resolved `ClientKeyResolver` key (see
[Rate Limiting](#-rate-limiting)). `per-client-fairness` orders admission (round-robin across waiting
clients) while `max-concurrent-per-client` bounds it: with the cap set, one client can no longer
hold every free permit. The whole surface binds under `utiltools.bulkhead`; every numeric bound is
validated at startup and a bad value fails the application with the offending property name in the
message.

| Property | Default | Purpose |
| :--- | :--- | :--- |
| `utiltools.bulkhead.enabled` | `true` | Master switch for the filter; `false` passes every request through with no permit, no counters and no quarantine |
| `utiltools.bulkhead.max-concurrent` | `64` | Permits (concurrent in-flight requests) the bulkhead admits; a value below `1` fails startup |
| `utiltools.bulkhead.max-concurrent-per-client` | `0` | Ceiling on the permits one client (normalized `ClientKeyResolver` key) may hold at once. `0` disables the cap and keeps the work-conserving behaviour; `1..maxConcurrent` bounds one client's concurrent permits while the other permits stay available to other clients; anything else (negative, or greater than `max-concurrent`) fails startup. The cap never overrides `max-concurrent`: a grant requires both. A waiter whose client is at the cap stays parked in its lane, still loses its bounded wait, and still counts towards `quarantine-threshold` |
| `utiltools.bulkhead.max-wait-ms` | `0` | Bounded wait for a free permit; `0` rejects immediately with `429 BULKHEAD_FULL` instead of parking a worker thread. Range `0..60000`; outside fails startup |
| `utiltools.bulkhead.per-client-fairness` | `true` | Round-robin admission (one waiter per client lane per round) so a deep single-client backlog cannot starve a new caller; `false` restores the single arrival-ordered FIFO lane with identical accounting |
| `utiltools.bulkhead.quarantine-enabled` | `true` | Master switch for the per-client quarantine machine; `false` records no timeouts, fast-fails no client and appends no transition |
| `utiltools.bulkhead.quarantine-threshold` | `3` | Consecutive **wait-lane** timeouts that move one client to `OPEN`; range `1..100`, outside fails startup |
| `utiltools.bulkhead.quarantine-cooldown-ms` | `30000` | How long an `OPEN` client fails fast before exactly one `HALF_OPEN` probe is admitted; range `0..3600000` (`0` makes the probe eligible immediately), outside fails startup |
| `utiltools.bulkhead.quarantine-max-tracked-clients` | `1024` | Hard cap on quarantined identities. Pressure may only evict a `CLOSED` entry — `OPEN`/`HALF_OPEN` entries are never victims, so a full registry of quarantined clients refuses the new registration and the request proceeds untracked; range `1..100000`, outside fails startup |
| `utiltools.bulkhead.quarantine-transition-log-capacity` | `128` | Bound on the newest-first transition log exposed by `GET /api/v1/utils/bulkhead/quarantine` (oldest rows are dropped first); range `1..4096`, outside fails startup |

The quarantine registry itself is inspected and reset through
`GET /api/v1/utils/bulkhead/quarantine` and
`POST /api/v1/utils/bulkhead/quarantine/{quarantineId}/reset` — both remain reachable while the
bulkhead is saturated, and neither exposes a raw client key. Reset request bodies are validated
before any `quarantineId` lookup: a body that omits `expectedConsecutiveFailures` or names it as
`null` is a `400` `VALIDATION_ERROR` and mutates nothing.

The operator drain gate quiesces the whole inbound bulkhead without disturbing in-flight work. It is
read, closed and reopened through `GET /api/v1/utils/bulkhead/drain`,
`POST /api/v1/utils/bulkhead/drain/suspend` and `POST /api/v1/utils/bulkhead/drain/resume` — three
control routes the bulkhead filter exempts exactly like the status and quarantine routes (they stay
reachable while the gate is closed and while the pool is saturated, and they are still rate limited).
Suspend requires a `reason` of `1..200` printable non-control characters and returns the one-time
`drainId`; resume requires that exact token, and both routes answer `400` `VALIDATION_ERROR` for a
blank, oversize or control-character body without mutating anything. Repeating a suspend while a gate
is active is `409` `BULKHEAD_DRAIN_CONFLICT` with `details.kind` `ALREADY_DRAINING`; resuming an open
gate is `NOT_DRAINING` and a wrong or already retired token is `TOKEN_MISMATCH`, both under the same
code with nothing mutated.

While the gate is closed the gate is a plain field set of `RequestBulkhead` mutated only under the
existing monitor (no second lock, no new collection, no new thread), and `DRAINING` is decided before
quarantine, capacity and the wait lane. A winning suspend leaves `active` untouched, decrements
`waiting` to `0`, removes every parked waiter from its lane and answers each of them `DRAINING`
without touching the wait-loss quarantine path (so `consecutiveFailures` is unchanged and a
`HALF_OPEN` probe waiter is restored to `OPEN` rather than being charged a failure), counting each
cancelled waiter once in `rejectedTotal`. Permits granted before the suspend stay valid: releasing
them while draining grants nothing new, and admission reopens immediately on resume. A request
refused because of the gate is `503` `BULKHEAD_DRAINING` with **no** `Retry-After` (an operator
decision is not capacity), `details` holding exactly `active` and `maxConcurrent` and nothing about
the caller, and the refusal happens in the filter — before the controller and before the body-limit
filter, so the request body is never read. `GET /api/v1/utils/bulkhead/status` reports the live gate
as `draining`, `drainId`, `drainedAt` and `drainReason`.

### Request Body Limit Configuration (`application.properties`)

`RequestBodyLimitFilter` is the last admission gate on the same `/api/v1/utils/*` requests, registered
right after `RequestBulkheadFilter` and ahead of the `DispatcherServlet`, so it runs only for requests
the rate limiter and the bulkhead already admitted. It bounds the raw request body bytes before any
JSON deserialization, so one oversized payload can no longer consume unbounded JVM memory ahead of
Bean Validation, a service guard or `AuditedOperations`.

The boundary is exact: a body of at most the configured limit is replayed byte-for-byte downstream
(empty bodies, `Content-Length`, `getInputStream()` and `getReader()` all preserved), while a larger
body is answered with `413 PAYLOAD_TOO_LARGE` and the standard error envelope. A declared
`Content-Length` above the limit is refused without reading a single body byte (`observedBytes` `0`);
chunked, missing or lying `Content-Length` bodies are read at most `limit + 1` bytes. The refused
request never reaches a controller, so it appends no journal entry and creates no job or contact
submission, and the bulkhead permit it held is released exactly once before the next request.

| Property | Default | Purpose |
| :--- | :--- | :--- |
| `utiltools.http.max-request-body-bytes` | `8388608` | Maximum accepted request body size in bytes for `/api/v1/utils/*`; range `1..67108864`, any value outside fails application startup with the offending property name in the message |

The default 8 MiB limit is above every existing legal payload, including the 1,000,000-character
text and JSON inputs. Inbound `Content-Encoding` decompression, `multipart/form-data` parsing bounds,
streaming uploads, response-size limits and per-route or per-client body limits are out of scope.

---

## 🧵 Maintenance Scheduler

The service runs eight background maintenance passes (`@Scheduled`, all with a fixed delay): the
audit journal reaper, the batch-hash job retention/lease reapers, the contact-submission reaper and
retry pass, rate-limit idle-bucket eviction, and the resilience probe-lease and fallback sweeps.
All of them run on **one shared, bounded scheduler pool** (`taskScheduler`, a
`ThreadPoolTaskScheduler` of daemon threads named `maintenance-1` … `maintenance-N`) instead of
Spring's default single-threaded scheduler, so a slow pass occupies one lane and every other pass
keeps its fixed-delay cadence. A blocked pass merely occupies one thread of the pool; it cannot
head-of-line-block the rest. A fixed-delay task still cannot overlap its own previous execution —
while a pass is running its next firing is deferred and the backlog is coalesced into one.
Independent passes share only the pool's capacity, never a per-task slot.

### Configuration (`application.properties`)

| Property | Default | Purpose |
| :--- | :--- | :--- |
| `utiltools.scheduling.pool-size` | `8` | Lanes in the shared pool; validated to `1..64` (one lane per maintenance pass by default) |
| `utiltools.scheduling.thread-name-prefix` | `maintenance-` | Worker thread name prefix, appended with a 1-based counter; must be non-blank |
| `utiltools.scheduling.await-termination-seconds` | `30` | Seconds to wait for in-flight passes at JVM exit; validated to `>= 0` |
| `utiltools.scheduling.pass-failure-threshold` | `3` | Consecutive failed ticks that quarantine one pass (`CLOSED` -> `OPEN`); validated to `1..100` |
| `utiltools.scheduling.pass-success-threshold` | `1` | Successful `HALF_OPEN` probes that close a quarantined pass; validated to `1..10` |
| `utiltools.scheduling.pass-cooldown-ms` | `60000` | Quarantine cooldown before the first recovery probe is admitted, in milliseconds; validated to `>= 0` |
| `utiltools.scheduling.pass-probe-lease-ms` | `10000` | Lease one admitted `HALF_OPEN` probe holds, so a hanging probe cannot wedge the pass forever; must be `> 0` |
| `utiltools.scheduling.pass-timeout-ms` | `30000` | Per-tick execution deadline for every pass, in milliseconds; a body that outlives it is interrupted, counted as a timeout failure and quarantined by the pass circuit; validated to `1..3600000` |

**Startup validation:** out-of-range or malformed values fail fast with a clear configuration
error before the app starts — e.g. `pool-size=0` or `pool-size=65` (must be `1..64`), a blank
`thread-name-prefix`, a negative `await-termination-seconds` (must be `>= 0`), a
`pass-failure-threshold` outside `1..100`, a `pass-success-threshold` outside `1..10`, a negative
`pass-cooldown-ms`, a `pass-probe-lease-ms` of `0` (must be `> 0`), or a `pass-timeout-ms` outside
`1..3600000` (default `30000`, i.e. 30s).

### Per-pass quarantine

Every pass is wrapped in its own `CLOSED` / `OPEN` / `HALF_OPEN` circuit
(`scheduling.MaintenancePassGuard`, one `resilience.CircuitBreaker` named `maintenance-passes` with
one fingerprint per `MaintenancePass`), so one failing pass can never starve the other seven:

| Transition | Trigger |
| :--- | :--- |
| `CLOSED` -> `OPEN` | `pass-failure-threshold` (`3`) consecutive failed ticks; a `QUARANTINE` row is recorded in the guard's bounded audit trail |
| `OPEN` -> `OPEN` | A scheduled tick during the cooldown; the tick counts as `skipped` and the pass body is **not** invoked |
| `CLOSED` -> `OPEN` (timeout) | A tick whose body is still running after `pass-timeout-ms` (`30000`); the body is interrupted, counted as `failed` + `timed out` and the pass quarantines exactly like a throwing tick |
| `OPEN` -> `HALF_OPEN` | `pass-cooldown-ms` (`60000`) elapsed; exactly one probe is admitted and holds a `pass-probe-lease-ms` (`10000`) lease |
| `HALF_OPEN` -> `OPEN` | The probe threw: the pass reopens with a fresh cooldown |
| `HALF_OPEN` -> `CLOSED` | `pass-success-threshold` (`1`) successful probes: `consecutiveFailures` resets to `0` and `succeeded` increments |
| `OPEN` -> `CLOSED` (operator reset) | `POST /api/v1/utils/maintenance/passes/{pass}/reset` with matching `expectedState` (`OPEN`) and `expectedConsecutiveFailures`: one `OPERATOR_RESET` audit row, `resets` increments and `lastResetAt` is stamped |

Pass failures go to the guard's own bounded audit trail only — never to the audit journal, so a
failing reaper cannot recursively feed itself.

**Bounded ticks.** Each tick body runs on its own daemon attempt thread
(`<thread-name-prefix>pass-<PASS>-<n>`) while the lane that holds the breaker admission waits at
most `pass-timeout-ms` for it. A body that has not finished by then is interrupted and rethrown as
a `PassTimeoutException`, so the lane is released and the existing failure threshold, cooldown and
probe lease quarantine the pass instead of letting a hung tick look healthy forever. A body that
ignores the interrupt stays alive as that pass's single *abandoned* attempt: further ticks for the
same pass are refused without spawning threads and counted as `overruns`, and at most 8 attempt
threads can be alive at once. The flag clears as soon as the abandoned body exits, or — if the body never
exits — when an operator releases it with
`POST /api/v1/utils/maintenance/passes/{pass}/detach`, which frees the pass slot and its attempt
unit exactly once so a fresh body and an audited reset can follow without a restart; either way
normal closed or half-open recovery proceeds. Attempt threads are daemons, so they never defeat
`await-termination-seconds` or block JVM exit.

**Graceful shutdown:** at JVM exit the pool waits up to
`utiltools.scheduling.await-termination-seconds` for in-flight passes to finish before forcing
termination; maintenance threads are daemons, so a zero grace period never blocks JVM exit either.

### Scheduler status endpoint

`GET /api/v1/utils/maintenance/scheduler` (read-only) reports the live scheduler state:

```json
{
  "poolSize": 8,
  "threadNamePrefix": "maintenance-",
  "awaitTerminationSeconds": 30,
  "activeThreadCount": 2,
  "completedTaskCount": 147,
  "queueDepth": 0
}
```

| Field | Meaning |
| :--- | :--- |
| `poolSize` | Configured lane count |
| `threadNamePrefix` | Configured worker thread name prefix |
| `awaitTerminationSeconds` | Configured shutdown grace period |
| `activeThreadCount` | Threads currently executing a maintenance pass |
| `completedTaskCount` | Total pass executions completed since startup |
| `queueDepth` | Passes currently waiting for a free lane |

### Refused submissions (scheduler rejections)

The shared pass pool is built with a `RejectedExecutionHandler`, so a submission the pool cannot
accept is no longer lost silently. Rejection is recorded **and** still thrown at the submitter:

- the pool appends one `MAINTENANCE_SCHEDULER_REJECT` journal entry *before* the throw, payload-free
  (`taskType`, `poolSize`, `activeCount`, `queueDepth`, `shuttingDown`), closed `SUCCEEDED` and
  marked non-replayable — a refusal is pool state at one instant, not a deterministic operation;
- a submitter on an HTTP request thread answers `429` with `error` `RESOURCE_EXHAUSTED` and the
  request's `requestId`, which is the same correlation id carried by the journal entry;
- a failing journal write is swallowed: the caller-visible refusal is unchanged, and the process's
  `rejectionCount()` remains the independent count of refusals. Retry the submission once capacity
  frees; nothing was admitted, so a retry is not a duplicate.

Operators read the refusals with the same route's `operation` filter:

```bash
curl -s 'http://localhost:8080/api/v1/utils/audit/entries?operation=MAINTENANCE_SCHEDULER_REJECT'
```

An unknown `operation` value answers `400` `BAD_REQUEST`; `state` composes with `operation`.

### Pass status endpoint

`GET /api/v1/utils/maintenance/passes` (read-only) reports one row per maintenance pass:

```json
{
  "success": true,
  "data": {
    "passes": [
      {
        "pass": "RATE_LIMIT_EVICT_IDLE_BUCKETS",
        "state": "OPEN",
        "consecutiveFailures": 3,
        "lastOutcome": "FAILED",
        "lastFailureAt": "2026-01-01T00:00:00Z",
        "lastSuccessAt": "2025-12-31T23:59:00Z",
        "nextProbeAt": "2026-01-01T00:01:00Z",
        "succeeded": 12,
        "failed": 3,
        "skipped": 1,
        "suspended": 0,
        "lastSuspendedAt": null,
        "timeoutMs": 30000,
        "timeouts": 1,
        "lastTimeoutAt": "2026-01-01T00:00:00Z",
        "overrunning": false,
        "abandonedAttemptId": null,
        "overruns": 0,
        "resets": 1,
        "lastResetAt": "2026-01-01T00:02:00Z",
        "detaches": 0,
        "lastDetachAt": null,
        "passSuspended": false,
        "passSuspensionId": null,
        "passSuspendedAt": null,
        "passSuspensionReason": null,
        "passSuspendedTicks": 0,
        "lastPassSuspendedAt": null
      }
    ],
    "auditSize": 1,
    "auditCapacity": 128,
    "suspension": {
      "suspended": false,
      "suspensionId": null,
      "suspendedAt": null,
      "reason": null
    },
    "recentTransitions": [
      {
        "at": "2026-01-01T00:00:00Z",
        "pass": "RATE_LIMIT_EVICT_IDLE_BUCKETS",
        "from": "CLOSED",
        "to": "OPEN",
        "trigger": "QUARANTINE"
      }
    ]
  }
}
```

| Field | Meaning |
| :--- | :--- |
| `passes[].state` | Per-pass circuit state: `CLOSED` (`1`), `OPEN` (`2`) or `HALF_OPEN` (`3`) |
| `passes[].consecutiveFailures` | Failed ticks since the last success |
| `passes[].lastOutcome` | Result of the last tick: `NONE` (never run) / `SUCCEEDED` / `FAILED` / `SKIPPED` (refused while `OPEN`) / `TIMED_OUT` (body outlived `timeoutMs`) / `OVERRUN` (refused because an abandoned attempt is still alive or the attempt cap is reached) |
| `passes[].lastFailureAt` / `lastSuccessAt` | Timestamps of the last failure / success (`null` until first observed) |
| `passes[].nextProbeAt` | When the next `HALF_OPEN` probe may be admitted (only while `OPEN`) |
| `passes[].succeeded` / `failed` / `skipped` | Lifetime tick counters for this pass; a timed-out tick counts as both `failed` and `timeouts`, an `OVERRUN` tick counts only as `overruns` |
| `passes[].suspended` / `lastSuspendedAt` | Ticks refused by the process-wide operator gate, and when the last one was refused (`null` until one happens); a reset never moves them |
| `passes[].timeoutMs` | Configured per-tick execution deadline (`utiltools.scheduling.pass-timeout-ms`, `30000`) |
| `passes[].timeouts` | Ticks of this pass that outlived `timeoutMs` and were recorded as failures |
| `passes[].lastTimeoutAt` | When this pass was last timed out (`null` until it happens) |
| `passes[].overrunning` | `true` while a timed-out body for this pass is still alive and blocking new attempts |
| `passes[].abandonedAttemptId` | Stable identifier (`passName-sequence`) of that abandoned attempt, reported only while it blocks the pass; `null` otherwise |
| `passes[].overruns` | Ticks refused before admission because of `overrunning` or the 8-attempt cap |
| `passes[].resets` | Accepted operator resets of this pass (`POST .../reset`); refused resets never move it |
| `passes[].lastResetAt` | When this pass was last reset by an operator (`null` until one is accepted) |
| `passes[].detaches` | Accepted operator detaches of this pass (`POST .../detach`); refused detaches never move it |
| `passes[].lastDetachAt` | When an abandoned attempt of this pass was last detached (`null` until one is accepted) |
| `auditSize` / `auditCapacity` | Rows currently held in the guard's bounded audit trail, and its cap (`128`) |
| `suspension` | Process-wide operator gate: `suspended`, plus `suspensionId` / `suspendedAt` / `reason` while a gate is active (`null` otherwise) |
| `recentTransitions` | Bounded (`<= 20`) newest-first list of state transitions |

The route is a pure projection of read-only guard accessors: polling it never advances a cooldown,
claims a probe lease or moves a counter, and it cannot quarantine, reset or suspend a pass.

Both `GET` routes are strictly read-only: they schedule, cancel, and mutate no maintenance pass.
The only mutating maintenance routes are the operator reset, the operator detach and the
suspension gate pair below.

### Pass reset endpoint (operator)

An operator who repaired the root cause of a quarantined pass no longer has to wait out
`pass-cooldown-ms` or restart the process:

```http
POST /api/v1/utils/maintenance/passes/RATE_LIMIT_EVICT_IDLE_BUCKETS/reset
Content-Type: application/json

{ "expectedState": "OPEN", "expectedConsecutiveFailures": 3 }
```

| Component | Rule |
| :--- | :--- |
| `{pass}` | A `MaintenancePass` name (case-insensitive); anything else is `400 BAD_REQUEST` with a bounded (<= 40 char) echo of the value |
| `expectedState` | Required; must be `OPEN` — any other value is `400 VALIDATION_ERROR` |
| `expectedConsecutiveFailures` | Required; a positive integer (`>= 1`); anything else is `400 VALIDATION_ERROR` |

**Success (`200`).** Exactly one caller wins: the pass moves `OPEN` -> `CLOSED`, `consecutiveFailures`
drops to `0`, `openedAt` / `resetAt` / `probeLeaseExpiresAt` and the failure window are cleared, one
`OPERATOR_RESET` row is appended to the guard's bounded audit trail, `resets` increments and
`lastResetAt` is stamped. The response body is the updated `passes[]` row, so the caller can render
the post-reset state without a follow-up `GET`. The next tick for that pass executes its body again.

**Refusal (`409 PASS_RESET_CONFLICT`).** The reset is refused *before* any mutation — state,
counters, timestamps and the audit trail are all unchanged, and no `resets`/`lastResetAt` movement is
recorded. `details.reason` carries the stable token:

| `details.reason` | Meaning |
| :--- | :--- |
| `UNKNOWN_PASS` | The breaker tracks no machine for that fingerprint |
| `NOT_OPEN` | The pass is `CLOSED` or `HALF_OPEN` (it is not quarantined any more) |
| `FAILURE_COUNT_MISMATCH` | The pass moved since the operator read its count (another tick failed, or it recovered) |
| `PROBE_LEASE_LIVE` | A `HALF_OPEN` probe holds its `pass-probe-lease-ms` lease; the reset cannot pre-empt it |
| `ATTEMPT_ALIVE` | A timed-out body for this pass is still running (`overrunning`), so closing the circuit would hide it |

`details` also echoes the bounded `pass`, `actualState`, `actualConsecutiveFailures` and
`expectedConsecutiveFailures`. The message is clamped to 200 characters and is assembled only from
the normalised pass name, `CircuitState` enum names and integer counters — never from an attempt
body's exception text or any other caller-supplied text. Concurrent or retried resets are
single-winner: the loser sees `NOT_OPEN` (or `FAILURE_COUNT_MISMATCH`) with no extra audit row.

### Pass detach endpoint (operator)

A body that ignores interruption outlives `pass-timeout-ms` as that pass's single *abandoned*
attempt: it is reported as `overrunning: true` with an `abandonedAttemptId`, and while it is alive
every later tick is refused as `OVERRUN` and a reset is refused with `409 ATTEMPT_ALIVE`. The JVM
cannot stop such a thread, so the operator releases the slot instead of the thread:

```http
POST /api/v1/utils/maintenance/passes/RATE_LIMIT_EVICT_IDLE_BUCKETS/detach
Content-Type: application/json

{ "expectedAttemptId": "RATE_LIMIT_EVICT_IDLE_BUCKETS-7", "reason": "body ignores interruption" }
```

| Component | Rule |
| :--- | :--- |
| `{pass}` | A `MaintenancePass` name (case-insensitive); anything else is `400 BAD_REQUEST` with a bounded (<= 40 char) echo of the value |
| `expectedAttemptId` | Required; the exact `abandonedAttemptId` the operator observed (`1..64` printable characters). A missing, blank, oversized or control-bearing value is `400 VALIDATION_ERROR` |
| `reason` | Required; `1..200` printable characters. A blank, oversized or control-bearing value is `400 VALIDATION_ERROR` |

**Success (`200`).** The named attempt is detached from the pass slot: `abandonedAttemptId` becomes
`null`, `overrunning` becomes `false`, `detaches` increments and `lastDetachAt` is stamped. The
attempt's `liveAttemptThreads` unit is released exactly once, so the pass can admit a fresh body
immediately — even while the detached thread is still running — and the following
`POST .../reset` on an `OPEN` pass is accepted. When the detached thread finally exits it releases
nothing, clears no flag and moves no counter of the newer attempt. Detach is **not** a circuit
transition: state, `consecutiveFailures`, `nextProbeAt`, the probe lease, the failure window and the
guard's audit trail are all untouched, and no `AuditJournalService` entry is written — the operator's
audited step stays the reset. The response body is the updated `passes[]` row.

**Refusal (`409 PASS_RESET_CONFLICT`).** The request is refused *before* any mutation — the pass row,
the audit trail and every counter are byte-identical afterwards. `details.reason` carries the stable
token:

| `details.reason` | Meaning |
| :--- | :--- |
| `NO_ABANDONED_ATTEMPT` | This pass has no live abandoned attempt (nothing to detach, or the body already exited) |
| `ATTEMPT_ID_MISMATCH` | The pass is overrunning, but the live abandoned attempt carries a different token (a newer tick was abandoned since the operator read the row) |

`details` also echoes the bounded `pass`, `actualState` and `actualConsecutiveFailures`; the message
is clamped to 200 characters and never contains the caller's token or reason text. Concurrent or
retried detaches are single-winner: the loser sees `NO_ABANDONED_ATTEMPT` (or
`ATTEMPT_ID_MISMATCH`) with no extra mutation.

### Suspension gate endpoint pair (operator)

Quarantine and reset operate on one pass at a time. To stop **all eight** background mutation passes
atomically — during incident recovery or a rolling deploy — the guard carries one process-wide
operator gate that is checked *before* circuit admission:

```http
POST /api/v1/utils/maintenance/suspend
Content-Type: application/json

{ "reason": "incident: reaper runaway" }
```

| Component | Rule |
| :--- | :--- |
| `reason` | Required; `1..200` printable characters. A blank, oversized, missing or ISO-control-bearing value is `400 VALIDATION_ERROR` (control characters are rejected outright — this is a free-text operator field, not a log line) |
| `suspensionId` (resume) | Required; must be the *exact* active token — no trimming, no case folding; a blank, oversized or stale value is `400 VALIDATION_ERROR` / `409 PASS_SUSPENSION_CONFLICT` respectively |

**Success (`200`).** `suspend` opens the gate and returns the generated `suspensionId`, the
`suspendedAt` instant and the accepted `reason`; `resume` closes it and echoes the released
`suspensionId` with `suspended: false`.

**The invariant.** While the gate is active no pass body starts and no circuit state,
`consecutiveFailures`, probe lease, `nextProbeAt` or `succeeded` / `failed` / `skipped` counter
changes. An arriving tick becomes a new `Outcome.SUSPENDED`: the guard increments only that pass's
`suspended` counter and stamps `lastSuspendedAt` / `lastOutcome`, and it never calls
`breaker.execute`, so the tick is *reported*, not silently dropped. `GET /passes` keeps showing the
truth: `suspension.suspended` is `true`, the per-pass `suspended` counters climb, and everything else
stays byte-identical.

**In-flight attempts are preserved (REQ-04).** A pass body that is already running when `suspend` is
called is not interrupted: it completes, or it times out under `pass-timeout-ms` with the existing
quarantine rules, and it is counted exactly once. Only ticks arriving after the gate is active are
refused. `resume` resets no circuit, cooldown, probe lease or counter, so a pass that was `OPEN`
before the suspension is still `OPEN` (same `consecutiveFailures`, same `nextProbeAt`) afterwards and
must still cool down normally.

**Refusal (`409 PASS_SUSPENSION_CONFLICT`).** Both routes are fenced, and a refusal happens *before*
any mutation: the gate and every pass row — including the bounded `AUDIT_CAPACITY` audit trail and
all counters — are left byte-identical. `details.kind` carries the stable token, and `details.suspendedAt`
echoes the still-active gate instant:

| `details.kind` | Route | Meaning |
| :--- | :--- | :--- |
| `ALREADY_SUSPENDED` | `suspend` | A gate is already active; resume it before suspending again |
| `TOKEN_MISMATCH` | `resume` | The supplied `suspensionId` is not the active one (stale token, after another operator already resumed) |
| `NOT_SUSPENDED` | `resume` | No gate is active, so there is nothing to resume |

Scope is deliberate: one JVM, one gate — no persistence, no cluster-wide lease, no TTL or
auto-resume, and no history log beyond the existing bounded audit trail. The gate fences scheduled
ticks only: `GET /passes`, the operator reset and the two suspension routes themselves stay
available while suspended.

### Per-pass suspension gate endpoint pair (operator)

The process-wide gate above stops **all eight** passes at once. When only one pass is misbehaving —
the reaper evicting live buckets, say — the same guard carries one *independent* gate per pass, so
the other seven keep running:

```http
POST /api/v1/utils/maintenance/passes/RATE_LIMIT_EVICT_IDLE_BUCKETS/suspend
Content-Type: application/json

{ "reason": "incident: reaper evicting live buckets" }
```

```json
{
  "success": true,
  "message": "maintenance pass suspended",
  "data": {
    "pass": "RATE_LIMIT_EVICT_IDLE_BUCKETS",
    "suspended": true,
    "suspensionId": "9f0c1b7e-1c4a-4d1e-9a55-2b1f0c9a7d31",
    "suspendedAt": "2026-01-01T00:05:00Z",
    "reason": "incident: reaper evicting live buckets"
  },
  "error": null,
  "details": null
}
```

`POST /api/v1/utils/maintenance/passes/{pass}/resume` with `{ "suspensionId": "9f0c1b7e-..." }`
releases exactly that pass's gate and echoes the released interval with `suspended: false`; a token
minted for a different pass never matches.

| Component | Rule |
| :--- | :--- |
| `{pass}` | A `MaintenancePass` enum name (case-insensitive); an unknown value is `400 BAD_REQUEST` and the raw path is never echoed |
| `reason` (suspend) | Required; `1..200` printable characters, exactly as on the process-wide route — blank, oversized or ISO-control-bearing values are `400 VALIDATION_ERROR` |
| `suspensionId` (resume) | Required; must be the *exact* per-pass token for **that** pass — no trimming, no case folding; blank or oversized is `400 VALIDATION_ERROR`, a well-formed but stale or foreign token is `409 PASS_SUSPENSION_CONFLICT` |

**Independence (REQ-01).** A per-pass gate is one entry in a per-pass map that is separate from the
process-wide gate. Closing it writes only that entry: no other pass's gate, circuit state,
`consecutiveFailures`, probe lease or counter moves, and the process-wide gate is neither read nor
written. The suspended pass's arriving ticks become `Outcome.SUSPENDED` — the guard increments only
that pass's `passSuspendedTicks`, stamps `lastPassSuspendedAt` / `lastOutcome` and never calls
`breaker.execute`, so a suspended pass is *reported*, not silently dropped.

**Precedence.** The process-wide gate is checked first and governs all eight passes, so while it is
active a per-pass suspend is refused (`PROCESS_WIDE_GATE_ACTIVE`) and no per-pass gate can be opened
or released; the reverse does not hold — a per-pass gate is not a reason to refuse the process-wide
`resume`. A pass whose timed-out attempt is still alive is refused (`PASS_ATTEMPT_ALIVE`) because a
gate would hide the wedged body; detach it first.

**Refusal (`409 PASS_SUSPENSION_CONFLICT`).** Every refusal happens *before* any mutation: both the
per-pass map and the process-wide gate, every pass row, the audit trail and all counters stay
byte-identical.

| `details.kind` | Route | Meaning |
| :--- | :--- | :--- |
| `PASS_ALREADY_SUSPENDED` | `passes/{pass}/suspend` | That pass already has its own gate; resume it before suspending again |
| `PASS_ATTEMPT_ALIVE` | `passes/{pass}/suspend` | The pass has a live abandoned attempt; detach it before suspending |
| `PROCESS_WIDE_GATE_ACTIVE` | both per-pass routes | The process-wide gate is up, so it already governs this pass |
| `TOKEN_MISMATCH` | `passes/{pass}/resume` | The supplied token is not that pass's active per-pass token |
| `NOT_SUSPENDED` | `passes/{pass}/resume` | No per-pass gate is registered for that pass |

`GET /passes` stays the truth for both gates: the per-pass view is carried on each row
(`passSuspended`, `passSuspensionId`, `passSuspendedAt`, `passSuspensionReason`,
`passSuspendedTicks`, `lastPassSuspendedAt`) while `suspension` keeps projecting the process-wide
gate. Like the process-wide gate, per-pass scope is one JVM and in-memory only: no persistence, no
cluster-wide lease, no TTL or auto-resume.

---

## 🔌 Circuit Breaker & Resilience (operator)

### Fingerprint reset endpoint (operator)

The per-fingerprint JSONPath circuit breaker quarantines a caller after its consecutive-failure
threshold and then refuses every request _under that fingerprint_ until its 30-second cooldown
expires. `POST /api/v1/utils/json/query` joins that same machine map: the caller's
`X-Client-Fingerprint` header selects the machine and an absent header uses `default`, so an operator
reset or probe of `fp-a` acts on exactly the machine the live query route consults for `fp-a`. That cooldown is a built-in default (`CircuitBreakerConfig.defaults()`), not a configurable
property — nothing in `application.properties` changes it. Once the root cause is repaired, an
operator closes exactly one quarantined fingerprint without waiting out the cooldown or restarting
the process:

```http
POST /api/v1/utils/resilience/reset
Content-Type: application/json
X-Client-Fingerprint: fp-a

{ "expectedState": "OPEN", "expectedConsecutiveFailures": 5 }
```

| Component | Rule |
| :--- | :--- |
| `X-Client-Fingerprint` | Required; `[A-Za-z0-9_.:-]{1,64}`. A missing, blank or malformed value is `400 BAD_REQUEST` with `error: "BAD_REQUEST"` and the message `X-Client-Fingerprint must match [A-Za-z0-9_.:-]{1,64}` — a privileged reset never falls back to the `default` machine |
| `expectedState` | Required; must be `OPEN`. Any other value (or a missing one) is `400 VALIDATION_ERROR` |
| `expectedConsecutiveFailures` | Required; a positive integer (`>= 1`); anything else is `400 VALIDATION_ERROR`. It must equal the live count reported by `GET /api/v1/utils/resilience` |

Both `400` paths are a `BAD_REQUEST` HTTP status, but the error code differs: a body that cannot be
decoded as JSON never reaches bean validation and is `400 BAD_REQUEST`
(`Malformed JSON request body: …`), while a decoded body whose fields fail `@Valid` is
`400 VALIDATION_ERROR` (`Validation failed` with `details` listing the field messages).

**Success (`200`).** Exactly one caller wins: the fingerprint moves `OPEN` -> `CLOSED`,
`consecutiveFailures` and `consecutiveSuccesses` drop to `0`, `resetAt` and
`probeLeaseExpiresAt` become `null`, `probeInFlight` becomes `false`, the probe generation is
bumped so an earlier in-flight outcome is orphaned, and exactly one `OPERATOR_RESET` row is
appended to the breaker's bounded audit trail. The response carries the post-reset snapshot plus
that row:

```json
{
  "success": true,
  "message": "Fingerprint reset",
  "data": {
    "fingerprint": "fp-a",
    "state": "CLOSED",
    "consecutiveFailures": 0,
    "consecutiveSuccesses": 0,
    "resetAt": null,
    "probeInFlight": false,
    "probeLeaseExpiresAt": null,
    "transition": {
      "seq": 12,
      "timestamp": "2026-10-31T00:50:38.707903775Z",
      "breaker": "json-query",
      "fingerprint": "fp-a",
      "from": "OPEN",
      "to": "CLOSED",
      "trigger": "OPERATOR_RESET",
      "reason": "operator reset from OPEN after 5 consecutive failures"
    }
  },
  "requestId": "9f3c1a7e-5b2d-4c8a-9e10-2f6d4b8a1c33",
  "timestamp": "2026-10-31T00:50:38.707903775Z"
}
```

The counters and deadlines are the post-reset constants, not a re-read of the machine, so a
concurrent trip between the reset and a follow-up `GET` can never make this `200` disagree with
the transition row it returns.

**Refusal (`409 PASS_RESET_CONFLICT`).** The reset is refused *before* any mutation — state,
counters, deadlines and the audit trail are unchanged, and no `OPERATOR_RESET` row is written.

| `details.reason` | Meaning |
| :--- | :--- |
| `UNKNOWN_PASS` | The breaker tracks no machine for that fingerprint; an operator cannot reset a fingerprint that never failed |
| `STATE_MISMATCH` | The fingerprint is `CLOSED` or `HALF_OPEN` — it is not quarantined any more |
| `COUNT_MISMATCH` | The fingerprint moved since the operator read its count (it failed again, or recovered) |
| `LIVE_PROBE` | A `HALF_OPEN` probe holds its lease; the reset cannot pre-empt it |

`details` also echoes the bounded `pass` (the normalised fingerprint, at most 40 characters),
`actualState`, `actualConsecutiveFailures`, `expectedState` and `expectedConsecutiveFailures`.
These four tokens are this route's own vocabulary: the maintenance-pass reset route keeps
`UNKNOWN_PASS` / `NOT_OPEN` / `FAILURE_COUNT_MISMATCH` / `PROBE_LEASE_LIVE` unchanged, so a client
that reads both routes should treat `NOT_OPEN` and `STATE_MISMATCH` as the same fence,
`FAILURE_COUNT_MISMATCH` and `COUNT_MISMATCH` as the same fence and `PROBE_LEASE_LIVE` and
`LIVE_PROBE` as the same fence. The message is
clamped to 200 characters and is assembled only from the normalised `pass` (the caller-named
fingerprint, bounded to 40 printable characters with control characters replaced),
`CircuitState` enum names and integer counters: it never echoes the caller's request body or free
text, and the fingerprint it does echo is the bounded, sanitised header value. Concurrent or
retried resets are single-winner: the loser sees `STATE_MISMATCH` (or `COUNT_MISMATCH`) with no
extra audit row.

**This is an operator action, not a utility operation.** Unlike `/api/v1/utils/json/query` and
the other tool endpoints, a successful reset creates **no `OperationType` journal entry** — the
`OPERATOR_RESET` transition row returned in `data.transition` is the audit surface. The operation
journal (`GET /api/v1/utils/audit/entries`) is therefore unchanged by a reset.

---

## 🛡 Unified Response & Error Handling

When client input fails validation or business rules, `@RestControllerAdvice` formats a clean, standardized error response:

```json
{
  "success": false,
  "message": "Validation failed",
  "error": "VALIDATION_ERROR",
  "details": [
    "algorithm is required (e.g., SHA-256, SHA-512, MD5)",
    "content to hash is required"
  ],
  "timestamp": "2026-10-31T00:50:00Z"
}
```

| HTTP Status | Error Code | Trigger Condition |
| :--- | :--- | :--- |
| `400 BAD_REQUEST` | `VALIDATION_ERROR` | Missing required fields (`@NotBlank`, `@NotNull`, etc.) |
| `400 BAD_REQUEST` | `BAD_REQUEST` | Invalid timezone ID, unsupported hash algorithm, unsupported checksum algorithm on `crypto/checksum` (anything outside `CRC32`/`CRC32C`/`ADLER32` from a direct service call), corrupt Base64 or Base64 that decodes to bytes that are not valid UTF-8, Base32/Base58/Base85 text outside its alphabet, Base85 text of an impossible length or Base85 bytes that are not valid UTF-8, malformed or non-UTF-8 percent escape on `crypto/url`, malformed compact JWT (segment count, base64url, UTF-8, JSON shape, `alg`/`typ`) on `crypto/jwt/decode`, and a malformed compact JWT or an `alg` outside `HS256`/`HS384`/`HS512` on `crypto/jwt/verify`, and a malformed or non-object `payload`, an unsupported `algorithm` or a non-printable `type` on `crypto/jwt/sign`, and the AES-GCM failures: malformed standard Base64, a `keyBase64` that does not decode to 16, 24 or 32 bytes, an `ivBase64` that does not decode to 12 bytes, a `ciphertextBase64` payload outside 16..8208 bytes, decrypted bytes that are not valid UTF-8, an oversized `plaintext` (8192 bytes) or `aad` (4096 bytes) or a caller-supplied `ivBase64` on `crypto/aes/encrypt` from a direct service call, and every authentication failure on `crypto/aes/decrypt` (tampered ciphertext, tag, IV or AAD, or a wrong key) reported as the single message `AES-GCM authentication failed: ciphertext, tag, IV, AAD or key is incorrect` |
| `400 BAD_REQUEST` | `BAD_REQUEST` | Malformed HTTP request body |
| `404 NOT_FOUND` | `JOB_NOT_FOUND` | Unknown or evicted batch job id |
| `404 NOT_FOUND` | `NOT_FOUND` | Unknown audit journal entry id |
| `404 NOT_FOUND` | `BULKHEAD_QUARANTINE_NOT_FOUND` | `POST /api/v1/utils/bulkhead/quarantine/{quarantineId}/reset` names a `quarantineId` the registry does not know (a malformed, unknown or already-reset id); `details.quarantineId` echoes the id the caller supplied and nothing about the caller is exposed |
| `409 CONFLICT` | `PASS_SUSPENSION_CONFLICT` | Duplicate suspend while a gate is active, resume with a stale token, or resume with no gate active; `details.kind` is `ALREADY_SUSPENDED` / `TOKEN_MISMATCH` / `NOT_SUSPENDED`, and the gate plus every pass row stay byte-identical |
| `409 CONFLICT` | `CONTACT_DISPATCH_SUSPENDED` | A new non-idempotent contact admission (submit, retry, redrive or due automatic retry) while the dispatch gate is active: no attempt, journal entry, execution lease, quota charge, redrive budget or idempotency change; `details` carries `suspendedAt` only — no `suspensionId` and no `reason`. A same-key same-payload submit still answers its existing snapshot |
| `409 CONFLICT` | `CONTACT_DISPATCH_GATE_CONFLICT` | Duplicate suspend while the gate is active, resume with a stale token, or resume with no gate active: `details.kind` is `ALREADY_SUSPENDED` / `TOKEN_MISMATCH` / `NOT_SUSPENDED` plus `details.suspendedAt`, and the gate snapshot stays unchanged |
| `404 NOT_FOUND` | `CONTACT_DELIVERY_QUARANTINE_NOT_FOUND` | `POST /api/v1/utils/contact/submissions/delivery-quarantine/reset` names a `quarantineId` the registry does not know (unknown, evicted by capacity, or the feature is disabled); the response echoes only the supplied opaque id and never a client key |
| `409 CONFLICT` | `CONTACT_DELIVERY_QUARANTINE_CONFLICT` | A reset that refuses because the entry cannot be released now: `details.kind` is `PROBE_IN_FLIGHT` (a `HALF_OPEN` probe is owned by an in-flight admission) or `NOT_QUARANTINED` (the entry is already `CLOSED`), and the entry plus its `operatorResetCount` stay byte-identical |
| `429 TOO_MANY_REQUESTS` | `CONTACT_DELIVERY_QUARANTINED` | A non-idempotent contact admission (submit, retry, redrive, deadline extension or automatic retry-scanner admission) for a client whose delivery quarantine is `OPEN`, or `HALF_OPEN` with a probe already in flight; `Retry-After` is the positive integer `retryAfterSeconds` and `details` carries only `quarantineId`, `retryAfterSeconds` and `threshold` (never a client key), and the refusal mutates neither the row nor the idempotency, quota, pending, retry-budget or journal state |
| `409 CONFLICT` | `REPLAY_CONFLICT` | Replay of a FAILED, non-deterministic, oversized, or still-PENDING entry, or a replay of an entry whose claim is already `IN_PROGRESS` (live lease) or was lost to a lease takeover |
| `409 CONFLICT` | `JOB_RETRY_CONFLICT` | Retry of a `QUEUED`/`RUNNING`/`CANCELLING`/`COMPLETED`/`CANCELLED` batch job, or of a `FAILED` job whose `attempt` already equals `maxAttempts` |
| `409 CONFLICT` | `IDEMPOTENCY_CONFLICT` | Batch job idempotency key reused with a different request payload |
| `409 CONFLICT` | `BULKHEAD_QUARANTINE_CONFLICT` | A fenced quarantine reset refuses because the entry moved since the operator read it: `details.reason` is `STATE_MISMATCH` (live state differs from `expectedState`), `COUNT_MISMATCH` (live `consecutiveFailures` differs from `expectedConsecutiveFailures`) or `LIVE_PROBE` (a `HALF_OPEN` probe is in flight); `details` also carries `quarantineId`, the live `state`/`consecutiveFailures` and the `expectedConsecutiveFailures`, and nothing is mutated |
| `409 CONFLICT` | `BULKHEAD_DRAIN_CONFLICT` | `POST /api/v1/utils/bulkhead/drain/suspend` while a drain gate is already active (`details.kind` = `ALREADY_DRAINING`), `POST /api/v1/utils/bulkhead/drain/resume` while no gate is active (`NOT_DRAINING`), or a resume whose `drainId` is not the exact live one-time token (`TOKEN_MISMATCH`); `details` carries only `kind` and `drainedAt` (the instant the live gate was closed, `null` when nothing is draining), and a refused call mutates no gate, no token and no counter |
| `409 CONFLICT` | `JOB_CANCELLATION_CONFLICT` | Cancellation attempted on a batch job that is `COMPLETED` or `FAILED` (a `QUEUED` or `RUNNING` job is cancelled: `CANCELLED` or `CANCELLING`) |
| `413 PAYLOAD_TOO_LARGE` | `PAYLOAD_TOO_LARGE` | `/api/v1/utils/*` request body larger than `utiltools.http.max-request-body-bytes` (see [Request Body Limit](#request-body-limit-configuration-applicationproperties)): message `Request body exceeds the configured limit`, `details` carries only `limitBytes` and `observedBytes` (`observedBytes` is `0` for a header-only rejection), the body is never deserialized, no journal entry is appended and no controller runs; `X-Request-Id` still identifies the request |
| `429 TOO_MANY_REQUESTS` | `QUEUE_FULL` | Batch job queue is saturated; retry after capacity frees |
| `429 TOO_MANY_REQUESTS` | `JOB_QUOTA_EXCEEDED` | Client holds `utiltools.jobs.max-active-jobs-per-client` non-terminal batch jobs; `details` carries `limit` and `activeJobs` |
| `202`, then `FAILED` on poll (`data.error`) | `BATCH_ITEM_HASH_FAILED` | One or more items threw while hashing and not every item ended up durably hashed; the remaining items were still hashed, and `succeededItems` / `failedItems` carry the per-item outcome |
| `429 TOO_MANY_REQUESTS` | `BULKHEAD_CLIENT_QUARANTINED` | The request's client key — `ClientKeyResolver.resolve(...)`, i.e. `request.getRemoteAddr()`, or the first well-formed `X-Forwarded-For` entry when `utiltools.ratelimit.trust-forwarded-header=true`, the same identity the rate limiter uses (the `X-Client-Fingerprint` header belongs to the circuit breaker and never names a bulkhead client) — is in bulkhead quarantine because it lost its bounded wait `utiltools.bulkhead.quarantine-threshold` times consecutively; the attempt fails fast without entering the wait lane or consuming a permit, `Retry-After` is the positive integer `retryAfterSeconds`, and `details` carries only `quarantineId`, `retryAfterSeconds` and `threshold` (never the client key) |
| `429 TOO_MANY_REQUESTS` | `RATE_LIMITED` | Request budget for `/api/v1/utils/*` exhausted (see [Rate Limiting](#-rate-limiting)) |
| `503 SERVICE_UNAVAILABLE` | `BULKHEAD_DRAINING` | The process-wide operator drain gate is closed, so no new admission is granted; the refusal comes from `RequestBulkheadFilter` before the controller and before the body-limit filter (no body byte is read), carries **no** `Retry-After` because a drain is an operator decision rather than capacity, and `details` holds exactly `active` and `maxConcurrent` — no client key, no path and no operator free text — while permits granted before the suspend stay valid and are released exactly once |
| `500 INTERNAL_SERVER_ERROR` | `INTERNAL_SERVER_ERROR` | Unhandled runtime exception |

---

## 📖 Interactive API Documentation (Swagger UI)

Interactive Swagger UI and OpenAPI documentation are enabled out-of-the-box:

- **Swagger UI**: [http://localhost:8080/swagger-ui/index.html](http://localhost:8080/swagger-ui/index.html)
- **OpenAPI 3 JSON Specification**: [http://localhost:8080/v3/api-docs](http://localhost:8080/v3/api-docs)

You can explore endpoints, inspect schemas, and test API calls directly inside your web browser.

---

## 🚀 Quick Start Guide

### Prerequisites
- **JDK 21** or later
- **Maven 3.8+** (or use the pre-packaged `./mvnw`)

### Run with Maven Wrapper
```bash
# Clone or navigate to the directory
cd /home/aiteam/sample/utiltools_api

# Run application
./mvnw spring-boot:run
```

### Run with Packaged JAR
```bash
# Package the application
./mvnw clean package

# Run the standalone executable JAR
java -jar target/utiltools-api-0.0.1-SNAPSHOT.jar
```

### Run with Docker
A multi-stage [`Dockerfile`](Dockerfile) is included for container deployments:

```bash
# Build the Docker image
docker build -t utiltools-api:latest .

# Run the container
docker run -d -p 8080:8080 --name utiltools-api utiltools-api:latest
```

---

## 🧪 Automated Testing

The project is built with Test-Driven Development (TDD) using JUnit 5, MockMvc, and AssertJ:

```bash
./mvnw clean test
```

### Test Suite Summary:

- **`DateTimeServiceTest`**: Epoch parsing, timezone shifts, duration math, DST-aware shift arithmetic (month-end clamping, spring-forward, fall-back), boundary checks.
- **`DateTimeControllerTest`**: Full HTTP endpoint testing with MockMvc, including shift validation and error envelopes.
- **`CryptoServiceTest`**: Standard hashing vectors, HMAC calculations, Base64 encode/decode, Base58 known vector (`"Hello World!"` ⇄ `2NEpo7TZRRrLZSi2U`), leading-zero/NUL preservation, RFC 1924 Base85 known vector (`"Hello"` ⇄ `NM&qnZv`), the `"foo"` ⇄ `W^Zo` partial-final-group vector, RFC 9285 Base45 known vectors (`"Hello!!"` ⇄ `%69 VD92EX0`, `"base-45"` ⇄ `UJCLQE7W581`, `"ietf!"` ⇄ `QED8WEX0`) with their full/partial-group and Unicode round-trips, 1/2/3-byte partial-group and 4-byte round-trips, off-alphabet and non-UTF-8 Base85 rejection and the 8192-character guard, Unicode round-trip, invalid-alphabet and non-UTF-8 rejection, URL percent-encoding across `COMPONENT`/`PATH`/`FORM` (round-trip, mode-specific `+`, malformed escape and undecodable UTF-8 rejection), UUID v4 generation, UUIDv7 fixed-clock vector, UUIDv8 fixed-clock vector and counter-modulo-65536 masking, fixed-clock UUIDv1 and UUIDv6 vectors, `version=V1|V4|V6|V7|V8` parsing, clock-regression monotonicity, UUID inspection with the UUIDv1 (`f81d4fae-7dec-11d0-a765-00a0c91e6bf6` → `854991792216`) and UUIDv6 (`1EC9414C-232A-6B00-B3C8-9F6BDECED846` → `1645557742000`) Gregorian vectors, `floorDiv` flooring for pre-epoch identifiers, and `null` timestamps for every other version including v4 and v8, and 8-thread x 2000 duplicate-free V1/V6 concurrency invariants alongside 8-thread x 10000 duplicate-free V7/V8 concurrency invariants, and deterministic HMAC JWT signing (`jwtSign`) covering the known HS256 `{"sub":"1234567890","name":"John Doe","iat":1516239022}` vector with `secretKey` `your-256-bit-secret`, HS384/HS512 48- and 64-byte signatures with `jwtVerify` round-trips, default `HS256`/`JWT`, byte-identical repeat signing, `jwtVerify`/`jwtDecode` round-trips, tampered-token and wrong-secret `valid=false`, payload member-order preservation and the pinned malformed / non-object / unsupported-algorithm / blank / non-printable / 10000-and-8192-character-bound rejections, and AES-GCM coverage: UTF-8 round-trips through `aesEncrypt` → `aesDecrypt` for the empty string, multibyte text (`"héllo ☃ 𝄞"`) and AAD with every key size 16/24/32 bytes reporting `AES-128-GCM`/`AES-192-GCM`/`AES-256-GCM` with `keyBits` 128/192/256, two encryptions of identical inputs differing in both `ivBase64` and `ciphertextBase64` with every IV decoding to exactly 12 bytes, the externally known AES-128-GCM vector (16 zero key bytes, 12 zero IV bytes, 16 zero plaintext bytes → ciphertext `0388dace60b6a392f328c2b971b2fe78` + tag `ab6e47d42cec13bdf53a67b21257bddf`), the one normalized `AES-GCM authentication failed: ciphertext, tag, IV, AAD or key is incorrect` message for tampered ciphertext, tag, IV or AAD and a wrong key, and the rejection of malformed standard Base64, 15- and 33-byte keys, 11- and 16-byte IVs, oversized plaintext/AAD and ciphertext payloads, a caller-supplied IV on encrypt and invalid decrypted UTF-8.
- **`CryptoControllerTest`**: HTTP validation and crypto response envelope testing, including `crypto/url` encode/decode, decode-only `crypto/jwt/decode` (`algorithm`, `payload`, `signatureBytes`, `verified=false`, no raw token or signature echoed), the `crypto/jwt/verify` HS256/HS384/HS512 positives, the `valid=false` tampered-signature/tampered-payload/wrong-secret/empty-signature cases, the 400 `BAD_REQUEST` malformed-token and disallowed-algorithm rejections plus the 400 `VALIDATION_ERROR` blank/oversized fields with no journal entry, 400 `BAD_REQUEST` vs `VALIDATION_ERROR`, and `CRYPTO_URL` / `CRYPTO_JWT_DECODE` / `CRYPTO_JWT_VERIFY` / `CRYPTO_BASE85` journal/replay (`VERIFIED`), plus the Base85 route 200 envelope for `ENCODE`/`DECODE`, lowercase action normalisation and the 400 `VALIDATION_ERROR`/`BAD_REQUEST` rejections, the RFC 9285 Base45 route (`%69 VD92EX0` ⇄ `"Hello!!"`) with its blank/oversized/bad-action `VALIDATION_ERROR`, malformed-Base45 and non-UTF-8 `BAD_REQUEST` rejections and `CRYPTO_BASE45` journal/replay (`VERIFIED`), including `version=V1|V4|V6|V7|V8` selection, compact UUIDv6, UUIDv7 and UUIDv8, `CRYPTO_UUID` journal/replay for V8, the 400 unified envelope for an unknown `version`, and `uuid/inspect` with the UUIDv1 and UUIDv6 Gregorian-millisecond vectors plus the `null` timestamp for v4 and v8, and `crypto/jwt/sign` 200 `JWT signed successfully` with a token that verifies and decodes through the HTTP routes and never echoes `secretKey` or the raw signature, the 400 `BAD_REQUEST` malformed / non-object / unsupported-algorithm / non-printable-type envelope, the 400 `VALIDATION_ERROR` blank/oversized fields with no journal entry, and the `CRYPTO_JWT_SIGN` journal entry with `secretKey` masked as `***` that replays to the identical token as `VERIFIED`, and both AES-GCM routes: `200` `AES-GCM encryption completed successfully` with `ivBase64`, `ciphertextBase64`, `algorithm`, `keyBits`, `tagBits` and `aadBytes` feeding `aes/decrypt` back to the original plaintext, `400 VALIDATION_ERROR` with no journal entry for a missing/blank field, an over-limit `plaintext`/`aad`/`ciphertextBase64` and a caller-supplied `ivBase64`, `400 BAD_REQUEST` for malformed Base64, wrong decoded key/IV lengths, a wrong key and a tampered ciphertext/tag/IV/AAD, the `***` `keyBase64` and `plaintext` in the `CRYPTO_AES_ENCRYPT`/`CRYPTO_AES_DECRYPT` audit entries with the decrypt result `plaintext` masked, `409 REPLAY_CONFLICT` on replaying either entry, and the assertion that no success or error body ever contains the key.
- **`JsonServiceTest`**: Formatting, minification, Jackson parsing error positions, JSONPath queries, six-op patch success, rollback to byte-identical original, missing paths, malformed pointers, `-` append, dry runs, input-not-mutated.
- **`JsonControllerTest`**: JSON endpoints MockMvc test suite, including the 200 patch envelope, the 422 `PATCH_ROLLBACK` audit payload, empty-`operations` validation rejection, and the stale-fallback envelopes: an opt-in request served from the cache with `staleFallback`/`cachedAt`/`cacheAgeMillis` on an `OPEN` breaker, plus the unchanged `503` `CIRCUIT_OPEN` envelope for a miss, a different `jsonPath` and a non-opt-in caller.
- **`TextServiceTest`**: Every operation (`UPPER`, `LOWER`, `TITLE`, `CAMEL`, `SNAKE`, `KEBAB`, `SLUG`, `SENTENCE_CASE`, `REVERSE`, `TOGGLE_CASE`, including code-point reversal of multi-byte emoji/char-4 characters), sentence-case idempotence and `[.!?]`-run boundaries, diacritic slugging over NFD, emoji/surrogate-pair and multiline statistics, blank-text constraint violations, unknown-operation rejection, and `changed`/`length` measured in code points; plus replace coverage: `$n` group expansion, literal metacharacters, `all=false` first-match-only, case-insensitive matching, no-match results, invalid-regex rejection, code-point `length`, every request constraint bound, and the 1000000-character result bound; plus `text/wrap` coverage: greedy wrapping at a code-point width, whitespace-run collapsing to a single space, `breakLongWords=false` keeping an overlong word intact on its own line, `breakLongWords=true` chunking an overlong word at `maxLineLength` while never splitting an astral pair, `longestLineLength`/`lineCount`/`changed`/`length` accounting, and the oversized-result rejection; plus `text/lines` coverage: every operation (`TRIM`, `REMOVE_EMPTY`, `DEDUPE`, `SORT_ASC`, `SORT_DESC`), CRLF/CR input normalisation, trailing-empty-line handling, case-insensitive deduplication and folding-aware stable sorting (both with `caseSensitive=false` and `true`), the `inputLineCount`/`outputLineCount`/`removedEmptyLines`/`removedDuplicates`/`changed`/code-point-`length` accounting, every bean constraint on the request and the oversized-result rejection.
- **`TextControllerTest`**: Text endpoints MockMvc suite, including the snake-case and sentence-case transform envelopes, diacritic slugging, `400 VALIDATION_ERROR` for an unknown operation, `400 VALIDATION_ERROR` for blank text, and a `TEXT_TRANSFORM` entry listed by `/audit/entries` and replayed as `VERIFIED`; a replace envelope with `$n` groups, `400 BAD_REQUEST` for an invalid regex (journalled `TEXT_REPLACE`/`FAILED`), `400 VALIDATION_ERROR` for blank text, an absent `replacement` and an oversized `pattern`, and a `TEXT_REPLACE` entry listed by `/audit/entries` and replayed as `VERIFIED`. The `text/wrap` cases add the 200 `Text wrapped successfully` envelope with its reflowed `result` and line metadata, `400 VALIDATION_ERROR` for blank text, for a non-positive or oversized `maxLineLength` and for an absent or `null` `breakLongWords` (which is why every wrap request in the suite sends the flag explicitly), `400 BAD_REQUEST` for a wrap whose result would exceed the bound, and a `TEXT_WRAP` entry listed by `/audit/entries` and replayed as `VERIFIED` without appending an entry. The `text/lines` cases add the 200 `Text lines processed successfully` envelope with the line counters for all five operations, `400 VALIDATION_ERROR` for blank text, an unknown operation, an oversized `text` and an absent or `null` `caseSensitive` (which is why every lines request in the suite sends the flag explicitly), `400 BAD_REQUEST` for an LF-joined result past the bound (journalled `TEXT_LINES`/`FAILED`), and a `TEXT_LINES` entry listed by `/audit/entries` and replayed as `VERIFIED` without appending an entry.
- **`BatchHashJobServiceTest`**: Concurrent same-key deduplication, key/payload fingerprint conflict detection (changed items, reordered items, changed algorithm or `secretKey`), 8-thread different-payload races, identical-key/identical-payload retries that mint no second execution, queue-saturation rollback and retry, result ordering, worker-failure terminal state, eviction safety, queued cancellation (single transition, no hashing afterwards, idempotent repeat), `RUNNING`/terminal cancellation conflict, and `CANCELLED` eviction only after the retention cutoff. Retry coverage: transient failure then a successful retry (`attempt` 2, attempt-1 `FAILED` entry retained), `RUNNING`/`COMPLETED`/`CANCELLED` conflicts that leave the snapshot unchanged, attempt exhaustion at `maxAttempts`, stale-worker fencing (a superseded generation writes nothing after a retry), and queue-rejection rollback that leaves the job `FAILED` with an unconsumed attempt while a later retry succeeds. Checkpoint coverage: a transient failure at a chosen item reports `completedItems` equal to the hashes that succeeded and leaves `results` absent; the retry rehashes only the suffix (per-item invocation counts) and publishes the full batch in input order with `resumedFrom` on the second attempt; per-item isolation coverage: one item's hash throwing keeps the batch going (later items still hashed, `failedItems` on the snapshot and the attempt row, `itemFailures` in the attempt's `BATCH_HASH` entry), every item throwing still ends `FAILED` with `BATCH_ITEM_HASH_FAILED`, a retry hashes **only** the unprocessed indices while a resumed attempt reports job-wide outcomes including the inherited prefix, and lease renewal plus heartbeat stay live across item failures; a stale worker from a reaped or superseded generation cannot advance or overwrite the checkpoint (replaying `executeAttempt` leaves the snapshot identical); a `429 QUEUE_FULL` retry restores the exact pre-retry `FAILED` snapshot including attempt, `completedItems` and the checkpoint; the journal descriptor and outcome carry `resumedFrom`/`completedItems` but never items or `secretKey`; and a cancelled job exposes no checkpoint results.
  Heartbeat coverage: a `RUNNING` job with a live lease extends `executionLeaseExpiresAt` to `Instant.now(clock) + executionLeaseSeconds` and stamps `lastHeartbeatAt` with the same instant; an unknown `jobId` is `404 JOB_NOT_FOUND`, a `QUEUED`/`CANCELLING`/`COMPLETED`/`CANCELLED` job is `409 JOB_RETRY_CONFLICT`, and an already-expired lease is `400 BAD_REQUEST` without reviving it; a heartbeat from a superseded attempt generation writes neither the lease nor a journal row; the success writes exactly one `HEARTBEAT` row with the bounded detail `lease renewed via heartbeat`; and the entry's `status`, `results`, `error`, `completedAt`, `startedAt`, `checkpoint` and `attemptHistory` are byte-identical afterwards.
- **`BatchJobControllerTest`**: Job endpoints MockMvc suite (202 submit/retry, 400, 404 `JOB_NOT_FOUND`, 409 `IDEMPOTENCY_CONFLICT`, 429 `QUEUE_FULL`, `DELETE` 200 `CANCELLED`, 404 `JOB_NOT_FOUND`, 409 `JOB_CANCELLATION_CONFLICT`, and `POST …/retry` 202 `QUEUED` vs 409 `JOB_RETRY_CONFLICT` with `jobId`/`status`/`attempt`/`maxAttempts` details, plus the additive `completedItems` on a `FAILED` snapshot beside every pre-existing field, and `POST …/heartbeat` returning the `200` success envelope with the renewed `executionLeaseExpiresAt`/`lastHeartbeatAt` beside `404 JOB_NOT_FOUND`, `409 JOB_RETRY_CONFLICT` and `400 BAD_REQUEST` error envelopes for each failure case).
- **`GlobalExceptionHandlerTest`**: Centralized error mapping and constraint validation verification.
- **`SlidingWindowRateLimiterTest`**: Exact-cap concurrent admission, deterministic window rollover on a mutable `Clock`, denials consuming no capacity, per-client isolation, idle eviction, and cap enforcement under many spoofed keys.
- **`RateLimitFilterTest`**: MockMvc proof of the `429 RATE_LIMITED` envelope, `Retry-After`/`X-RateLimit-*` headers, and that a rejected call never invokes the controller.
- **`RateLimitConfigTest`**: Property binding and overrides, filter registration for `/api/v1/utils/*` ahead of Spring MVC, and the `@Scheduled` cleanup wiring.
- **`CircuitBreakerTest`**: CLOSED→OPEN thresholds, forced `probe()` semantics, and the `HALF_OPEN` probe lease — a concurrent caller inside the lease gets `CIRCUIT_OPEN` "probe already in flight" with no audit row, a clock advance past the lease admits a new probe with exactly one `PROBE_LEASE_EXPIRED` row, late success and late failure from the superseded generation change no counter/state and append no row, and `reapExpiredProbe()` is idempotent.
- **`ResilienceControllerTest`**: MockMvc coverage of `GET /api/v1/utils/resilience` (`probeInFlight` / `probeLeaseExpiresAt` in the payload) and of `POST /api/v1/utils/resilience/probe` with the unified envelope.
- **`AuditTrailTest`**: Bounded audit ring buffer ordering and capacity-eviction behaviour.
- **`AuditJournalServiceTest` / `AuditReplayServiceTest` / `AuditJournalReaperTest` / `AuditControllerTest` (operator abort)**: Claim-generation fencing and the `ABORTED` exit, all on a `MutableAuditClock` with latch-blocked replays and no sleeps. `AuditJournalServiceTest` proves the journal contract: abort requires the current non-secret `claimId` and `ABORTED` is terminal (`abortRequiresCurrentClaimIdAndIsTerminal`), a repeat abort with the current `claimId` is idempotent and leaves exactly one row (`repeatAbortIsIdempotent`), a stale claim id, an expired lease and a terminal replay answer `409` with zero mutation (`abortRejectsStaleClaimIdExpiredLeaseAndTerminalReplayWithoutMutation`, `abortRejectsTerminalReplayWithoutMutation`), an unknown or evicted entry is `404` (`abortUnknownIdReturns404`), the abort log is bounded newest-first and payload-free (`abortLogIsBoundedNewestFirstAndPayloadFree`), a maximal operator reason is clamped without stranding a surrogate (`abortClampsReasonWithoutSplittingSurrogatePairs`), the entry keeps its `state`/`result`/`completedAt` plus a fresh-`claimId` replay (`abortedEntryIsReplayableUnderAFreshClaim`), the winner's late completion is fenced (`abortEndsLiveClaimAndFencesLateCompletion`), and 50 abort-versus-complete races each yield exactly one winner with an abort-log size equal to the successful aborts (`abortVersusCompleteRacesHaveExactlyOneWinner`). `AuditReplayServiceTest` blocks a replay inside `AuditedOperations.replayInvoke`, aborts it while blocked, releases it to a `409 REPLAY_CONFLICT` that cannot overwrite `ABORTED`, and re-claims the entry under a new `claimId` (`abortFencesTheBlockedReplayAndTheEntryStaysReplayable`), plus the `404` surface (`abortOfUnknownEntryIsNotFound`). `AuditJournalReaperTest` shows the reaper ignoring an `ABORTED` claim whose old lease already lapsed: no `REPLAY_LEASE_EXPIRED` tombstone, no exhaustion-counter movement, and a later claim minting a new `claimId` (`reaperIgnoresAbortedClaimAndLaterClaimGetsNewClaimId`). MockMvc coverage in `AuditControllerTest`: the `200` envelope with `data.replay.state` `ABORTED` (`shouldAbortLiveClaim`), `400 VALIDATION_ERROR` for a blank `claimId` (`shouldRejectBlankClaimId`) and an oversized `reason` (`shouldRejectOversizedReason`), `404` (`shouldReturn404ForUnknownAbortTarget`), `409 REPLAY_CONFLICT` for a stale claim id, a terminal replay and an expired lease (`shouldConflictOnStaleAbortClaimId`, `shouldConflictOnTerminalAbort`, `shouldConflictOnExpiredAbortLease`), and `GET /api/v1/utils/audit/replay-aborts` (`shouldReturnEmptyAbortLog`, `shouldListReplayAbortsNewestFirstClamped`). The ownerless sources are pinned by `abortOfSuspendedClaimClearsSuspensionAndAppendsOneRow` and `abortOfResumedLeaselessClaimSucceeds` (`AuditJournalServiceTest`), the idempotent repeat of both by `repeatAbortOfOwnerlessClaimIsIdempotent`, the suspended-then-stale refusal by the extended `abortRejectsStaleClaimIdExpiredLeaseAndTerminalReplayWithoutMutation`, 50 abort-versus-resume races on a `SUSPENDED` claim by `concurrentAbortVersusResumeOnSuspendedClaimHasExactlyOneWinner`, resume-after-abort plus fresh reclaim by `resumeRefusesAbortedClaimAndFreshClaimMintsNewClaimId` (`AuditReplaySuspendTest`), reaper non-interference for both aborted ownerless shapes by `reaperIgnoresAbortedOwnerlessClaimWithoutTombstone` (`AuditJournalReaperTest`), and the MockMvc suspended abort, repeat and byte-identical refusals by `shouldAbortSuspendedClaimAndRepeatIdempotently` (`AuditControllerTest`).
- **`JsonQueryCircuitOpenTest`**: End-to-end proof that an `OPEN` breaker maps to a `503` `CIRCUIT_OPEN` envelope on `/api/v1/utils/json/query`.
- **`JsonQueryFallbackCacheTest`**: Clock-driven unit coverage of the last-known-good cache — key normalization and SHA-256 collision-free separation of `json`/`jsonPath` pairs, `remember`/`serve` round-trip, TTL expiry on a mutable `Clock`, oldest-first eviction under `max-entries`, the scheduled sweep, and the bounded hit/miss/expired/eviction counters.
- **`JsonQueryStaleFallbackTest`**: Service-level fallback proof — a warmed cache plus an `OPEN` breaker returns the cached result with `staleFallback=true`, the original `cachedAt` and a correct `cacheAgeMillis` while breaker state, counters and `resetAt` stay byte-identical; a miss, an expired TTL entry, a different `jsonPath` and `allowStaleFallback=false` all still raise the original `CIRCUIT_OPEN`; a live failure keeps the previous cached value; a fallback is never re-inserted; and an opt-in call appends a non-deterministic `JSON_QUERY_FALLBACK` entry that is rejected for replay with `NON_DETERMINISTIC`.
- **`JsonQueryFingerprintIsolationTest`**: MockMvc proof that `X-Client-Fingerprint` reaches the breaker — `fp-a` tripped `OPEN` returns `503` `CIRCUIT_OPEN` while the same body under `fp-b` still returns `200` and the `/resilience` snapshot shows `fp-a` quarantined with `fp-b` and `default` `CLOSED`; an operator reset of `fp-a` recovers only `fp-a` and leaves `fp-b` state, counters and probe lease byte-identical; the `JSON_QUERY` entry stores only the normalised fingerprint (`" fp-a "` -> `fp-a`, a malformed header -> `default`, at most 64 characters); `JsonQueryRequest` keeps exactly `json`/`jsonPath`/`allowStaleFallback`; the one-arg `JsonService.query(request)` still targets the default machine; and replaying a `SUCCEEDED` query returns `VERIFIED` while its fingerprint is `OPEN`, with no breaker counter and no fallback-cache entry touched.
- **`RequestBodyLimitFilterTest` / `RequestBodyLimitConfigTest` / `RequestBodyLimitBulkheadChainTest` / `RequestBodyLimitSideEffectTest`**: The `413 PAYLOAD_TOO_LARGE` body bound. `RequestBodyLimitFilterTest` proves the exact boundary (a body equal to the limit reaches the controller, one byte more is `413`), byte-for-byte replay of empty bodies, truthful `Content-Length`, `getInputStream()` and `getReader()`, zero body reads for a declared `Content-Length` over the limit, at most `limit + 1` bytes read for chunked/unknown-length and under-declared `Content-Length` bodies, and the envelope (`success=false`, error `PAYLOAD_TOO_LARGE`, message `Request body exceeds the configured limit`, `details` keys exactly `limitBytes` and `observedBytes`, JSON content type, `requestId` equal to the `X-Request-Id` header). `RequestBodyLimitConfigTest` pins the `utiltools.http.max-request-body-bytes` binding (default `8388608`, `1` and `67108864` accepted, `0`, `-1` and `67108865` failing startup with the property named), the single `FilterRegistrationBean<RequestBodyLimitFilter>` and its order after `RequestBulkheadFilter`. `RequestBodyLimitBulkheadChainTest` shows a rate-limited request keeps `429 RATE_LIMITED` and a bulkhead refusal keeps `429 BULKHEAD_FULL` with no body byte read, and that an oversized admitted request returns `413` only after bulkhead admission with `snapshot().active()` back to `0` and the next request acquiring the previously held permit. `RequestBodyLimitSideEffectTest` runs the real context: after a `413` no audit entry, batch job or contact submission exists, and the default `8388608` limit still accepts the 1,000,000-character text and JSON payloads end to end.
- **`RequestBulkheadDrainTest` / `RequestBulkheadDrainStressTest` / `BulkheadDrainControllerTest` / `BulkheadDrainFilterTest`**: The process-wide operator drain gate. Unit proof that a suspend with `N` active permits and `M` parked waiters leaves `active == N`, `waiting == 0` and no queued grant, that every parked waiter gets `DRAINING` (counted once in `rejectedTotal`, never charged to quarantine and never appended as a timeout transition), that releasing all `N` permits while draining grants nothing, and that resume restores admission with `active + available == maxConcurrent` at every observation. A bounded concurrent stress test races admit/release/suspend/resume and proves that after each successful suspend no admission linearizes until resume, no permit is ever granted past `maxConcurrent`, and every granted permit is released exactly once. A quarantine regression test suspends while a `HALF_OPEN` probe waiter is parked, proves `consecutiveFailures` is unchanged and the entry returns to `OPEN`, then resumes and proves the client can still probe to `CLOSED` instead of being stuck. MockMvc coverage of `GET /api/v1/utils/bulkhead/drain`, `POST .../drain/suspend` and `POST .../drain/resume`, the `ALREADY_DRAINING` / `NOT_DRAINING` / `TOKEN_MISMATCH` `409 BULKHEAD_DRAIN_CONFLICT` kinds, blank/oversize/control-character validation of `reason` and `drainId`, and refusal responses that mutate nothing. Filter proof that the refusal is `503 BULKHEAD_DRAINING` with no `Retry-After` and only `active`/`maxConcurrent` in `details`, that it bypasses the controller and the body-limit filter, that the drain control routes stay reachable while draining, and that an async request admitted before the suspend keeps (and release-once reconciles) its permit across suspend, completion and resume.
- **`UtiltoolsApiApplicationTests`**: Spring ApplicationContext loading verification.

---

## 🔎 Configuration Check (`python3 cli.py check`)

The repository ships a small Python maintainer toolkit under `src/ai_maintainer/`. Before running a
maintenance cycle, pre-flight the resolved `MaintainerConfig` with the read-only `check` command:

```bash
python3 cli.py check
```

It prints one row per check to stdout, sends any failure lines to stderr, and never writes state,
enqueues a task or starts the engine loop. `--maintainer-root PATH` and `--config PATH` override
the root and the `config.json` that are validated.

```text
[PASS] paths.maintainer_root       /home/me/ai_team
[SKIP] paths.ai_team_root          not configured
[SKIP] paths.default_project_root  not configured
[PASS] config.consistency          configuration layers load cleanly
[PASS] models.primary_model        primary_model: free for cli=pi (llama3:free)
[SKIP] models.secondary_model      secondary_model: cli not pi (unset), tier not checked
[WARN] framework.orchestrator      unknown (no FrameworkWatcher and no active_task directory)
[INFO] framework.queue             unknown (n/a queued, n/a active, last completed none)
check: 3 passed, 0 failed, 3 skipped, 1 warnings
```

**Exit codes:** `0` — every check passed (warnings and skips are fine); `1` — at least one `FAIL`
row; `2` — argparse usage error (unknown flag / subcommand).

**Check ids:** `paths.maintainer_root`, `paths.ai_team_root`, `paths.default_project_root`
(must be existing directories, unset optional paths are skipped), `config.consistency`
(the `MaintainerConfig.load` layers — built-in defaults → optional `must_config.py` →
`config.json` → `MAINTAINER_*` environment variables → keyword overrides — must load), `models.primary_model`,
`models.secondary_model` (must be free tier when their CLI is `pi`), `framework.orchestrator`
(orchestrator up/down from `FrameworkWatcher.get_status()` or the `active_task` heartbeat) and
`framework.queue` (queue state, active task count, last completed task).

Rows are `PASS`, `FAIL`, `SKIP`, `WARN` or `INFO`. Configure the paths with the environment
variables `MAINTAINER_ROOT`, `MAINTAINER_AI_TEAM_ROOT` and `MAINTAINER_DEFAULT_PROJECT_ROOT` (or
the `--maintainer-root` flag for the root being validated). The three path fields are **not**
`MaintainerConfig` fields, so they cannot be set from `config.json`: that file only accepts
`MaintainerConfig` keys (`primary_cli`, `primary_model`, `secondary_cli`, `secondary_model` and the
tuning values), and any other key makes the `config.consistency` row fail with
`unknown config key(s) in config.json: [...]`. There is no `.env` layer; `config.json` and the
`MAINTAINER_*` variables are the only configuration sources.

---

## 📊 Maintainer Status (`python3 cli.py status [--json]`)

`status` is the read-only reporter next to `check`. It summarises what the maintainer is doing —
daemon heartbeat, orchestrator, active task, queue, memory and the persisted counters — without
starting the engine, acquiring a lock, enqueuing work or writing any file:

```bash
python3 cli.py status          # human-readable summary
python3 cli.py status --json   # one JSON object on stdout, for tooling
```

```text
maintainer status
daemon: running (source=active_task, heartbeat_age=12.0s)
orchestrator: up
active task: UTILTOOLS-60
queue: busy (1 queued, 2 active, last completed UTILTOOLS-59)
memory: rss 15.0 MiB, peak 14.9 MiB
counters: total_cycles=12 bugs_patched=3 total_learnings=7
latest task run: UTILTOOLS-60 in_progress (age 42.0s)
unavailable: none
```

`--json` prints exactly one JSON object (single line, trailing newline) whose top-level keys are
`daemon_status`, `orchestrator_up`, `orchestrator_status`, `active_task_id`, `queue_state`,
`queue_depth`, `active_tasks`, `last_completed_task`, `heartbeat_age_sec`, `memory`,
`total_cycles`, `bugs_patched`, `total_learnings`, `latest_task_run`, `generated_at`, `sources`
and `unavailable`. Text mode renders those same fields, so the two modes never disagree. The
payload is a superset of the required core key set: `last_completed_task` and
`heartbeat_age_sec` are additional documented keys (INV-1 requires presence, not exclusivity).
Every number is finite, so the document parses with a strict JSON parser (`NaN`/`Infinity` are
dropped to `null` rather than emitted).

- `daemon_status` is `running` (heartbeat younger than 900 s), `stale` or `unknown`;
  `orchestrator_up` is `true`/`false`/`null` alongside the same value as `orchestrator_status`.
- Counters are read from the read-only document `<state_root>/maintainer_status.json`
  (`total_cycles`, `bugs_patched`, `total_learnings`, optional `latest_task_run`). The file is an
  input only: `status` never creates, refreshes or migrates it. Missing or malformed documents
  yield `null` values plus the field name in `unavailable`, never an error. Only a regular file is
  read (a FIFO, device or directory at that path is ignored) and a bounded read is parsed, so
  oversized, deeply nested or invalid documents degrade instead of raising.
- In text mode every document-supplied string is flattened to one printable line, so a task id
  cannot forge extra report lines.
- `memory` describes the process running `status` (`rss_kb`/`peak_rss_kb` from `/proc`, or
  `available: false`).
- `sources` says where each value came from (`FrameworkWatcher`, `active_task`, the counter
  document, `this_process`, `none`/`unavailable`), so a `null` is attributable.
- No config values, model ids or absolute paths appear in the output.

**Exit codes:** `0` — a report was rendered (this holds for `running` and `stale` alike, and for
configured-but-unreachable state); `2` — argparse usage error. `status` never exits `1`; the
verdict belongs to `check`. `--maintainer-root PATH` and `--config PATH` override the root and the
`config.json` that are read.
