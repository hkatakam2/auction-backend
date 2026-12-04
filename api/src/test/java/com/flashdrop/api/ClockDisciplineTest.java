package com.flashdrop.api;

import com.flashdrop.api.config.ClockConfig;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class ClockDisciplineTest {

    private static final Pattern FORBIDDEN_TIME_CALLS = Pattern.compile(
            "\\b(?:Instant|LocalDateTime|OffsetDateTime|ZonedDateTime|LocalDate)\\.now\\s*\\("
                    + "|\\bSystem\\.currentTimeMillis\\s*\\("
                    + "|\\bnew\\s+(?:java\\.util\\.)?Date\\s*\\("
    );

    @Test
    void mainSourcesContainZeroDirectWallClockCalls() throws IOException {
        Path mainJava = Path.of("src/main/java");
        assertThat(Files.isDirectory(mainJava)).isTrue();

        List<Path> javaFiles;
        try (Stream<Path> walk = Files.walk(mainJava)) {
            javaFiles = walk.filter(p -> p.toString().endsWith(".java")).toList();
        }
        assertThat(javaFiles).isNotEmpty();

        for (Path file : javaFiles) {
            String source = Files.readString(file, StandardCharsets.UTF_8);
            assertThat(FORBIDDEN_TIME_CALLS.matcher(source).find())
                    .as("Direct wall-clock call forbidden in %s; inject java.time.Clock instead", file)
                    .isFalse();
        }
    }

    @Test
    void defaultClockBeanUsesUtc() {
        Clock clock = new ClockConfig().clock();
        assertThat(clock.getZone()).isEqualTo(ZoneOffset.UTC);
    }
}
