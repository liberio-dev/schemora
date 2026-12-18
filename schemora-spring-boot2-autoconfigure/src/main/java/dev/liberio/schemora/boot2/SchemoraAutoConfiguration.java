package dev.liberio.schemora.boot2;

import dev.liberio.schemora.Schemora;
import dev.liberio.schemora.SchemoraException;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.boot.autoconfigure.AutoConfigureAfter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ResourceLoader;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.ClassUtils;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Runs Schemora on startup of a Spring Boot 2 application, against the application's {@link DataSource}.
 *
 * <p>Active when there is a single (or primary) DataSource and {@code schemora.enabled=true}.
 * Requires {@code schemora.enabled} (true or false) and {@code schemora.service-name}: startup fails if either is
 * missing, so whether migrations run is always a deliberate choice.
 */
@Configuration(proxyBeanMethods = false)
@AutoConfigureAfter(DataSourceAutoConfiguration.class)
@ConditionalOnClass(Schemora.class)
@ConditionalOnSingleCandidate(DataSource.class)
@EnableConfigurationProperties(SchemoraProperties.class)
public class SchemoraAutoConfiguration {

    private static final Log LOG = LogFactory.getLog(SchemoraAutoConfiguration.class);
    private static final String ENABLED = "schemora.enabled";

    /**
     * Fails startup when {@code schemora.enabled} is missing or is not {@code true}/{@code false}: adding the
     * dependency must never run migrations by accident, and must never silently do nothing either.
     */
    @Bean
    @Conditional(EnabledNotDecided.class)
    static Object schemoraEnabledRequired(Environment environment) {
        String value = environment.getProperty(ENABLED);
        if (value == null) {
            throw new SchemoraException(ENABLED + " is required: set it to true to run migrations on startup, "
                    + "or to false to turn Schemora off.");
        }
        throw new SchemoraException(ENABLED + " must be true or false, but is '" + value + "'.");
    }

