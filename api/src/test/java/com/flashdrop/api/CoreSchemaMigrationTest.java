package com.flashdrop.api;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class CoreSchemaMigrationTest {

    private static final String CORE_MIGRATION_PATH = "db/migration/V1__init_core_schema.sql";
    private static final String LEGACY_MIGRATION_PATH = "db/migration/V1__init.sql";

    @Test
    void coreMigrationExistsAndLegacyPlaceholderIsRemoved() {
        ClassLoader classLoader = getClass().getClassLoader();
        assertThat(classLoader.getResource(CORE_MIGRATION_PATH)).isNotNull();
        assertThat(classLoader.getResource(LEGACY_MIGRATION_PATH)).isNull();
    }

    @Test
    void allCoreTablesAreDeclared() {
        String ddl = stripComments(loadMigrationSql());

        for (String table : List.of(
                "dealers",
                "inventory_items",
                "lots",
                "reservations",
                "reservation_items",
                "bids"
        )) {
            assertThat(ddl)
                    .as("Expected CREATE TABLE %s", table)
                    .containsPattern("(?i)\\bCREATE\\s+TABLE\\s+" + Pattern.quote(table) + "\\b");
        }
    }

    @Test
    void moneyColumnsUseBigintAndNeverFloatingOrNumericTypes() {
        String ddl = stripComments(loadMigrationSql());

        assertThat(ddl).containsPattern("(?i)\\bstarting_price_cents\\s+BIGINT\\s+NOT\\s+NULL\\b");
        assertThat(ddl).containsPattern("(?i)\\bamount_cents\\s+BIGINT\\s+NOT\\s+NULL\\b");

        assertThat(ddl)
                .doesNotContainPattern("(?i)\\b(FLOAT|DOUBLE|REAL|DECIMAL|NUMERIC)\\b");
    }

    @Test
    void allTimestampsAreTimestamptzNotNullWithoutDbDefaults() {
        String ddl = stripComments(loadMigrationSql());

        List<String> timestampColumns = List.of("created_at", "updated_at", "close_time", "expires_at");
        for (String column : timestampColumns) {
            Matcher matcher = Pattern.compile("(?im)^\\s*" + Pattern.quote(column) + "\\s+([^,]+)").matcher(ddl);
            int matches = 0;
            while (matcher.find()) {
                matches++;
                String definition = matcher.group(1);
                assertThat(definition)
                        .as("Column %s must be TIMESTAMPTZ NOT NULL without DEFAULT", column)
                        .containsPattern("(?i)^TIMESTAMPTZ\\s+NOT\\s+NULL\\b")
                        .doesNotContainPattern("(?i)\\bDEFAULT\\b");
            }
            assertThat(matches)
                    .as("Expected at least one definition for timestamp column %s", column)
                    .isGreaterThan(0);
        }

        assertThat(ddl)
                .doesNotContainPattern("(?i)\\b(NOW\\s*\\(|CURRENT_TIMESTAMP|clock_timestamp\\s*\\()");
    }

    @Test
    void checkConstraintsAndCompositePrimaryKeyAreEnforced() {
        String ddl = stripComments(loadMigrationSql());

        assertThat(ddl).containsPattern("(?i)CHECK\\s*\\(\\s*available_qty\\s*>=\\s*0\\s*\\)");
        assertThat(ddl).containsPattern("(?i)CHECK\\s*\\(\\s*starting_price_cents\\s*>\\s*0\\s*\\)");
        assertThat(ddl).containsPattern("(?i)CHECK\\s*\\(\\s*amount_cents\\s*>\\s*0\\s*\\)");
        assertThat(ddl).containsPattern("(?i)CHECK\\s*\\(\\s*quantity\\s*>\\s*0\\s*\\)");

        assertThat(ddl).containsPattern("(?i)CONSTRAINT\\s+chk_dealers_status\\s+CHECK\\s*\\(\\s*status\\s+IN\\s*\\(");
        assertThat(ddl).containsPattern("(?i)CONSTRAINT\\s+chk_inventory_items_status\\s+CHECK\\s*\\(\\s*status\\s+IN\\s*\\(");
        assertThat(ddl).containsPattern("(?i)CONSTRAINT\\s+chk_lots_status\\s+CHECK\\s*\\(\\s*status\\s+IN\\s*\\(");
        assertThat(ddl).containsPattern("(?i)CONSTRAINT\\s+chk_reservations_status\\s+CHECK\\s*\\(\\s*status\\s+IN\\s*\\(");
        assertThat(ddl).containsPattern("(?i)CONSTRAINT\\s+chk_bids_status\\s+CHECK\\s*\\(\\s*status\\s+IN\\s*\\(");

        assertThat(ddl).containsPattern("(?i)PRIMARY\\s+KEY\\s*\\(\\s*reservation_id\\s*,\\s*sku_id\\s*\\)");
    }

    private String loadMigrationSql() {
        try (InputStream is = getClass().getClassLoader().getResourceAsStream(CORE_MIGRATION_PATH)) {
            assertThat(is).isNotNull();
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("Failed to read " + CORE_MIGRATION_PATH, e);
        }
    }

    private static String stripComments(String sql) {
        return sql.replaceAll("(?m)--.*$", "");
    }
}
