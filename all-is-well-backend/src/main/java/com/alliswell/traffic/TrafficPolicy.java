package com.alliswell.traffic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class TrafficPolicy {
    private static final int MAX_SNAPSHOT_BYTES = 512 * 1024;
    private static final Duration RELOAD_INTERVAL = Duration.ofMillis(250);
    private static final Duration CLOCK_TOLERANCE = Duration.ofSeconds(2);

    private final ObjectMapper json;
    private final Path file;
    private final Mode mode;
    private final Duration maxAge;
    private JsonNode snapshot;
    private Instant nextRead = Instant.MIN;

    public TrafficPolicy(ObjectMapper json, @Value("${traffic.mode:off}") String mode,
                         @Value("${traffic.scores-file:logs/traffic-scores.json}") String file,
                         @Value("${traffic.max-score-age:PT15S}") Duration maxAge) {
        this.json = json;
        this.file = Path.of(file);
        this.mode = Mode.valueOf(mode.trim().toUpperCase(Locale.ROOT));
        if (maxAge.isZero() || maxAge.isNegative()) {
            throw new IllegalArgumentException("traffic.max-score-age must be positive");
        }
        this.maxAge = maxAge;
    }

    public Decision evaluate(String sessionId, boolean recentReleases, Instant now) {
        if (mode == Mode.OFF) {
            return null;
        }
        JsonNode current = snapshotAt(now);
        if (current == null || !fresh(current.path("generatedAt"), now)) {
            return Decision.unavailable();
        }
        JsonNode row = current.path("scores").path(sessionId);
        JsonNode score = row.path("score");
        JsonNode flagged = row.path("flagged");
        if (!score.isNumber() || !Double.isFinite(score.doubleValue()) || !flagged.isBoolean()
                || !fresh(row.path("observedAt"), now)) {
            return Decision.unavailable();
        }
        double value = score.doubleValue();
        if (!flagged.booleanValue()) {
            return new Decision("NORMAL", value, false);
        }
        if (!recentReleases) {
            return new Decision("FLAGGED", value, false);
        }
        boolean restrict = mode == Mode.ENFORCE;
        return new Decision(restrict ? "RESTRICTED" : "WOULD_RESTRICT", value, restrict);
    }

    private boolean fresh(JsonNode timestamp, Instant now) {
        if (!timestamp.isTextual()) {
            return false;
        }
        try {
            Instant observed = Instant.parse(timestamp.textValue());
            return !observed.isBefore(now.minus(maxAge)) && !observed.isAfter(now.plus(CLOCK_TOLERANCE));
        } catch (DateTimeParseException error) {
            return false;
        }
    }

    private synchronized JsonNode snapshotAt(Instant now) {
        if (!now.isBefore(nextRead)) {
            nextRead = now.plus(RELOAD_INTERVAL);
            try (var input = Files.newInputStream(file)) {
                byte[] contents = input.readNBytes(MAX_SNAPSHOT_BYTES + 1);
                snapshot = contents.length <= MAX_SNAPSHOT_BYTES ? json.readTree(contents) : null;
            } catch (IOException | SecurityException error) {
                snapshot = null;
            }
        }
        return snapshot;
    }

    private enum Mode {
        OFF, OBSERVE, ENFORCE
    }

    public record Decision(String outcome, Double score, boolean restrict) {
        private static Decision unavailable() {
            return new Decision("SCORE_UNAVAILABLE", null, false);
        }
    }
}
