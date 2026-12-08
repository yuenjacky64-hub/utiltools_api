# Changelog

## [v0.184.0] - 2026-12-08

- POST /api/v1/utils/json/query now selects its circuit breaker machine from the optional X-Client-Fingerprint header; absent/blank/malformed maps to the default machine (never a 400).
- JsonService.query(JsonQueryRequest, String) executes via circuitBreaker.execute(fingerprint, ...); the one-arg query(request) stays a default-machine delegate and the content-addressed stale-fallback cache is unchanged.
- JSON_QUERY / JSON_QUERY_FALLBACK entries journal the normalized fingerprint alongside the query in an internal wrapper; the public JsonQueryRequest body schema is untouched.
- Audit replay of a stored JSON query runs through the query engine, not the live breaker, so an OPEN fingerprint cannot flip a SUCCEEDED entry to FAILED and replay moves no counters or cache state.
- README route docs and the /json/query OpenAPI description document the per-fingerprint isolation.

