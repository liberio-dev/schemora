package dev.liberio.schemora.boot3;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.util.ClassUtils;

import java.util.Collections;

/**
 * Switches off Spring Boot's own Flyway auto-configuration when Schemora is active (open question Q5), so Flyway
 * and Schemora never both migrate the same database. Runs before the application context exists.
 *
 * <p>The setting is added with the <b>lowest</b> priority, so a user who explicitly sets
 * {@code spring.flyway.enabled=true} still gets their way (and a warning). It only acts when Flyway is on the class
 * path, schemora.enabled is true, and {@code schemora.disable-spring-flyway} is not false.
 * Registered in {@code META-INF/spring.factories}.
 */
public class SchemoraFlywayEnvironmentPostProcessor implements EnvironmentPostProcessor {

    /** Name of the property source we add; its presence tells the auto-configuration to log a warning. */
    public static final String PROPERTY_SOURCE = "schemoraDisablesSpringFlyway";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        ClassLoader classLoader = application == null ? null : application.getClassLoader();
        if (!ClassUtils.isPresent("org.flywaydb.core.Flyway", classLoader)) {
            return;
        }
        if (!environment.getProperty("schemora.enabled", Boolean.class, false)
                || !environment.getProperty("schemora.disable-spring-flyway", Boolean.class, true)
                || environment.containsProperty("spring.flyway.enabled")) {
            return;
        }
        environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE,
                Collections.<String, Object>singletonMap("spring.flyway.enabled", "false")));
    }
}
