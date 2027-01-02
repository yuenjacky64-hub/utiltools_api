# Design Specification: Java 21 & Spring Boot 4 Util Tools API Server

**Version:** 1.1
**Status:** Implemented — this document is the machine-checked reference for the shipped server
**Machine gate:** `bash tools/check_design_spec.sh --all` (spec ↔ `src/main` cross-check)
**Last reconciled with the code:** UTILTOOLS-165

## 1. Overview
The **Util Tools API Server** is a lightweight, high-performance RESTful utility service built from scratch using
**Java 21** and **Spring Boot 4**. It ships **13 feature packages**, **11 controllers** and **139 HTTP routes** under
`/api/v1/utils`, grouped into the tool families of §2. Every state-changing utility call is journalled through
`AuditJournalService` (§4.4), every response uses the envelope of §4.1, and every route, DTO and operation type named
below is verified against the shipped sources by `tools/check_design_spec.sh`.

## 2. Selected Utility Tools
The service exposes the following tool families. Each bullet names its base path and one route per line; the
normative contract (handler, annotation, DTOs, journal operation) is §4.3.

1. **DateTime & Timezone Engine (`/api/v1/utils/datetime`)**:
   - Universal developer pain point across distributed systems and microservices.
   - `POST /api/v1/utils/datetime/convert` → `DateTimeConvertResponse`, journal `DATETIME_CONVERT`.
   - `POST /api/v1/utils/datetime/diff` → `DateTimeDiffResponse`, journal `DATETIME_DIFF`.
   - `POST /api/v1/utils/datetime/shift` → `DateTimeShiftResponse`, journal `DATETIME_SHIFT`.
   - `POST /api/v1/utils/datetime/duration` → `DateTimeDurationResponse`, journal `DATETIME_DURATION`.
   - `POST /api/v1/utils/datetime/business-days` → `DateTimeBusinessDaysResponse`, journal `DATETIME_BUSINESS_DAYS`.
   - `POST /api/v1/utils/datetime/business-days/between` → `DateTimeBusinessDaysBetweenResponse`, journal `DATETIME_BUSINESS_DAYS_BETWEEN`.
   - `POST /api/v1/utils/datetime/range` → `DateTimeRangeResponse`, journal `DATETIME_RANGE`.
   - `POST /api/v1/utils/datetime/overlap` → `DateTimeOverlapResponse`, journal `DATETIME_OVERLAP`.
   - `POST /api/v1/utils/datetime/parse` → `DateTimeParseResponse`, journal `DATETIME_PARSE`.
   - `POST /api/v1/utils/datetime/cron/next` → `DateTimeCronResponse`, journal `DATETIME_CRON_NEXT`.
   - `GET /api/v1/utils/datetime/current` → `CurrentTimeResponse`, journal `DATETIME_CURRENT`.
   - `GET /api/v1/utils/datetime/timezones` → `TimeZoneListResponse`, no journalled operation.
   - `GET /api/v1/utils/datetime/week` → `DateTimeWeekResponse`, no journalled operation.
   - `GET /api/v1/utils/datetime/week-date` → `DateTimeWeekResponse`, no journalled operation.
   - `GET /api/v1/utils/datetime/leap-year` → `DateTimeLeapYearResponse`, no journalled operation.

2. **Crypto & Encoding Engine (`/api/v1/utils/crypto`)**:
   - Essential for security operations, signature checks, token debugging, and data transmission.
   - `POST /api/v1/utils/crypto/hash` → `HashResponse`, journal `CRYPTO_HASH`.
   - `POST /api/v1/utils/crypto/base64` → `Base64Response`, journal `CRYPTO_BASE64`.
   - `POST /api/v1/utils/crypto/base32` → `Base32Response`, journal `CRYPTO_BASE32`.
   - `POST /api/v1/utils/crypto/base58` → `Base58Response`, journal `CRYPTO_BASE58`.
   - `POST /api/v1/utils/crypto/base85` → `Base85Response`, journal `CRYPTO_BASE85` (RFC 1924 alphabet, 4-byte big-endian groups, `ceil(5n/4)` characters, decode pads the final group with `'u'` and rounds to the nearest `256^r` multiple).
   - `POST /api/v1/utils/crypto/base45` → `Base45Response`, journal `CRYPTO_BASE45` (RFC 9285 alphabet `0-9A-Z $%*+-./:`, 2-byte big-endian groups written least-significant digit first, 3 characters per 2 bytes and 2 for a final single byte, pure and replayable).
   - `POST /api/v1/utils/crypto/hex` → `HexResponse`, journal `CRYPTO_HEX`.
   - `POST /api/v1/utils/crypto/checksum` → `ChecksumResponse`, journal `CRYPTO_CHECKSUM`.
   - `POST /api/v1/utils/crypto/url` → `UrlResponse`, journal `CRYPTO_URL`.
   - `POST /api/v1/utils/crypto/url/parse` → `UrlParseResponse`, journal `CRYPTO_URL_PARSE`.
   - `POST /api/v1/utils/crypto/jwt/decode` → `JwtDecodeResponse`, journal `CRYPTO_JWT_DECODE`.
   - `GET /api/v1/utils/crypto/uuid` → `UuidResponse`, journal `CRYPTO_UUID`.
   - `GET /api/v1/utils/crypto/uuid/inspect` → `UuidInspectResponse`, no journalled operation.
   - `GET /api/v1/utils/crypto/random` → `RandomResponse`, no journalled operation.
   - `POST /api/v1/utils/crypto/pbkdf2` → `Pbkdf2Response`, journal `CRYPTO_PBKDF2`.
   - `POST /api/v1/utils/crypto/aes/encrypt` → `AesEncryptResponse`, journal `CRYPTO_AES_ENCRYPT` (AES-GCM, `AES/GCM/NoPadding`, server-generated 12-byte IV, 128-bit tag; UTF-8 `plaintext` ≤ 8192 bytes, optional UTF-8 `aad` ≤ 4096 bytes, standard-Base64 key of 16, 24 or 32 bytes reported as `AES-128-GCM`/`AES-192-GCM`/`AES-256-GCM`; non-replayable).
   - `POST /api/v1/utils/crypto/aes/decrypt` → `AesDecryptResponse`, journal `CRYPTO_AES_DECRYPT` (verifies the AES-GCM tag before strictly decoding UTF-8 plaintext and collapses every tamper, wrong-IV, wrong-AAD or wrong-key case into one `AES-GCM authentication failed: …` message; non-replayable).

3. **JSON & Data Processor (`/api/v1/utils/json`)**:
   - Vital for API debugging, log processing, and webhook payload inspection.
   - `POST /api/v1/utils/json/format` → `JsonFormatResponse`, journal `JSON_FORMAT`.
   - `POST /api/v1/utils/json/validate` → `JsonValidateResponse`, journal `JSON_VALIDATE`.
   - `POST /api/v1/utils/json/query` → `JsonQueryResponse`, journal `JSON_QUERY`.
   - `POST /api/v1/utils/json/flatten` → `JsonFlattenResponse`, journal `JSON_FLATTEN`.
   - `POST /api/v1/utils/json/unflatten` → `JsonUnflattenResponse`, journal `JSON_UNFLATTEN`.
   - `POST /api/v1/utils/json/merge-patch` → `JsonMergePatchResponse`, journal `JSON_MERGE_PATCH`.
   - `POST /api/v1/utils/json/merge-patch/generate` → `JsonMergePatchGenerateResponse`, journal `JSON_MERGE_PATCH_GENERATE`.
   - `POST /api/v1/utils/json/patch` → `JsonPatchResponse`, no journalled operation.
   - `POST /api/v1/utils/json/patch/generate` → `JsonGeneratePatchResponse`, journal `JSON_PATCH_GENERATE`.
   - `POST /api/v1/utils/json/pointer` → `JsonPointerResponse`, journal `JSON_POINTER`.
   - `POST /api/v1/utils/json/to-csv` → `JsonToCsvResponse`, journal `JSON_TO_CSV`.
   - `POST /api/v1/utils/json/from-csv` → `JsonFromCsvResponse`, journal `JSON_FROM_CSV`.
   - `POST /api/v1/utils/json/csv-to-json` → `JsonCsvResponse`, journal `JSON_CSV_TO_JSON`.
   - `POST /api/v1/utils/json/to-ndjson` → `JsonToNdjsonResponse`, journal `JSON_TO_NDJSON`.
   - `POST /api/v1/utils/json/from-ndjson` → `JsonFromNdjsonResponse`, journal `JSON_FROM_NDJSON`.
   - `POST /api/v1/utils/json/diff` → `JsonDiffResponse`, journal `JSON_DIFF`.
   - `POST /api/v1/utils/json/canonicalize` → `JsonCanonicalizeResponse`, journal `JSON_CANONICALIZE`.

4. **Text Processing (`/api/v1/utils/text`)**:
   - Line, word and regex work on raw text without leaving the shell pipeline.
   - `POST /api/v1/utils/text/transform` → `TextTransformResponse`, journal `TEXT_TRANSFORM`.
   - `POST /api/v1/utils/text/normalize` → `TextNormalizeResponse`, journal `TEXT_NORMALIZE`.
   - `POST /api/v1/utils/text/replace` → `TextReplaceResponse`, journal `TEXT_REPLACE`.
   - `POST /api/v1/utils/text/html-entities` → `TextHtmlEntitiesResponse`, journal `TEXT_HTML_ENTITIES`.
   - `POST /api/v1/utils/text/stats` → `TextStatsResponse`, journal `TEXT_STATS`.
   - `POST /api/v1/utils/text/truncate` → `TextTruncateResponse`, journal `TEXT_TRUNCATE`.
   - `POST /api/v1/utils/text/word-frequency` → `TextWordFrequencyResponse`, journal `TEXT_WORD_FREQUENCY`.
   - `POST /api/v1/utils/text/similarity` → `TextSimilarityResponse`, journal `TEXT_SIMILARITY`.
   - `POST /api/v1/utils/text/diff` → `TextDiffResponse`, journal `TEXT_DIFF`.
   - `POST /api/v1/utils/text/matches` → `TextMatchResponse`, journal `TEXT_REGEX_MATCHES`.
   - `POST /api/v1/utils/text/wrap` → `TextWrapResponse`, journal `TEXT_WRAP`.
   - `POST /api/v1/utils/text/lines` → `TextLinesResponse`, journal `TEXT_LINES`.
   - `POST /api/v1/utils/text/pad` → `TextPadResponse`, journal `TEXT_PAD`.

5. **Batch Hashing Jobs (`/api/v1/utils/jobs`)**:
   - Long-running digests submitted as jobs, polled with a lease/heartbeat protocol and cancellable.
   - `POST /api/v1/utils/jobs/hash` → `BatchHashJobResponse`, journal `BATCH_HASH`.
   - `GET /api/v1/utils/jobs` → `List<BatchHashJobResponse>`, no journalled operation.
   - `GET /api/v1/utils/jobs/redrives` → `List<JobRedriveRecord>`, no journalled operation.
   - `GET /api/v1/utils/jobs/{jobId}` → `BatchHashJobResponse`, no journalled operation.
   - `GET /api/v1/utils/jobs/quarantine-status` → `JobsQuarantineStatusResponse`, no journalled operation.
   - `DELETE /api/v1/utils/jobs/{jobId}` → `BatchHashJobResponse`, no journalled operation.
   - `POST /api/v1/utils/jobs/{jobId}/retry` → `BatchHashJobResponse`, journal `BATCH_HASH`.
   - `POST /api/v1/utils/jobs/{jobId}/retry-failed` → `BatchHashJobResponse`, journal `BATCH_HASH`.
   - `POST /api/v1/utils/jobs/{jobId}/heartbeat` → `BatchHashJobResponse`, journal `BATCH_HASH`.
   - `POST /api/v1/utils/jobs/{jobId}/redrive` → `BatchHashJobResponse`, journal `BATCH_HASH`.
   - `POST /api/v1/utils/jobs/{jobId}/restart` → `BatchHashJobResponse`, journal `BATCH_HASH`.
   - `GET /api/v1/utils/jobs/restarts` → `List<JobRestartRecord>`, no journalled operation.
   - `GET /api/v1/utils/jobs/force-cancels` → `List<JobForceCancelRecord>`, no journalled operation.
   - `POST /api/v1/utils/jobs/{jobId}/force-cancel` → `BatchHashJobResponse`, no journalled operation.
   - `POST /api/v1/utils/jobs/{jobId}/pause` → `BatchHashJobResponse`, no journalled operation.
   - `POST /api/v1/utils/jobs/{jobId}/resume` → `BatchHashJobResponse`, no journalled operation.
   - `POST /api/v1/utils/jobs/admission-gate/clients` → `JobClientAdmissionGateResponse`, no journalled operation.
   - `GET /api/v1/utils/jobs/admission-gate/clients` → `List<JobClientAdmissionGateResponse>`, no journalled operation.
   - `POST /api/v1/utils/jobs/admission-gate/clients/{suspensionId}/resume` → `JobClientAdmissionGateResponse`, no journalled operation.

   Per-client admission gates isolate one noisy client without blocking the rest: the suspend body names only a
   1..64 printable selector `jobId` plus a 1..200 printable `reason`, the matching job's normalized client key is
   resolved under the job registry lock and is never echoed in a response, conflict detail or error message, and the
   bounded map (`utiltools.jobs.max-client-admission-gates`, default `100`, non-positive fails startup) is addressed
   externally by the selector and an opaque `suspensionId`. A closed gate refuses that client's `submit`, `retry`,
   `retry-failed`, `redrive`, `restart`, `resume` and reaper failover with `409 JOB_ADMISSION_SUSPENDED` and changes
   nothing, while other clients keep admitting; already-admitted `QUEUED`/`RUNNING` jobs drain normally and a
   lapsed lease inside a closed client gate terminalizes `FAILED`/`EXECUTION_LEASE_EXPIRED` exactly once with no
   failover and one release. The suspend conflicts are `409 JOB_ADMISSION_GATE_CONFLICT` with `details.kind`
   `PROCESS_WIDE_GATE_ACTIVE`, `ALREADY_SUSPENDED` or `CLIENT_GATE_CAPACITY_EXCEEDED` (a live gate is never evicted),
   an unknown or evicted selector is `404 JOB_NOT_FOUND`, and the resume is token-fenced (`TOKEN_MISMATCH`,
   `NOT_SUSPENDED`).
   - Execution share is bounded as well as admission order: `utiltools.jobs.max-running-jobs-per-client`
     (default `0`, disabled; accepts `0` or `1..utiltools.jobs.max-active-jobs-per-client`) caps how many
     worker lanes one client may occupy in the `RUNNING` state, while `utiltools.jobs.max-redrives` bounds
     the operator redrive budget described in §4.4.

