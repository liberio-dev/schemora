package dev.liberio.schemora.sample;

import dev.liberio.schemora.HistoryEntry;
import dev.liberio.schemora.Schemora;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/** A brand-new database: Schemora creates the tables before Hibernate validates them. */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest
class SipServiceApplicationTest {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        final String url = SharedPostgres.newDatabase("fresh_db");
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> SharedPostgres.get().getUsername());
        registry.add("spring.datasource.password", () -> SharedPostgres.get().getPassword());
    }

    @Autowired
    Schemora schemora;

    @Autowired
    SipMandateRepository mandates;

    @Autowired
    ApplicationContext context;

    @Test
    void migrationsRunBeforeJpaSoTheAppWorks() {
        mandates.save(new SipMandate(1001L, "INF209K01VN2", new BigDecimal("5000.00"), 5));

        assertThat(mandates.count()).isEqualTo(1);
        assertThat(schemora.history()).extracting(e -> e.getServiceName() + ":" + e.getVersion() + ":" + e.getType())
                .containsExactly("sip-service:1:SQL", "sip-service:5:SQL");
    }

    @Test
    void springBootsOwnFlywayIsSwitchedOff() {
        assertThat(context.getBeanNamesForType(Flyway.class)).isEmpty();
    }
}
