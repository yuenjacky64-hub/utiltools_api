package com.example.utiltools.bulkhead;

import java.util.Map;

import com.example.utiltools.UtiltoolsApiApplication;
import com.example.utiltools.ratelimit.RateLimitConfig;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.Filter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = UtiltoolsApiApplication.class)
@DisplayName("BulkheadConfig")
class BulkheadConfigTest {

    @Autowired
    private ApplicationContext context;

    @Test
    @DisplayName("exactly one registration exists for /api/v1/utils/* after the rate-limit filter")
    void filterRegisteredOnceForUtilsPathsAfterRateLimitAndBeforeSpringMvc() {
        FilterRegistrationBean<?> registration =
                context.getBean("requestBulkheadFilter", FilterRegistrationBean.class);

        assertThat(registration.getFilter()).isInstanceOf(RequestBulkheadFilter.class);
        assertThat(registration.getUrlPatterns()).containsExactly("/api/v1/utils/*");
        assertThat(registration.getOrder()).isEqualTo(BulkheadConfig.REQUEST_BULKHEAD_FILTER_ORDER);
        assertThat(registration.getOrder()).isGreaterThan(RateLimitConfig.RATE_LIMIT_FILTER_ORDER);

        long registrations = context.getBeansOfType(FilterRegistrationBean.class).values().stream()
                .filter(bean -> bean.getFilter() instanceof RequestBulkheadFilter)
                .count();
        assertThat(registrations).isEqualTo(1);

        // Not a scanned @Component: no raw filter bean may exist beside the registration.
        Map<String, Filter> rawFilterBeans = context.getBeansOfType(Filter.class);
        assertThat(rawFilterBeans.values()).noneMatch(filter -> filter instanceof RequestBulkheadFilter);
    }

    @Test
    @DisplayName("class-level defaults are enabled, 64 concurrent and a zero wait")
    void defaultsBind() {
        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class)
                .run(ctx -> {
                    BulkheadProperties properties = ctx.getBean(BulkheadProperties.class);
                    assertThat(properties.enabled()).isTrue();
                    assertThat(properties.maxConcurrent()).isEqualTo(64);
                    assertThat(properties.maxWaitMs()).isZero();
                    assertThat(BulkheadConfig.REQUEST_BULKHEAD_FILTER_ORDER)
                            .isGreaterThan(RateLimitConfig.RATE_LIMIT_FILTER_ORDER);
                });
    }

    @Test
    @DisplayName("application defaults bind through the running application context")
    void applicationDefaultsBind() {
        BulkheadProperties properties = context.getBean(BulkheadProperties.class);

        assertThat(properties.enabled()).isTrue();
        assertThat(properties.maxConcurrent()).isEqualTo(64);
        assertThat(properties.maxWaitMs()).isZero();
        assertThat(context.getBean(RequestBulkhead.class)).isNotNull();
        assertThat(context.getBean(BulkheadStatusController.class)).isNotNull();
    }

    @Test
    @DisplayName("explicit properties override the class-level defaults")
    void propertiesOverride() {
        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class)
                .withPropertyValues("utiltools.bulkhead.enabled=false",
                        "utiltools.bulkhead.max-concurrent=8",
                        "utiltools.bulkhead.max-wait-ms=250")
                .run(ctx -> {
                    BulkheadProperties properties = ctx.getBean(BulkheadProperties.class);
                    assertThat(properties.enabled()).isFalse();
                    assertThat(properties.maxConcurrent()).isEqualTo(8);
                    assertThat(properties.maxWaitMs()).isEqualTo(250L);
                });
    }

    @Test
    @DisplayName("maxConcurrent=0 fails startup naming the offending property")
    void zeroMaxConcurrentFailsStartup() {
        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class)
                .withPropertyValues("utiltools.bulkhead.max-concurrent=0")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalArgumentException.class)
                            .hasStackTraceContaining("utiltools.bulkhead.max-concurrent");
                });
    }

    @Test
    @DisplayName("max-concurrent-per-client defaults to 0, binds 0 and maxConcurrent, and rejects out-of-range values")
    void maxConcurrentPerClientBindsAndRejectsOutOfRange() {
        // Default: no per-client cap, so today's work-conserving behaviour is untouched.
        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(BulkheadProperties.class).maxConcurrentPerClient()).isZero();
                });

        // Explicit 0 disables the cap.
        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class)
                .withPropertyValues("utiltools.bulkhead.max-concurrent=4",
                        "utiltools.bulkhead.max-concurrent-per-client=0")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    BulkheadProperties properties = ctx.getBean(BulkheadProperties.class);
                    assertThat(properties.maxConcurrent()).isEqualTo(4);
                    assertThat(properties.maxConcurrentPerClient()).isZero();
                });

        // The cap may equal maxConcurrent: the upper bound is inclusive.
        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class)
                .withPropertyValues("utiltools.bulkhead.max-concurrent=4",
                        "utiltools.bulkhead.max-concurrent-per-client=4")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(BulkheadProperties.class).maxConcurrentPerClient())
                            .isEqualTo(4);
                });

        // Negative and greater-than-maxConcurrent values fail startup naming the offending property.
        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class)
                .withPropertyValues("utiltools.bulkhead.max-concurrent=4",
                        "utiltools.bulkhead.max-concurrent-per-client=-1")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalArgumentException.class)
                            .hasStackTraceContaining("utiltools.bulkhead.max-concurrent-per-client");
                });

        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class)
                .withPropertyValues("utiltools.bulkhead.max-concurrent=4",
                        "utiltools.bulkhead.max-concurrent-per-client=5")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalArgumentException.class)
                            .hasStackTraceContaining("utiltools.bulkhead.max-concurrent-per-client");
                });
    }

    @Test
    @DisplayName("maxWaitMs=60001 fails startup naming the offending property")
    void excessiveMaxWaitFailsStartup() {
        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class)
                .withPropertyValues("utiltools.bulkhead.max-wait-ms=60001")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalArgumentException.class)
                            .hasStackTraceContaining("utiltools.bulkhead.max-wait-ms");
                });

        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class)
                .withPropertyValues("utiltools.bulkhead.max-wait-ms=-1")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalArgumentException.class)
                            .hasStackTraceContaining("utiltools.bulkhead.max-wait-ms");
                });
    }

    @Configuration
    @EnableConfigurationProperties({BulkheadProperties.class})
    static class PropertiesOnlyConfig {

        @org.springframework.context.annotation.Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }
}
