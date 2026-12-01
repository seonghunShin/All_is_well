package com.alliswell.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.alliswell.flights.FlightOfferCatalog.Offer;
import com.alliswell.traffic.ReservationEvents;
import com.alliswell.traffic.TrafficPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Deterministic service scenarios; these assertions are not a real load or model-accuracy benchmark. */
class ReservationScenarioTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();
    private final MutableClock clock = new MutableClock();

    @Test
    void normalFamilyCanReselectThreeSeatsOnceEvenWhenModelFlagsItsSession() throws Exception {
        var service = service(3);
        var family = service.join("family");
        var observer = service.join("observer");
        Offer offer = offer("family-flight", "GMP → CJU", 3, clock.instant().plusSeconds(3600));
        scores(List.of(family), false);
        var initial = service.hold("family", family.token(), offer.id(), List.of("13C", "13A", "13B"), () -> offer);
        assertEquals(List.of("13A", "13B", "13C"), initial.legs().get(0).seats());
        service.release("family", family.token(), initial.holdId());

        // An intentionally flagged snapshot checks the guard against a harmless single reselection.
        clock.advance(Duration.ofSeconds(1));
        scores(List.of(family), true);
        var reselected = service.hold("family", family.token(), offer.id(), List.of("14A", "14B", "14C"), () -> offer);
        var booking = service.confirm("family", family.token(), reselected.holdId());
        assertEquals(3, booking.passengers());
        assertEquals(List.of("14A", "14B", "14C"), booking.seats());
        assertEquals(new BigDecimal("360000"), booking.total());
        assertEquals(List.of("14A", "14B", "14C"),
                service.availability("observer", observer.token(), () -> offer).occupiedSeats());
        List<JsonNode> events = events();
        assertEquals(1, count(events, "SEAT_RELEASE", "RELEASED"));
        assertEquals(1, count(events, "AI_DECISION", "FLAGGED"));
        assertEquals(0, count(events, "AI_DECISION", "RESTRICTED"));
        assertEquals(1, count(events, "BOOKING_CONFIRM", "CONFIRMED"));
    }

    @Test
    void suddenNormalSurgeKeepsFifoAndCompletesAllBookingsWithoutAiRestrictions() throws Exception {
        var service = service(3);
        List<ReservationService.QueueView> joined = new ArrayList<>();
        for (int index = 0; index < 12; index++) {
            var ticket = service.join("normal-" + index);
            joined.add(ticket);
            assertEquals(index < 3 ? BookingState.Status.ADMITTED : BookingState.Status.WAITING, ticket.state());
            assertEquals(index < 3 ? 0 : index - 2, ticket.position());
        }
        scores(joined, false);
        Offer offer = offer("surge-flight", "GMP → CJU", 1, clock.instant().plusSeconds(3600));
        for (int index = 0; index < joined.size(); index++) {
            String owner = "normal-" + index;
            var ticket = joined.get(index);
            assertEquals(BookingState.Status.ADMITTED, service.status(owner, ticket.token()).state());
            var hold = service.hold(owner, ticket.token(), offer.id(), List.of((index + 1) + "A"), () -> offer);
            clock.advance(Duration.ofSeconds(1));
            service.confirm(owner, ticket.token(), hold.holdId());
            assertEquals(1, service.bookings(owner).size());
        }
        List<JsonNode> events = events();
        assertEquals(joined.stream().map(ReservationService.QueueView::sessionId).toList(),
                events.stream().filter(row -> row.path("action").asText().equals("QUEUE_ADMIT"))
                        .map(row -> row.path("sessionId").asText()).toList());
        assertEquals(12, count(events, "QUEUE_ENQUEUED", "WAITING"));
        assertEquals(12, count(events, "BOOKING_CONFIRM", "CONFIRMED"));
        assertEquals(12, count(events, "AI_DECISION", "NORMAL"));
        assertEquals(0, count(events, "AI_DECISION", "RESTRICTED"));
        assertEquals(0, count(events, "AI_DECISION", "WOULD_RESTRICT"));
        String lastSession = joined.get(joined.size() - 1).sessionId();
        Instant enqueuedAt = timestamp(events, lastSession, "QUEUE_ENQUEUED");
        Instant admittedAt = timestamp(events, lastSession, "QUEUE_ADMIT");
        assertEquals(Duration.ofSeconds(9), Duration.between(enqueuedAt, admittedAt));
    }

    @Test
    void differentOutboundsCompetingForOneReturnSeatLeaveLosersOutboundImmediatelyAvailable() throws Exception {
        var service = service(3);
        var first = service.join("first");
        var second = service.join("second");
        var independent = service.join("independent");
        scores(List.of(first, second, independent), false);
        Offer outboundOne = offer("outbound-one", "GMP → CJU", 1, clock.instant().plusSeconds(3600));
        Offer outboundTwo = offer("outbound-two", "GMP → CJU", 1, clock.instant().plusSeconds(7200));
        Offer inbound = offer("shared-inbound", "CJU → GMP", 1, clock.instant().plusSeconds(3 * 86400));
        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        Attempt one;
        Attempt two;
        try {
            var futureOne = workers.submit(() -> compete(service, "first", first.token(), outboundOne, inbound, start));
            var futureTwo = workers.submit(() -> compete(service, "second", second.token(), outboundTwo, inbound, start));
            start.countDown();
            one = futureOne.get(3, TimeUnit.SECONDS);
            two = futureTwo.get(3, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }
        assertEquals(1, List.of(one, two).stream().filter(attempt -> attempt.hold() != null).count());
        Attempt winner = one.hold() != null ? one : two;
        Attempt loser = one.hold() == null ? one : two;
        assertEquals("SEAT_UNAVAILABLE", loser.failure());
        assertEquals(2, winner.hold().legs().size());
        assertEquals(List.of("13B"),
                service.availability("independent", independent.token(), () -> inbound).occupiedSeats());
        assertEquals(List.of("13A"),
                service.availability("independent", independent.token(), winner::outbound).occupiedSeats());
        assertTrue(service.availability("independent", independent.token(), loser::outbound).occupiedSeats().isEmpty());

        // The winning round trip remains held while an unrelated booking claims the losing outbound.
        var single = service.hold("independent", independent.token(), loser.outbound().id(), List.of("13A"), loser::outbound);
        var independentBooking = service.confirm("independent", independent.token(), single.holdId());
        assertEquals(loser.outbound().flightId(), independentBooking.flightId());
        assertEquals(1, independentBooking.legs().size());
        var winningBooking = service.confirm(winner.owner(), winner.token(), winner.hold().holdId());
        assertEquals(2, winningBooking.legs().size());
        assertTrue(service.bookings(loser.owner()).isEmpty());
        assertEquals(1, count(events(), "SEAT_HOLD", "SEAT_UNAVAILABLE"));
    }

    private ReservationService service(int capacity) {
        var properties = new BookingProperties(capacity, 100, 100, 60, Duration.ofMinutes(10),
                Duration.ofMinutes(5), Duration.ofMinutes(2), Duration.ofMinutes(10));
        var policy = new TrafficPolicy(json, "enforce", directory.resolve("scores.json").toString(), Duration.ofSeconds(15));
        return new ReservationService(new MemoryBookingStorage(), properties,
                new ReservationEvents(json, directory.resolve("events.jsonl").toString()), clock, policy);
    }

    private void scores(List<ReservationService.QueueView> tickets, boolean flagged) throws Exception {
        var rows = new LinkedHashMap<String, Map<String, Object>>();
        for (var ticket : tickets) {
            rows.put(ticket.sessionId(), Map.of("observedAt", clock.instant().toString(),
                    "flagged", flagged, "score", flagged ? .8 : .2));
        }
        json.writeValue(directory.resolve("scores.json").toFile(),
                Map.of("generatedAt", clock.instant().toString(), "scores", rows));
    }

    private List<JsonNode> events() throws Exception {
        List<JsonNode> rows = new ArrayList<>();
        for (String line : Files.readAllLines(directory.resolve("events.jsonl"))) {
            rows.add(json.readTree(line));
        }
        return rows;
    }

    private static long count(List<JsonNode> events, String action, String outcome) {
        return events.stream().filter(row -> row.path("action").asText().equals(action)
                && row.path("outcome").asText().equals(outcome)).count();
    }

    private static Instant timestamp(List<JsonNode> events, String sessionId, String action) {
        return events.stream().filter(row -> row.path("sessionId").asText().equals(sessionId)
                && row.path("action").asText().equals(action)).map(row -> Instant.parse(row.path("timestamp").asText()))
                .findFirst().orElseThrow();
    }

    private static Offer offer(String id, String route, int passengers, Instant departure) {
        var seats = new LinkedHashMap<String, Integer>();
        for (int row = 1; row <= 20; row++) {
            for (char column : "ABC".toCharArray()) {
                seats.put(row + String.valueOf(column), row == 13 && column == 'A' ? 15000 : 0);
            }
        }
        return new Offer(id, id, "virtual", id, "시나리오 항공", "PR101", route,
                "2026-12-01", "09:00", "10:00", 0, 60, "economy", passengers,
                BigDecimal.valueOf(120000L * passengers), "KRW", departure, departure, Map.copyOf(seats));
    }

    private static Attempt compete(ReservationService service, String owner, String token,
                                    Offer outbound, Offer inbound, CountDownLatch start) throws Exception {
        start.await();
        try {
            var hold = service.holdRoundTrip(owner, token, List.of(
                    new ReservationService.HoldSelection(outbound.id(), List.of("13A")),
                    new ReservationService.HoldSelection(inbound.id(), List.of("13B"))),
                    id -> id.equals(outbound.id()) ? outbound : inbound);
            return new Attempt(owner, token, outbound, hold, null);
        } catch (ReservationException failure) {
            return new Attempt(owner, token, outbound, null, failure.code());
        }
    }

    private record Attempt(String owner, String token, Offer outbound, ReservationService.HoldPriceView hold,
                           String failure) {}

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-11-30T00:00:00Z");
        void advance(Duration duration) { now = now.plus(duration); }
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }
}
