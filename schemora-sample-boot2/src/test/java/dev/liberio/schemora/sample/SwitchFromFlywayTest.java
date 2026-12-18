package dev.liberio.schemora.sample;

import dev.liberio.schemora.HistoryEntry;
import dev.liberio.schemora.Schemora;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Criterion A3: the catalog service ran on plain Flyway until now. After adding the Schemora starter it starts normally,
 * takes over the Flyway history and runs nothing twice.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest
class SwitchFromFlywayTest {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        final String url = SharedPostgres.newDatabase("legacy_flyway_db");
        // yesterday's deployment: plain Flyway
        Flyway.configure().dataSource(url, SharedPostgres.get().getUsername(), SharedPostgres.get().getPassword())
                .locations("classpath:db/migration").load().migrate();
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> SharedPostgres.get().getUsername());
        registry.add("spring.datasource.password", () -> SharedPostgres.get().getPassword());
    }

    @Autowired
    Schemora schemora;

    @Test
    void flywayHistoryIsTakenOverAndNothingRunsTwice() {
        assertThat(schemora.history()).extracting(e -> e.getVersion() + ":" + e.getType())
                .containsExactly("1:IMPORTED", "5:IMPORTED");
    }
}
