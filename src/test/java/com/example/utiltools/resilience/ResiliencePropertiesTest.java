package com.example.utiltools.resilience;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The {@code utiltools.resilience.max-fingerprints} bound: 256 by default, and a non-positive value
 * is a startup failure rather than a silent clamp, because the bound is what makes capacity
 * pressure quarantine-safe.
 */
class ResiliencePropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesOnlyConfig.class);

    @Test
    @DisplayName("defaults to 256 and rejects a non-positive max-fingerprints")
    void shouldDefaultTo256AndRejectNonPositiveMaxFingerprints() {
        assertThat(ResilienceProperties.defaults().maxFingerprints())
                .isEqualTo(CircuitBreaker.DEFAULT_MAX_FINGERPRINTS)
                .isEqualTo(256);
        assertThat(new ResilienceProperties(1).maxFingerprints()).isEqualTo(1);

        assertThatThrownBy(() -> new ResilienceProperties(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("utiltools.resilience.max-fingerprints")
                .hasMessageContaining(">= 1");
        assertThatThrownBy(() -> new ResilienceProperties(-7))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("utiltools.resilience.max-fingerprints");

        runner.run(ctx -> {
            assertThat(ctx).hasSingleBean(ResilienceProperties.class);
            assertThat(ctx.getBean(ResilienceProperties.class).maxFingerprints()).isEqualTo(256);
        });

        runner.withPropertyValues("utiltools.resilience.max-fingerprints=8")
                .run(ctx -> assertThat(ctx.getBean(ResilienceProperties.class).maxFingerprints())
                        .isEqualTo(8));

        runner.withPropertyValues("utiltools.resilience.max-fingerprints=0")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ResilienceProperties.class)
    static class PropertiesOnlyConfig {
    }
}