6. **Audit Journal (`/api/v1/utils/audit`)**:
   - Append-only journal of utility calls with verify, replay, reap and quarantine surfaces.
   - `GET /api/v1/utils/audit/entries` → `List<AuditEntry>`, no journalled operation.
   - `GET /api/v1/utils/audit/entries/{id}` → `AuditEntry`, no journalled operation.
   - `POST /api/v1/utils/audit/entries/{id}/replay` → `AuditEntry`, no journalled operation.
   - `POST /api/v1/utils/audit/verify` → `JournalVerifyResponse`, no journalled operation.
   - `POST /api/v1/utils/audit/reaps` → `JournalReapResponse`, no journalled operation.
   - `GET /api/v1/utils/audit/reaps` → `List<ReapRecord>`, no journalled operation.
   - `POST /api/v1/utils/audit/entries/{id}/replay/abort` → `AuditEntry`, no journalled operation.
   - `POST /api/v1/utils/audit/entries/{id}/replay/suspend` → `AuditEntry`, journals `AUDIT_REPLAY_SUSPEND`.
   - `POST /api/v1/utils/audit/entries/{id}/replay/resume` → `AuditEntry`, journals `AUDIT_REPLAY_RESUME`.
   - `GET /api/v1/utils/audit/replay-aborts` → `List<ReplayAbortRecord>`, no journalled operation.
   - `POST /api/v1/utils/audit/entries/{id}/replay/backoff/reset` → `AuditEntry`, journals `AUDIT_REPLAY_BACKOFF_RESET`.
   - `GET /api/v1/utils/audit/replay-backoffs` → `List<ReplayBackoffResetRecord>`, no journalled operation.
   - `GET /api/v1/utils/audit/quarantine-status` → `QuarantineStatusResponse`, no journalled operation.

7. **Resilience Controls (`/api/v1/utils/resilience`)**:
   - Circuit-breaker state inspection and a probe route that drives the breaker open/closed.
   - `GET /api/v1/utils/resilience` → `ResilienceResponse`, no journalled operation.
   - `POST /api/v1/utils/resilience/probe` → `CircuitBreaker.ProbeResult`, no journalled operation.

8. **Rate Limiting & Bulkhead (`/api/v1/utils/rate-limit`, `/api/v1/utils/bulkhead`)**:
   - Sliding-window admission control per client key, plus the concurrency bulkhead.
   - `GET /api/v1/utils/rate-limit/status` → `RateLimitStatusResponse`, no journalled operation.
   - `GET /api/v1/utils/bulkhead/status` → `BulkheadStatusResponse`, no journalled operation.
   - `GET /api/v1/utils/bulkhead/quarantine` → `BulkheadQuarantineListResponse`, no journalled operation.
   - `POST /api/v1/utils/bulkhead/quarantine/{quarantineId}/reset` → `BulkheadQuarantineResetResponse`, no journalled operation.
   - `GET /api/v1/utils/bulkhead/drain` → `BulkheadDrainGateResponse`, no journalled operation.
   - `POST /api/v1/utils/bulkhead/drain/suspend` → `BulkheadDrainGateResponse`, no journalled operation.
   - `POST /api/v1/utils/bulkhead/drain/resume` → `BulkheadDrainGateResponse`, no journalled operation.
   - The inbound bulkhead filter rejects without a journalled operation and with the bounded codes
     `BULKHEAD_FULL` (429, server at capacity) and `BULKHEAD_CLIENT_QUARANTINED` (429, the caller key is
     quarantined for losing its bounded wait `threshold` times consecutively; `Retry-After` is the positive
     integer `retryAfterSeconds` and `details` carries only `quarantineId`, `retryAfterSeconds` and `threshold`).
   - The gate and its quarantine machine bind under `utiltools.bulkhead`: `utiltools.bulkhead.enabled`
     (`true`), `utiltools.bulkhead.max-concurrent` (`64`), `utiltools.bulkhead.max-wait-ms` (`0`),
     `utiltools.bulkhead.per-client-fairness` (`true`), `utiltools.bulkhead.quarantine-enabled` (`true`),
     `utiltools.bulkhead.quarantine-threshold` (`3`, `1..100`),
     `utiltools.bulkhead.quarantine-cooldown-ms` (`30000`, `0..3600000`),
     `utiltools.bulkhead.quarantine-max-tracked-clients` (`1024`, `1..100000`) and
     `utiltools.bulkhead.quarantine-transition-log-capacity` (`128`, `1..4096`), plus
     `utiltools.bulkhead.max-concurrent-per-client` (`0`, `0` or `1..maxConcurrent`). Every numeric
     bound is validated at startup and fails the application with the offending property name in the
     message.
   - `RequestBodyLimitFilter` is the sibling HTTP-boundary gate on the same `/api/v1/utils/*`
     requests, registered once through a `FilterRegistrationBean` after `RequestBulkheadFilter` and
     ahead of the `DispatcherServlet`: it bounds the raw request body bytes before any JSON
     deserialization, replays an admitted body byte-for-byte (empty bodies, `Content-Length`,
     `getInputStream()` and `getReader()` preserved), refuses a declared `Content-Length` over the
     limit without reading a body byte and reads at most `limit + 1` bytes for chunked, missing or
     under-declared lengths. An oversized body is rejected with `413 PAYLOAD_TOO_LARGE` (message
     `Request body exceeds the configured limit`, `details` keys exactly `limitBytes` and
     `observedBytes`), never reaches a controller, appends no journal entry and releases the held
     bulkhead permit exactly once. It binds under `utiltools.http.max-request-body-bytes`
     (`8388608`, range `1..67108864`), and a value outside the range fails startup with the
     offending property name in the message.

9. **Maintenance Scheduling (`/api/v1/utils/maintenance`)**:
   - Scheduler passes, their per-pass reset guards and the scheduler clock.
   - `GET /api/v1/utils/maintenance/scheduler` → `Map<String, Object>`, no journalled operation.
   - `GET /api/v1/utils/maintenance/passes` → `MaintenancePassesResponse`, no journalled operation.
   - `POST /api/v1/utils/maintenance/passes/{pass}/reset` → `MaintenancePassesResponse.Row`, no journalled operation.
   - `POST /api/v1/utils/maintenance/passes/{pass}/detach` → `MaintenancePassesResponse.Row`, no journalled operation.
   - A refused submission to the shared pool is journalled as `MAINTENANCE_SCHEDULER_REJECT` even though none of these routes submits work; see §4.4.

10. **Contact Intake (`/api/v1/utils/contact/submissions`)**:
   - Idempotent submission intake with retry, redrive and quarantine release.
   - `POST /api/v1/utils/contact/submissions` → `ContactSubmissionResponse`, journal `CONTACT_SUBMIT`.
   - `GET /api/v1/utils/contact/submissions` → `List<ContactSubmissionResponse>`, no journalled operation.
   - `GET /api/v1/utils/contact/submissions/{id}` → `ContactSubmissionResponse`, no journalled operation.
   - `POST /api/v1/utils/contact/submissions/{id}/retry` → `ContactSubmissionResponse`, journal `CONTACT_SUBMIT`.
   - `POST /api/v1/utils/contact/submissions/{id}/redrive` → `ContactSubmissionResponse`, journal `CONTACT_SUBMIT`.
   - `POST /api/v1/utils/contact/submissions/{id}/heartbeat` → `ContactSubmissionResponse`, journal `CONTACT_HEARTBEAT`.
   - `DELETE /api/v1/utils/contact/submissions/{id}` → `ContactSubmissionResponse`, no journalled operation.
   - `POST /api/v1/utils/contact/submissions/{id}/pause` → `ContactSubmissionResponse`, no journalled operation.
   - `POST /api/v1/utils/contact/submissions/{id}/resume` → `ContactSubmissionResponse`, no journalled operation.
   - `GET /api/v1/utils/contact/submissions/quarantine-status` → `ContactQuarantineStatusResponse`, no journalled operation.
   - `POST /api/v1/utils/contact/submissions/{id}/abort` → `ContactSubmissionResponse`, journal `CONTACT_SUBMIT`.
   - `GET /api/v1/utils/contact/submissions/aborts` → `ContactAbortLogResponse`, no journalled operation.
   - `POST /api/v1/utils/contact/submissions/{id}/deadline/extend` → `ContactSubmissionResponse`, journal `CONTACT_SUBMIT`.
   - `GET /api/v1/utils/contact/submissions/deadline-extensions` → `ContactDeadlineExtensionLogResponse`, no journalled operation.
   - `GET /api/v1/utils/contact/submissions/delivery-quarantine` → `ContactDeliveryQuarantineStatusResponse`, no journalled operation.
   - `POST /api/v1/utils/contact/submissions/delivery-quarantine/reset` → `ContactDeliveryQuarantineEntryResponse`, no journalled operation.
   - `GET /api/v1/utils/contact/dispatch` → `ContactDispatchGateResponse`, no journalled operation.
   - `POST /api/v1/utils/contact/dispatch/suspend` → `ContactDispatchGateResponse`, no journalled operation.
   - `POST /api/v1/utils/contact/dispatch/resume` → `ContactDispatchGateResponse`, no journalled operation.
   - `POST /api/v1/utils/contact/dispatch/clients` → `ContactClientDispatchGateResponse`, no journalled operation.
   - `GET /api/v1/utils/contact/dispatch/clients` → `List<ContactClientDispatchGateResponse>`, no journalled operation.
   - `POST /api/v1/utils/contact/dispatch/clients/{suspensionId}/resume` → `ContactClientDispatchGateResponse`, no journalled operation.

---

## 3. Architecture & Tech Stack

- **Language**: Java 21 (Records, Pattern Matching, Modern `java.time`, Modern Stream APIs)
- **Framework**: Spring Boot 4 (`4.1.2.RELEASE` / `spring-boot-starter-webmvc`, `spring-boot-starter-validation`)
- **JSON & Query Processing**: Jackson (`ObjectMapper`), Jayway JsonPath
- **Documentation**: OpenAPI 3.0 / Swagger UI (`springdoc-openapi-starter-webmvc-ui`)
- **Testing**: JUnit 5, MockMvc, AssertJ
- **Cross-cutting**: servlet filters for request ids, rate limiting and the bulkhead; a custom circuit breaker
  (`resilience`); an append-only audit journal (`audit`) with replay heartbeats.

