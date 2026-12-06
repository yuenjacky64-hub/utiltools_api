package com.example.utiltools.bulkhead;

import java.util.ArrayList;
import java.util.List;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;

/**
 * Deterministic {@link AsyncContext} for filter tests: records listeners and lets the test fire
 * {@code onComplete} / {@code onError} / {@code onTimeout} in a fixed order, without depending on
 * container or {@code MockAsyncContext} internals.
 */
final class RecordingAsyncContext implements AsyncContext {

    private final ServletRequest request;
    private final ServletResponse response;
    private final List<AsyncListener> listeners = new ArrayList<>();
    private long timeout;
    private int completed;

    RecordingAsyncContext(ServletRequest request, ServletResponse response) {
        this.request = request;
        this.response = response;
    }

    int listenerCount() {
        return listeners.size();
    }

    int completionCount() {
        return completed;
    }

    void fireComplete() {
        completed++;
        for (AsyncListener listener : new ArrayList<>(listeners)) {
            try {
                listener.onComplete(new AsyncEvent(this));
            } catch (java.io.IOException ex) {
                throw new IllegalStateException(ex);
            }
        }
    }

    void fireError() {
        for (AsyncListener listener : new ArrayList<>(listeners)) {
            try {
                listener.onError(new AsyncEvent(this));
            } catch (java.io.IOException ex) {
                throw new IllegalStateException(ex);
            }
        }
    }

    void fireTimeout() {
        for (AsyncListener listener : new ArrayList<>(listeners)) {
            try {
                listener.onTimeout(new AsyncEvent(this));
            } catch (java.io.IOException ex) {
                throw new IllegalStateException(ex);
            }
        }
    }

    @Override
    public void addListener(AsyncListener listener) {
        listeners.add(listener);
    }

    @Override
    public void addListener(AsyncListener listener, ServletRequest servletRequest,
                            ServletResponse servletResponse) {
        listeners.add(listener);
    }

    @Override
    public <T extends AsyncListener> T createListener(Class<T> clazz) {
        try {
            return clazz.getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("cannot instantiate " + clazz.getName(), ex);
        }
    }

    @Override
    public void complete() {
        fireComplete();
    }

    @Override
    public void start(Runnable run) {
        run.run();
    }

    @Override
    public ServletRequest getRequest() {
        return request;
    }

    @Override
    public ServletResponse getResponse() {
        return response;
    }

    @Override
    public boolean hasOriginalRequestAndResponse() {
        return true;
    }

    @Override
    public void dispatch() {
        // no-op for the unit slice
    }

    @Override
    public void dispatch(String path) {
        // no-op for the unit slice
    }

    @Override
    public void dispatch(ServletContext context, String path) {
        // no-op for the unit slice
    }

    @Override
    public void setTimeout(long timeout) {
        this.timeout = timeout;
    }

    @Override
    public long getTimeout() {
        return timeout;
    }
}
