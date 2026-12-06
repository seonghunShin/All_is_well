package com.alliswell.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.alliswell.auth.AccountSession;
import com.alliswell.flights.FlightOfferCatalog.Offer;
import com.alliswell.traffic.ReservationEvents;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PortOnePaymentsTest {
    private static final String OWNER = "traveler";
    private static final String ORIGIN = "http://localhost:5173";
    private static final String STORE = "store-fixture";
    private static final String CHANNEL = "channel-key-test";

    @TempDir Path directory;
    private final TestClock clock = new TestClock();
    private ReservationService reservations;
    private PortOnePayments payments;
    private FakeGateway gateway;
    private String orderId;

    @BeforeEach
    void prepareTestOrder() {
        var json = new ObjectMapper().findAndRegisterModules();
        var settings = new BookingProperties(3, 20, 100, 60, Duration.ofMinutes(10), Duration.ofMinutes(5),
                Duration.ofMinutes(2), Duration.ofMinutes(10));
        reservations = new ReservationService(new MemoryBookingStorage(), settings,
                new ReservationEvents(json, directory.resolve("reservation-events.jsonl").toString()), clock);
        gateway = new FakeGateway(json);
        payments = new PortOnePayments(reservations, gateway);
        var admission = reservations.join(OWNER);
        var offer = offer("real");
        var hold = reservations.hold(OWNER, admission.token(), offer.id(), List.of("13A"), () -> offer);
        var buyer = new AccountSession.Buyer(OWNER, "시연 고객", "traveler@example.test");
        var order = payments.prepare(buyer, admission.token(), hold.holdId(), "010-0000-0000", ORIGIN);

        orderId = order.orderId();
        assertEquals(orderId, order.request().paymentId());
        assertEquals(1_000, order.request().totalAmount());
        assertEquals(CHANNEL, order.request().channelKey());
        assertEquals("CURRENCY_KRW", order.request().currency());
        assertEquals("CARD", order.request().payMethod());
        assertEquals(buyer.email(), order.request().customer().email());
        assertEquals("01000000000", order.request().customer().phoneNumber());
    }

    @Test
    void anExistingVirtualHoldCannotStartCardCheckout() {
        String owner = "previous-traveler";
        var admission = reservations.join(owner);
        var offer = offer("virtual");
        var hold = reservations.hold(owner, admission.token(), offer.id(), List.of("13A"), () -> offer);
        var buyer = new AccountSession.Buyer(owner, "실습 고객", "previous@example.test");

        assertEquals("OFFER_EXPIRED", assertThrows(ReservationException.class,
                () -> payments.prepare(buyer, admission.token(), hold.holdId(), "010-0000-0000", ORIGIN)).code());
        assertEquals(0, gateway.lookups.get());
        assertEquals(List.of(), reservations.bookings(owner));
    }

    @Test
    void pendingPaymentDoesNotBookAndVerifiedApprovalCreatesOneReceipt() {
        assertEquals("pending", payments.verify(OWNER, orderId).status());
        assertEquals(List.of(), reservations.bookings(OWNER));
        gateway.response = approval("TEST", 1_000);
        var result = payments.verify(OWNER, orderId);

        assertEquals("confirmed", result.status());
        assertEquals("portone", result.booking().paymentProvider());
        assertEquals(1_000, result.booking().paymentAmount());
        assertEquals(new BigDecimal("55000"), result.booking().total());
        payments.acceptWebhook(orderId, STORE);
        assertEquals(result.booking().code(), payments.verify(OWNER, orderId).booking().code());
        assertEquals(2, gateway.lookups.get());
        assertEquals(List.of(result.booking()), reservations.bookings(OWNER));
    }

    @Test
    void checksOwnershipAndPaymentProviderBeforeAnyLookupOrDirectConfirmation() {
        assertEquals("PAYMENT_NOT_FOUND", assertThrows(ReservationException.class,
                () -> payments.verify("another-account", orderId)).code());
        payments.acceptWebhook(orderId, "unrelated-store");
        assertEquals(0, gateway.lookups.get());
        assertNull(reservations.claimInicis(orderId));
        reservations.closeInicis(orderId);
        assertEquals("pending", reservations.payment(OWNER, orderId).status());
    }

    @Test
    void webhookCanConfirmAndBrowserCanReadTheSameReservation() {
        gateway.response = approval("TEST", 1_000);
        payments.acceptWebhook(orderId, STORE);
        payments.acceptWebhook(orderId, STORE);
        assertEquals("confirmed", payments.verify(OWNER, orderId).status());
        assertEquals(1, gateway.lookups.get());
        assertEquals(1, reservations.bookings(OWNER).size());
    }

    @Test
    void simultaneousBrowserAndWebhookApprovalCreateOnlyOneReservation() throws Exception {
        gateway.response = approval("TEST", 1_000);
        gateway.concurrentLookups = new CountDownLatch(2);
        var requests = Executors.newFixedThreadPool(2);
        try {
            var browser = requests.submit(() -> payments.verify(OWNER, orderId));
            var webhook = requests.submit(() -> payments.acceptWebhook(orderId, STORE));
            webhook.get(7, TimeUnit.SECONDS);
            var confirmed = browser.get(7, TimeUnit.SECONDS);

            assertEquals("confirmed", confirmed.status());
            assertEquals(List.of(confirmed.booking()), reservations.bookings(OWNER));
            assertEquals(2, gateway.lookups.get());
        } finally {
            requests.shutdownNow();
        }
    }

    @Test
    void refusesLiveChannelsAndDoesNotReopenAnUncertainCharge() {
        gateway.response = approval("LIVE", 1_000);
        assertEquals("review", payments.verify(OWNER, orderId).status());
        assertEquals(List.of(), reservations.bookings(OWNER));
    }

    @Test
    void recordsLateVerifiedApprovalForReviewWithoutTakingAnExpiredSeat() {
        clock.now = clock.now.plus(Duration.ofMinutes(4));
        gateway.response = approval("TEST", 1_000);
        payments.acceptWebhook(orderId, STORE);
        assertEquals("review", payments.verify(OWNER, orderId).status());
        assertEquals(List.of(), reservations.bookings(OWNER));
    }

    private PortOneGateway.Payment approval(String mode, long amount) {
        return new PortOneGateway.Payment(orderId, STORE, "PAID", amount, "KRW", "V2",
                "fixture-transaction", "fixture-pg", mode, CHANNEL, "INICIS_V2", "PaymentMethodCard", amount, 0L);
    }

    private Offer offer(String kind) {
        var departure = clock.instant().plus(Duration.ofHours(2));
        return new Offer(kind + "-offer", kind + "-flight", kind, "test-1", "연습항공", "PR101",
                "GMP → CJU", "2026-12-06", "19:00", "20:00", 0, 60, "economy", 1,
                new BigDecimal("55000"), "KRW", departure, departure, Map.of("13A", 0));
    }

    private static final class FakeGateway extends PortOneGateway {
        private Payment response;
        private final AtomicInteger lookups = new AtomicInteger();
        private CountDownLatch concurrentLookups;

        FakeGateway(ObjectMapper json) {
            super(json, STORE, CHANNEL, "fixture-api-secret", ORIGIN);
        }

        @Override
        Payment lookup(String orderId) {
            lookups.incrementAndGet();
            if (concurrentLookups != null) {
                concurrentLookups.countDown();
                try {
                    if (!concurrentLookups.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Both payment requests must reach the provider.");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }
            return response;
        }
    }

    private static final class TestClock extends Clock {
        private Instant now = Instant.parse("2026-12-06T04:00:00Z");

        @Override
        public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override
        public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }

        @Override
        public Instant instant() { return now; }
    }
}
