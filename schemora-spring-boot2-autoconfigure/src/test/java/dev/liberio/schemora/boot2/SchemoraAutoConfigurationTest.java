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
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class SchemoraAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class, SchemoraAutoConfiguration.class))
            .withPropertyValues("spring.datasource.url=jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1",
                    "schemora.locations=classpath:db/sip");

    @Test
    void migratesOnStartup() {
        runner.withPropertyValues("schemora.service-name=sip-service").run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(Schemora.class)
                    .hasSingleBean(SchemoraMigrationInitializer.class);
            List<HistoryEntry> history = context.getBean(Schemora.class).history();
            assertThat(history).extracting(HistoryEntry::getScript)
                    .containsExactly("V1__create_sip_mandates.sql", "V5__add_step_up.sql");
            assertThat(history).allMatch(e -> e.getServiceName().equals("sip-service"));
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
        runner.withPropertyValues("schemora.service-name=sip-service", "schemora.mode=validate").run(context ->
                assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("2 migration(s) not applied yet"));
    }

    @Test
    void extraTargetDatabaseIsMigratedToo() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SchemoraAutoConfiguration.class))
                .withUserConfiguration(TwoDataSources.class)
                .withPropertyValues("schemora.service-name=order-service", "schemora.locations=classpath:db/sip",
                        "schemora.targets.reporting.data-source=reportingDataSource",
                        "schemora.targets.reporting.locations=classpath:db/reporting")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(SchemoraMigrationInitializer.class).getSchemoras()).hasSize(2);
                    DataSource reporting = context.getBean("reportingDataSource", DataSource.class);
                    assertThat(Schemora.builder().dataSource(reporting).serviceName("x").build().history())
                            .extracting(HistoryEntry::getScript).containsExactly("V1__create_daily_aum.sql");
                });
    }

    @Test
    void springFlywayIsSwitchedOffUnlessTheUserSaysOtherwise() {
        SchemoraFlywayEnvironmentPostProcessor processor = new SchemoraFlywayEnvironmentPostProcessor();

        MockEnvironment plain = new MockEnvironment();
        processor.postProcessEnvironment(plain, new SpringApplication());
        assertThat(plain.getProperty("spring.flyway.enabled")).isEqualTo("false");

        MockEnvironment explicit = new MockEnvironment().withProperty("spring.flyway.enabled", "true");
        processor.postProcessEnvironment(explicit, new SpringApplication());
        assertThat(explicit.getProperty("spring.flyway.enabled")).isEqualTo("true");

        MockEnvironment off = new MockEnvironment().withProperty("schemora.enabled", "false");
        processor.postProcessEnvironment(off, new SpringApplication());
        assertThat(off.getProperty("spring.flyway.enabled")).isNull();

        MockEnvironment optOut = new MockEnvironment().withProperty("schemora.disable-spring-flyway", "false");
        processor.postProcessEnvironment(optOut, new SpringApplication());
        assertThat(optOut.getProperty("spring.flyway.enabled")).isNull();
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
