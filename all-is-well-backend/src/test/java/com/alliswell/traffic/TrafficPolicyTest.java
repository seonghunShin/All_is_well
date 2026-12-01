package com.alliswell.traffic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TrafficPolicyTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();
    private final Instant now = Instant.parse("2026-11-30T00:00:00Z");

    @Test
    void scoresOnlyRestrictInEnforceModeWithRecentReleases() throws Exception {
        writeScore(now, now, true);
        assertNull(policy("off").evaluate("session", true, now));
        var observation = policy("observe").evaluate("session", true, now);
        assertEquals("WOULD_RESTRICT", observation.outcome());
        assertFalse(observation.restrict());

        var enforcement = policy("enforce");
        assertFalse(enforcement.evaluate("session", false, now).restrict());
        assertTrue(enforcement.evaluate("session", true, now).restrict());
        assertFalse(enforcement.evaluate("another-session", true, now).restrict());
    }

    @Test
    void staleOrMissingWorkerDataLeavesServerRulesInControl() throws Exception {
        var policy = policy("enforce");
        assertEquals("SCORE_UNAVAILABLE", policy.evaluate("session", true, now).outcome());

        writeScore(now, now.minusSeconds(16), true);
        assertFalse(policy.evaluate("session", true, now.plusSeconds(1)).restrict());

        Instant next = now.plusSeconds(2);
        writeScore(next, next, true);
        assertTrue(policy.evaluate("session", true, next).restrict());
        assertFalse(policy.evaluate("session", true, next.plusSeconds(16)).restrict());

        Files.writeString(directory.resolve("scores.json"), "{");
        assertEquals("SCORE_UNAVAILABLE", policy.evaluate("session", true, next.plusSeconds(17)).outcome());
    }

    private TrafficPolicy policy(String mode) {
        return new TrafficPolicy(json, mode, directory.resolve("scores.json").toString(), Duration.ofSeconds(15));
    }

    private void writeScore(Instant generatedAt, Instant observedAt, boolean flagged) throws Exception {
        json.writeValue(directory.resolve("scores.json").toFile(), Map.of(
                "generatedAt", generatedAt.toString(),
                "scores", Map.of("session", Map.of("observedAt", observedAt.toString(),
                        "flagged", flagged, "score", .71))));
    }
}
