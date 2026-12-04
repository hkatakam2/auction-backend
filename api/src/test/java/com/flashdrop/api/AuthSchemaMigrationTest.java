package com.flashdrop.api;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class AuthSchemaMigrationTest {

    private static final String AUTH_MIGRATION_PATH = "db/migration/V2__auth_and_refresh_tokens.sql";

    @Test
    void migrationExistsAndCreatesRuntimeRoleIdempotentlyWithLeastPrivilege() {
        String ddl = stripComments(loadMigrationSql());

        assertThat(ddl)
                .containsPattern("(?is)\\bDO\\s+\\$\\$.*?pg_roles.*?rolname\\s*=\\s*'app_runtime'.*?CREATE\\s+ROLE\\s+app_runtime\\b.*?\\$\\$;");

        assertThat(ddl)
                .containsPattern("(?i)\\bCREATE\\s+ROLE\\s+app_runtime\\b")
                .containsPattern("(?i)\\bLOGIN\\b")
                .containsPattern("(?i)\\bNOSUPERUSER\\b")
                .containsPattern("(?i)\\bNOBYPASSRLS\\b");

        assertThat(ddl)
                .containsPattern("(?i)GRANT\\s+USAGE\\s+ON\\s+SCHEMA\\s+public\\s+TO\\s+app_runtime")
                .containsPattern("(?i)GRANT\\s+SELECT\\s*,\\s*INSERT\\s*,\\s*UPDATE\\s*,\\s*DELETE\\s+ON\\s+ALL\\s+TABLES\\s+IN\\s+SCHEMA\\s+public\\s+TO\\s+app_runtime")
                .containsPattern("(?i)ALTER\\s+DEFAULT\\s+PRIVILEGES\\s+IN\\s+SCHEMA\\s+public\\s+GRANT\\s+SELECT\\s*,\\s*INSERT\\s*,\\s*UPDATE\\s*,\\s*DELETE\\s+ON\\s+TABLES\\s+TO\\s+app_runtime");
    }

    @Test
    void dealersAlterationAddsPasswordHashAndRoleWithCheckConstraint() {
        String ddl = stripComments(loadMigrationSql());

        assertThat(ddl)
                .containsPattern("(?i)ALTER\\s+TABLE\\s+dealers")
                .containsPattern("(?i)ADD\\s+COLUMN\\s+password_hash\\s+TEXT\\s+NOT\\s+NULL\\s+DEFAULT\\s+''")
                .containsPattern("(?i)ADD\\s+COLUMN\\s+role\\s+TEXT\\s+NOT\\s+NULL\\s+DEFAULT\\s+'DEALER'")
                .containsPattern("(?i)CHECK\\s*\\(\\s*role\\s+IN\\s*\\(\\s*'DEALER'\\s*,\\s*'SUPPORT_READONLY'\\s*,\\s*'ADMIN'\\s*\\)\\s*\\)");
    }

    @Test
    void refreshTokensTableAndIndexesAreDeclaredWithoutTimestampDefaults() {
        String rawSql = loadMigrationSql();
        String ddl = stripComments(rawSql);

        assertThat(ddl)
                .containsPattern("(?i)CREATE\\s+TABLE\\s+refresh_tokens\\b")
                .containsPattern("(?i)\\bid\\s+UUID\\s+PRIMARY\\s+KEY\\s+DEFAULT\\s+gen_random_uuid\\(\\)")
                .containsPattern("(?i)\\bdealer_id\\s+UUID\\s+NOT\\s+NULL\\s+REFERENCES\\s+dealers\\s*\\(\\s*id\\s*\\)\\s+ON\\s+DELETE\\s+CASCADE")
                .containsPattern("(?i)\\btoken_family_id\\s+UUID\\s+NOT\\s+NULL\\b")
                .containsPattern("(?i)\\btoken_hash\\s+TEXT\\s+NOT\\s+NULL\\s+UNIQUE\\b")
                .containsPattern("(?i)\\breplaced_by_id\\s+UUID\\s+REFERENCES\\s+refresh_tokens\\s*\\(\\s*id\\s*\\)")
                .containsPattern("(?i)CREATE\\s+INDEX\\s+\\w+\\s+ON\\s+refresh_tokens\\s*\\(\\s*token_family_id\\s*\\)")
                .containsPattern("(?i)CREATE\\s+INDEX\\s+\\w+\\s+ON\\s+refresh_tokens\\s*\\(\\s*dealer_id\\s*\\)");

        for (String column : List.of("expires_at", "revoked_at", "created_at")) {
            Matcher matcher = Pattern.compile("(?im)^\\s*" + Pattern.quote(column) + "\\s+([^,)]+)").matcher(ddl);
            assertThat(matcher.find())
                    .as("Expected column %s in refresh_tokens", column)
                    .isTrue();
            String definition = matcher.group(1);
            assertThat(definition)
                    .as("Column %s must use TIMESTAMPTZ without DEFAULT", column)
                    .containsPattern("(?i)^TIMESTAMPTZ\\b")
                    .doesNotContainPattern("(?i)\\bDEFAULT\\b");
        }

        assertThat(rawSql)
                .doesNotContainPattern("(?i)\\b(NOW\\s*\\(|CURRENT_TIMESTAMP|clock_timestamp\\s*\\()");
    }

    @Test
    @SuppressWarnings("unchecked")
    void applicationYmlSeparatesRuntimeDatasourceFromFlywayMigrator() {
        Yaml yaml = new Yaml();
        Map<String, Object> root;
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("application.yml")) {
            assertThat(is).isNotNull();
            root = yaml.load(is);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        Map<String, Object> spring = (Map<String, Object>) root.get("spring");
        Map<String, Object> datasource = (Map<String, Object>) spring.get("datasource");
        Map<String, Object> flyway = (Map<String, Object>) spring.get("flyway");

        assertThat(String.valueOf(datasource.get("username"))).isEqualTo("${SPRING_DATASOURCE_USERNAME:app_runtime}");
        assertThat(String.valueOf(datasource.get("password"))).isEqualTo("${SPRING_DATASOURCE_PASSWORD:app_runtime}");
        assertThat(String.valueOf(flyway.get("user"))).isEqualTo("${SPRING_FLYWAY_USER:app}");
        assertThat(String.valueOf(flyway.get("password"))).isEqualTo("${SPRING_FLYWAY_PASSWORD:app}");
    }

    private String loadMigrationSql() {
        try (InputStream is = getClass().getClassLoader().getResourceAsStream(AUTH_MIGRATION_PATH)) {
            assertThat(is).isNotNull();
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("Failed to read " + AUTH_MIGRATION_PATH, e);
        }
    }

    private static String stripComments(String sql) {
        return sql.replaceAll("(?m)--.*$", "");
    }
}
