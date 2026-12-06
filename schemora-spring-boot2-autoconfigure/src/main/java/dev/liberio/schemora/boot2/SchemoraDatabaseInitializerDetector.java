package dev.liberio.schemora.boot2;

import org.springframework.boot.sql.init.dependency.AbstractBeansOfTypeDatabaseInitializerDetector;

import java.util.Collections;
import java.util.Set;

/**
 * Tells Spring Boot that {@link SchemoraMigrationInitializer} initializes the database, so that beans which use the
 * database (JPA's EntityManagerFactory, JdbcTemplate, jOOQ, ...) are created only after migrations ran. This is the
 * same mechanism Spring Boot uses for its own Flyway and Liquibase support. Registered in
 * {@code META-INF/spring.factories}.
 */
public class SchemoraDatabaseInitializerDetector extends AbstractBeansOfTypeDatabaseInitializerDetector {

    @Override
    protected Set<Class<?>> getDatabaseInitializerBeanTypes() {
        return Collections.singleton(SchemoraMigrationInitializer.class);
    }
}
