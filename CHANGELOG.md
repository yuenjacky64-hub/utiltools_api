# Changelog

## [v0.172.0] - 2026-12-07

- POST /api/v1/utils/contact/submissions/{id}/purge removes a generation-fenced DEAD_LETTERED row and appends one payload-free tombstone
- GET /api/v1/utils/contact/submissions/purges lists the bounded tombstone log newest-first (capacity utiltools.contact.purge-tombstone-capacity, default 100)
- GET /submissions/quarantine-status now reports purgedCount from the same registry snapshot
- A legal purge releases the idempotency key and quota charge; live, retryable, terminal and stale rows are refused with 409 and stay byte-identical

