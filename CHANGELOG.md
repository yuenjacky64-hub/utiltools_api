# Changelog

## [v0.151.0] - 2026-12-06

- `POST /api/v1/utils/crypto/url` now caps `content` at 8192 characters at both the DTO (`@Size`, 400 VALIDATION_ERROR) and service (`CRYPTO_MAX_CONTENT_LENGTH` guard, 400 BAD_REQUEST) layers, matching every sibling crypto codec and `/url/parse`.
- README crypto endpoint table, the URL percent-encoding section and the `/url` OpenAPI description now state the 8192-character bound and both rejection paths.
- New tests: `shouldRejectOverCapUrlContentForEncodeAndDecode`, `shouldNotJournalOverCapUrlRequests`, `shouldAcceptAtCapUrlContent`, `urlShouldEnforceContentCapInServiceGuard` (110 crypto tests green).

## [v0.150.0] - 2026-12-06

- `POST /api/v1/utils/crypto/url` now caps `content` at 8192 characters at both the DTO (`@Size`, 400 VALIDATION_ERROR) and service (`CRYPTO_MAX_CONTENT_LENGTH` guard, 400 BAD_REQUEST) layers, matching every sibling crypto codec and `/url/parse`.
- README crypto endpoint table, the URL percent-encoding section and the `/url` OpenAPI description now state the 8192-character bound and both rejection paths.
- New tests: `shouldRejectOverCapUrlContentForEncodeAndDecode`, `shouldNotJournalOverCapUrlRequests`, `shouldAcceptAtCapUrlContent`, `urlShouldEnforceContentCapInServiceGuard` (110 crypto tests green).

