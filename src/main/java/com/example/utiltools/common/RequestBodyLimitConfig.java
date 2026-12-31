package com.example.utiltools.common;

import com.example.utiltools.bulkhead.BulkheadConfig;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the process-wide inbound request-body bound: the single {@link RequestBodyLimitFilter}
 * registration for {@code /api/v1/utils/*}.
 *
 * <p>The filter is deliberately not a scanned {@code @Component} — a component-scanned filter plus
 * this {@code FilterRegistrationBean} would run the gate twice and, worse, re-read a stream that
 * the first pass already consumed.</p>
 *
 * <p>The order is derived from {@link BulkheadConfig#REQUEST_BULKHEAD_FILTER_ORDER} so the body
 * gate can never drift ahead of the bulkhead and buffer traffic the bulkhead would have refused:
 * buffering happens under a held permit, which is what bounds worst-case buffered bytes to
 * {@code max-request-body-bytes x utiltools.bulkhead.max-concurrent}.</p>
 */
@Configuration
@EnableConfigurationProperties(RequestBodyLimitProperties.class)
public class RequestBodyLimitConfig {

    /** After {@code RequestBulkheadFilter} ({@code HIGHEST_PRECEDENCE + 20}), before dispatch. */
    public static final int REQUEST_BODY_LIMIT_FILTER_ORDER =
            BulkheadConfig.REQUEST_BULKHEAD_FILTER_ORDER + 10;

    @Bean
    public FilterRegistrationBean<RequestBodyLimitFilter> requestBodyLimitFilter(
            RequestBodyLimitProperties properties, ObjectMapper objectMapper) {
        FilterRegistrationBean<RequestBodyLimitFilter> registration =
                new FilterRegistrationBean<>(new RequestBodyLimitFilter(properties, objectMapper));
        registration.addUrlPatterns("/api/v1/utils/*");
        registration.setOrder(REQUEST_BODY_LIMIT_FILTER_ORDER);
        registration.setName("requestBodyLimitFilter");
        // Explicit: an async-capable filter must not be registered async-unsupported.
        registration.setAsyncSupported(true);
        return registration;
    }
}