    /** Matches when {@code schemora.enabled} is missing or is neither true nor false. */
    static final class EnabledNotDecided implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            String value = context.getEnvironment().getProperty(ENABLED);
            return value == null
                    || !("true".equalsIgnoreCase(value.trim()) || "false".equalsIgnoreCase(value.trim()));
        }
    }

    /** The Schemora instance for the main DataSource; inject it to call {@code history()} or {@code repair()}. */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "schemora", name = "enabled", havingValue = "true")
    public Schemora schemora(DataSource dataSource, SchemoraProperties properties, ResourceLoader resourceLoader,
                             Environment environment) {
        return build(migrationConnection(dataSource, properties, environment), properties,
                properties.getLocations(), resourceLoader);
    }

    /**
     * The connection migrations use: the application's DataSource, or a separate connection when schemora.url or
     * schemora.user is set, so the application itself can run with a user that cannot change the schema.
     */
    static Schemora.Builder migrationConnection(DataSource dataSource, SchemoraProperties p, Environment environment) {
        boolean separate = StringUtils.hasText(p.getUrl()) || StringUtils.hasText(p.getUser());
        if (!separate) {
            if (p.getPassword() != null) {
                throw new SchemoraException("schemora.password is set but schemora.user is not: set schemora.user "
                        + "to the database user that runs migrations, or remove schemora.password.");
            }
            return Schemora.builder().dataSource(dataSource);
        }
        String url = StringUtils.hasText(p.getUrl()) ? p.getUrl() : environment.getProperty("spring.datasource.url");
        if (!StringUtils.hasText(url)) {
            throw new SchemoraException("schemora.url is required: schemora.user is set, but there is no "
                    + "spring.datasource.url to fall back to.");
        }
        String user;
        String password;
        if (StringUtils.hasText(p.getUser())) {
            user = p.getUser();
            password = p.getPassword(); // never the application's password for a different user
        } else {
            user = environment.getProperty("spring.datasource.username");
            password = p.getPassword() != null ? p.getPassword() : environment.getProperty("spring.datasource.password");
        }
        return Schemora.builder().dataSource(url, user, password);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "schemora", name = "enabled", havingValue = "true")
    public SchemoraMigrationInitializer schemoraMigrationInitializer(Schemora schemora, SchemoraProperties properties,
                                                                     BeanFactory beanFactory,
                                                                     ResourceLoader resourceLoader,
                                                                     Environment environment) {
        warnAboutFlyway(environment);
        List<Schemora> all = new ArrayList<>();
        all.add(schemora);
        for (Map.Entry<String, SchemoraProperties.Target> e : properties.getTargets().entrySet()) {
            all.add(buildTarget(e.getKey(), e.getValue(), properties, beanFactory, resourceLoader));
        }
        return new SchemoraMigrationInitializer(all);
    }

    private static Schemora buildTarget(String name, SchemoraProperties.Target target, SchemoraProperties properties,
                                        BeanFactory beanFactory, ResourceLoader resourceLoader) {
        String prefix = "schemora.targets." + name;
        if (!StringUtils.hasText(target.getDataSource())) {
            throw new SchemoraException(prefix + ".data-source is required: the bean name of the DataSource");
        }
        if (target.getLocations() == null || target.getLocations().isEmpty()) {
            throw new SchemoraException(prefix + ".locations is required, e.g. classpath:db/" + name);
        }
        DataSource dataSource;
        try {
            dataSource = beanFactory.getBean(target.getDataSource(), DataSource.class);
        } catch (NoSuchBeanDefinitionException e) {
            throw new SchemoraException(prefix + ".data-source: no DataSource bean named '"
                    + target.getDataSource() + "'", e);
        }
        return build(Schemora.builder().dataSource(dataSource), properties, target.getLocations(), resourceLoader);
    }

    private static Schemora build(Schemora.Builder connection, SchemoraProperties p, List<String> locations,
                                  ResourceLoader resourceLoader) {
        if (!StringUtils.hasText(p.getServiceName())) {
            throw new SchemoraException("schemora.service-name is required: the permanent name of this service, "
                    + "for example the value of spring.application.name. Set schemora.enabled=false to turn "
                    + "Schemora off.");
        }
        return connection
                .serviceName(p.getServiceName())
                .locations(locations)
                .mode(p.getMode())
                .outOfOrder(p.isOutOfOrder())
                .lockTimeout(p.getLockTimeout())
                .historySchema(p.getHistory().getSchema())
                .historyTable(p.getHistory().getTable())
                .flywayImport(p.getFlywayImport().isEnabled())
                .flywaySchema(p.getFlywayImport().getSchema())
                .flywayTable(p.getFlywayImport().getTable())
                .baselineVersion(p.getBaseline().getVersion())
                .baselineDescription(p.getBaseline().getDescription())
                .classLoader(resourceLoader.getClassLoader())
                .build();
    }

    private static void warnAboutFlyway(Environment environment) {
        if (environment instanceof ConfigurableEnvironment && ((ConfigurableEnvironment) environment)
                .getPropertySources().contains(SchemoraFlywayEnvironmentPostProcessor.PROPERTY_SOURCE)) {
            LOG.warn("Schemora: Spring Boot's Flyway auto-configuration was switched off because Schemora migrates "
                    + "this database. Existing Flyway history is imported on first start. To keep Flyway running "
                    + "anyway, set spring.flyway.enabled=true (not recommended).");
        } else if (environment.getProperty("spring.flyway.enabled", Boolean.class, false)
                && ClassUtils.isPresent("org.flywaydb.core.Flyway", SchemoraAutoConfiguration.class.getClassLoader())) {
            LOG.warn("Schemora: spring.flyway.enabled=true, so Flyway AND Schemora will both migrate on startup. "
                    + "Make sure they use different databases or migration locations.");
        }
    }
}
