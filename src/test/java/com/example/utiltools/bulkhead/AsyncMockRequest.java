package com.example.utiltools.bulkhead;

import jakarta.servlet.AsyncContext;

import org.springframework.mock.web.MockHttpServletRequest;

/**
 * {@link MockHttpServletRequest} whose async lifecycle is owned by a {@link RecordingAsyncContext},
 * so a test can assert that the bulkhead keeps a permit until the async cycle ends.
 */
class AsyncMockRequest extends MockHttpServletRequest {

    private final RecordingAsyncContext asyncContext;
    private boolean asyncStarted;

    AsyncMockRequest(String path) {
        super("GET", path);
        this.asyncContext = new RecordingAsyncContext(this, null);
    }

    RecordingAsyncContext asyncContext() {
        return asyncContext;
    }

    @Override
    public AsyncContext startAsync() {
        asyncStarted = true;
        return asyncContext;
    }

    @Override
    public AsyncContext getAsyncContext() {
        return asyncContext;
    }

    @Override
    public boolean isAsyncStarted() {
        return asyncStarted;
    }
}