### Package Structure
One glyph line per shipped package directory, each expanding its real sub-paths and every `*.java` file. Verified
against the tree on disk by `bash tools/check_design_spec.sh --packages`.
```
com.example.utiltools/
├── UtiltoolsApiApplication.java
├── common/
│   ├── ApiResponse.java
│   ├── AuditEntryNotFoundException.java
│   ├── ErrorResponse.java
│   ├── GlobalExceptionHandler.java
│   ├── IsoInstant.java
│   ├── ReapConflictException.java
│   ├── ReplayConflictException.java
│   ├── RequestBodyLimitConfig.java
│   ├── RequestBodyLimitFilter.java
│   ├── RequestBodyLimitProperties.java
│   ├── RequestContext.java
│   └── RequestIdFilter.java
├── config/
│   └── OpenApiConfig.java
├── crypto/
│   ├── controller/CryptoController.java
│   ├── dto/
│   │   ├── AesDecryptRequest.java
│   │   ├── AesDecryptResponse.java
│   │   ├── AesEncryptRequest.java
│   │   ├── AesEncryptResponse.java
│   │   ├── Base32Request.java
│   │   ├── Base32Response.java
│   │   ├── Base45Request.java
│   │   ├── Base45Response.java
│   │   ├── Base58Request.java
│   │   ├── Base58Response.java
│   │   ├── Base64Request.java
│   │   ├── Base64Response.java
│   │   ├── Base85Request.java
│   │   ├── Base85Response.java
│   │   ├── ChecksumRequest.java
│   │   ├── ChecksumResponse.java
│   │   ├── HashRequest.java
│   │   ├── HashResponse.java
│   │   ├── HexRequest.java
│   │   ├── HexResponse.java
│   │   ├── HmacVerifyRequest.java
│   │   ├── HmacVerifyResponse.java
│   │   ├── IdnRequest.java
│   │   ├── IdnResponse.java
│   │   ├── JwtDecodeRequest.java
│   │   ├── JwtDecodeResponse.java
│   │   ├── JwtSignRequest.java
│   │   ├── JwtSignResponse.java
│   │   ├── JwtVerifyRequest.java
│   │   ├── JwtVerifyResponse.java
│   │   ├── Pbkdf2Request.java
│   │   ├── Pbkdf2Response.java
│   │   ├── RandomResponse.java
│   │   ├── TotpRequest.java
│   │   ├── TotpResponse.java
│   │   ├── UrlParseRequest.java
│   │   ├── UrlParseResponse.java
│   │   ├── UrlQueryParameter.java
│   │   ├── UrlRequest.java
│   │   ├── UrlResponse.java
│   │   ├── UuidInspectResponse.java
│   │   ├── UuidResponse.java
│   │   ├── UuidV3Request.java
│   │   ├── UuidV3Response.java
│   │   ├── UuidV5Request.java
│   │   └── UuidV5Response.java
│   └── service/CryptoService.java
├── datetime/
│   ├── controller/DateTimeController.java
│   ├── dto/
│   │   ├── CurrentTimeResponse.java
│   │   ├── DateTimeBusinessDaysBetweenRequest.java
│   │   ├── DateTimeBusinessDaysBetweenResponse.java
│   │   ├── DateTimeBusinessDaysRequest.java
│   │   ├── DateTimeBusinessDaysResponse.java
│   │   ├── DateTimeConvertRequest.java
│   │   ├── DateTimeConvertResponse.java
│   │   ├── DateTimeCronRequest.java
│   │   ├── DateTimeCronResponse.java
│   │   ├── DateTimeDiffRequest.java
│   │   ├── DateTimeDiffResponse.java
│   │   ├── DateTimeDurationRequest.java
│   │   ├── DateTimeDurationResponse.java
│   │   ├── DateTimeLeapYearResponse.java
│   │   ├── DateTimeOverlapRequest.java
│   │   ├── DateTimeOverlapResponse.java
│   │   ├── DateTimeParseRequest.java
│   │   ├── DateTimeParseResponse.java
│   │   ├── DateTimeRangeRequest.java
│   │   ├── DateTimeRangeResponse.java
│   │   ├── DateTimeShiftRequest.java
│   │   ├── DateTimeShiftResponse.java
│   │   ├── DateTimeWeekResponse.java
│   │   ├── TimeZoneInfo.java
│   │   └── TimeZoneListResponse.java
│   └── service/DateTimeService.java
├── json/
│   ├── controller/JsonController.java
│   ├── dto/
│   │   ├── JsonCanonicalizeRequest.java
│   │   ├── JsonCanonicalizeResponse.java
│   │   ├── JsonCsvRequest.java
│   │   ├── JsonCsvResponse.java
│   │   ├── JsonDiffDetail.java
│   │   ├── JsonDiffRequest.java
│   │   ├── JsonDiffResponse.java
│   │   ├── JsonEscapeRequest.java
│   │   ├── JsonEscapeResponse.java
│   │   ├── JsonFlattenRequest.java
│   │   ├── JsonFlattenResponse.java
│   │   ├── JsonFormatRequest.java
│   │   ├── JsonFormatResponse.java
│   │   ├── JsonFromCsvRequest.java
│   │   ├── JsonFromCsvResponse.java
│   │   ├── JsonFromNdjsonRequest.java
│   │   ├── JsonFromNdjsonResponse.java
│   │   ├── JsonGeneratePatchRequest.java
│   │   ├── JsonGeneratePatchResponse.java
│   │   ├── JsonMergePatchGenerateRequest.java
│   │   ├── JsonMergePatchGenerateResponse.java
│   │   ├── JsonMergePatchRequest.java
│   │   ├── JsonMergePatchResponse.java
│   │   ├── JsonPatchOperation.java
│   │   ├── JsonPatchRequest.java
│   │   ├── JsonPatchResponse.java
│   │   ├── JsonPointerRequest.java
│   │   ├── JsonPointerResponse.java
│   │   ├── JsonQueryRequest.java
│   │   ├── JsonQueryResponse.java
│   │   ├── JsonSummaryRequest.java
│   │   ├── JsonSummaryResponse.java
│   │   ├── JsonToCsvRequest.java
│   │   ├── JsonToCsvResponse.java
│   │   ├── JsonToNdjsonRequest.java
│   │   ├── JsonToNdjsonResponse.java
│   │   ├── JsonUnescapeRequest.java
│   │   ├── JsonUnescapeResponse.java
│   │   ├── JsonUnflattenRequest.java
│   │   ├── JsonUnflattenResponse.java
│   │   ├── JsonValidateRequest.java
│   │   └── JsonValidateResponse.java
│   ├── exception/JsonPatchRollbackException.java
│   └── service/
│       ├── JsonQueryFallbackCache.java
│       └── JsonService.java
├── text/
│   ├── controller/TextController.java
│   ├── dto/
│   │   ├── TextDiffDetail.java
│   │   ├── TextDiffRequest.java
│   │   ├── TextDiffResponse.java
│   │   ├── TextHtmlEntitiesRequest.java
│   │   ├── TextHtmlEntitiesResponse.java
│   │   ├── TextLinesRequest.java
│   │   ├── TextLinesResponse.java
│   │   ├── TextMatchDetail.java
│   │   ├── TextMatchRequest.java
│   │   ├── TextMatchResponse.java
│   │   ├── TextNormalizeRequest.java
│   │   ├── TextNormalizeResponse.java
│   │   ├── TextPadRequest.java
│   │   ├── TextPadResponse.java
│   │   ├── TextReplaceRequest.java
│   │   ├── TextReplaceResponse.java
│   │   ├── TextSimilarityRequest.java
│   │   ├── TextSimilarityResponse.java
│   │   ├── TextStatsRequest.java
│   │   ├── TextStatsResponse.java
│   │   ├── TextTransformRequest.java
│   │   ├── TextTransformResponse.java
│   │   ├── TextTruncateRequest.java
│   │   ├── TextTruncateResponse.java
│   │   ├── TextWordFrequencyRequest.java
│   │   ├── TextWordFrequencyResponse.java
│   │   ├── TextWrapRequest.java
│   │   ├── TextWrapResponse.java
│   │   └── TokenizerScheme.java
│   ├── exception/RegexTimeoutException.java
│   └── service/
│       ├── BudgetedCharSequence.java
│       └── TextService.java
├── jobs/
│   ├── BatchHashJobResponse.java
│   ├── BatchHashJobService.java
│   ├── BatchHashRequest.java
│   ├── BatchJobController.java
│   ├── IdempotencyConflictException.java
│   ├── JobAdmissionGateConflictException.java
│   ├── JobAdmissionGateController.java
│   ├── JobAdmissionGateResponse.java
│   ├── JobAdmissionResumeRequest.java
│   ├── JobAdmissionSuspendRequest.java
│   ├── JobClientAdmissionGateResponse.java
│   ├── JobClientAdmissionSuspendRequest.java
│   ├── JobAdmissionSuspendedException.java
│   ├── JobAttempt.java
│   ├── JobCancellationConflictException.java
│   ├── JobForceCancelRecord.java
│   ├── JobForceCancelRequest.java
│   ├── JobNotFoundException.java
│   ├── JobPauseConflictException.java
│   ├── JobPauseRequest.java
│   ├── JobQueueFullException.java
│   ├── JobQuotaExceededException.java
│   ├── JobRedriveRecord.java
│   ├── JobRedriveRequest.java
│   ├── JobRestartConflictException.java
│   ├── JobRestartRecord.java
│   ├── JobRestartRequest.java
│   ├── JobResumeRequest.java
│   ├── JobRetryConflictException.java
│   ├── JobRetryFailedItemsRequest.java
│   ├── JobStatus.java
│   └── JobsQuarantineStatusResponse.java
├── audit/
│   ├── controller/AuditController.java
│   ├── dto/
│   │   ├── AuditReplayAbortRequest.java
│   │   ├── AuditReplayBackoffResetRequest.java
│   │   ├── AuditReplayQuarantineResetRequest.java
│   │   ├── AuditReplayResumeRequest.java
│   │   ├── AuditReplaySuspendRequest.java
│   │   ├── JournalReapResponse.java
│   │   ├── JournalVerifyResponse.java
│   │   ├── JournalVerifyResult.java
│   │   └── QuarantineStatusResponse.java
│   ├── model/
│   │   ├── AuditEntry.java
│   │   ├── JournalState.java
│   │   ├── JsonQueryJournalRequest.java
│   │   ├── OperationType.java
│   │   ├── ReapReason.java
│   │   ├── ReapRecord.java
│   │   ├── ReplayAbortRecord.java
│   │   ├── ReplayBackoffResetRecord.java
│   │   ├── ReplayRecord.java
│   │   ├── ReplayResetRecord.java
│   │   └── ReplayState.java
│   └── service/
│       ├── AuditJournalService.java
│       ├── AuditReplayService.java
│       ├── AuditedOperations.java
│       ├── ReplayClaim.java
│       └── ReplayHeartbeatScheduler.java
├── resilience/
│   ├── AuditEntry.java
│   ├── AuditTrail.java
│   ├── CircuitBreaker.java
│   ├── CircuitBreakerConfig.java
│   ├── CircuitBreakerOpenException.java
│   ├── CircuitState.java
│   ├── CircuitTrigger.java
│   ├── FingerprintResetConflictException.java
│   ├── FingerprintResetRequest.java
│   ├── FingerprintResetResponse.java
│   ├── Fingerprints.java
│   ├── PassResetConflictException.java
│   ├── ProbeRequest.java
│   ├── ResilienceConfig.java
│   ├── ResilienceController.java
│   ├── ResilienceProperties.java
│   └── ResilienceResponse.java
├── ratelimit/
│   ├── ClientKeyResolver.java
│   ├── RateLimitConfig.java
│   ├── RateLimitCostProperties.java
│   ├── RateLimitFilter.java
│   ├── RateLimitHeaders.java
│   ├── RateLimitProperties.java
│   ├── RateLimitStatusController.java
│   ├── RateLimitStatusResponse.java
│   ├── RouteCostResolver.java
│   └── SlidingWindowRateLimiter.java
├── bulkhead/
│   ├── BulkheadConfig.java
│   ├── BulkheadDrainConflictException.java
│   ├── BulkheadDrainGateResponse.java
│   ├── BulkheadDrainResumeRequest.java
│   ├── BulkheadDrainSuspendRequest.java
│   ├── BulkheadProperties.java
│   ├── BulkheadQuarantineConflictException.java
│   ├── BulkheadQuarantineEntry.java
│   ├── BulkheadQuarantineListResponse.java
│   ├── BulkheadQuarantineNotFoundException.java
│   ├── BulkheadQuarantineResetRequest.java
│   ├── BulkheadQuarantineResetResponse.java
│   ├── BulkheadQuarantineState.java
│   ├── BulkheadQuarantineTransition.java
│   ├── BulkheadQuarantineTrigger.java
│   ├── BulkheadStatusController.java
│   ├── BulkheadStatusResponse.java
│   ├── RequestBulkhead.java
│   └── RequestBulkheadFilter.java
├── contact/
│   ├── ContactAbortLogResponse.java
│   ├── ContactAbortRecord.java
│   ├── ContactAbortRequest.java
│   ├── ContactAttempt.java
│   ├── ContactAuditDescriptor.java
│   ├── ContactClientDispatchGateResponse.java
│   ├── ContactClientDispatchSuspendRequest.java
│   ├── ContactController.java
│   ├── ContactDeadlineExtendRequest.java
│   ├── ContactDeadlineExtensionLogResponse.java
│   ├── ContactDeadlineExtensionRecord.java
│   ├── ContactDeliveryQuarantineConflictException.java
│   ├── ContactDeliveryQuarantineEntryResponse.java
│   ├── ContactDeliveryQuarantineNotFoundException.java
│   ├── ContactDeliveryQuarantineRegistry.java
│   ├── ContactDeliveryQuarantineResetRequest.java
│   ├── ContactDeliveryQuarantineStatusResponse.java
│   ├── ContactDeliveryQuarantinedException.java
│   ├── ContactDispatchGateConflictException.java
│   ├── ContactDispatchGateController.java
│   ├── ContactDispatchGateResponse.java
│   ├── ContactDispatchResumeRequest.java
│   ├── ContactDispatchSuspendRequest.java
│   ├── ContactDispatchSuspendedException.java
│   ├── ContactDispatcher.java
│   ├── ContactHeartbeatRequest.java
│   ├── ContactIdempotencyConflictException.java
│   ├── ContactPauseRequest.java
│   ├── ContactPendingLimitExceededException.java
│   ├── ContactPurgeLogResponse.java
│   ├── ContactPurgeRecord.java
│   ├── ContactPurgeRequest.java
│   ├── ContactQuarantineStatusResponse.java
│   ├── ContactQueueFullException.java
│   ├── ContactQuotaExceededException.java
│   ├── ContactResumeRequest.java
│   ├── ContactStatus.java
│   ├── ContactSubmissionNotFoundException.java
│   ├── ContactSubmissionRequest.java
│   ├── ContactSubmissionResponse.java
│   ├── ContactSubmissionService.java
│   └── ContactTransitionConflictException.java
└── scheduling/
    ├── MaintenancePass.java
    ├── MaintenancePassGuard.java
    ├── MaintenancePassSuspensionResponse.java
    ├── MaintenancePassesResponse.java
    ├── MaintenanceRejectionRecorder.java
    ├── MaintenanceSchedulerRejectHandler.java
    ├── MaintenanceSchedulingConfig.java
    ├── MaintenanceSchedulingProperties.java
    ├── MaintenanceSuspensionResponse.java
    ├── MaintenanceTaskRejection.java
    ├── MaintenanceTaskScheduler.java
    ├── PassDetachRequest.java
    ├── PassResetRequest.java
    ├── PassSuspensionConflictException.java
    ├── PassTimeoutException.java
    ├── ResumeRequest.java
    ├── SchedulerStatusController.java
    └── SuspendRequest.java
```

---

## 4. API Specification & Data Models

### 4.1 Unified Response Envelope
Every endpoint returns a consistent JSON envelope:
```json
{
  "success": true,
  "message": "Operation successful",
  "data": { ... },
  "timestamp": "2026-10-31T00:35:00Z"
}
```

In case of error (4xx / 5xx):
```json
{
  "success": false,
  "message": "Invalid JSON syntax at line 2, column 5",
  "error": "BAD_REQUEST",
  "details": ["..."],
  "timestamp": "2026-10-31T00:35:00Z"
}
```

Routes that return a paginated or multi-row payload keep the rows inside `data`; routes documented as `—` in the
§4.3 `Request DTO` column take no body (path and query parameters only).

### 4.2 Endpoint Details

The worked examples below are illustrative; §4.3 is the normative, machine-checked contract.

#### DateTime Utility
1. `POST /api/v1/utils/datetime/convert`
   - Request:
     ```json
     {
       "input": "1730335200000",
       "inputFormat": "EPOCH_MILLIS",
       "targetTimeZone": "Asia/Tokyo"
     }
     ```
   - Response:
     ```json
     {
       "epochMillis": 1730335200000,
       "epochSeconds": 1730335200,
       "isoUtc": "2024-10-31T00:40:00Z",
       "formattedTarget": "2024-10-31T09:40:00+09:00",
       "targetTimeZone": "Asia/Tokyo"
     }
     ```
2. `POST /api/v1/utils/datetime/diff`
   - Request:
     ```json
     {
       "start": "2026-01-01T00:00:00Z",
       "end": "2026-01-03T12:30:00Z"
     }
     ```
   - Response:
     ```json
     {
       "days": 2,
       "hours": 60,
       "minutes": 3630,
       "seconds": 217800,
       "humanReadable": "2 days 12 hours 30 minutes 0 seconds"
     }
     ```
3. `GET /api/v1/utils/datetime/current`
   - Response:
     ```json
     {
       "epochMillis": 1793407200000,
       "epochSeconds": 1793407200,
       "utc": "2026-10-31T00:40:00Z",
       "local": "2026-10-30T20:40:00-04:00",
       "timeZone": "America/New_York"
     }
     ```
4. `POST /api/v1/utils/datetime/business-days`
   - Request:
     ```json
     {
       "start": "2026-01-01",
       "end": "2026-01-31",
       "holidays": ["2026-01-01"]
     }
     ```
   - Response:
     ```json
     { "businessDays": 21, "calendarDays": 30 }
     ```

#### Crypto & Encoding Utility
1. `POST /api/v1/utils/crypto/hash`
   - Request:
     ```json
     {
       "algorithm": "SHA-256",
       "content": "Hello World",
       "secretKey": null
     }
     ```
   - Response:
     ```json
     {
       "algorithm": "SHA-256",
       "digest": "a591a6d40bf420404a011733cfb7b190d62c65bf0bcda32b57b277d9ad9f146e"
     }
     ```
2. `POST /api/v1/utils/crypto/base64`
   - Request:
     ```json
     {
       "action": "ENCODE",
       "content": "Hello World",
       "urlSafe": false
     }
     ```
   - Response:
     ```json
     {
       "action": "ENCODE",
       "result": "SGVsbG8gV29ybGQ="
     }
     ```
