package dev.liberio.schemora.sample;

import dev.liberio.schemora.HistoryEntry;
import dev.liberio.schemora.Schemora;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

/**
 * A minimal "SIP service". Nothing here is Schemora-specific except printing the history at the end: adding the
 * starter and setting schemora.service-name is all it takes.
 */
@SpringBootApplication
public class SipServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(SipServiceApplication.class, args);
    }

    /** Shows the database-wide history once the app has started. */
    @Bean
    CommandLineRunner printHistory(Schemora schemora, SipMandateRepository mandates) {
        return args -> {
            System.out.println("---- schemora_history (all services) ----");
            for (HistoryEntry e : schemora.history()) {
                System.out.printf("%-14s V%-4s %-32s %-8s %-8s %s%n", e.getServiceName(), e.getVersion(),
                        e.getScript(), e.getType(), e.getStatus(), e.getHost());
            }
            System.out.println("SIP mandates in database: " + mandates.count());
        };
    }
}
