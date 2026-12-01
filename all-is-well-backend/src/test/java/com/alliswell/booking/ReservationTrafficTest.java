package com.alliswell.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.alliswell.traffic.ReservationEvents;
import com.alliswell.traffic.TrafficPolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReservationTrafficTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();
    private final MutableClock clock = new MutableClock();

    @Test
    void observationLogsItsDecisionAndKeepsAcceptingHolds() throws Exception {
        var service = service("observe");
        var queue = service.join();
        releaseTwice(service, queue.token());
        flag(queue.sessionId());
        var hold = service.hold(queue.token(), "TEST-FLIGHT", List.of("13A"));
        assertTrue(Files.readString(directory.resolve("events.jsonl")).contains("WOULD_RESTRICT"));
        service.confirm(queue.token(), hold.holdId());
    }

    @Test
    void enforcementRestrictsNewHoldsWhileKeepingExistingReservationsConfirmable() throws Exception {
        var service = service("enforce");
        var first = service.join();
        var second = service.join();
        releaseTwice(service, first.token());
        releaseTwice(service, second.token());
        var inProgress = service.hold(second.token(), "TEST-FLIGHT", List.of("14A"));
        flag(first.sessionId(), second.sessionId());

        var rejection = assertThrows(ReservationException.class,
                () -> service.hold(first.token(), "TEST-FLIGHT", List.of("13A")));
        assertEquals("AI_HOLD_RESTRICTED", rejection.code());
        assertEquals(inProgress.holdId(), service.hold(second.token(), "TEST-FLIGHT", List.of("14A")).holdId());
        service.confirm(second.token(), inProgress.holdId());

        clock.now = clock.now.plusSeconds(16);
        var recovered = service.hold(first.token(), "TEST-FLIGHT", List.of("13A"));
        service.confirm(first.token(), recovered.holdId());
    }

    private ReservationService service(String mode) {
        var settings = new BookingProperties(3, 10, 10, 60, Duration.ofMinutes(10),
                Duration.ofMinutes(5), Duration.ofMinutes(2), Duration.ofMinutes(10));
        var events = new ReservationEvents(json, directory.resolve("events.jsonl").toString());
        var policy = new TrafficPolicy(json, mode, directory.resolve("scores.json").toString(), Duration.ofSeconds(15));
        return new ReservationService(new MemoryBookingStorage(), settings, events, clock, policy);
    }

    private static void releaseTwice(ReservationService service, String token) {
        for (int i = 0; i < 2; i++) {
            String id = service.hold(token, "TEST-FLIGHT", List.of("13A")).holdId();
            service.release(token, id);
        }
    }

    private void flag(String... sessions) throws Exception {
        clock.now = clock.now.plusSeconds(1);
        var row = Map.of("observedAt", clock.now.toString(), "flagged", true, "score", .7);
        var scores = new java.util.HashMap<String, Map<String, ?>>(sessions.length);
        for (String session : sessions) {
            scores.put(session, row);
        }
        json.writeValue(directory.resolve("scores.json").toFile(),
                Map.of("generatedAt", clock.now.toString(), "scores", scores));
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-11-30T00:00:00Z");

        @Override public Instant instant() { return now; }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }
}