3. `GET /api/v1/utils/crypto/uuid`
   - Optional `version` accepts `V1|V4|V6|V7|V8` (default `V4`): `V4` is random; `V1` is RFC 4122
     time-based (60-bit Gregorian 100-ns timestamp, version nibble `1`, RFC 4122 variant, 14-bit clock
     sequence and a random 48-bit multicast node — never the host MAC address; V1 canonical strings are
     **not** lexicographically ordered by creation time because `time_low` occupies the most-significant
     bits, so order V1 ids by the decoded timestamp), and `V6` is the RFC 9562
     reordered layout of the same timestamp with version nibble `6`, so V6 canonical strings sort
     lexicographically by creation time
     while V7/V8 are 48-bit unix-millisecond prefixed; `compact=true` returns 32-hex values.
   - Response:
     ```json
     {
       "count": 3,
       "uuids": [
         "e58ed763-928c-4155-bee9-fdbaaadc15f3",
         "8f288d44-0c21-4f9e-a611-3008928ee55b",
         "2c8fb995-1f95-46bd-8951-6f0ce3a88c22"
       ]
     }
     ```

#### JSON & Data Processor Utility
1. `POST /api/v1/utils/json/format`
   - Request:
     ```json
     {
       "json": "{\"name\":\"Alice\",\"age\":30}",
       "minify": false,
       "indent": 2
     }
     ```
   - Response:
     ```json
     {
       "formattedJson": "{\n  \"name\" : \"Alice\",\n  \"age\" : 30\n}"
     }
     ```
2. `POST /api/v1/utils/json/validate`
   - Request:
     ```json
     {
       "json": "{\"invalid\": [}"
     }
     ```
   - Response:
     ```json
     {
       "valid": false,
       "error": "Unexpected close marker '}': expected ']' at line 1, column 15",
       "line": 1,
       "column": 15
     }
     ```
3. `POST /api/v1/utils/json/query`
   - Request:
     ```json
     {
       "json": "{\"store\":{\"book\":[{\"title\":\"Sayings of the Century\",\"price\":8.95}]}}",
       "jsonPath": "$.store.book[*].title"
     }
     ```
   - Response:
     ```json
     {
       "jsonPath": "$.store.book[*].title",
       "result": ["Sayings of the Century"]
     }
     ```

#### Text Processing Utility
1. `POST /api/v1/utils/text/transform`
   - Request:
     ```json
     { "text": "Hello World", "operation": "UPPER" }
     ```
   - Response:
     ```json
     { "result": "HELLO WORLD" }
     ```
2. `POST /api/v1/utils/text/matches`
   - Request:
     ```json
     { "text": "a1 b22 c333", "pattern": "\\d+" }
     ```
   - Response:
     ```json
     { "matchCount": 3, "matches": ["1", "22", "333"] }
     ```
3. `POST /api/v1/utils/text/pad`
   - Request:
     ```json
     { "text": "7", "targetLength": 4, "alignment": "RIGHT" }
     ```
   - Response:
     ```json
     { "result": "   7", "alignment": "RIGHT", "paddingAdded": 3, "changed": true, "length": 4 }
     ```

#### Batch Hashing Jobs Utility
1. `POST /api/v1/utils/jobs/hash`
   - Request:
     ```json
     { "items": ["alpha", "beta"], "algorithm": "SHA-256" }
     ```
   - Response:
     ```json
     { "jobId": "0f1c…9a", "status": "QUEUED", "attempt": 0 }
     ```
2. `GET /api/v1/utils/jobs/{jobId}`
   - Response:
     ```json
     { "jobId": "0f1c…9a", "status": "RUNNING", "attempt": 1, "leaseExpiresAt": "2026-10-31T00:41:00Z" }
     ```

**Execution fairness.** Round-robin admission bounds a client's *order* in the queue;
`utiltools.jobs.max-running-jobs-per-client` bounds the *execution share* that order buys. The default `0`
disables the ceiling, so the dispatcher fills every worker from the round-robin lanes exactly as before.
With a positive cap, a client whose counted `RUNNING` attempts have reached the cap is never handed another
attempt: its lane is parked in order — nothing is dropped, reordered or marked served — while free workers
keep taking other eligible clients' work, and when every still-queued client is capped the dispatcher waits
for a release notification instead of spinning. A running slot is acquired only at the hand-off of an
attempt to a worker and released exactly once on every terminal path (worker completion or failure,
cooperative cancellation, deadline expiry, execution-lease expiry, automatic failover, drain sweep, and a
rejected executor hand-off, which also restores the lane entry); a worker fenced by generation never
releases a newer attempt's slot. `QUEUED` work — including attempts requeued by retry, retry-failed, redrive
or automatic failover — holds no running slot until the dispatcher admits it, and a quota or queue-full
refusal leaves the running count, quota count and capacity reservation untouched. Non-default values outside
`1..utiltools.jobs.max-active-jobs-per-client`, negative included, fail startup naming the property.

#### Audit Journal Utility
1. `GET /api/v1/utils/audit/entries`
   - Response:
     ```json
     [{ "id": "e-1", "operationType": "DATETIME_CONVERT", "status": "SUCCEEDED" }]
     ```
2. `POST /api/v1/utils/audit/verify`
   - Response:
     ```json
     { "intact": true, "checked": 128, "firstBrokenId": null }
     ```

#### Resilience, Rate Limit & Bulkhead Surfaces
1. `GET /api/v1/utils/resilience`
   - Response:
     ```json
     { "state": "CLOSED", "failureRate": 0.0, "consecutiveFailures": 0 }
     ```
2. `GET /api/v1/utils/rate-limit/status`
   - Response:
     ```json
     { "limit": 120, "remaining": 118, "windowSeconds": 60 }
     ```
3. `GET /api/v1/utils/bulkhead/status`
   - Response:
     ```json
     { "maxConcurrent": 32, "inFlight": 1, "queueDepth": 0 }
     ```
4. `GET /api/v1/utils/bulkhead/quarantine`
   - Request: none. Read-only; never mutates, admits or rejects anything.
   - Response `BulkheadQuarantineListResponse`: effective `threshold`/`cooldownMs`,
     aggregate `quarantinedClients`/`halfOpenClients`/`trackedClients`, a bounded
     `entries` list (`quarantineId`, `state`, `consecutiveFailures`, `openedAt`,
     `nextProbeAt`, `halfOpen` — never the raw client key) and a bounded
     newest-first `transitions` log (`fromState`, `toState`, `trigger`,
     `quarantineId`, `consecutiveFailures`, `at`).
5. `POST /api/v1/utils/bulkhead/quarantine/{quarantineId}/reset`
   - Request `BulkheadQuarantineResetRequest`: `{ "expectedState": "OPEN", "expectedConsecutiveFailures": 3 }`
   - Response `BulkheadQuarantineResetResponse`: the reset entry (`quarantineId`,
     `previousState`, `state` (`CLOSED`), `consecutiveFailures` (`0`), `operatorResetCount`, `at`).
   - 404 `BULKHEAD_QUARANTINE_NOT_FOUND` for an unknown `quarantineId`; 409
     `BULKHEAD_QUARANTINE_CONFLICT` with `details.reason` in
     `{STATE_MISMATCH, COUNT_MISMATCH, LIVE_PROBE}` when a fence refuses. Neither route
     is journalled and both stay reachable while the bulkhead is saturated.
   - `expectedConsecutiveFailures` is required: it is a boxed `Integer` with `@NotNull`,
     `@Min(0)` and `@Max(Integer.MAX_VALUE)`, so a missing or `null` value is a `400`
     `VALIDATION_ERROR` decided by request validation before the `quarantineId` lookup;
     it is never reported as `404`/`409`.

#### Maintenance Scheduling Utility
1. `GET /api/v1/utils/maintenance/passes`
   - Response:
     ```json
     { "passes": [{ "pass": "JOURNAL_REAP", "lastRunAt": "2026-10-31T00:00:00Z", "nextRunAt": "2026-10-31T01:00:00Z" }] }
     ```

#### Contact Intake Utility
1. `POST /api/v1/utils/contact/submissions`
   - Request:
     ```json
     { "name": "Ada", "email": "ada@example.com", "message": "Hello", "idempotencyKey": "k-1" }
     ```
   - Response:
     ```json
     { "submissionId": "s-1", "status": "QUEUED", "attempt": 0, "maxAttempts": 3 }
     ```

The quarantine state `DEAD_LETTERED` has three origins: an attempt-ceiling upgrade of a retryable
failure (bounded error `CONTACT_DISPATCH_FAILED` / `CONTACT_DELIVERY_LEASE_EXPIRED`), an expired
execution lease reaped after its heartbeats stopped, and - as documented here - an explicit operator
abort. `POST /api/v1/utils/contact/submissions/{id}/abort` fences one live `DISPATCHING` attempt by
its generation (`{"attempt": n, "reason": "..."}`, `attempt` `@NotNull` `@Min(1)`, `reason` 1..200
printable non-control characters), moves it through the same terminalization funnel to
`DEAD_LETTERED` with the bounded error `CONTACT_OPERATOR_ABORTED`, clears the lease, `dispatchStarted`
and `nextRetryAt`, withdraws the lane entry, releases the client quota charge and the
`pendingAttempts` slot exactly once, closes that generation's `CONTACT_SUBMIT` journal entry exactly
once with the `CONTACT_DEAD_LETTERED` detail, and best-effort interrupts the captured worker without
blocking under the registry lock. It opens no new `OperationType` and no journal entry of its own.
`DELETE` still owns pre-dispatch cancellation and batch-job force-cancel is untouched. The generation
fence discards any late completion, deadline sweep or lease reap from the aborted generation, even
after a redrive has created `attempt+1`; a repeat abort of an operator-aborted row at the same
attempt is idempotent (`200`, no second record). Each winning abort appends exactly one payload-free
`ContactAbortRecord` (`submissionId`, `attempt`, `previousStatus`, `status`, `redrives`, `reason`,
`abortedAt` - no name, email, message, idempotency key or client key) to a 100-record log that evicts
the oldest first, readable newest first through `GET /api/v1/utils/contact/submissions/aborts`
(`limit` default `20`, clamped to `1..100`). An operator-aborted row is counted by
`GET /api/v1/utils/contact/submissions/quarantine-status` and stays eligible for `/redrive` and
`/purge` under their existing budget, deadline and capacity gates.

`POST /api/v1/utils/contact/submissions/{id}/deadline/extend` is the **only** exit from a submission
that failed with `CONTACT_DEADLINE_EXCEEDED` once its `deadlineAt` has passed: retry, redrive and
heartbeat all refuse a row past its deadline, and `/purge` accepts only `DEAD_LETTERED` rows. One
winning call is a single `registryLock` transition that moves `deadlineAt` to `now +
extensionSeconds` (1..3600), sets `maxAttempts` to `attempt + 1`, re-queues `attempt + 1` and
re-admits it through the existing dispatch gates, quota, execution lease and a **new**
`CONTACT_SUBMIT` journal entry (no new `OperationType`), and increments the per-submission
`deadlineExtensions` count bounded by `utiltools.contact.max-deadline-extensions` (default `1`; `0`
disables the route; negative values fail startup). A stale `attempt` generation, a row that is not
`FAILED` with `CONTACT_DEADLINE_EXCEEDED`, a `deadlineAt` that has not yet passed or a spent budget
is `409 CONTACT_TRANSITION_CONFLICT`; a closed process-wide or per-client dispatch gate is `409
CONTACT_DISPATCH_SUSPENDED` and writes nothing at all; a saturated admission is `429
CONTACT_QUEUE_FULL` with the exact prior `FAILED` snapshot restored - including the original
`deadlineAt` and extension count - and the reserved slot released exactly once. Each win appends
exactly one payload-free `ContactDeadlineExtensionRecord` (`submissionId`, `previousAttempt`,
`attempt`, `previousDeadlineAt`, `newDeadlineAt`, `deadlineExtensions`, `reason`, `extendedAt` - no
name, email, message, idempotency key or client key) to a 100-record log that evicts the oldest
first, readable newest first through `GET /api/v1/utils/contact/submissions/deadline-extensions`
(`limit` default `20`, clamped to `1..100`) with the effective `capacity`. Repeated polling mutates
nothing, and the literal `deadline-extensions` segment resolves ahead of `GET /{id}`.

`PAUSED` is the fourth non-terminal contact state and the only per-row hold: it replaces neither the
process-wide nor the per-client dispatch gate (which keep blocking all future admissions) and is
reached only through `POST /api/v1/utils/contact/submissions/{id}/pause` (`{"attempt": n, "reason":
"..."}`, `attempt` `@NotNull` `@Min(1)`, `reason` 1..200 printable non-control characters). The legal
edges are `QUEUED -> PAUSED`, `DISPATCHING -> PAUSED` only while `dispatchStarted` is `false`,
`PAUSED -> DISPATCHING` on resume, `PAUSED -> CANCELLED` and `PAUSED -> FAILED` for deadline expiry.
A `PAUSED` row is non-terminal: it retains its per-client active quota charge, its `deadlineAt`, its
open `CONTACT_SUBMIT` journal entry and its `attempt` generation, and owns no `pendingAttempts` slot,
no lane entry, no worker, no `lastHeartbeatAt` and no `executionLeaseExpiresAt`. Pause releases the
`pendingAttempts` slot exactly once, stamps `pausedAt` / `pauseReason` on the snapshot and bumps the
row's dispatch epoch; a repeat pause at the same attempt is idempotent (`200`, zero writes). A stale
attempt, a terminal row, or a `DISPATCHING` row whose `dispatchStarted` is `true` is `409
CONTACT_TRANSITION_CONFLICT` and leaves the snapshot, every counter, the lane ring and the epoch
byte-identical. `POST /api/v1/utils/contact/submissions/{id}/resume` (`{"attempt": n}`) returns the
row to `DISPATCHING` at the same attempt with a fresh `lastHeartbeatAt` / `executionLeaseExpiresAt`,
clears `pausedAt` / `pauseReason`, re-takes exactly one `pendingAttempts` slot, never charges the
client quota a second time and bumps the epoch again - so a hand-off queued before the pause can
never deliver after a same-attempt resume (`runAttempt`, `finishAttempt` and `reEnqueue` accept only
the current epoch and the current `DISPATCHING` generation). Expiry wins over resume: a `deadlineAt`
at or before now transitions `PAUSED -> FAILED` with `CONTACT_DEADLINE_EXCEEDED`, closes the
`CONTACT_SUBMIT` entry exactly once, releases the quota charge exactly once and still answers `409
CONTACT_TRANSITION_CONFLICT`; a closed gate is `409 CONTACT_DISPATCH_SUSPENDED` and a full pending
pool is `429 CONTACT_QUEUE_FULL`, both restoring a byte-identical `PAUSED` snapshot. Cancel
(`DELETE`), the shutdown drain and the deadline sweep while `PAUSED` each reach a terminal state
without dispatching, without a second pending-slot decrement, with exactly one journal close and
exactly one quota release. Neither route opens a new `OperationType` or a journal entry of its own,
and `GET /api/v1/utils/contact/submissions/quarantine-status` counts a `PAUSED` row as retained and
quota-holding but not pending, so the per-client ceiling still refuses the next admission.

