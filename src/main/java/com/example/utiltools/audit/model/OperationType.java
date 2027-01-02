package com.example.utiltools.audit.model;

/** The journalled utility operations and whether they are deterministic. */
public enum OperationType {

    DATETIME_CONVERT(true),
    DATETIME_DIFF(true),
    DATETIME_SHIFT(true),
    DATETIME_DURATION(true),
    DATETIME_BUSINESS_DAYS(true),
    DATETIME_BUSINESS_DAYS_BETWEEN(true),
    DATETIME_RANGE(true),
    DATETIME_OVERLAP(true),
    DATETIME_CRON_NEXT(true),
    DATETIME_PARSE(true),
    DATETIME_CURRENT(false),
    CRYPTO_HASH(true),
    CRYPTO_HMAC_VERIFY(true),
    CRYPTO_PBKDF2(true),
    CRYPTO_BASE64(true),
    CRYPTO_BASE32(true),
    CRYPTO_BASE58(true),
    CRYPTO_BASE85(true),
    CRYPTO_BASE45(true),
    CRYPTO_HEX(true),
    CRYPTO_CHECKSUM(true),
    CRYPTO_URL(true),
    CRYPTO_URL_PARSE(true),
    CRYPTO_IDN(true),
    CRYPTO_JWT_DECODE(true),
    // A pure MAC check over the retained request (no clock, no randomness): replay re-verifies the
    // stored token byte-identically instead of trusting the stored verdict.
    CRYPTO_JWT_VERIFY(true),
    // The header, payload and MAC are a pure function of the retained request (no clock, no
    // randomness): replay re-signs the stored request to the byte-identical token.
    CRYPTO_JWT_SIGN(true),
    CRYPTO_UUID(false),
    // UUIDv3 is a pure function of the journalled namespace and name (MD5, no clock, no randomness),
    // so a stored entry replays byte-identically.
    CRYPTO_UUID_V3(true),
    CRYPTO_UUID_V5(true),
    // A TOTP step is wall-clock dependent (the default timestamp comes from the service clock), so a
    // journalled entry can never be replayed as if it were the same live evaluation.
    CRYPTO_TOTP(false),
    // AES-GCM encryption draws a fresh 12-byte IV from SecureRandom on every call, so a journalled entry
    // can never replay as if it were the same live evaluation (a replayed encrypt would also mint a
    // second ciphertext the stored entry does not know about).
    CRYPTO_AES_ENCRYPT(false),
    // AES-GCM decryption is journalled for auditability only: replaying it would republish plaintext into
    // the audit trail, so it is non-replayable.
    CRYPTO_AES_DECRYPT(false),
    JSON_FORMAT(true),
    JSON_VALIDATE(true),
    JSON_QUERY(true),
    // An opt-in stale answer is a cached last-known-good result, not a fresh deterministic
    // evaluation: non-deterministic so it can never replay as if it were a live query.
    JSON_QUERY_FALLBACK(false),
    JSON_FLATTEN(true),
    JSON_UNFLATTEN(true),
    JSON_MERGE_PATCH(true),
    // A pure function of the retained request (no clock, no randomness, no secret): the emitted
    // merge-patch document replays identically, so a stored entry verifies as VERIFIED.
    JSON_MERGE_PATCH_GENERATE(true),
    JSON_TO_CSV(true),
    JSON_FROM_CSV(true),
    JSON_CSV_TO_JSON(true),
    JSON_TO_NDJSON(true),
    JSON_FROM_NDJSON(true),
    JSON_DIFF(true),
    JSON_PATCH_GENERATE(true),
    JSON_POINTER(true),
    JSON_ESCAPE(true),
    JSON_UNESCAPE(true),
    JSON_SUMMARY(true),
    // A pure function of the retained request (no clock, no randomness, no secret): the JCS byte
    // sequence replays identically, so a stored entry verifies as VERIFIED byte-for-byte.
    JSON_CANONICALIZE(true),
    TEXT_TRANSFORM(true),
    TEXT_STATS(true),
    TEXT_REPLACE(true),
    TEXT_NORMALIZE(true),
    TEXT_HTML_ENTITIES(true),
    TEXT_TRUNCATE(true),
    TEXT_WORD_FREQUENCY(true),
    TEXT_SIMILARITY(true),
    TEXT_DIFF(true),
    TEXT_REGEX_MATCHES(true),
    TEXT_WRAP(true),
    TEXT_LINES(true),
    TEXT_PAD(true),
    BATCH_HASH(false),
    // A contact submission's dispatch attempt is non-deterministic end to end: delivery has a
    // wall-clock lease, a retry budget, and an out-of-scope dispatcher seam, so the entry never
    // replays as if it were a live evaluation (like BATCH_HASH and DATETIME_CURRENT).
    CONTACT_SUBMIT(false),
    // A heartbeat only extends a wall-clock execution lease that the reaper already owns; a
    // replayed renewal would extend a lease that no longer exists, so it is non-replayable.
    CONTACT_HEARTBEAT(false),
    // A refusal is an observation of pool saturation at one instant, not a deterministic operation
    // with a retained request, so it is journalled for visibility only and never replayable.
    MAINTENANCE_SCHEDULER_REJECT(false),
    // An operator transition on a replay claim: visibility only, never replayable.
    AUDIT_REPLAY_SUSPEND(false),
    AUDIT_REPLAY_RESUME(false),
    // An operator transition on a replay backoff: visibility only, never replayable.
    AUDIT_REPLAY_BACKOFF_RESET(false);

    private final boolean deterministic;

    OperationType(boolean deterministic) {
        this.deterministic = deterministic;
    }

    public boolean isDeterministic() {
        return deterministic;
    }
}
