package com.vemo.codereview.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.vemo.codereview.auth.interceptor.AuthInterceptor;
import com.vemo.codereview.report.service.DailyReportAggregationService;
import com.vemo.codereview.report.service.DailyReportPublisher;
import com.vemo.codereview.report.service.DailyReportScheduler;
import com.vemo.codereview.review.service.ReviewRuleService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.context.WebApplicationContext;

class InstanceRoleEnvironmentPostProcessorTest {

    private static final String ROLE = "code-reviewer.app.instance-role";
    private static final String WORKER = "code-reviewer.app.review-worker.enabled";
    private final InstanceRoleEnvironmentPostProcessor processor = new InstanceRoleEnvironmentPostProcessor();

    @Test
    void defaultsToAPlatformWithoutExplicitRole() {
        MockEnvironment environment = new MockEnvironment();
        SpringApplication application = new SpringApplication(Settings.class);
        processor.postProcessEnvironment(environment, application);
        assertThat(environment.getProperty(ROLE)).isEqualTo("PLATFORM");
        assertThat(application.getWebApplicationType()).isEqualTo(WebApplicationType.SERVLET);
    }

    @Test
    void rejectsUnknownRolesAndAnIdleShadowBeforeCreatingAnyBeans() {
        SpringApplication application = new SpringApplication(Settings.class);
        for (String role : new String[] {"", "V1", "WORKER", "ENGINE"}) {
            MockEnvironment invalid = new MockEnvironment().withProperty(ROLE, role);
            assertThatThrownBy(() -> processor.postProcessEnvironment(invalid, application))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(ROLE);
        }
        MockEnvironment disabled = new MockEnvironment().withProperty(ROLE, "SHADOW");
        assertThatThrownBy(() -> processor.postProcessEnvironment(disabled, application))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("code-reviewer.shadow.enabled");
    }

    @Test
    void shadowDisablesTheWebServerDespiteAnExplicitServletOverrideAndKeepsRuleReloading() {
        SpringApplication application = new SpringApplication(Settings.class);
        application.setBannerMode(Banner.Mode.OFF);
        try (ConfigurableApplicationContext context = application.run(
                "--spring.config.name=instance-role-test", "--spring.main.web-application-type=servlet",
                "--" + ROLE + "=SHADOW", "--" + WORKER + "=true", "--code-reviewer.shadow.enabled=true")) {
            assertThat(context).isNotInstanceOf(WebApplicationContext.class);
            assertThat(context.getBeansOfType(WebMvcConfig.class)).isEmpty();
            assertThat(context.getBeansOfType(DailyReportScheduler.class)).isEmpty();
            assertThat(context.getBeansOfType(ReviewRuleService.class)).hasSize(1);
            assertThat(context.getBean(AppProperties.class).getReviewWorker().isEnabled()).isFalse();
        }
    }

    @Test
    void platformKeepsMvcAndDailyReportsEvenWithWorkerDisabled() {
        new WebApplicationContextRunner()
            .withPropertyValues(ROLE + "=PLATFORM", WORKER + "=false")
            .withInitializer(context -> processor.postProcessEnvironment(context.getEnvironment(),
                new SpringApplication(Settings.class)))
            .withBean(AuthInterceptor.class, () -> mock(AuthInterceptor.class))
            .withBean(DailyReportAggregationService.class, () -> mock(DailyReportAggregationService.class))
            .withBean(DailyReportPublisher.class, () -> mock(DailyReportPublisher.class))
            .withUserConfiguration(Settings.class)
            .run(context -> {
                assertThat(context).hasSingleBean(WebMvcConfig.class).hasSingleBean(DailyReportScheduler.class);
                assertThat(context.getBean(AppProperties.class).getReviewWorker().isEnabled()).isFalse();
            });
    }

    @TestConfiguration
    @EnableConfigurationProperties({AppProperties.class, ReviewRuleProperties.class})
    @Import({WebMvcConfig.class, DailyReportScheduler.class, ReviewRuleService.class})
    static class Settings {
    }
}
