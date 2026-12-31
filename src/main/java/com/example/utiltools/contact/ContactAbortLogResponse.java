package com.example.utiltools.contact;

import java.util.List;

/**
 * Read-only envelope of the abort log (REQ-06), returned by
 * {@code GET /api/v1/utils/contact/submissions/aborts}.
 *
 * <p>{@code aborts} holds the newest-first, payload-free {@link ContactAbortRecord} rows and is
 * capped at {@code limit}, which is the caller's limit clamped to {@code 1..MAX_LIST_LIMIT};
 * {@code capacity} is the effective {@code ABORT_LOG_CAPACITY} (100), so the operator can see how
 * many records the in-process log retains before the oldest is evicted. The response is a
 * projection: polling it never mutates the registry, the quota counters, the journal or the abort
 * log.</p>
 */
public record ContactAbortLogResponse(List<ContactAbortRecord> aborts, int limit, int capacity) {
}
