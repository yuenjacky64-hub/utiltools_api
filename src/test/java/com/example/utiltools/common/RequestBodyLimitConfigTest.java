package com.example.utiltools.common;

import java.util.Map;

import com.example.utiltools.UtiltoolsApiApplication;
import com.example.utiltools.bulkhead.BulkheadConfig;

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
import org.springframework.core.Ordered;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Registration and binding coverage for {@link RequestBodyLimitConfig} and
 * {@link RequestBodyLimitProperties}: exactly one registration in the live chain (after the
 * bulkhead, before dispatch), the documented default and range, and startup failure naming the
 * offending property.
 */
@SpringBootTest(classes = UtiltoolsApiApplication.class)
@DisplayName("RequestBodyLimitConfig")
class RequestBodyLimitConfigTest {

    @Autowired
    private ApplicationContext context;

    @Test
    @DisplayName("exactly one registration exists for /api/v1/utils/* after the bulkhead filter")
    void registeredOnceAfterBulkheadBeforeDispatcherServlet() {
        FilterRegistrationBean<?> registration =
                context.getBean("requestBodyLimitFilter", FilterRegistrationBean.class);

        assertThat(registration.getFilter()).isInstanceOf(RequestBodyLimitFilter.class);
        assertThat(registration.getUrlPatterns()).containsExactly("/api/v1/utils/*");
        assertThat(registration.getOrder())
                .isEqualTo(RequestBodyLimitConfig.REQUEST_BODY_LIMIT_FILTER_ORDER);
        assertThat(registration.getOrder())
                .isGreaterThan(BulkheadConfig.REQUEST_BULKHEAD_FILTER_ORDER);
        assertThat(RequestBodyLimitConfig.REQUEST_BODY_LIMIT_FILTER_ORDER)
                .isLessThan(Ordered.LOWEST_PRECEDENCE);
        assertThat(registration.isAsyncSupported()).isTrue();

        long registrations = context.getBeansOfType(FilterRegistrationBean.class).values().stream()
                .filter(bean -> bean.getFilter() instanceof RequestBodyLimitFilter)
                .count();
        assertThat(registrations).isEqualTo(1);

        // Not a scanned @Component: no raw filter bean may exist beside the registration.
        Map<String, Filter> rawFilterBeans = context.getBeansOfType(Filter.class);
        assertThat(rawFilterBeans.values())
                .noneMatch(filter -> filter instanceof RequestBodyLimitFilter);
    }

    @Test
    @DisplayName("the default limit binds to 8388608 in the running application context")
    void applicationDefaultsBind() {
        assertThat(context.getBean(RequestBodyLimitProperties.class).maxRequestBodyBytes())
                .isEqualTo(8_388_608);
    }

    @Test
    @DisplayName("the default binds to 8388608, 1 and 67108864 are accepted, and 0, -1 and 67108865 fail startup")
    void invalidLimitFailsStartupNamingProperty() {
        // The documented default and both range boundaries bind.
        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(RequestBodyLimitProperties.class).maxRequestBodyBytes())
                            .isEqualTo(8_388_608);
                });

        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class)
                .withPropertyValues("utiltools.http.max-request-body-bytes=1")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(RequestBodyLimitProperties.class).maxRequestBodyBytes())
                            .isEqualTo(1);
                });

        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class)
                .withPropertyValues("utiltools.http.max-request-body-bytes=67108864")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(RequestBodyLimitProperties.class).maxRequestBodyBytes())
                            .isEqualTo(67_108_864);
                });

        for (String invalid : new String[] {"0", "-1", "67108865"}) {
            new ApplicationContextRunner()
                    .withUserConfiguration(PropertiesOnlyConfig.class)
                    .withPropertyValues("utiltools.http.max-request-body-bytes=" + invalid)
                    .run(ctx -> {
                        assertThat(ctx).as("limit %s must fail startup", invalid).hasFailed();
                        assertThat(ctx.getStartupFailure())
                                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                                .hasStackTraceContaining("utiltools.http.max-request-body-bytes");
                    });
        }
    }

    @Configuration
    @EnableConfigurationProperties(RequestBodyLimitProperties.class)
    static class PropertiesOnlyConfig {
    }
}
