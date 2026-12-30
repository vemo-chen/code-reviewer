package com.vemo.codereview.common.config;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/** Select the role after profile loading and before Spring creates the application context. */
public final class InstanceRoleEnvironmentPostProcessor implements EnvironmentPostProcessor {

    private static final String DEFAULT_ROLE = "PLATFORM";
    private static final String ROLE = "code-reviewer.app.instance-role";
    private static final String ENABLED = "code-reviewer.shadow.enabled";
    private static final String SHADOW_WORKER = "code-reviewer.shadow.worker-enabled";
    private static final String WORKER = "code-reviewer.app.review-worker.enabled";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Binder binder = Binder.get(environment);
        String role = binder.bind(ROLE, String.class).orElse(DEFAULT_ROLE).trim().toUpperCase(Locale.ROOT);
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put(ROLE, role);
        if ("SHADOW".equals(role)) {
            if (!binder.bind(ENABLED, Boolean.class).orElse(false)
                    || !binder.bind(SHADOW_WORKER, Boolean.class).orElse(true)) {
                throw new IllegalStateException("SHADOW requires " + ENABLED + "=true and an enabled shadow worker");
            }
            // Override even explicit servlet and formal worker settings inherited from the platform.
            settings.put(WORKER, false);
            settings.put(SHADOW_WORKER, true);
            settings.put("spring.sql.init.mode", "never");
            settings.put("spring.main.web-application-type", "none");
            application.setWebApplicationType(WebApplicationType.NONE);
        } else if (!DEFAULT_ROLE.equals(role)) {
            throw new IllegalStateException(ROLE + " must be PLATFORM or SHADOW");
        }
        environment.getPropertySources().addFirst(new MapPropertySource("reviewInstanceRole", settings));
    }
}
