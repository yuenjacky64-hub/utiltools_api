# Changelog

## [v0.175.0] - 2026-12-07

- Add optional `deadlineSeconds` (`@Min(1)`/`@Max(3600)`) to `POST /api/v1/utils/contact/submissions` and server default `utiltools.contact.default-deadline-seconds` (`0` = disabled, `0..3600`).
- Freeze `deadlineAt = admittedAt + effectiveSeconds` per submission; include the effective deadline in the idempotency fingerprint (`409 CONTACT_IDEMPOTENCY_CONFLICT` on mismatch) and project `deadlineAt` in the response (null-omitted).
- Extend the guarded `reapScheduled` pass so deadline expiry wins over lease expiry: exactly one `FAILED` transition with the new bounded code `CONTACT_DEADLINE_EXCEEDED`, cleared heartbeat/lease/nextRetry, one journal close and one quota release.
- Make `retry`/`redrive`/`heartbeat`/`admitAutomaticRetry` and the retry scan deadline-aware; late dispatcher completions are fenced by the existing generation check.

