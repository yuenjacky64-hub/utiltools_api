package com.example.utiltools.contact;

import java.util.List;

/**
 * Read-only envelope of the deadline-extension log (REQ-05), returned by
 * {@code GET /api/v1/utils/contact/submissions/deadline-extensions}.
 *
 * <p>{@code extensions} holds the newest-first, payload-free
 * {@link ContactDeadlineExtensionRecord} rows and is capped at {@code limit}, which is the
 * caller's limit clamped to {@code 1..MAX_LIST_LIMIT}; {@code capacity} is the effective
 * {@code DEADLINE_EXTENSION_LOG_CAPACITY} (100), so the operator can see how many records the
 * in-process log retains before the oldest is evicted. The response is a projection: polling it
 * never mutates the registry, the quota counters, the journal or the extension log.</p>
 */
public record ContactDeadlineExtensionLogResponse(
        List<ContactDeadlineExtensionRecord> extensions, int limit, int capacity) {
}