The pending pool keeps its global bound (`worker-count + queue-capacity`), so
`utiltools.contact.max-pending-submissions-per-client` (default `0`, disabled; must be `0` or within
`1..utiltools.contact.max-active-submissions-per-client`, and an out-of-range value fails startup with
the property name in the message) adds a per-client bound on the same slots instead of a second
independent counter: a client's pending count is derived from its rows whose `pendingHeld` flag is set,
so it can never drift from the release paths, and the counts sum exactly to `pendingAttempts` under
`registryLock`. Every admission path that takes a pending slot - submit, manual retry, redrive,
deadline extension, resume and the automatic retry scan - checks the budget before its first mutation
and refuses a caller at the cap with `429 CONTACT_PENDING_LIMIT_EXCEEDED` whose bounded `details` carry
only the effective `limit` and the current `pending` count, never a client key; the refusal appends no
audit entry, creates no row and no idempotency mapping, and mutates no counter or index. Pause releases
the client's pending budget exactly once while keeping the per-client active quota charge and the open
`CONTACT_SUBMIT` journal entry, resume re-checks the budget atomically and re-takes exactly one slot
(restoring the byte-identical `PAUSED` snapshot on refusal), and completion, failure, cancel, abort,
purge, deadline expiry and the shutdown drain each release the budget exactly once - a count is never
negative and never decremented twice. The automatic retry scan treats the refusal as a client-scoped
quota refusal: it defers only the attempted row without burning an attempt or opening a journal entry,
skips that client's remaining candidates for the current scan, keeps admitting other clients, and
advances the rotation cursor so a capped client cannot pin the head of the round-robin schedule, while
global saturation still stops the scan. `GET /api/v1/utils/contact/submissions/quarantine-status`
reports the effective bound as `maxPendingSubmissionsPerClient` (`0` = no per-client pending budget)
alongside the existing global pending gate and `maxDispatchingPerClient`, and no new route, no new
`OperationType` and no second pending counter are introduced.

The per-client delivery quarantine isolates one failing delivery identity instead of letting it burn
its own attempts and retry-scanner turns: consecutive current-generation dispatcher failures
(`CONTACT_DISPATCH_FAILED` and `CONTACT_DELIVERY_LEASE_EXPIRED` only) increment the client's
`consecutiveFailures` under the existing `registryLock` and open the entry at
`utiltools.contact.delivery-quarantine-threshold` (default `0` = disabled and nothing tracked;
otherwise `1..100`), with `utiltools.contact.delivery-quarantine-cooldown-ms` (default `30000`, range
`0..3600000`) as the cooldown and
`utiltools.contact.delivery-quarantine-max-tracked-clients` (default `1024`, range `1..100000`) as the
bounded map size; an out-of-range value fails startup naming the exact property. While the entry is
`OPEN` - and while a `HALF_OPEN` probe is already in flight - every non-idempotent admission path
(submit, manual retry, redrive, deadline extension and the automatic retry scan) is refused side
effect free with `429 CONTACT_DELIVERY_QUARANTINED` carrying `Retry-After` and the bounded details
`quarantineId`, `retryAfterSeconds` and `threshold`, never a client key. At or after `nextProbeAt`
exactly one admission wins the `HALF_OPEN` probe under the registry lock and owns it with a
`(submissionId, generation, epoch)` token; concurrent admissions stay refused, probe success closes
the entry with `consecutiveFailures` reset, probe failure reopens it with a fresh cooldown, and
rollback (quota/queue/pending/gate refusal), cancel, pause and deadline expiry each release the probe
exactly once so the client never wedges. A late completion from a reaped, superseded or post-probe
attempt matches neither the attempt generation nor the probe token and mutates nothing. Only `CLOSED`
entries are evicted under `max-tracked-clients`; an excess failure for a new client is dropped and
counted in `capacityRefusalCount` rather than evicting live `OPEN`/`HALF_OPEN` state. Each
`CLOSED -> OPEN` edge re-mints the opaque `quarantineId`. The read-only
`GET /api/v1/utils/contact/submissions/delivery-quarantine` reports the effective `threshold`,
`cooldownMs`, `maxTrackedClients`, the bounded aggregates (`trackedCount`, `openCount`,
`halfOpenCount`, `probeInFlightCount`, `capacityRefusalCount`) and entries keyed only by
`quarantineId` (`state`, `consecutiveFailures`, `openedAt`, `nextProbeAt`, `halfOpen`,
`probeInFlight`, `operatorResetCount`), never a client key or submission payload;
`POST /api/v1/utils/contact/submissions/delivery-quarantine/reset` closes the named entry with
`400 VALIDATION_ERROR` before any lookup, `404 CONTACT_DELIVERY_QUARANTINE_NOT_FOUND` for an unknown,
evicted or disabled-feature id, and `409 CONTACT_DELIVERY_QUARANTINE_CONFLICT` with `details.kind`
`PROBE_IN_FLIGHT` or `NOT_QUARANTINED`. Both routes open no journal entry and add no
`OperationType`, and the existing dispatch-gate and dead-letter quarantine contracts are unchanged.

### 4.3 Route × DTO × journal contract
One row per shipped route, derived from the controller annotations and the `auditedOperations` seam — no hand-written
route list. `—` means "no request body" (`GET`/`DELETE`) or "this route opens no journal entry". Verified by
`bash tools/check_design_spec.sh --routes --dto`.

