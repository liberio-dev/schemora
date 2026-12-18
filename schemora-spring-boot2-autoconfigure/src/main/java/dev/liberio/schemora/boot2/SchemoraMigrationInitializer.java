package dev.liberio.schemora.boot2;

import dev.liberio.schemora.Schemora;
import org.springframework.beans.factory.InitializingBean;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Runs Schemora while the application context starts. Spring Boot makes everything that uses the database
 * (JPA/Hibernate, JdbcTemplate, ...) wait for this bean, via {@link SchemoraDatabaseInitializerDetector}.
 */
public class SchemoraMigrationInitializer implements InitializingBean {

    private final List<Schemora> schemoras;

    public SchemoraMigrationInitializer(List<Schemora> schemoras) {
        this.schemoras = Collections.unmodifiableList(new ArrayList<>(schemoras));
    }

    /** The main database first, then extra targets, in configuration order. */
    public List<Schemora> getSchemoras() {
        return schemoras;
    }

    @Override
    public void afterPropertiesSet() {
        for (Schemora schemora : schemoras) {
            schemora.migrate();
        }
    }
}
