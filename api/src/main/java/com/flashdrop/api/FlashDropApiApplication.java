package com.flashdrop.api;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Arrays;
import java.util.Map;

@SpringBootApplication
public class FlashDropApiApplication {

    private static final Logger log = LoggerFactory.getLogger(FlashDropApiApplication.class);

    public static void main(String[] args) {
        if (Arrays.asList(args).contains("--migrate-only")) {
            runMigrationsOnly();
            return;
        }
        SpringApplication.run(FlashDropApiApplication.class, args);
    }

    private static void runMigrationsOnly() {
        String url = envOrDefault("SPRING_DATASOURCE_URL", "jdbc:postgresql://localhost:5432/flashdrop");
        String user = envOrDefault("SPRING_FLYWAY_USER", "app");
        String password = envOrDefault("SPRING_FLYWAY_PASSWORD", "app");
        String target = envOrDefault("SPRING_FLYWAY_TARGET", "latest");

        MigrateResult result = Flyway.configure()
                .dataSource(url, user, password)
                .locations("classpath:db/migration")
                .target(target)
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .load()
                .migrate();

        log.info(
                "Flyway --migrate-only completed: target={}, migrationsExecuted={}, schemaVersion={}",
                target,
                result.migrationsExecuted,
                result.targetSchemaVersion
        );
    }

    private static String envOrDefault(String name, String fallback) {
        String value = System.getenv(name);
        return (value == null || value.isBlank()) ? fallback : value;
    }
}
