# Changelog

## [v0.163.0] - 2026-12-07

- Contact `CONTACT_SUBMIT` audit entries now carry the request id captured when the attempt was admitted on the caller thread instead of the synthetic `submissionId:attempt-N` (UTILTOOLS-170).
- Automatic retries admitted by the retry scanner journal the fixed `contact-auto-retry` marker, so ambient request ids are never inherited (UTILTOOLS-170).
- Pooled workers install and clear the attempt's request id around dispatch; no `ThreadLocal` leakage between reused threads (UTILTOOLS-170).

