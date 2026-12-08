package com.example.utiltools.audit.model;

import com.example.utiltools.json.dto.JsonQueryRequest;

/**
 * Internal journal value for {@code JSON_QUERY} / {@code JSON_QUERY_FALLBACK}: the caller's query
 * paired with the <em>normalized</em> breaker fingerprint that served it.
 *
 * <p>The public {@link JsonQueryRequest} body schema is unchanged, so a fingerprint can only ever
 * arrive through the {@code X-Client-Fingerprint} header; this wrapper is what the journal stores.
 * Only {@code Fingerprints.normalize} output reaches {@link #fingerprint()} — at most 64 characters
 * from {@code [A-Za-z0-9_.:-]} — so a raw header value can never reach an audit entry. Replay
 * resolves the stored value by {@code instanceof} on the in-memory object, never by deserializing
 * the stored tree, so no polymorphic type information is needed.</p>
 */
public record JsonQueryJournalRequest(JsonQueryRequest request, String fingerprint) {
}