| # | Route | Handler | Mapping | Request DTO | Response payload | Operation |
| :-- | :---- | :------ | :------ | :---------- | :--------------- | :-------- |
| 1 | `GET /api/v1/utils/audit/entries` | `AuditController.list` | `@GetMapping("/entries")` | `—` | `List<AuditEntry>` | `—` |
| 2 | `GET /api/v1/utils/audit/entries/{id}` | `AuditController.find` | `@GetMapping("/entries/{id}")` | `—` | `AuditEntry` | `—` |
| 3 | `POST /api/v1/utils/audit/entries/{id}/replay` | `AuditController.replay` | `@PostMapping("/entries/{id}/replay")` | `—` | `AuditEntry` | `—` |
| 4 | `POST /api/v1/utils/audit/verify` | `AuditController.verify` | `@PostMapping("/verify")` | `—` | `JournalVerifyResponse` | `—` |
| 5 | `POST /api/v1/utils/audit/reaps` | `AuditController.reap` | `@PostMapping("/reaps")` | `—` | `JournalReapResponse` | `—` |
| 6 | `GET /api/v1/utils/audit/reaps` | `AuditController.reaps` | `@GetMapping("/reaps")` | `—` | `List<ReapRecord>` | `—` |
| 7 | `POST /api/v1/utils/audit/entries/{id}/replay/abort` | `AuditController.abortReplay` | `@PostMapping("/entries/{id}/replay/abort")` | `AuditReplayAbortRequest` | `AuditEntry` | `—` |
| 8 | `GET /api/v1/utils/audit/replay-aborts` | `AuditController.replayAborts` | `@GetMapping("/replay-aborts")` | `—` | `List<ReplayAbortRecord>` | `—` |
| 9 | `GET /api/v1/utils/audit/quarantine-status` | `AuditController.quarantineStatus` | `@GetMapping("/quarantine-status")` | `—` | `QuarantineStatusResponse` | `—` |
| 10 | `GET /api/v1/utils/bulkhead/status` | `BulkheadStatusController.status` | `@GetMapping("/bulkhead/status")` | `—` | `BulkheadStatusResponse` | `—` |
| 11 | `POST /api/v1/utils/contact/submissions` | `ContactController.submit` | `@PostMapping` | `ContactSubmissionRequest` | `ContactSubmissionResponse` | `CONTACT_SUBMIT` |
| 12 | `GET /api/v1/utils/contact/submissions` | `ContactController.list` | `@GetMapping` | `—` | `List<ContactSubmissionResponse>` | `—` |
| 13 | `GET /api/v1/utils/contact/submissions/{id}` | `ContactController.get` | `@GetMapping("/{id}")` | `—` | `ContactSubmissionResponse` | `—` |
| 14 | `POST /api/v1/utils/contact/submissions/{id}/retry` | `ContactController.retry` | `@PostMapping("/{id}/retry")` | `—` | `ContactSubmissionResponse` | `CONTACT_SUBMIT` |
| 15 | `POST /api/v1/utils/contact/submissions/{id}/redrive` | `ContactController.redrive` | `@PostMapping("/{id}/redrive")` | `—` | `ContactSubmissionResponse` | `CONTACT_SUBMIT` |
| 16 | `POST /api/v1/utils/contact/submissions/{id}/heartbeat` | `ContactController.heartbeat` | `@PostMapping("/{id}/heartbeat")` | `ContactHeartbeatRequest` | `ContactSubmissionResponse` | `CONTACT_HEARTBEAT` |
| 17 | `DELETE /api/v1/utils/contact/submissions/{id}` | `ContactController.cancel` | `@DeleteMapping("/{id}")` | `—` | `ContactSubmissionResponse` | `—` |
| 18 | `GET /api/v1/utils/contact/submissions/quarantine-status` | `ContactController.quarantineStatus` | `@GetMapping("/quarantine-status")` | `—` | `ContactQuarantineStatusResponse` | `—` |
| 19 | `POST /api/v1/utils/crypto/hash` | `CryptoController.hash` | `@PostMapping("/hash")` | `HashRequest` | `HashResponse` | `CRYPTO_HASH` |
| 20 | `POST /api/v1/utils/crypto/base64` | `CryptoController.base64` | `@PostMapping("/base64")` | `Base64Request` | `Base64Response` | `CRYPTO_BASE64` |
| 21 | `POST /api/v1/utils/crypto/base32` | `CryptoController.base32` | `@PostMapping("/base32")` | `Base32Request` | `Base32Response` | `CRYPTO_BASE32` |
| 22 | `POST /api/v1/utils/crypto/base58` | `CryptoController.base58` | `@PostMapping("/base58")` | `Base58Request` | `Base58Response` | `CRYPTO_BASE58` |
| 23 | `POST /api/v1/utils/crypto/hex` | `CryptoController.hex` | `@PostMapping("/hex")` | `HexRequest` | `HexResponse` | `CRYPTO_HEX` |
| 24 | `POST /api/v1/utils/crypto/checksum` | `CryptoController.checksum` | `@PostMapping("/checksum")` | `ChecksumRequest` | `ChecksumResponse` | `CRYPTO_CHECKSUM` |
| 25 | `POST /api/v1/utils/crypto/url` | `CryptoController.url` | `@PostMapping("/url")` | `UrlRequest` | `UrlResponse` | `CRYPTO_URL` |
| 26 | `POST /api/v1/utils/crypto/url/parse` | `CryptoController.parseUrl` | `@PostMapping("/url/parse")` | `UrlParseRequest` | `UrlParseResponse` | `CRYPTO_URL_PARSE` |
| 27 | `POST /api/v1/utils/crypto/jwt/decode` | `CryptoController.jwtDecode` | `@PostMapping("/jwt/decode")` | `JwtDecodeRequest` | `JwtDecodeResponse` | `CRYPTO_JWT_DECODE` |
| 28 | `GET /api/v1/utils/crypto/uuid` | `CryptoController.uuid` | `@GetMapping("/uuid")` | `—` | `UuidResponse` | `CRYPTO_UUID` |
| 29 | `GET /api/v1/utils/crypto/uuid/inspect` | `CryptoController.uuidInspect` | `@GetMapping("/uuid/inspect")` | `—` | `UuidInspectResponse` | `—` |
| 30 | `POST /api/v1/utils/datetime/convert` | `DateTimeController.convert` | `@PostMapping("/convert")` | `DateTimeConvertRequest` | `DateTimeConvertResponse` | `DATETIME_CONVERT` |
| 31 | `POST /api/v1/utils/datetime/diff` | `DateTimeController.diff` | `@PostMapping("/diff")` | `DateTimeDiffRequest` | `DateTimeDiffResponse` | `DATETIME_DIFF` |
| 32 | `POST /api/v1/utils/datetime/shift` | `DateTimeController.shift` | `@PostMapping("/shift")` | `DateTimeShiftRequest` | `DateTimeShiftResponse` | `DATETIME_SHIFT` |
| 33 | `POST /api/v1/utils/datetime/duration` | `DateTimeController.duration` | `@PostMapping("/duration")` | `DateTimeDurationRequest` | `DateTimeDurationResponse` | `DATETIME_DURATION` |
| 34 | `POST /api/v1/utils/datetime/business-days` | `DateTimeController.businessDays` | `@PostMapping("/business-days")` | `DateTimeBusinessDaysRequest` | `DateTimeBusinessDaysResponse` | `DATETIME_BUSINESS_DAYS` |
| 35 | `POST /api/v1/utils/datetime/business-days/between` | `DateTimeController.businessDaysBetween` | `@PostMapping("/business-days/between")` | `DateTimeBusinessDaysBetweenRequest` | `DateTimeBusinessDaysBetweenResponse` | `DATETIME_BUSINESS_DAYS_BETWEEN` |
| 36 | `POST /api/v1/utils/datetime/range` | `DateTimeController.range` | `@PostMapping("/range")` | `DateTimeRangeRequest` | `DateTimeRangeResponse` | `DATETIME_RANGE` |
| 37 | `POST /api/v1/utils/datetime/overlap` | `DateTimeController.overlap` | `@PostMapping("/overlap")` | `DateTimeOverlapRequest` | `DateTimeOverlapResponse` | `DATETIME_OVERLAP` |
| 38 | `POST /api/v1/utils/datetime/cron/next` | `DateTimeController.cronNext` | `@PostMapping("/cron/next")` | `DateTimeCronRequest` | `DateTimeCronResponse` | `DATETIME_CRON_NEXT` |
| 39 | `POST /api/v1/utils/datetime/parse` | `DateTimeController.parse` | `@PostMapping("/parse")` | `DateTimeParseRequest` | `DateTimeParseResponse` | `DATETIME_PARSE` |
| 40 | `GET /api/v1/utils/datetime/current` | `DateTimeController.current` | `@GetMapping("/current")` | `—` | `CurrentTimeResponse` | `DATETIME_CURRENT` |
| 41 | `GET /api/v1/utils/datetime/timezones` | `DateTimeController.timezones` | `@GetMapping("/timezones")` | `—` | `TimeZoneListResponse` | `—` |
| 42 | `GET /api/v1/utils/datetime/week` | `DateTimeController.week` | `@GetMapping("/week")` | `—` | `DateTimeWeekResponse` | `—` |
| 43 | `GET /api/v1/utils/datetime/week-date` | `DateTimeController.weekDate` | `@GetMapping("/week-date")` | `—` | `DateTimeWeekResponse` | `—` |
| 44 | `POST /api/v1/utils/jobs/hash` | `BatchJobController.submit` | `@PostMapping("/hash")` | `BatchHashRequest` | `BatchHashJobResponse` | `BATCH_HASH` |
| 45 | `GET /api/v1/utils/jobs` | `BatchJobController.list` | `@GetMapping` | `—` | `List<BatchHashJobResponse>` | `—` |
| 46 | `GET /api/v1/utils/jobs/redrives` | `BatchJobController.redrives` | `@GetMapping("/redrives")` | `—` | `List<JobRedriveRecord>` | `—` |
| 47 | `POST /api/v1/utils/jobs/{jobId}/redrive` | `BatchJobController.redrive` | `@PostMapping("/{jobId}/redrive")` | `JobRedriveRequest` | `BatchHashJobResponse` | `BATCH_HASH` |
| 48 | `GET /api/v1/utils/jobs/{jobId}` | `BatchJobController.status` | `@GetMapping("/{jobId}")` | `—` | `BatchHashJobResponse` | `—` |
| 49 | `GET /api/v1/utils/jobs/quarantine-status` | `BatchJobController.quarantineStatus` | `@GetMapping("/quarantine-status")` | `—` | `JobsQuarantineStatusResponse` | `—` |
| 50 | `DELETE /api/v1/utils/jobs/{jobId}` | `BatchJobController.cancel` | `@DeleteMapping("/{jobId}")` | `—` | `BatchHashJobResponse` | `—` |
| 51 | `POST /api/v1/utils/jobs/{jobId}/retry` | `BatchJobController.retry` | `@PostMapping("/{jobId}/retry")` | `—` | `BatchHashJobResponse` | `BATCH_HASH` |
| 52 | `POST /api/v1/utils/jobs/{jobId}/heartbeat` | `BatchJobController.heartbeat` | `@PostMapping("/{jobId}/heartbeat")` | `—` | `BatchHashJobResponse` | `BATCH_HASH` |
| 53 | `POST /api/v1/utils/jobs/{jobId}/retry-failed` | `BatchJobController.retryFailedItems` | `@PostMapping("/{jobId}/retry-failed")` | `JobRetryFailedItemsRequest` | `BatchHashJobResponse` | `BATCH_HASH` |
| 54 | `POST /api/v1/utils/json/format` | `JsonController.format` | `@PostMapping("/format")` | `JsonFormatRequest` | `JsonFormatResponse` | `JSON_FORMAT` |
| 55 | `POST /api/v1/utils/json/validate` | `JsonController.validate` | `@PostMapping("/validate")` | `JsonValidateRequest` | `JsonValidateResponse` | `JSON_VALIDATE` |
| 56 | `POST /api/v1/utils/json/query` | `JsonController.query` | `@PostMapping("/query")` | `JsonQueryRequest` | `JsonQueryResponse` | `JSON_QUERY` |
| 57 | `POST /api/v1/utils/json/flatten` | `JsonController.flatten` | `@PostMapping("/flatten")` | `JsonFlattenRequest` | `JsonFlattenResponse` | `JSON_FLATTEN` |
| 58 | `POST /api/v1/utils/json/unflatten` | `JsonController.unflatten` | `@PostMapping("/unflatten")` | `JsonUnflattenRequest` | `JsonUnflattenResponse` | `JSON_UNFLATTEN` |
| 59 | `POST /api/v1/utils/json/merge-patch` | `JsonController.mergePatch` | `@PostMapping("/merge-patch")` | `JsonMergePatchRequest` | `JsonMergePatchResponse` | `JSON_MERGE_PATCH` |
| 60 | `POST /api/v1/utils/json/patch` | `JsonController.patch` | `@PostMapping("/patch")` | `JsonPatchRequest` | `JsonPatchResponse` | `—` |
| 61 | `POST /api/v1/utils/json/pointer` | `JsonController.pointer` | `@PostMapping("/pointer")` | `JsonPointerRequest` | `JsonPointerResponse` | `JSON_POINTER` |
| 62 | `POST /api/v1/utils/json/to-csv` | `JsonController.toCsv` | `@PostMapping("/to-csv")` | `JsonToCsvRequest` | `JsonToCsvResponse` | `JSON_TO_CSV` |
| 63 | `POST /api/v1/utils/json/from-csv` | `JsonController.fromCsv` | `@PostMapping("/from-csv")` | `JsonFromCsvRequest` | `JsonFromCsvResponse` | `JSON_FROM_CSV` |
| 64 | `POST /api/v1/utils/json/csv-to-json` | `JsonController.csvToJson` | `@PostMapping("/csv-to-json")` | `JsonCsvRequest` | `JsonCsvResponse` | `JSON_CSV_TO_JSON` |
| 65 | `POST /api/v1/utils/json/to-ndjson` | `JsonController.toNdjson` | `@PostMapping("/to-ndjson")` | `JsonToNdjsonRequest` | `JsonToNdjsonResponse` | `JSON_TO_NDJSON` |
| 66 | `POST /api/v1/utils/json/from-ndjson` | `JsonController.fromNdjson` | `@PostMapping("/from-ndjson")` | `JsonFromNdjsonRequest` | `JsonFromNdjsonResponse` | `JSON_FROM_NDJSON` |
| 67 | `POST /api/v1/utils/json/diff` | `JsonController.diff` | `@PostMapping("/diff")` | `JsonDiffRequest` | `JsonDiffResponse` | `JSON_DIFF` |
| 68 | `GET /api/v1/utils/rate-limit/status` | `RateLimitStatusController.status` | `@GetMapping("/rate-limit/status")` | `—` | `RateLimitStatusResponse` | `—` |
| 69 | `GET /api/v1/utils/resilience` | `ResilienceController.state` | `@GetMapping` | `—` | `ResilienceResponse` | `—` |
| 70 | `POST /api/v1/utils/resilience/probe` | `ResilienceController.probe` | `@PostMapping("/probe")` | `—` | `CircuitBreaker.ProbeResult` | `—` |
| 71 | `GET /api/v1/utils/maintenance/scheduler` | `SchedulerStatusController.schedulerStatus` | `@GetMapping("/scheduler")` | `—` | `Map<String, Object>` | `—` |
| 72 | `GET /api/v1/utils/maintenance/passes` | `SchedulerStatusController.maintenancePasses` | `@GetMapping("/passes")` | `—` | `MaintenancePassesResponse` | `—` |
| 73 | `POST /api/v1/utils/maintenance/passes/{pass}/reset` | `SchedulerStatusController.resetPass` | `@PostMapping("/passes/{pass}/reset")` | `PassResetRequest` | `MaintenancePassesResponse.Row` | `—` |
| 74 | `POST /api/v1/utils/maintenance/passes/{pass}/detach` | `SchedulerStatusController.detachAbandonedAttempt` | `@PostMapping("/passes/{pass}/detach")` | `PassDetachRequest` | `MaintenancePassesResponse.Row` | `—` |
| 75 | `POST /api/v1/utils/text/transform` | `TextController.transform` | `@PostMapping("/transform")` | `TextTransformRequest` | `TextTransformResponse` | `TEXT_TRANSFORM` |
| 76 | `POST /api/v1/utils/text/normalize` | `TextController.normalize` | `@PostMapping("/normalize")` | `TextNormalizeRequest` | `TextNormalizeResponse` | `TEXT_NORMALIZE` |
| 77 | `POST /api/v1/utils/text/replace` | `TextController.replace` | `@PostMapping("/replace")` | `TextReplaceRequest` | `TextReplaceResponse` | `TEXT_REPLACE` |
| 78 | `POST /api/v1/utils/text/html-entities` | `TextController.htmlEntities` | `@PostMapping("/html-entities")` | `TextHtmlEntitiesRequest` | `TextHtmlEntitiesResponse` | `TEXT_HTML_ENTITIES` |
| 79 | `POST /api/v1/utils/text/stats` | `TextController.stats` | `@PostMapping("/stats")` | `TextStatsRequest` | `TextStatsResponse` | `TEXT_STATS` |
| 80 | `POST /api/v1/utils/text/truncate` | `TextController.truncate` | `@PostMapping("/truncate")` | `TextTruncateRequest` | `TextTruncateResponse` | `TEXT_TRUNCATE` |
| 81 | `POST /api/v1/utils/text/word-frequency` | `TextController.wordFrequency` | `@PostMapping("/word-frequency")` | `TextWordFrequencyRequest` | `TextWordFrequencyResponse` | `TEXT_WORD_FREQUENCY` |
| 82 | `POST /api/v1/utils/text/similarity` | `TextController.similarity` | `@PostMapping("/similarity")` | `TextSimilarityRequest` | `TextSimilarityResponse` | `TEXT_SIMILARITY` |
| 83 | `POST /api/v1/utils/text/diff` | `TextController.diff` | `@PostMapping("/diff")` | `TextDiffRequest` | `TextDiffResponse` | `TEXT_DIFF` |
| 84 | `POST /api/v1/utils/text/matches` | `TextController.matches` | `@PostMapping("/matches")` | `TextMatchRequest` | `TextMatchResponse` | `TEXT_REGEX_MATCHES` |
| 85 | `POST /api/v1/utils/text/wrap` | `TextController.wrap` | `@PostMapping("/wrap")` | `TextWrapRequest` | `TextWrapResponse` | `TEXT_WRAP` |
| 86 | `POST /api/v1/utils/text/lines` | `TextController.lines` | `@PostMapping("/lines")` | `TextLinesRequest` | `TextLinesResponse` | `TEXT_LINES` |
| 87 | `POST /api/v1/utils/crypto/pbkdf2` | `CryptoController.pbkdf2` | `@PostMapping("/pbkdf2")` | `Pbkdf2Request` | `Pbkdf2Response` | `CRYPTO_PBKDF2` |
| 88 | `POST /api/v1/utils/crypto/totp` | `CryptoController.totp` | `@PostMapping("/totp")` | `TotpRequest` | `TotpResponse` | `CRYPTO_TOTP` |
| 89 | `POST /api/v1/utils/crypto/hmac/verify` | `CryptoController.hmacVerify` | `@PostMapping("/hmac/verify")` | `HmacVerifyRequest` | `HmacVerifyResponse` | `CRYPTO_HMAC_VERIFY` |
| 90 | `POST /api/v1/utils/crypto/idn` | `CryptoController.idn` | `@PostMapping("/idn")` | `IdnRequest` | `IdnResponse` | `CRYPTO_IDN` |
| 91 | `POST /api/v1/utils/crypto/uuid/v5` | `CryptoController.uuidV5` | `@PostMapping("/uuid/v5")` | `UuidV5Request` | `UuidV5Response` | `CRYPTO_UUID_V5` |
| 92 | `GET /api/v1/utils/crypto/random` | `CryptoController.random` | `@GetMapping("/random")` | `—` | `RandomResponse` | `—` |
| 93 | `POST /api/v1/utils/json/escape` | `JsonController.escape` | `@PostMapping("/escape")` | `JsonEscapeRequest` | `JsonEscapeResponse` | `JSON_ESCAPE` |
| 94 | `POST /api/v1/utils/json/unescape` | `JsonController.unescape` | `@PostMapping("/unescape")` | `JsonUnescapeRequest` | `JsonUnescapeResponse` | `JSON_UNESCAPE` |
| 95 | `POST /api/v1/utils/maintenance/suspend` | `SchedulerStatusController.suspend` | `@PostMapping("/suspend")` | `SuspendRequest` | `MaintenanceSuspensionResponse` | `—` |
| 96 | `POST /api/v1/utils/maintenance/resume` | `SchedulerStatusController.resume` | `@PostMapping("/resume")` | `ResumeRequest` | `MaintenanceSuspensionResponse` | `—` |
| 97 | `POST /api/v1/utils/maintenance/passes/{pass}/suspend` | `SchedulerStatusController.suspendPass` | `@PostMapping("/passes/{pass}/suspend")` | `SuspendRequest` | `MaintenancePassSuspensionResponse` | `—` |
| 98 | `POST /api/v1/utils/maintenance/passes/{pass}/resume` | `SchedulerStatusController.resumePass` | `@PostMapping("/passes/{pass}/resume")` | `ResumeRequest` | `MaintenancePassSuspensionResponse` | `—` |
| 99 | `POST /api/v1/utils/resilience/reset` | `ResilienceController.reset` | `@PostMapping("/reset")` | `—` | `FingerprintResetResponse` | `—` |
| 100 | `GET /api/v1/utils/audit/replay-resets` | `AuditController.replayResets` | `@GetMapping("/replay-resets")` | `—` | `List<Map<String, Object>>` | `—` |
| 101 | `POST /api/v1/utils/audit/entries/{id}/replay/reset` | `AuditController.resetReplayQuarantine` | `@PostMapping("/entries/{id}/replay/reset")` | `AuditReplayQuarantineResetRequest` | `Map<String, Object>` | `—` |
| 102 | `GET /api/v1/utils/contact/submissions/purges` | `ContactController.purges` | `@GetMapping("/purges")` | `—` | `ContactPurgeLogResponse` | `—` |
| 103 | `POST /api/v1/utils/json/summary` | `JsonController.summary` | `@PostMapping("/summary")` | `JsonSummaryRequest` | `JsonSummaryResponse` | `JSON_SUMMARY` |
| 104 | `POST /api/v1/utils/text/pad` | `TextController.pad` | `@PostMapping("/pad")` | `TextPadRequest` | `TextPadResponse` | `TEXT_PAD` |
| 105 | `GET /api/v1/utils/bulkhead/quarantine` | `BulkheadStatusController.quarantine` | `@GetMapping("/bulkhead/quarantine")` | `—` | `BulkheadQuarantineListResponse` | `—` |
| 106 | `POST /api/v1/utils/bulkhead/quarantine/{quarantineId}/reset` | `BulkheadStatusController.resetQuarantine` | `@PostMapping("/bulkhead/quarantine/{quarantineId}/reset")` | `BulkheadQuarantineResetRequest` | `BulkheadQuarantineResetResponse` | `—` |
| 107 | `POST /api/v1/utils/crypto/base85` | `CryptoController.base85` | `@PostMapping("/base85")` | `Base85Request` | `Base85Response` | `CRYPTO_BASE85` |
| 108 | `POST /api/v1/utils/audit/entries/{id}/replay/suspend` | `AuditController.suspendReplay` | `@PostMapping("/entries/{id}/replay/suspend")` | `AuditReplaySuspendRequest` | `AuditEntry` | `AUDIT_REPLAY_SUSPEND` |
| 109 | `POST /api/v1/utils/audit/entries/{id}/replay/resume` | `AuditController.resumeReplay` | `@PostMapping("/entries/{id}/replay/resume")` | `AuditReplayResumeRequest` | `AuditEntry` | `AUDIT_REPLAY_RESUME` |
| 110 | `POST /api/v1/utils/crypto/uuid/v3` | `CryptoController.uuidV3` | `@PostMapping("/uuid/v3")` | `UuidV3Request` | `UuidV3Response` | `CRYPTO_UUID_V3` |
| 111 | `POST /api/v1/utils/json/patch/generate` | `JsonController.generatePatch` | `@PostMapping("/patch/generate")` | `JsonGeneratePatchRequest` | `JsonGeneratePatchResponse` | `JSON_PATCH_GENERATE` |
| 145 | `POST /api/v1/utils/json/merge-patch/generate` | `JsonController.generateMergePatch` | `@PostMapping("/merge-patch/generate")` | `JsonMergePatchGenerateRequest` | `JsonMergePatchGenerateResponse` | `JSON_MERGE_PATCH_GENERATE` |
| 112 | `POST /api/v1/utils/crypto/base45` | `CryptoController.base45` | `@PostMapping("/base45")` | `Base45Request` | `Base45Response` | `CRYPTO_BASE45` |
| 113 | `POST /api/v1/utils/crypto/jwt/verify` | `CryptoController.jwtVerify` | `@PostMapping("/jwt/verify")` | `JwtVerifyRequest` | `JwtVerifyResponse` | `CRYPTO_JWT_VERIFY` |
| 114 | `POST /api/v1/utils/crypto/jwt/sign` | `CryptoController.jwtSign` | `@PostMapping("/jwt/sign")` | `JwtSignRequest` | `JwtSignResponse` | `CRYPTO_JWT_SIGN` |
| 115 | `GET /api/v1/utils/contact/dispatch` | `ContactDispatchGateController.gate` | `@GetMapping` | `—` | `ContactDispatchGateResponse` | `—` |
| 116 | `POST /api/v1/utils/contact/dispatch/suspend` | `ContactDispatchGateController.suspend` | `@PostMapping("/suspend")` | `ContactDispatchSuspendRequest` | `ContactDispatchGateResponse` | `—` |
| 117 | `POST /api/v1/utils/contact/dispatch/resume` | `ContactDispatchGateController.resume` | `@PostMapping("/resume")` | `ContactDispatchResumeRequest` | `ContactDispatchGateResponse` | `—` |
| 118 | `POST /api/v1/utils/contact/dispatch/clients` | `ContactDispatchGateController.suspendClient` | `@PostMapping("/clients")` | `ContactClientDispatchSuspendRequest` | `ContactClientDispatchGateResponse` | `—` |
| 119 | `GET /api/v1/utils/contact/dispatch/clients` | `ContactDispatchGateController.clientGates` | `@GetMapping("/clients")` | `—` | `List<ContactClientDispatchGateResponse>` | `—` |
| 120 | `POST /api/v1/utils/contact/dispatch/clients/{suspensionId}/resume` | `ContactDispatchGateController.resumeClient` | `@PostMapping("/clients/{suspensionId}/resume")` | `—` | `ContactClientDispatchGateResponse` | `—` |
| 121 | `GET /api/v1/utils/jobs/force-cancels` | `BatchJobController.forceCancels` | `@GetMapping("/force-cancels")` | `—` | `List<JobForceCancelRecord>` | `—` |
| 122 | `POST /api/v1/utils/jobs/{jobId}/force-cancel` | `BatchJobController.forceCancel` | `@PostMapping("/{jobId}/force-cancel")` | `JobForceCancelRequest` | `BatchHashJobResponse` | `—` |
| 123 | `GET /api/v1/utils/jobs/admission-gate` | `JobAdmissionGateController.admissionGate` | `@GetMapping` | `—` | `JobAdmissionGateResponse` | `—` |
| 124 | `POST /api/v1/utils/jobs/admission-gate/suspend` | `JobAdmissionGateController.suspendAdmissionGate` | `@PostMapping("/suspend")` | `JobAdmissionSuspendRequest` | `JobAdmissionGateResponse` | `—` |
| 125 | `POST /api/v1/utils/jobs/admission-gate/resume` | `JobAdmissionGateController.resumeAdmissionGate` | `@PostMapping("/resume")` | `JobAdmissionResumeRequest` | `JobAdmissionGateResponse` | `—` |
| 126 | `POST /api/v1/utils/jobs/admission-gate/clients` | `JobAdmissionGateController.suspendClientAdmissionGate` | `@PostMapping("/clients")` | `JobClientAdmissionSuspendRequest` | `JobClientAdmissionGateResponse` | `—` |
| 127 | `GET /api/v1/utils/jobs/admission-gate/clients` | `JobAdmissionGateController.clientAdmissionGates` | `@GetMapping("/clients")` | `—` | `List<JobClientAdmissionGateResponse>` | `—` |
| 128 | `POST /api/v1/utils/jobs/admission-gate/clients/{suspensionId}/resume` | `JobAdmissionGateController.resumeClientAdmissionGate` | `@PostMapping("/clients/{suspensionId}/resume")` | `—` | `JobClientAdmissionGateResponse` | `—` |
| 129 | `POST /api/v1/utils/contact/submissions/{id}/abort` | `ContactController.abort` | `@PostMapping("/{id}/abort")` | `ContactAbortRequest` | `ContactSubmissionResponse` | `CONTACT_SUBMIT` |
| 130 | `POST /api/v1/utils/contact/submissions/{id}/purge` | `ContactController.purge` | `@PostMapping("/{id}/purge")` | `ContactPurgeRequest` | `ContactPurgeRecord` | `—` |
| 131 | `GET /api/v1/utils/contact/submissions/aborts` | `ContactController.abortLog` | `@GetMapping("/aborts")` | `—` | `ContactAbortLogResponse` | `—` |
| 132 | `GET /api/v1/utils/datetime/leap-year` | `DateTimeController.leapYear` | `@GetMapping("/leap-year")` | `—` | `DateTimeLeapYearResponse` | `—` |
| 133 | `POST /api/v1/utils/crypto/aes/encrypt` | `CryptoController.aesEncrypt` | `@PostMapping("/aes/encrypt")` | `AesEncryptRequest` | `AesEncryptResponse` | `CRYPTO_AES_ENCRYPT` |
| 134 | `POST /api/v1/utils/crypto/aes/decrypt` | `CryptoController.aesDecrypt` | `@PostMapping("/aes/decrypt")` | `AesDecryptRequest` | `AesDecryptResponse` | `CRYPTO_AES_DECRYPT` |
| 135 | `POST /api/v1/utils/contact/submissions/{id}/deadline/extend` | `ContactController.extendDeadline` | `@PostMapping("/{id}/deadline/extend")` | `ContactDeadlineExtendRequest` | `ContactSubmissionResponse` | `CONTACT_SUBMIT` |
| 136 | `GET /api/v1/utils/contact/submissions/deadline-extensions` | `ContactController.deadlineExtensions` | `@GetMapping("/deadline-extensions")` | `—` | `ContactDeadlineExtensionLogResponse` | `—` |
| 137 | `POST /api/v1/utils/json/canonicalize` | `JsonController.canonicalize` | `@PostMapping("/canonicalize")` | `JsonCanonicalizeRequest` | `JsonCanonicalizeResponse` | `JSON_CANONICALIZE` |
| 138 | `POST /api/v1/utils/jobs/{jobId}/pause` | `BatchJobController.pause` | `@PostMapping("/{jobId}/pause")` | `JobPauseRequest` | `BatchHashJobResponse` | `—` |
| 139 | `POST /api/v1/utils/jobs/{jobId}/resume` | `BatchJobController.resume` | `@PostMapping("/{jobId}/resume")` | `JobResumeRequest` | `BatchHashJobResponse` | `—` |
| 140 | `POST /api/v1/utils/audit/entries/{id}/replay/backoff/reset` | `AuditController.resetReplayBackoff` | `@PostMapping("/entries/{id}/replay/backoff/reset")` | `AuditReplayBackoffResetRequest` | `AuditEntry` | `AUDIT_REPLAY_BACKOFF_RESET` |
| 141 | `GET /api/v1/utils/audit/replay-backoffs` | `AuditController.replayBackoffs` | `@GetMapping("/replay-backoffs")` | `—` | `List<ReplayBackoffResetRecord>` | `—` |
| 142 | `GET /api/v1/utils/bulkhead/drain` | `BulkheadStatusController.drainGate` | `@GetMapping("/bulkhead/drain")` | `—` | `BulkheadDrainGateResponse` | `—` |
| 143 | `POST /api/v1/utils/bulkhead/drain/suspend` | `BulkheadStatusController.suspendDrain` | `@PostMapping("/bulkhead/drain/suspend")` | `BulkheadDrainSuspendRequest` | `BulkheadDrainGateResponse` | `—` |
| 144 | `POST /api/v1/utils/bulkhead/drain/resume` | `BulkheadStatusController.resumeDrain` | `@PostMapping("/bulkhead/drain/resume")` | `BulkheadDrainResumeRequest` | `BulkheadDrainGateResponse` | `—` |
| 146 | `POST /api/v1/utils/contact/submissions/{id}/pause` | `ContactController.pause` | `@PostMapping("/{id}/pause")` | `ContactPauseRequest` | `ContactSubmissionResponse` | `—` |
| 147 | `POST /api/v1/utils/contact/submissions/{id}/resume` | `ContactController.resume` | `@PostMapping("/{id}/resume")` | `ContactResumeRequest` | `ContactSubmissionResponse` | `—` |
| 148 | `POST /api/v1/utils/jobs/{jobId}/restart` | `BatchJobController.restart` | `@PostMapping("/{jobId}/restart")` | `JobRestartRequest` | `BatchHashJobResponse` | `BATCH_HASH` |
| 149 | `GET /api/v1/utils/jobs/restarts` | `BatchJobController.restarts` | `@GetMapping("/restarts")` | `—` | `List<JobRestartRecord>` | `—` |
| 150 | `GET /api/v1/utils/contact/submissions/delivery-quarantine` | `ContactController.deliveryQuarantineStatus` | `@GetMapping("/delivery-quarantine")` | `—` | `ContactDeliveryQuarantineStatusResponse` | `—` |
| 151 | `POST /api/v1/utils/contact/submissions/delivery-quarantine/reset` | `ContactController.resetDeliveryQuarantine` | `@PostMapping("/delivery-quarantine/reset")` | `ContactDeliveryQuarantineResetRequest` | `ContactDeliveryQuarantineEntryResponse` | `—` |

