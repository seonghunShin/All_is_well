package com.alliswell.booking;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

record BookingState(
        LinkedHashMap<String, Ticket> tickets,
        Map<String, Hold> holds,
        Map<String, Receipt> receipts,
        Map<String, PaymentOrder> payments) {

    BookingState {
        payments = payments == null ? new LinkedHashMap<>() : payments;
    }

    BookingState() {
        this(new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>());
    }

    enum Status {
        WAITING, ADMITTED, COMPLETED
    }

    enum PaymentStatus {
        PENDING, PROCESSING, CONFIRMED, FAILED, EXPIRED, REVIEW
    }

    enum PaymentProvider {
        INICIS, PORTONE
    }

    record PaymentOrder(String orderId, String holdId, String owner, String queueToken, int amount,
                        long expiresAt, PaymentStatus status, long updatedAt, PaymentProvider provider) {
        PaymentOrder {
            provider = provider == null ? PaymentProvider.INICIS : provider;
        }

        PaymentOrder withStatus(PaymentStatus next, long now) {
            return new PaymentOrder(orderId, holdId, owner, queueToken, amount, expiresAt, next, now, provider);
        }
    }

    record ApprovedPayment(String orderId, String tid, int amount, PaymentProvider provider) {
        ApprovedPayment {
            provider = provider == null ? PaymentProvider.INICIS : provider;
        }
    }

    record Ticket(
            String sessionId, String owner, Status status, long expiresAt,
            long requestWindowStart, int requests, long previousReleaseAt, long lastReleaseAt) {

        Ticket withStatus(Status next, long deadline) {
            return new Ticket(sessionId, owner, next, deadline, requestWindowStart, requests,
                    previousReleaseAt, lastReleaseAt);
        }

        Ticket withRequest(long now, long window) {
            if (requests == 0 || now - requestWindowStart >= window) {
                return new Ticket(sessionId, owner, status, expiresAt, now, 1, previousReleaseAt, lastReleaseAt);
            }
            return new Ticket(sessionId, owner, status, expiresAt, requestWindowStart, requests + 1,
                    previousReleaseAt, lastReleaseAt);
        }

        Ticket afterRelease(long now) {
            return new Ticket(sessionId, owner, status, expiresAt, requestWindowStart, requests, lastReleaseAt, now);
        }

        boolean hasRepeatedReleases(long now) {
            return previousReleaseAt > 0 && now >= lastReleaseAt && now - previousReleaseAt < 30_000;
        }
    }

    record Leg(String flightKey, List<String> seats, Quote quote) {
        Leg {
            seats = List.copyOf(seats);
        }
    }

    record Hold(String holdId, String sessionId, String flightKey, List<String> seats,
                long expiresAt, Quote quote, List<Leg> legs) {
        Hold {
            legs = legs == null ? List.of() : List.copyOf(legs);
        }

        Hold(String holdId, String sessionId, String flightKey, List<String> seats,
             long expiresAt, Quote quote) {
            this(holdId, sessionId, flightKey, seats, expiresAt, quote, List.of());
        }

        Hold withExpiry(long deadline) {
            return new Hold(holdId, sessionId, flightKey, seats, deadline, quote, legs);
        }

        // Older persisted snapshots contain only the original single-leg fields.
        List<Leg> inventoryLegs() {
            return legs.isEmpty() ? List.of(new Leg(flightKey, seats, quote)) : legs;
        }
    }

    record Receipt(String reservationId, String sessionId, String flightKey, List<String> seats,
                   long confirmedAt, String owner, Quote quote, Long canceledAt, List<Leg> legs,
                   ApprovedPayment payment) {
        Receipt {
            legs = legs == null ? List.of() : List.copyOf(legs);
        }

        Receipt(String reservationId, String sessionId, String flightKey, List<String> seats,
                long confirmedAt, String owner, Quote quote, Long canceledAt) {
            this(reservationId, sessionId, flightKey, seats, confirmedAt, owner, quote, canceledAt, List.of(), null);
        }

        List<Leg> inventoryLegs() {
            return legs.isEmpty() ? List.of(new Leg(flightKey, seats, quote)) : legs;
        }

        Receipt canceled(long now) {
            return new Receipt(reservationId, sessionId, flightKey, seats, confirmedAt, owner, quote, now, legs, payment);
        }
    }

    record Quote(String offerId, String kind, String flightId, String airline, String flightNums,
                 String route, String date, String depTime, String arrTime, int dayDiff,
                 Integer durationMin, String cabin, int passengers, BigDecimal fare, BigDecimal seatFee,
                 String currency, long departureAt, Long arrivalAt) {
        Quote(String offerId, String kind, String flightId, String airline, String flightNums,
              String route, String date, String depTime, String arrTime, int dayDiff,
              Integer durationMin, String cabin, int passengers, BigDecimal fare, BigDecimal seatFee,
              String currency, long departureAt) {
            this(offerId, kind, flightId, airline, flightNums, route, date, depTime, arrTime, dayDiff,
                    durationMin, cabin, passengers, fare, seatFee, currency, departureAt, null);
        }

        BigDecimal total() {
            return fare.add(seatFee);
        }
    }
}
