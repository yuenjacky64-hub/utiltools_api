package com.example.utiltools.bulkhead;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.example.utiltools.ratelimit.RateLimitConfig;
import com.example.utiltools.ratelimit.RateLimitProperties;

/**
 * Wires the process-wide request bulkhead: the single {@link RequestBulkheadFilter} registration.
 *
 * <p>The filter is deliberately not a scanned {@code @Component} — a component-scanned filter plus
 * this {@code FilterRegistrationBean} would run the gate twice and silently halve the effective
 * bound. {@link RequestBulkhead} itself is a scanned {@code @Component} so the filter and the status
 * controller share exactly one set of counters.</p>
 */
@Configuration
@EnableConfigurationProperties(BulkheadProperties.class)
public class BulkheadConfig {

    /** After {@code RequestIdFilter} and {@code RateLimitFilter}, before Spring MVC dispatch. */
    public static final int REQUEST_BULKHEAD_FILTER_ORDER = RateLimitConfig.RATE_LIMIT_FILTER_ORDER + 10;

    @Bean
    public FilterRegistrationBean<RequestBulkheadFilter> requestBulkheadFilter(
            RequestBulkhead bulkhead, BulkheadProperties properties,
            RateLimitProperties rateLimitProperties, ObjectMapper objectMapper) {
        FilterRegistrationBean<RequestBulkheadFilter> registration =
                new FilterRegistrationBean<>(new RequestBulkheadFilter(bulkhead, properties,
                        rateLimitProperties, objectMapper));
        registration.addUrlPatterns("/api/v1/utils/*");
        registration.setOrder(REQUEST_BULKHEAD_FILTER_ORDER);
        registration.setName("requestBulkheadFilter");
        // Explicit: an async-capable filter must not be registered async-unsupported.
        registration.setAsyncSupported(true);
        return registration;
    }
}