The two jobs redrive routes above are documented here because their refusal contract is not implied by the
`@ApiResponses` block alone. `POST /api/v1/utils/jobs/{jobId}/redrive` is the sole exit from an exhausted job: it
accepts only a `FAILED` job whose `attempt == expectedAttempt` (the generation the operator observed, 1-based),
`attempt >= maxAttempts` (the attempt budget must be spent) and `redrives < utiltools.jobs.max-redrives`.
`utiltools.jobs.max-redrives=0` disables the route (always 409).

- `202` with the requeued snapshot: `QUEUED`, `attempt + 1`, `maxAttempts + 1`, `redrives + 1`, the checkpoint of
  already-hashed items preserved (`completedItems` / `succeededItems` and every earlier digest), `failedItems` /
  `itemErrors` / `results` / `error` / lease fields cleared, a fresh `deadlineAt` measured from the redrive instant,
  and the requeued attempt back in the same client lane.
- `400` `VALIDATION_ERROR` — `expectedAttempt` missing, `null` or below 1, raised before the service sees the request.
- `404` `JOB_NOT_FOUND` — unknown or already evicted job id.
- `409` `JOB_RETRY_CONFLICT` — a stale `expectedAttempt`, a non-`FAILED` job, an unspent attempt budget or a spent
  redrive budget; nothing is mutated and nothing is logged.
- `429` `QUEUE_FULL` or `JOB_QUOTA_EXCEEDED` — admission refused; the `FAILED` snapshot is restored exactly and
  neither an attempt nor a redrive is consumed, and no redrive record is appended.
- `GET /api/v1/utils/jobs/redrives` is a pure read of the bounded in-memory redrive log (newest 100 retained, `limit`
  clamped to `1..100`, default `20`): accepted redrives only, newest first, payload-free (`jobId`,
  `previousAttempt`, `newAttempt`, `previousMaxAttempts`, `newMaxAttempts`, `redrives`, `redrivenAt`); an empty log
  answers `200` with an empty list, never `404`. It never journals and never mutates a job.
- Refusal order is `400` → `404` → `409` → `429`; the covering tests are
  `BatchJobControllerTest.shouldRedriveExhaustedJobAndMapEveryRefusal` and
  `BatchJobControllerTest.shouldPersistTheAcceptedRedriveThroughTheRealService`.

The jobs restart route above is documented for the same reason. `POST /api/v1/utils/jobs/{jobId}/restart`
is the sole legal `CANCELLED -> QUEUED` edge of the job state machine: it restarts a cancelled batch-hash
job in place — same `jobId`, idempotency key, stored request, `createdAt` and prior attempt-history rows —
with `{ "expectedAttempt": n, "reason": "..." }` (`expectedAttempt` `@NotNull` `@Min(1)`, `reason`
`@NotBlank`, 1..200 printable non-control characters, `@Size(max = 200)`), so an accidental or premature
cancellation stays recoverable while the original key is still bound to the job.

- `202` with the requeued snapshot: `QUEUED`, `attempt == expectedAttempt + 1` (the new generation fence),
  `maxAttempts` extended to `max(current maxAttempts, new attempt)` only when the new attempt would otherwise
  exceed it, `restarts + 1`, terminal and progress fields cleared, the job back in the same client lane
  through the existing admission, quota and fair-lane paths; exactly one payload-free `JobRestartRecord`
  (`jobId`, `previousAttempt`, `newAttempt`, `previousMaxAttempts`, `newMaxAttempts`, `restarts`, `reason`,
  `restartedAt`) is appended.
- `400` `VALIDATION_ERROR` — raised before the service sees the request; a missing `reason` or a
  missing/`null`/below-1 `expectedAttempt` refuses exactly like the redrive route.
