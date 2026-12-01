package com.alliswell.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.alliswell.flights.FlightOfferCatalog;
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
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

@EnabledIfEnvironmentVariable(named = "REDIS_TEST_ENABLED", matches = "true")
class RedisBookingStorageTest {
    @TempDir Path directory;

    @Test
    void twoServersShareAdmissionAndInventoryAndCanRetryConfirmation() throws Exception {
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration(
                System.getenv().getOrDefault("REDIS_HOST", "127.0.0.1"),
                Integer.parseInt(System.getenv().getOrDefault("REDIS_PORT", "6379")));
        LettuceConnectionFactory factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        StringRedisTemplate redis = new StringRedisTemplate(factory);
        String key = "all-is-well:test:" + UUID.randomUUID();
        try {
            exercise(redis, key);
        } finally {
            try {
                redis.delete(key);
            } finally {
                factory.destroy();
            }
        }
    }

    private void exercise(StringRedisTemplate redis, String key) throws Exception {
        ObjectMapper json = new ObjectMapper();
        var clock = new MutableClock();
        var properties = new BookingProperties(2, 12, 20, 60, Duration.ofMinutes(10),
                Duration.ofMinutes(5), Duration.ofSeconds(10), Duration.ofMinutes(10));
        var events = new ReservationEvents(json, directory.resolve("events.jsonl").toString());
        var first = new ReservationService(new RedisBookingStorage(redis, json, key), properties, events, clock);
        var second = new ReservationService(new RedisBookingStorage(redis, json, key), properties, events, clock);
        String firstTicket = first.join().token();
        String secondTicket = second.join().token();
        var waiting = second.join();
        assertEquals(BookingState.Status.WAITING, waiting.state());

        CountDownLatch start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        HoldAttempt firstResult;
        HoldAttempt secondResult;
        try {
            var firstTask = workers.submit(attempt(first, firstTicket, start));
            var secondTask = workers.submit(attempt(second, secondTicket, start));
            start.countDown();
            firstResult = firstTask.get(15, TimeUnit.SECONDS);
            secondResult = secondTask.get(15, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }
        assertNotEquals(firstResult.holdId() == null, secondResult.holdId() == null);
        HoldAttempt winner = firstResult.holdId() == null ? secondResult : firstResult;
        HoldAttempt loser = firstResult.holdId() == null ? firstResult : secondResult;
        assertEquals("SEAT_UNAVAILABLE", loser.code());

        clock.advance(Duration.ofSeconds(11));
        assertThrows(ReservationException.class, () -> first.confirm(winner.token(), winner.holdId()));
        var renewed = second.hold(loser.token(), "REDIS-TEST", List.of("13A"));
        var confirmed = first.confirm(loser.token(), renewed.holdId());
        assertEquals(confirmed.reservationId(), second.confirm(loser.token(), renewed.holdId()).reservationId());
        assertEquals(BookingState.Status.ADMITTED, first.status(waiting.token()).state());

        String owner = "account-1";
        var offer = new FlightOfferCatalog.Offer("demo-offer", "MANAGED-REDIS-TEST", "virtual", "flight-1",
                "실습항공", "DE101", "GMP → CJU", "2026-11-30", "10:00", "11:00", 0, 60,
                "economy", 1, BigDecimal.valueOf(50000), "KRW", clock.instant().plusSeconds(3600),
                clock.instant().plusSeconds(600), Map.of("13A", 0));
        String managed = first.join(owner).token();
        String managedHold = second.hold(owner, managed, offer.id(), List.of("13A"), () -> offer).holdId();
        var reservation = first.confirm(owner, managed, managedHold);
        assertEquals("canceled", second.cancel(owner, reservation.code()).status());
        String nextOwner = "account-2";
        String next = second.join(nextOwner).token();
        first.hold(nextOwner, next, offer.id(), List.of("13A"), () -> offer);
    }

    private static Callable<HoldAttempt> attempt(ReservationService service, String token, CountDownLatch start) {
        return () -> {
            start.await();
            try {
                return new HoldAttempt(token, service.hold(token, "REDIS-TEST", List.of("13A")).holdId(), "HELD");
            } catch (ReservationException error) {
                return new HoldAttempt(token, null, error.code());
            }
        };
    }

    private record HoldAttempt(String token, String holdId, String code) {}

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-11-30T00:00:00Z");

        void advance(Duration interval) { now = now.plus(interval); }

        @Override public Instant instant() { return now; }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }
}
