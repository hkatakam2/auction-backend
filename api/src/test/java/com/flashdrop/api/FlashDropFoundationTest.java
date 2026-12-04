package com.flashdrop.api;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FlashDropFoundationTest {

    @Test
    void jpaAndHibernateAreNotOnClasspath() {
        assertThatThrownBy(() -> Class.forName("org.hibernate.Session"))
                .isInstanceOf(ClassNotFoundException.class);
        assertThatThrownBy(() -> Class.forName("jakarta.persistence.Entity"))
                .isInstanceOf(ClassNotFoundException.class);
    }

    @Test
    void requiredStackClassesAreOnClasspath() throws ClassNotFoundException {
        assertThat(Class.forName("org.springframework.jdbc.core.JdbcTemplate")).isNotNull();
        assertThat(Class.forName("jakarta.validation.Validator")).isNotNull();
        assertThat(Class.forName("org.springframework.data.redis.core.StringRedisTemplate")).isNotNull();
        assertThat(Class.forName("org.flywaydb.core.Flyway")).isNotNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void actuatorHealthProbesAreConfiguredCorrectly() {
        Yaml yaml = new Yaml();
        Map<String, Object> root;
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("application.yml")) {
            assertThat(is).isNotNull();
            root = yaml.load(is);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        Map<String, Object> management = (Map<String, Object>) root.get("management");
        Map<String, Object> endpoint = (Map<String, Object>) management.get("endpoint");
        Map<String, Object> health = (Map<String, Object>) endpoint.get("health");
        Map<String, Object> group = (Map<String, Object>) health.get("group");

        Map<String, Object> liveness = (Map<String, Object>) group.get("liveness");
        assertThat(liveness.get("additional-path")).isEqualTo("server:/health/live");
        assertThat(String.valueOf(liveness.get("include"))).contains("livenessState");

        Map<String, Object> readiness = (Map<String, Object>) group.get("readiness");
        assertThat(readiness.get("additional-path")).isEqualTo("server:/health/ready");
        String readinessInclude = String.valueOf(readiness.get("include"));
        assertThat(List.of(readinessInclude.split("\\s*,\\s*")))
                .containsExactlyInAnyOrder("readinessState", "db", "redis");
    }
}