- `404` `JOB_NOT_FOUND` — unknown or already evicted job id.
- `409` `JOB_RESTART_CONFLICT` — a stale `expectedAttempt`, a non-`CANCELLED` job, a spent restart budget
  (`restarts >= utiltools.jobs.max-restarts`; the property defaults to `3` and `0` disables the route): the
  snapshot, budget and log are left byte-identical.
- `409` `JOB_ADMISSION_SUSPENDED` — a global or per-client admission gate is closed: the snapshot is left
  byte-identical, no reservation is leaked and no budget is consumed.
- `429` `QUEUE_FULL` or `JOB_QUOTA_EXCEEDED` — admission or enqueue refused; the exact pre-call `CANCELLED`
  snapshot is restored, every reservation is released exactly once, no attempt and no restart is consumed and
  no restart record is appended.
- Concurrent restarts from one `CANCELLED` generation serialize on the registry lock: exactly one caller
  wins, the losers observe the 409 with the snapshot unchanged. After a successful restart, a
  same-idempotency-key submission resolves to the restarted job's live snapshot, never to a second job or
  the old `CANCELLED` state.
- `GET /api/v1/utils/jobs/restarts` is a pure read of the bounded in-memory restart log (newest 100
  retained, `limit` clamped to `1..100`, default `20`): accepted restarts only, newest first, payload-free;
  an empty log answers `200` with an empty list, never `404`. It never journals and never mutates a job.

The JSON patch generation route above is documented here because its limits and refusal contract are not
implied by the `@ApiResponses` block alone. `POST /api/v1/utils/json/patch/generate` compares `jsonA` with
`jsonB` and answers `200` with `operations` (RFC 6902 `add`/`remove`/`replace` entries), `operationCount`
and `summary`; `jsonA` and `jsonB` are each capped at 1,000,000 characters (`400 VALIDATION_ERROR` past
that cap). Malformed JSON, a document nested deeper than 64 levels, or more than 100 generated operations
return 400 BAD_REQUEST.

The merge-patch generation route is documented for the same reason.
`POST /api/v1/utils/json/merge-patch/generate` answers `200` with `patch` (the deterministic RFC 7396
merge-patch document that turns `jsonA` into `jsonB`, applicable through
`POST /api/v1/utils/json/merge-patch`) and `changed`; `jsonA` and `jsonB` are each capped at 1,000,000
characters (`400 VALIDATION_ERROR` past that cap). Identical objects answer `{}` with `changed=false`, while
identical non-object roots answer an applicable replacement. Malformed JSON and a document nested deeper
than 64 levels return 400 BAD_REQUEST. Because RFC 7396 `null` means delete rather than set, a `jsonB` that
would need a member created with JSON `null` (a key absent from `jsonA` but `null` in `jsonB`, or a `null`
nested inside an object replacement) is refused with 400 BAD_REQUEST carrying
`merge patch cannot represent null at <pointer>: RFC 7396 null means delete rather than set`; deleting an
existing `jsonA` member and a `null` inside an array replacement stay legal. An accepted call is journalled
as `JSON_MERGE_PATCH_GENERATE` and replays to the identical patch.

### 4.4 Journalled operation catalogue
Every `OperationType` constant, its determinism flag and the route that emits it. Constants with no route are listed
explicitly rather than dropped. Verified by `bash tools/check_design_spec.sh --ops`.

| OperationType | Deterministic | Emitting route(s) |
| :------------ | :------------ | :---------------- |
| `DATETIME_CONVERT` | true | `POST /api/v1/utils/datetime/convert` |
| `DATETIME_DIFF` | true | `POST /api/v1/utils/datetime/diff` |
| `DATETIME_SHIFT` | true | `POST /api/v1/utils/datetime/shift` |
| `DATETIME_DURATION` | true | `POST /api/v1/utils/datetime/duration` |
| `DATETIME_BUSINESS_DAYS` | true | `POST /api/v1/utils/datetime/business-days` |
| `DATETIME_BUSINESS_DAYS_BETWEEN` | true | `POST /api/v1/utils/datetime/business-days/between` |
| `DATETIME_RANGE` | true | `POST /api/v1/utils/datetime/range` |
| `DATETIME_OVERLAP` | true | `POST /api/v1/utils/datetime/overlap` |
| `DATETIME_CRON_NEXT` | true | `POST /api/v1/utils/datetime/cron/next` |
| `DATETIME_PARSE` | true | `POST /api/v1/utils/datetime/parse` |
| `DATETIME_CURRENT` | false | `GET /api/v1/utils/datetime/current` |
| `CRYPTO_HASH` | true | `POST /api/v1/utils/crypto/hash` |
| `CRYPTO_BASE64` | true | `POST /api/v1/utils/crypto/base64` |
| `CRYPTO_BASE32` | true | `POST /api/v1/utils/crypto/base32` |
| `CRYPTO_BASE58` | true | `POST /api/v1/utils/crypto/base58` |
| `CRYPTO_BASE85` | true | `POST /api/v1/utils/crypto/base85` |
| `CRYPTO_BASE45` | true | `POST /api/v1/utils/crypto/base45` |
| `CRYPTO_HEX` | true | `POST /api/v1/utils/crypto/hex` |
| `CRYPTO_CHECKSUM` | true | `POST /api/v1/utils/crypto/checksum` |
| `CRYPTO_URL` | true | `POST /api/v1/utils/crypto/url` |
| `CRYPTO_URL_PARSE` | true | `POST /api/v1/utils/crypto/url/parse` |
| `CRYPTO_JWT_DECODE` | true | `POST /api/v1/utils/crypto/jwt/decode` |
| `CRYPTO_JWT_VERIFY` | true | `POST /api/v1/utils/crypto/jwt/verify` |
| `CRYPTO_JWT_SIGN` | true | `POST /api/v1/utils/crypto/jwt/sign` |
| `CRYPTO_UUID` | false | `GET /api/v1/utils/crypto/uuid` |
| `CRYPTO_TOTP` | false | `POST /api/v1/utils/crypto/totp` |
| `CRYPTO_PBKDF2` | true | `POST /api/v1/utils/crypto/pbkdf2` |
| `CRYPTO_AES_ENCRYPT` | false | `POST /api/v1/utils/crypto/aes/encrypt` |
| `CRYPTO_AES_DECRYPT` | false | `POST /api/v1/utils/crypto/aes/decrypt` |
| `JSON_FORMAT` | true | `POST /api/v1/utils/json/format` |
| `JSON_VALIDATE` | true | `POST /api/v1/utils/json/validate` |
| `JSON_QUERY` | true | `POST /api/v1/utils/json/query` |
| `JSON_QUERY_FALLBACK` | false | same route as `JSON_QUERY` (stale-answer branch of `POST /api/v1/utils/json/query`) |
| `JSON_FLATTEN` | true | `POST /api/v1/utils/json/flatten` |
| `JSON_UNFLATTEN` | true | `POST /api/v1/utils/json/unflatten` |
| `JSON_MERGE_PATCH` | true | `POST /api/v1/utils/json/merge-patch` |
| `JSON_MERGE_PATCH_GENERATE` | true | `POST /api/v1/utils/json/merge-patch/generate` |
| `JSON_TO_CSV` | true | `POST /api/v1/utils/json/to-csv` |
| `JSON_FROM_CSV` | true | `POST /api/v1/utils/json/from-csv` |
| `JSON_CSV_TO_JSON` | true | `POST /api/v1/utils/json/csv-to-json` |
| `JSON_TO_NDJSON` | true | `POST /api/v1/utils/json/to-ndjson` |
| `JSON_FROM_NDJSON` | true | `POST /api/v1/utils/json/from-ndjson` |
| `JSON_DIFF` | true | `POST /api/v1/utils/json/diff` |
| `JSON_POINTER` | true | `POST /api/v1/utils/json/pointer` |
| `JSON_SUMMARY` | true | `POST /api/v1/utils/json/summary` |
| `JSON_CANONICALIZE` | true | `POST /api/v1/utils/json/canonicalize` |
| `JSON_PATCH_GENERATE` | true | `POST /api/v1/utils/json/patch/generate` |
| `TEXT_TRANSFORM` | true | `POST /api/v1/utils/text/transform` |
| `TEXT_STATS` | true | `POST /api/v1/utils/text/stats` |
| `TEXT_REPLACE` | true | `POST /api/v1/utils/text/replace` |
| `TEXT_NORMALIZE` | true | `POST /api/v1/utils/text/normalize` |
| `TEXT_HTML_ENTITIES` | true | `POST /api/v1/utils/text/html-entities` |
| `TEXT_TRUNCATE` | true | `POST /api/v1/utils/text/truncate` |
| `TEXT_WORD_FREQUENCY` | true | `POST /api/v1/utils/text/word-frequency` |
| `TEXT_SIMILARITY` | true | `POST /api/v1/utils/text/similarity` |
| `TEXT_DIFF` | true | `POST /api/v1/utils/text/diff` |
| `TEXT_REGEX_MATCHES` | true | `POST /api/v1/utils/text/matches` |
| `TEXT_WRAP` | true | `POST /api/v1/utils/text/wrap` |
| `TEXT_LINES` | true | `POST /api/v1/utils/text/lines` |
| `TEXT_PAD` | true | `POST /api/v1/utils/text/pad` |
| `BATCH_HASH` | false | `POST /api/v1/utils/jobs/hash` |
| `BATCH_HASH` | false | `POST /api/v1/utils/jobs/{jobId}/retry` |
| `BATCH_HASH` | false | `POST /api/v1/utils/jobs/{jobId}/heartbeat` |
| `BATCH_HASH` | false | `POST /api/v1/utils/jobs/{jobId}/redrive` |
| `CONTACT_SUBMIT` | false | `POST /api/v1/utils/contact/submissions` |
| `CONTACT_SUBMIT` | false | `POST /api/v1/utils/contact/submissions/{id}/retry` |
| `CONTACT_SUBMIT` | false | `POST /api/v1/utils/contact/submissions/{id}/redrive` |
| `CONTACT_HEARTBEAT` | false | `POST /api/v1/utils/contact/submissions/{id}/heartbeat` |
| `CRYPTO_HMAC_VERIFY` | true | `POST /api/v1/utils/crypto/hmac/verify` |
| `CRYPTO_IDN` | true | `POST /api/v1/utils/crypto/idn` |
| `CRYPTO_UUID_V5` | true | `POST /api/v1/utils/crypto/uuid/v5` |
| `CRYPTO_UUID_V3` | true | `POST /api/v1/utils/crypto/uuid/v3` |
| `JSON_ESCAPE` | true | `POST /api/v1/utils/json/escape` |
| `JSON_UNESCAPE` | true | `POST /api/v1/utils/json/unescape` |
| `MAINTENANCE_SCHEDULER_REJECT` | false | defined, not routed — emitted by `MaintenanceSchedulerRejectHandler.rejectedExecution` on the submitting thread when the shared `MaintenanceTaskScheduler` pool refuses a task; no controller route submits to that pool today, and the caller still sees the refusal as `429 RESOURCE_EXHAUSTED` with the same `requestId` as the journal entry |
| `AUDIT_REPLAY_SUSPEND` | false | `POST /api/v1/utils/audit/entries/{id}/replay/suspend` |
| `AUDIT_REPLAY_RESUME` | false | `POST /api/v1/utils/audit/entries/{id}/replay/resume` |
| `AUDIT_REPLAY_BACKOFF_RESET` | false | `POST /api/v1/utils/audit/entries/{id}/replay/backoff/reset` |

---

## 5. Error Handling & Validation
- Jakarta Validation annotations (`@NotBlank`, `@NotNull`, `@Min`, `@Max`, `@Pattern`).
- MethodArgumentNotValidException caught by `@RestControllerAdvice` returning field errors.
- Business exception handling for invalid timezones (`ZoneRulesException`), unsupported algorithms (`NoSuchAlgorithmException`), corrupted Base64/PEM input (`IllegalArgumentException`), and JSON syntax errors (`JsonProcessingException`).
- Journal and job/contact conflicts surface as `409` (`ReapConflictException`, `ReplayConflictException`,
  `PassResetConflictException`, `IdempotencyConflictException`, `JobRetryConflictException`,
  `ContactTransitionConflictException`, `ContactDispatchSuspendedException` (`409
  CONTACT_DISPATCH_SUSPENDED`) and `ContactDispatchGateConflictException` (`409
  CONTACT_DISPATCH_GATE_CONFLICT`, with `details.kind` `ALREADY_SUSPENDED`, `TOKEN_MISMATCH`,
  `NOT_SUSPENDED`, `PROCESS_WIDE_GATE_ACTIVE` or the per-client `CLIENT_GATE_CAPACITY_EXCEEDED`));
  `404` for `AuditEntryNotFoundException`, `JobNotFoundException`,
  `ContactSubmissionNotFoundException`.
- `429` carries the rate-limit envelope (`RateLimitHeaders`, `ContactQuotaExceededException`,
  `JobQuotaExceededException`); `503` is returned by an open circuit (`CircuitBreakerOpenException`) and by a full
  jobs/contact queue (`JobQueueFullException`, `ContactQueueFullException`).
- `413 PAYLOAD_TOO_LARGE` (`PAYLOAD_TOO_LARGE`) is written by `RequestBodyLimitFilter` — not by an
  exception handler — for an `/api/v1/utils/*` request body above
  `utiltools.http.max-request-body-bytes`: message `Request body exceeds the configured limit`,
  `details` carries only `limitBytes` and `observedBytes` (`0` for a header-only rejection), the
  response keeps the `X-Request-Id` assigned by `RequestIdFilter`, and no controller, journal entry,
  job or contact submission is produced.

---

## 6. Testing Strategy
- Unit tests for services:
  - `DateTimeServiceTest`: Timezone shifts, epoch conversions, edge-case durations.
  - `CryptoServiceTest`: Known vectors for SHA-256 / MD5 / HMAC, Base64 roundtrip, UUID format verification.
  - `JsonServiceTest`: Valid vs malformed JSON, pretty-printing, complex JSONPath queries.
- MockMvc Integration tests:
  - `DateTimeControllerTest`: HTTP endpoint testing with JSON payloads and error cases.
  - `CryptoControllerTest`: HTTP endpoint testing for hashing and UUID generation.
  - `JsonControllerTest`: HTTP endpoint testing for formatting, validation, and JSONPath extraction.
- Cross-checks:
  - `tools/check_design_spec.sh --all`: this document against `src/main` (packages, files, routes, DTOs, operations).
  - `tools/check_discovery_report.sh`: the discovery report's evidence blocks.
- End-to-end verification:
  - Application startup check and curl tests against running server.
