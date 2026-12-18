package dev.liberio.schemora.boot2;

import dev.liberio.schemora.HistoryEntry;
import dev.liberio.schemora.Schemora;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.mock.env.MockEnvironment;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class SchemoraAutoConfigurationTest {

    /** No schemora.enabled: the starter must refuse to guess. */
    private final ApplicationContextRunner undecided = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class, SchemoraAutoConfiguration.class))
            .withPropertyValues("spring.datasource.url=jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1",
                    "schemora.locations=classpath:db/catalog");

    private final ApplicationContextRunner runner = undecided.withPropertyValues("schemora.enabled=true");

    @Test
    void missingEnabledFailsStartupWithAClearMessage() {
        undecided.withPropertyValues("schemora.service-name=catalog-service").run(context ->
                assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("schemora.enabled is required"));
    }

    @Test
    void enabledMustBeTrueOrFalse() {
        undecided.withPropertyValues("schemora.service-name=catalog-service", "schemora.enabled=yes").run(context ->
                assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("schemora.enabled must be true or false, but is 'yes'"));
    }

    @Test
    void migratesOnStartup() {
        runner.withPropertyValues("schemora.service-name=catalog-service").run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(Schemora.class)
                    .hasSingleBean(SchemoraMigrationInitializer.class);
            List<HistoryEntry> history = context.getBean(Schemora.class).history();
            assertThat(history).extracting(HistoryEntry::getScript)
                    .containsExactly("V1__create_products.sql", "V5__add_discount.sql");
            assertThat(history).allMatch(e -> e.getServiceName().equals("catalog-service"));
        });
    }

    @Test
    void missingServiceNameFailsStartupWithAClearMessage() {
        runner.run(context -> assertThat(context).hasFailed().getFailure()
                .rootCause().hasMessageContaining("schemora.service-name is required"));
    }

    @Test
    void canBeSwitchedOff() {
        runner.withPropertyValues("schemora.enabled=false").run(context ->
                assertThat(context).hasNotFailed().doesNotHaveBean(Schemora.class));
    }

    @Test
    void validateModeFailsStartupWhenMigrationsArePending() {
        runner.withPropertyValues("schemora.service-name=catalog-service", "schemora.mode=validate").run(context ->
                assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("2 migration(s) not applied yet"));
    }

    @Test
    void extraTargetDatabaseIsMigratedToo() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SchemoraAutoConfiguration.class))
                .withUserConfiguration(TwoDataSources.class)
                .withPropertyValues("schemora.enabled=true", "schemora.service-name=order-service", "schemora.locations=classpath:db/catalog",
                        "schemora.targets.reporting.data-source=reportingDataSource",
                        "schemora.targets.reporting.locations=classpath:db/reporting")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(SchemoraMigrationInitializer.class).getSchemoras()).hasSize(2);
                    DataSource reporting = context.getBean("reportingDataSource", DataSource.class);
                    assertThat(Schemora.builder().dataSource(reporting).serviceName("x").build().history())
                            .extracting(HistoryEntry::getScript).containsExactly("V1__create_daily_sales.sql");
                });
    }

    @Test
    void springFlywayIsSwitchedOffUnlessTheUserSaysOtherwise() {
        SchemoraFlywayEnvironmentPostProcessor processor = new SchemoraFlywayEnvironmentPostProcessor();

        MockEnvironment enabled = new MockEnvironment().withProperty("schemora.enabled", "true");
        processor.postProcessEnvironment(enabled, new SpringApplication());
        assertThat(enabled.getProperty("spring.flyway.enabled")).isEqualTo("false");

        MockEnvironment undecided = new MockEnvironment();
        processor.postProcessEnvironment(undecided, new SpringApplication());
        assertThat(undecided.getProperty("spring.flyway.enabled")).isNull();

        MockEnvironment explicit = new MockEnvironment().withProperty("schemora.enabled", "true")
                .withProperty("spring.flyway.enabled", "true");
        processor.postProcessEnvironment(explicit, new SpringApplication());
        assertThat(explicit.getProperty("spring.flyway.enabled")).isEqualTo("true");

        MockEnvironment off = new MockEnvironment().withProperty("schemora.enabled", "false");
        processor.postProcessEnvironment(off, new SpringApplication());
        assertThat(off.getProperty("spring.flyway.enabled")).isNull();

        MockEnvironment optOut = new MockEnvironment().withProperty("schemora.enabled", "true")
                .withProperty("schemora.disable-spring-flyway", "false");
        processor.postProcessEnvironment(optOut, new SpringApplication());
        assertThat(optOut.getProperty("spring.flyway.enabled")).isNull();
    }

    @Test
    void migratesAsSchemoraUserWhenItIsSet() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (Connection admin = DriverManager.getConnection(url, "sa", "");
             Statement st = admin.createStatement()) {
            st.execute("CREATE USER MIGRATOR PASSWORD 'migrator-secret' ADMIN");
        }
        runner.withPropertyValues("spring.datasource.url=" + url, "spring.datasource.username=sa",
                        "schemora.service-name=catalog-service", "schemora.user=MIGRATOR",
                        "schemora.password=migrator-secret")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(Schemora.class).history())
                            .extracting(HistoryEntry::getInstalledBy).containsOnly("MIGRATOR");
                });
    }

    @Test
    void schemoraUrlMigratesItsOwnConnectionNotTheApplications() {
        String migrationUrl = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        runner.withPropertyValues("schemora.service-name=catalog-service", "schemora.url=" + migrationUrl,
                        "schemora.user=sa")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(Schemora.class).history()).hasSize(2);
                    try (Connection app = context.getBean(DataSource.class).getConnection();
                         ResultSet tables = app.getMetaData().getTables(null, null, "PRODUCTS", null)) {
                        assertThat(tables.next()).as("table in the application's database").isFalse();
                    }
                });
    }

    @Test
    void passwordWithoutUserFailsStartupWithAClearMessage() {
        runner.withPropertyValues("schemora.service-name=catalog-service", "schemora.password=secret")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("schemora.password is set but schemora.user is not"));
    }

    @Configuration(proxyBeanMethods = false)
    static class TwoDataSources {
        @Bean
        @Primary
        DataSource dataSource() {
            return DataSourceBuilder.create().url("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1").build();
        }

        @Bean
        DataSource reportingDataSource() {
            return DataSourceBuilder.create().url("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1").build();
        }
    }
}
