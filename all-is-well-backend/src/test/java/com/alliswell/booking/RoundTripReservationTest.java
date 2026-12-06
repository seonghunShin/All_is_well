package com.alliswell.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.alliswell.flights.FlightOfferCatalog.Offer;
import com.alliswell.traffic.ReservationEvents;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RoundTripReservationTest {
    @TempDir Path tempDir;

    @Test
    void roundTripIsOnePricedHoldAndReceiptAndCancellationFreesBothLegs() {
        Fixture f = fixture();
        var ticket = f.service.join("owner");
        var observer = f.service.join("observer");
        var hold = f.hold("owner", ticket.token());
        assertEquals(new BigDecimal("200000"), hold.fare());
        assertEquals(new BigDecimal("15000"), hold.seatFee());
        assertEquals(new BigDecimal("215000"), hold.total());
        assertEquals(List.of(new BigDecimal("135000"), new BigDecimal("80000")),
                hold.legs().stream().map(ReservationService.LegView::total).toList());
        assertEquals(hold, f.service.holdRoundTrip("owner", ticket.token(), selections(),
                id -> { throw new AssertionError("A retry must retain both existing fare snapshots"); }));
        assertEquals(List.of("13A"), f.service.availability("observer", observer.token(), () -> f.out).occupiedSeats());
        assertEquals(List.of("13B"), f.service.availability("observer", observer.token(), () -> f.back).occupiedSeats());

        var booking = f.service.confirm("owner", ticket.token(), hold.holdId());
        assertEquals(hold.total(), booking.total());
        assertEquals(hold.legs(), booking.legs());
        assertEquals("GMP → CJU", booking.route());
        assertEquals(booking, f.service.confirm("owner", ticket.token(), hold.holdId()));
        assertEquals(List.of(booking), f.service.bookings("owner"));
        assertTrue(f.service.bookings("observer").isEmpty());
        assertEquals(List.of("13B"), f.service.availability("observer", observer.token(), () -> f.back).occupiedSeats());

        var canceled = f.service.cancel("owner", booking.code());
        assertEquals("canceled", canceled.status());
        assertEquals(booking.legs(), canceled.legs());
        assertEquals(canceled, f.service.cancel("owner", booking.code()));
        assertTrue(f.service.availability("observer", observer.token(), () -> f.out).occupiedSeats().isEmpty());
        assertTrue(f.service.availability("observer", observer.token(), () -> f.back).occupiedSeats().isEmpty());
    }

    @Test
    void conflictOnReturnLegDoesNotPartiallyHoldOutbound() {
        Fixture f = fixture();
        var blocker = f.service.join("blocker");
        var first = f.service.hold("blocker", blocker.token(), f.back.id(), List.of("13B"), () -> f.back);
        var traveler = f.service.join("traveler");
        var observer = f.service.join("observer");
        assertCode("SEAT_UNAVAILABLE", () -> f.hold("traveler", traveler.token()));
        assertTrue(f.service.availability("observer", observer.token(), () -> f.out).occupiedSeats().isEmpty());
        assertEquals(List.of("13B"), f.service.availability("observer", observer.token(), () -> f.back).occupiedSeats());
        f.service.release("blocker", blocker.token(), first.holdId());
        assertEquals(2, f.hold("traveler", traveler.token()).legs().size());
    }

    @Test
    void concurrentRoundTripsReserveBothLegsForOnlyOneTraveler() throws Exception {
        Fixture f = fixture();
        var one = f.service.join("one");
        var two = f.service.join("two");
        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> compete(f, "one", one.token(), start));
            var second = workers.submit(() -> compete(f, "two", two.token(), start));
            start.countDown();
            assertEquals(List.of("HELD", "SEAT_UNAVAILABLE"),
                    List.of(first.get(3, TimeUnit.SECONDS), second.get(3, TimeUnit.SECONDS)).stream().sorted().toList());
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void releaseWithdrawalAndExpirationEachFreeBothLegs() {
        for (String action : List.of("release", "withdraw", "expire")) {
            Fixture f = fixture();
            var traveler = f.service.join("traveler");
            var observer = f.service.join("observer");
            var hold = f.hold("traveler", traveler.token());
            switch (action) {
                case "release" -> f.service.release("traveler", traveler.token(), hold.holdId());
                case "withdraw" -> f.service.withdraw("traveler", traveler.token());
                case "expire" -> f.clock.advance(Duration.ofMinutes(2));
                default -> throw new AssertionError(action);
            }
            assertTrue(f.service.availability("observer", observer.token(), () -> f.out).occupiedSeats().isEmpty(), action);
            assertTrue(f.service.availability("observer", observer.token(), () -> f.back).occupiedSeats().isEmpty(), action);
            if (action.equals("expire")) {
                assertCode("HOLD_NOT_FOUND", () -> f.service.confirm("traveler", traveler.token(), hold.holdId()));
            }
        }
    }

    @Test
    void validatesReturnRouteCabinCurrencyPassengerCountAndBothSeatSelections() {
        Fixture f = fixture();
        var ticket = f.service.join("owner");
        for (Offer invalid : List.of(
                copy(f.back, "CJU → PUS", "economy", 1, "KRW", f.back.departureAt(), f.back.arrivalAt()),
                copy(f.back, f.back.route(), "business", 1, "KRW", f.back.departureAt(), f.back.arrivalAt()),
                copy(f.back, f.back.route(), "economy", 1, "USD", f.back.departureAt(), f.back.arrivalAt()))) {
            assertCode("INVALID_ITINERARY", () -> f.service.holdRoundTrip("owner", ticket.token(), selections(),
                    id -> id.equals(f.out.id()) ? f.out : invalid));
        }
        Offer twoPassengers = copy(f.back, f.back.route(), "economy", 2, "KRW", f.back.departureAt(), f.back.arrivalAt());
        assertCode("INVALID_ITINERARY", () -> f.service.holdRoundTrip("owner", ticket.token(), List.of(
                selections().get(0), new ReservationService.HoldSelection("back", List.of("13A", "13B"))),
                id -> id.equals("out") ? f.out : twoPassengers));
        assertCode("INVALID_SEATS", () -> f.service.holdRoundTrip("owner", ticket.token(), List.of(
                selections().get(0), new ReservationService.HoldSelection("back", List.of("13A", "13B"))), f::offer));
        assertCode("INVALID_REQUEST", () -> f.service.holdRoundTrip("owner", ticket.token(), List.of(selections().get(0)), f::offer));
        assertEquals(2, f.hold("owner", ticket.token()).legs().size());
    }

    @Test
    void returnMustDepartStrictlyAfterReliableUtcArrivalAndUnknownArrivalIsRejected() {
        Fixture f = fixture();
        var ticket = f.service.join("owner");
        for (Instant departure : List.of(f.out.arrivalAt().minusSeconds(1), f.out.arrivalAt())) {
            Offer overlapping = copy(f.back, f.back.route(), "economy", 1, "KRW", departure, departure.plusSeconds(3600));
            assertCode("INVALID_ITINERARY", () -> f.service.holdRoundTrip("owner", ticket.token(), selections(),
                    id -> id.equals("out") ? f.out : overlapping));
        }
        Offer unknown = copy(f.out, f.out.route(), "economy", 1, "KRW", f.out.departureAt(), null);
        assertCode("SCHEDULE_UNVERIFIABLE", () -> f.service.holdRoundTrip("owner", ticket.token(), selections(),
                id -> id.equals("out") ? unknown : f.back));
        assertEquals(2, f.hold("owner", ticket.token()).legs().size());
    }

    @Test
    void cardTestCallbackCreatesOneReceiptAndPreservesTheSeparateAuthorizationAmount() {
        Fixture f = fixture(new JsonStorage());
        var owner = f.service.join("owner");
        var hold = f.hold("owner", owner.token());
        var payment = f.service.prepareInicis("owner", owner.token(), hold.holdId(), 1000);
        assertEquals(payment.orderId(), f.service.prepareInicis("owner", owner.token(), hold.holdId(), 1000).orderId());
        assertCode("PAYMENT_NOT_FOUND", () -> f.service.payment("other", payment.orderId()));
        assertCode("PAYMENT_IN_PROGRESS", () -> f.service.confirm("owner", owner.token(), hold.holdId()));
        assertEquals(1000, f.service.claimInicis(payment.orderId()).amount());
        assertNull(f.service.claimInicis(payment.orderId()));
        assertCode("PAYMENT_IN_PROGRESS", () -> f.service.release("owner", owner.token(), hold.holdId()));

        var confirmed = f.service.confirmInicis(payment.orderId(), "test-tid");
        assertEquals("confirmed", confirmed.status());
        assertEquals("inicis", confirmed.booking().paymentProvider());
        assertEquals(1000, confirmed.booking().paymentAmount());
        assertEquals(new BigDecimal("215000"), confirmed.booking().total());
        assertEquals(2, confirmed.booking().legs().size());
        assertNull(f.service.claimInicis(payment.orderId()));
        assertEquals(confirmed.booking().code(), f.service.bookings("owner").get(0).code());
        assertEquals(1000, f.service.cancel("owner", confirmed.booking().code()).paymentAmount());
    }

    @Test
    void closingOrExpiringACardAttemptPreventsApprovalAndDoesNotCreateAReceipt() {
        Fixture f = fixture();
        var owner = f.service.join("owner");
        var hold = f.hold("owner", owner.token());
        var first = f.service.prepareInicis("owner", owner.token(), hold.holdId(), 1000);
        f.service.closeInicis(first.orderId());
        assertNull(f.service.claimInicis(first.orderId()));

        f.clock.advance(Duration.ofMinutes(1));
        var second = f.service.prepareInicis("owner", owner.token(), hold.holdId(), 1000);
        assertEquals(first.expiresAt(), second.expiresAt());
        f.clock.advance(Duration.ofMinutes(2));
        assertNull(f.service.claimInicis(second.orderId()));
        assertEquals("expired", f.service.payment("owner", second.orderId()).status());
        assertTrue(f.service.bookings("owner").isEmpty());
    }

    @Test
    void firstCardCheckoutSurvivesTheOriginalAdmissionDeadlineAndSlowApproval() {
        Fixture f = fixture();
        var owner = f.service.join("owner");
        f.clock.advance(Duration.ofMinutes(4).plusSeconds(50));
        var hold = f.hold("owner", owner.token());
        assertEquals(owner.expiresAt(), hold.expiresAt());

        var payment = f.service.prepareInicis("owner", owner.token(), hold.holdId(), 1000);
        assertEquals(f.clock.instant().plus(Duration.ofMinutes(3)), payment.expiresAt());
        f.clock.advance(Duration.ofMinutes(3).minusSeconds(1));
        assertEquals(1000, f.service.claimInicis(payment.orderId()).amount());
        f.clock.advance(Duration.ofSeconds(5));
        assertEquals("confirmed", f.service.confirmInicis(payment.orderId(), "test-tid").status());
        assertEquals(1, f.service.bookings("owner").size());
    }

    @Test
    void legacySingleLegSnapshotsDeserializeAndRemainBookableAndCancelable() throws Exception {
        var jsonStorage = new JsonStorage();
        Fixture f = fixture(jsonStorage);
        var owner = f.service.join("owner");
        var observer = f.service.join("observer");
        var hold = f.service.hold("owner", owner.token(), f.out.id(), List.of("13A"), () -> f.out);
        jsonStorage.removeNewFields();
        assertEquals(List.of("13A"), f.service.availability("observer", observer.token(), () -> f.out).occupiedSeats());
        var booking = f.service.confirm("owner", owner.token(), hold.holdId());
        assertEquals(1, booking.legs().size());
        assertEquals(new BigDecimal("135000"), booking.total());
        jsonStorage.removeNewFields();
        var restored = f.service.bookings("owner").get(0);
        assertEquals(booking.code(), restored.code());
        assertEquals(1, restored.legs().size());
        assertFalse(restored.legs().isEmpty());
        f.service.cancel("owner", restored.code());
        assertTrue(f.service.availability("observer", observer.token(), () -> f.out).occupiedSeats().isEmpty());
    }

    @Test
    void roundTripSnapshotSurvivesStorageSerialization() {
        Fixture f = fixture(new JsonStorage());
        var owner = f.service.join("owner");
        var hold = f.hold("owner", owner.token());
        var booking = f.service.confirm("owner", owner.token(), hold.holdId());
        assertEquals(booking, f.service.bookings("owner").get(0));
        assertEquals(2, booking.legs().size());
        assertEquals(f.out.arrivalAt(), booking.legs().get(0).arrivalAt());
    }

    private Fixture fixture() {
        return fixture(new MemoryBookingStorage());
    }

    private Fixture fixture(BookingStorage storage) {
        var clock = new TestClock();
        var settings = new BookingProperties(5, 20, 100, 200, Duration.ofMinutes(10),
                Duration.ofMinutes(5), Duration.ofMinutes(2), Duration.ofMinutes(10));
        var service = new ReservationService(storage, settings,
                new ReservationEvents(new ObjectMapper(), tempDir.resolve("events.jsonl").toString()), clock);
        var out = offer("out", "GMP → CJU", clock.instant().plusSeconds(3600), "120000");
        var back = offer("back", "CJU → GMP", clock.instant().plusSeconds(3 * 86400), "80000");
        return new Fixture(service, clock, out, back);
    }

    private static List<ReservationService.HoldSelection> selections() {
        return List.of(new ReservationService.HoldSelection("out", List.of("13A")),
                new ReservationService.HoldSelection("back", List.of("13B")));
    }

    private static Offer offer(String id, String route, Instant departure, String fare) {
        return new Offer(id, "flight-" + id, "real", id, "연습항공", "PR101", route,
                "2026-12-01", "09:00", "10:00", 0, 60, "economy", 1, new BigDecimal(fare),
                "KRW", departure, departure, Map.of("13A", 15000, "13B", 0));
    }

    private static Offer copy(Offer source, String route, String cabin, int passengers, String currency,
                              Instant departure, Instant arrival) {
        return new Offer(source.id(), source.flightKey(), source.kind(), source.flightId(), source.airline(),
                source.flightNums(), route, source.date(), source.depTime(), source.arrTime(), source.dayDiff(),
                source.durationMin(), cabin, passengers, source.fare(), currency, departure, source.expiresAt(), source.seats(), arrival);
    }

    private static String compete(Fixture f, String owner, String token, CountDownLatch start) throws Exception {
        start.await();
        try {
            f.hold(owner, token);
            return "HELD";
        } catch (ReservationException failure) {
            return failure.code();
        }
    }

    private static void assertCode(String code, Runnable action) {
        assertEquals(code, assertThrows(ReservationException.class, action::run).code());
    }

    private record Fixture(ReservationService service, TestClock clock, Offer out, Offer back) {
        Offer offer(String id) {
            return id.equals(out.id()) ? out : back;
        }

        ReservationService.HoldPriceView hold(String owner, String token) {
            return service.holdRoundTrip(owner, token, selections(), this::offer);
        }
    }

    private static final class TestClock extends Clock {
        private Instant now = Instant.parse("2026-11-30T00:00:00Z");
        void advance(Duration duration) { now = now.plus(duration); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }

    private static final class JsonStorage implements BookingStorage {
        private final ObjectMapper json = new ObjectMapper();
        private String snapshot = "{\"tickets\":{},\"holds\":{},\"receipts\":{}}";

        @Override
        public synchronized <T> T update(Function<BookingState, T> operation) {
            try {
                BookingState state = json.readValue(snapshot, BookingState.class);
                T result = operation.apply(state);
                snapshot = json.writeValueAsString(state);
                return result;
            } catch (java.io.IOException error) {
                throw new AssertionError(error);
            }
        }

        void removeNewFields() throws Exception {
            ObjectNode root = (ObjectNode) json.readTree(snapshot);
            root.remove("payments");
            for (String collection : List.of("holds", "receipts")) {
                for (var value : root.path(collection)) {
                    ((ObjectNode) value).remove("legs");
                    ((ObjectNode) value).remove("payment");
                    ((ObjectNode) value.path("quote")).remove("arrivalAt");
                }
            }
            snapshot = json.writeValueAsString(root);
        }
    }
}
