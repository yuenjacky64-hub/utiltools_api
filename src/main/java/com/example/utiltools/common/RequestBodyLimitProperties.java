package com.example.utiltools.common;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuration surface for the process-wide inbound request-body bound.
 *
 * <p>One process-wide limit, applied by {@link RequestBodyLimitFilter} to every
 * {@code /api/v1/utils/*} request before Spring MVC deserializes the body. The default
 * ({@code 8388608} bytes, 8 MiB) is deliberately above every legal payload the API accepts,
 * including the 1,000,000-character text and JSON fields, so legal traffic is untouched.</p>
 *
 * <p>The range is validated here so a misconfiguration (for example {@code 0} or a value above the
 * 64 MiB ceiling) fails application startup naming the offending property rather than surfacing as
 * a runtime surprise. There is no {@code enabled} switch: the range {@code 1..67108864} is the whole
 * switch surface.</p>
 */
@ConfigurationProperties(prefix = "utiltools.http")
public record RequestBodyLimitProperties(
        @DefaultValue("8388608") int maxRequestBodyBytes) {

    /** Smallest accepted limit: a 1-byte body is the tightest bound that still admits traffic. */
    public static final int MIN = 1;

    /** Largest accepted limit: 64 MiB, the same order of magnitude as the JVM heap headroom. */
    public static final int MAX = 67_108_864;

    public RequestBodyLimitProperties {
        if (maxRequestBodyBytes < MIN || maxRequestBodyBytes > MAX) {
            throw new IllegalArgumentException(
                    "utiltools.http.max-request-body-bytes must be between " + MIN + " and " + MAX
                            + ", got " + maxRequestBodyBytes);
        }
    }
}
