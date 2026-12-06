package com.alliswell.booking;

import static com.alliswell.booking.BookingState.Status.ADMITTED;
import static com.alliswell.booking.BookingState.Status.COMPLETED;
import static com.alliswell.booking.BookingState.Status.WAITING;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.GONE;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.TOO_MANY_REQUESTS;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import com.alliswell.booking.BookingState.ApprovedPayment;
import com.alliswell.booking.BookingState.Hold;
import com.alliswell.booking.BookingState.Leg;
import com.alliswell.booking.BookingState.PaymentOrder;
import com.alliswell.booking.BookingState.PaymentProvider;
import com.alliswell.booking.BookingState.PaymentStatus;
import com.alliswell.booking.BookingState.Quote;
import com.alliswell.booking.BookingState.Receipt;
import com.alliswell.booking.BookingState.Status;
import com.alliswell.booking.BookingState.Ticket;
import com.alliswell.flights.FlightOfferCatalog;
import com.alliswell.traffic.ReservationEvents;
import com.alliswell.traffic.TrafficPolicy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
class ReservationService {

    private static final Pattern FLIGHT_KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,79}");
    private static final Pattern SEAT = Pattern.compile("[1-9][0-9]?[A-F]");
    private static final Pattern ROUTE = Pattern.compile("([A-Z]{3})\\s*→\\s*([A-Z]{3})");
    private static final long REQUEST_WINDOW_MS = 60_000L;
    private static final long PAYMENT_WINDOW_MS = Duration.ofMinutes(3).toMillis();
    private static final long PAYMENT_APPROVAL_MS = Duration.ofSeconds(15).toMillis();
    private static final long PAYMENT_REVIEW_MS = Duration.ofMinutes(2).toMillis();
    private static final long PAYMENT_HISTORY_MS = Duration.ofHours(48).toMillis();

    private final BookingStorage storage;
    private final BookingProperties properties;
    private final ReservationEvents events;
    private final Clock clock;
    private final TrafficPolicy traffic;

    @Autowired
    ReservationService(BookingStorage storage, BookingProperties properties, ReservationEvents events, TrafficPolicy traffic) {
        this(storage, properties, events, Clock.systemUTC(), traffic);
    }

    ReservationService(BookingStorage storage, BookingProperties properties,
                       ReservationEvents events, Clock clock) {
        this(storage, properties, events, clock, null);
    }

    ReservationService(BookingStorage storage, BookingProperties properties,
                       ReservationEvents events, Clock clock, TrafficPolicy traffic) {
        this.storage = storage;
        this.properties = properties;
        this.events = events;
        this.clock = clock;
        this.traffic = traffic;
    }

    QueueView join() {
        return join(null);
    }

    QueueView join(String owner) {
        return update("QUEUE_JOIN", owner, null, false, (state, token, ticket, now, signals) -> {
            if (owner != null) {
                for (var entry : state.tickets().entrySet()) {
                    Ticket existing = entry.getValue();
                    if (owner.equals(existing.owner()) && existing.status() != COMPLETED) {
                        QueueView view = queueView(state, entry.getKey());
                        return new Action<>(view, existing.sessionId(), view.state().name());
                    }
                }
            }
            long count = state.tickets().values().stream()
                    .filter(existing -> managed(owner) == managed(existing.owner()))
                    .count();
            if (count >= properties.maxSessions()) {
                throw new ReservationException(TOO_MANY_REQUESTS, "QUEUE_FULL", "대기열이 가득 찼어요.");
            }
            String queueToken = UUID.randomUUID().toString();
            Ticket waiting = new Ticket(UUID.randomUUID().toString(), owner, WAITING,
                    now + properties.queueTtl().toMillis(), 0, 0, 0, 0);
            state.tickets().put(queueToken, waiting);
            signals.add(new Signal(waiting.sessionId(), "QUEUE_ENQUEUED", "WAITING"));
            admitWaiting(state, managed(owner), now, signals);
            QueueView view = queueView(state, queueToken);
            return new Action<>(view, waiting.sessionId(), view.state().name());
        });
    }

    QueueView status(String queueToken) {
        return status(null, queueToken);
    }

    QueueView status(String owner, String queueToken) {
        return withTicket("QUEUE_STATUS", owner, queueToken, (state, token, ticket, now, signals) -> {
            QueueView view = queueView(state, token);
            return new Action<>(view, ticket.sessionId(), view.state().name());
        });
    }

    HoldView hold(String queueToken, String flightKey, List<String> seats) {
        return withTicket("SEAT_HOLD", null, queueToken, (state, token, ticket, now, signals) -> {
            requireAdmission(ticket);
            String flight = normalizeFlight(flightKey);
            List<String> requested = normalizeSeats(seats);
            Hold hold = createHold(state, ticket, List.of(new Leg(flight, requested, null)), now, signals);
            return new Action<>(holdView(hold), ticket.sessionId(), "HELD");
        });
    }

    HoldPriceView hold(String owner, String queueToken, String offerId,
                       List<String> seats, Supplier<FlightOfferCatalog.Offer> loadOffer) {
        return holdManaged(owner, queueToken, List.of(new HoldSelection(offerId, seats)), id -> loadOffer.get());
    }

    HoldPriceView holdRoundTrip(String owner, String queueToken, List<HoldSelection> legs,
                              Function<String, FlightOfferCatalog.Offer> loadOffer) {
        if (legs == null || legs.size() != 2) {
            throw new ReservationException(BAD_REQUEST, "INVALID_REQUEST", "왕복 여정에는 가는편과 오는편이 필요해요.");
        }
        return holdManaged(owner, queueToken, legs, loadOffer);
    }

    private HoldPriceView holdManaged(String owner, String queueToken, List<HoldSelection> selections,
                                     Function<String, FlightOfferCatalog.Offer> loadOffer) {
        return withTicket("SEAT_HOLD", owner, queueToken, (state, token, ticket, now, signals) -> {
            requireAdmission(ticket);
            List<HoldSelection> requested = new ArrayList<>();
            for (HoldSelection selection : selections) {
                if (selection == null || selection.offerId() == null || selection.offerId().isBlank()) {
                    throw new ReservationException(BAD_REQUEST, "INVALID_REQUEST", "조회 항공편을 선택해 주세요.");
                }
                requested.add(new HoldSelection(selection.offerId(), normalizeSeats(selection.seats())));
            }
            Hold existing = currentHold(state, ticket);
            if (existing != null) {
                List<HoldSelection> saved = existing.inventoryLegs().stream()
                        .map(leg -> new HoldSelection(leg.quote().offerId(), leg.seats())).toList();
                if (saved.equals(requested)) {
                    return new Action<>(holdPriceView(existing), ticket.sessionId(), "HELD");
                }
                throw new ReservationException(CONFLICT, "HOLD_EXISTS", "기존 좌석 선점을 먼저 해제해 주세요.");
            }
            List<FlightOfferCatalog.Offer> offers = new ArrayList<>();
            List<Leg> reserved = new ArrayList<>();
            for (HoldSelection selection : requested) {
                var offer = loadOffer.apply(selection.offerId());
                requireFutureFlight(offer, now);
                if (!selection.offerId().equals(offer.id())) {
                    throw new ReservationException(BAD_REQUEST, "INVALID_REQUEST", "조회 항공편 식별자를 확인해 주세요.");
                }
                List<String> seats = selection.seats();
                if (seats.size() != offer.passengers() || !offer.seats().keySet().containsAll(seats)) {
                    throw new ReservationException(BAD_REQUEST, "INVALID_SEATS", "인원수와 선택 가능한 좌석 번호를 확인해 주세요.");
                }
                BigDecimal seatFee = seats.stream()
                        .map(seat -> BigDecimal.valueOf(offer.seats().get(seat)))
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
                Quote quote = new Quote(offer.id(), offer.kind(), offer.flightId(), offer.airline(),
                        offer.flightNums(), offer.route(), offer.date(), offer.depTime(), offer.arrTime(),
                        offer.dayDiff(), offer.durationMin(), offer.cabin(), offer.passengers(), offer.fare(),
                        seatFee, offer.currency(), offer.departureAt().toEpochMilli(),
                        offer.arrivalAt() == null ? null : offer.arrivalAt().toEpochMilli());
                offers.add(offer);
                reserved.add(new Leg(offer.flightKey(), seats, quote));
            }
            if (offers.size() == 2) {
                validateRoundTrip(offers.get(0), offers.get(1));
            }
            Hold hold = createHold(state, ticket, reserved, now, signals);
            return new Action<>(holdPriceView(hold), ticket.sessionId(), "HELD");
        });
    }

    private static void validateRoundTrip(FlightOfferCatalog.Offer outbound, FlightOfferCatalog.Offer inbound) {
        var first = ROUTE.matcher(outbound.route());
        var second = ROUTE.matcher(inbound.route());
        if (!first.matches() || !second.matches() || first.group(1).equals(first.group(2))
                || !first.group(1).equals(second.group(2)) || !first.group(2).equals(second.group(1))
                || outbound.flightKey().equals(inbound.flightKey())
                || !Objects.equals(outbound.currency(), inbound.currency())
                || !Objects.equals(outbound.cabin(), inbound.cabin())
                || outbound.passengers() != inbound.passengers()) {
            throw new ReservationException(BAD_REQUEST, "INVALID_ITINERARY", "왕복 노선, 좌석 등급, 인원 및 통화를 확인해 주세요.");
        }
        if (outbound.arrivalAt() == null || inbound.arrivalAt() == null
                || !outbound.arrivalAt().isAfter(outbound.departureAt())
                || !inbound.arrivalAt().isAfter(inbound.departureAt())) {
            throw new ReservationException(BAD_REQUEST, "SCHEDULE_UNVERIFIABLE", "도착 시각을 확인할 수 없어 왕복으로 예약할 수 없어요.");
        }
        if (!inbound.departureAt().isAfter(outbound.arrivalAt())) {
            throw new ReservationException(BAD_REQUEST, "INVALID_ITINERARY", "오는편은 가는편 도착 이후에 출발해야 해요.");
        }
    }

    AvailabilityView availability(String owner, String queueToken,
                                  Supplier<FlightOfferCatalog.Offer> loadOffer) {
        return withTicket("SEAT_AVAILABILITY", owner, queueToken, (state, token, ticket, now, signals) -> {
            requireAdmission(ticket);
            var offer = loadOffer.get();
            requireFutureFlight(offer, now);
            TreeSet<String> occupied = occupiedSeats(state, offer.flightKey(), true, ticket.sessionId());
            occupied.retainAll(offer.seats().keySet());
            return new Action<>(new AvailabilityView(List.copyOf(occupied), Map.copyOf(offer.seats())),
                    ticket.sessionId(), "AVAILABLE");
        });
    }

    void withdraw(String owner, String queueToken) {
        update("QUEUE_WITHDRAW", owner, queueToken, false, (state, token, ticket, now, signals) -> {
            if (ticket == null || ticket.status() == COMPLETED) {
                return new Action<>(null, null, null);
            }
            Hold activeHold = currentHold(state, ticket);
            if (activeHold != null) {
                requireNoProcessingPayment(state, activeHold.holdId());
            }
            state.tickets().remove(token);
            state.holds().values().removeIf(hold -> hold.sessionId().equals(ticket.sessionId()));
            admitWaiting(state, managed(owner), now, signals);
            return new Action<>(null, ticket.sessionId(), "WITHDRAWN");
        });
    }

    List<BookingView> bookings(String owner) {
        return update("BOOKING_LIST", owner, null, false, (state, token, ticket, now, signals) -> {
            List<BookingView> bookings = state.receipts().values().stream()
                    .filter(receipt -> owner.equals(receipt.owner()))
                    .sorted(Comparator.comparingLong(Receipt::confirmedAt).reversed()
                            .thenComparing(Receipt::reservationId))
                    .map(receipt -> bookingView(receipt, now))
                    .toList();
            return new Action<>(bookings, null, null);
        });
    }

    BookingView cancel(String owner, String code) {
        return update("BOOKING_CANCEL", owner, null, false, (state, token, ticket, now, signals) -> {
            for (var entry : state.receipts().entrySet()) {
                Receipt receipt = entry.getValue();
                if (!owner.equals(receipt.owner()) || !code.equals(receipt.reservationId())) {
                    continue;
                }
                if (receipt.canceledAt() != null) {
                    return new Action<>(bookingView(receipt, now), receipt.sessionId(), "ALREADY_CANCELED");
                }
                if (receipt.quote().departureAt() <= now) {
                    throw new ReservationException(CONFLICT, "CANCELLATION_CLOSED", "출발 시간이 지나 취소할 수 없어요.");
                }
                Receipt canceled = receipt.canceled(now);
                entry.setValue(canceled);
                return new Action<>(bookingView(canceled, now), receipt.sessionId(), "CANCELED");
            }
            throw new ReservationException(NOT_FOUND, "BOOKING_NOT_FOUND", "예약 내역을 찾을 수 없어요.");
        });
    }

    void release(String queueToken, String holdId) {
        release(null, queueToken, holdId);
    }

    void release(String owner, String queueToken, String holdId) {
        withTicket("SEAT_RELEASE", owner, queueToken, (state, token, ticket, now, signals) -> {
            requireAdmission(ticket);
            requireHold(state, holdId, ticket);
            requireNoProcessingPayment(state, holdId);
            state.holds().remove(holdId);
            state.tickets().put(token, ticket.afterRelease(now));
            return new Action<>(null, ticket.sessionId(), "RELEASED");
        });
    }

    // Test fixtures only. HTTP bookings require verified provider approval.
    ReceiptView confirm(String queueToken, String holdId) {
        return receiptView(confirmReceipt(null, queueToken, holdId));
    }

    BookingView confirm(String owner, String queueToken, String holdId) {
        return bookingView(confirmReceipt(owner, queueToken, holdId), clock.millis());
    }

    PaymentView prepareInicis(String owner, String queueToken, String holdId, int amount) {
        return preparePayment(owner, queueToken, holdId, amount, PaymentProvider.INICIS);
    }

    PaymentView preparePayment(String owner, String queueToken, String holdId, int amount, PaymentProvider provider) {
        return withTicket("PAYMENT_PREPARE", owner, queueToken, (state, token, ticket, now, signals) -> {
            requireAdmission(ticket);
            Hold hold = requireHold(state, holdId, ticket);
            if (hold.inventoryLegs().stream().anyMatch(leg -> leg.quote() == null || !"real".equals(leg.quote().kind()))) {
                throw new ReservationException(GONE, "OFFER_EXPIRED", "실제 항공편을 다시 검색해 주세요.");
            }
            requireBookingCapacity(state, owner);
            PaymentOrder pending = null;
            boolean startedCheckout = false;
            for (PaymentOrder order : state.payments().values()) {
                if (!owner.equals(order.owner())) {
                    continue;
                }
                if (order.status() == PaymentStatus.REVIEW) {
                    throw new ReservationException(CONFLICT, "PAYMENT_REVIEW", "이전 카드 테스트 거래를 확인해 주세요.");
                }
                if (order.status() == PaymentStatus.PROCESSING) {
                    throw paymentInProgress();
                }
                if (order.status() == PaymentStatus.PENDING && holdId.equals(order.holdId())) {
                    if (order.provider() != provider) {
                        throw paymentInProgress();
                    }
                    pending = order;
                }
                startedCheckout |= token.equals(order.queueToken());
            }
            if (pending != null) {
                return new Action<>(paymentView(state, pending, now), ticket.sessionId(), "ALREADY_PREPARED");
            }
            if (!startedCheckout) {
                // A first checkout may start close to the admission deadline.
                hold = keepSeatsForCheckout(state, token, ticket, hold, now + PAYMENT_WINDOW_MS);
            }
            String orderId = UUID.randomUUID().toString();
            PaymentOrder order = new PaymentOrder(orderId, holdId, owner, token, amount,
                    hold.expiresAt(), PaymentStatus.PENDING, now, provider);
            state.payments().put(orderId, order);
            return new Action<>(paymentView(state, order, now), ticket.sessionId(), "PREPARED");
        });
    }

    PaymentView payment(String owner, String orderId) {
        return update("PAYMENT_STATUS", owner, null, false, (state, token, ticket, now, signals) -> {
            PaymentOrder order = state.payments().get(orderId);
            if (order == null || !owner.equals(order.owner())) {
                throw new ReservationException(NOT_FOUND, "PAYMENT_NOT_FOUND", "결제 요청을 찾을 수 없어요.");
            }
            return new Action<>(paymentView(state, order, now), null, null);
        });
    }

    PaymentOrder portOneOrder(String owner, String orderId) {
        return update("PAYMENT_STATUS", owner, null, false, (state, token, ticket, now, signals) -> {
            PaymentOrder order = state.payments().get(orderId);
            boolean available = order != null && order.provider() == PaymentProvider.PORTONE
                    && (owner == null || owner.equals(order.owner()));
            return new Action<>(available ? order : null, null, null);
        });
    }

    PaymentAttempt claimInicis(String orderId) {
        return update("PAYMENT_AUTH", null, null, false, (state, token, ticket, now, signals) -> {
            PaymentOrder order = state.payments().get(orderId);
            if (order == null || order.provider() != PaymentProvider.INICIS || order.status() != PaymentStatus.PENDING) {
                return new Action<>(null, null, null);
            }
            Ticket admitted = state.tickets().get(order.queueToken());
            if (admitted == null || admitted.status() != ADMITTED || !order.owner().equals(admitted.owner())) {
                state.payments().put(orderId, order.withStatus(PaymentStatus.FAILED, now));
                return new Action<>(null, null, null);
            }
            Hold hold = requireHold(state, order.holdId(), admitted);
            requireBookingCapacity(state, order.owner());
            keepSeatsForCheckout(state, order.queueToken(), admitted, hold, now + PAYMENT_APPROVAL_MS);
            state.payments().put(orderId, order.withStatus(PaymentStatus.PROCESSING, now));
            return new Action<>(new PaymentAttempt(order.amount()), hold.sessionId(), "PROCESSING");
        });
    }

    private static Hold keepSeatsForCheckout(BookingState state, String token, Ticket ticket, Hold hold,
                                             long deadline) {
        long expiresAt = deadline;
        for (Leg leg : hold.inventoryLegs()) {
            if (leg.quote() != null) {
                expiresAt = Math.min(expiresAt, leg.quote().departureAt());
            }
        }
        if (expiresAt <= hold.expiresAt()) {
            return hold;
        }
        Hold extended = hold.withExpiry(expiresAt);
        state.holds().put(hold.holdId(), extended);
        if (expiresAt > ticket.expiresAt()) {
            state.tickets().put(token, ticket.withStatus(ADMITTED, expiresAt));
        }
        return extended;
    }

    void closeInicis(String orderId) {
        updatePaymentStatus(orderId, PaymentProvider.INICIS, PaymentStatus.PENDING, PaymentStatus.FAILED);
    }

    void failInicis(String orderId, String status) {
        PaymentStatus outcome = "review".equals(status) ? PaymentStatus.REVIEW : PaymentStatus.FAILED;
        updatePaymentStatus(orderId, PaymentProvider.INICIS, PaymentStatus.PROCESSING, outcome);
    }

    void failPortOne(String orderId, PaymentStatus status) {
        updatePaymentStatus(orderId, PaymentProvider.PORTONE, PaymentStatus.PENDING, status);
    }

    private void updatePaymentStatus(String orderId, PaymentProvider provider, PaymentStatus expected, PaymentStatus next) {
        update("PAYMENT_RESULT", null, null, false, (state, token, ticket, now, signals) -> {
            PaymentOrder order = state.payments().get(orderId);
            if (order != null && order.provider() == provider && order.status() == expected) {
                state.payments().put(orderId, order.withStatus(next, now));
            }
            return new Action<>(null, null, null);
        });
    }

    PaymentView confirmInicis(String orderId, String tid) {
        return confirmPayment(orderId, tid, PaymentProvider.INICIS, PaymentStatus.PROCESSING);
    }

    PaymentView confirmPortOne(String orderId, String transactionId) {
        return confirmPayment(orderId, transactionId, PaymentProvider.PORTONE, PaymentStatus.PENDING);
    }

    private PaymentView confirmPayment(String orderId, String transactionId, PaymentProvider provider,
                                       PaymentStatus expected) {
        return update("BOOKING_CONFIRM", null, null, false, (state, token, ticket, now, signals) -> {
            PaymentOrder order = state.payments().get(orderId);
            if (order == null || order.provider() != provider) {
                throw new ReservationException(CONFLICT, "PAYMENT_STATE_CHANGED", "결제 상태를 확인해 주세요.");
            }
            if (order.status() != expected) {
                if (provider == PaymentProvider.INICIS) {
                    throw new ReservationException(CONFLICT, "PAYMENT_STATE_CHANGED", "결제 상태를 확인해 주세요.");
                }
                if (order.status() == PaymentStatus.EXPIRED || order.status() == PaymentStatus.FAILED) {
                    order = order.withStatus(PaymentStatus.REVIEW, now);
                    state.payments().put(orderId, order);
                }
                return new Action<>(paymentView(state, order, now), null, null);
            }
            Ticket admitted = state.tickets().get(order.queueToken());
            if (admitted == null || !order.owner().equals(admitted.owner())) {
                throw new ReservationException(GONE, "HOLD_EXPIRED", "결제 중 좌석 선점 시간이 끝났어요.");
            }
            requireAdmission(admitted);
            Hold hold = requireHold(state, order.holdId(), admitted);
            ApprovedPayment payment = new ApprovedPayment(orderId, transactionId, order.amount(), provider);
            finishReceipt(state, order.owner(), order.queueToken(), admitted, hold, now, signals, payment);
            PaymentOrder confirmed = order.withStatus(PaymentStatus.CONFIRMED, now);
            state.payments().put(orderId, confirmed);
            return new Action<>(paymentView(state, confirmed, now), admitted.sessionId(), "CONFIRMED");
        });
    }

    private static void requireNoProcessingPayment(BookingState state, String holdId) {
        if (state.payments().values().stream().anyMatch(order -> holdId.equals(order.holdId())
                && order.status() == PaymentStatus.PROCESSING)) {
            throw paymentInProgress();
        }
    }

    private static ReservationException paymentInProgress() {
        return new ReservationException(CONFLICT, "PAYMENT_IN_PROGRESS", "카드 테스트 결제 결과를 확인해 주세요.");
    }

    private Receipt confirmReceipt(String owner, String queueToken, String holdId) {
        return withTicket("BOOKING_CONFIRM", owner, queueToken, (state, token, ticket, now, signals) -> {
            Receipt existing = state.receipts().get(holdId);
            if (existing != null && existing.sessionId().equals(ticket.sessionId())) {
                return new Action<>(existing, ticket.sessionId(), "ALREADY_CONFIRMED");
            }
            requireAdmission(ticket);
            Hold hold = requireHold(state, holdId, ticket);
            if (state.payments().values().stream().anyMatch(order -> holdId.equals(order.holdId())
                    && (order.status() == PaymentStatus.PENDING || order.status() == PaymentStatus.PROCESSING
                            || order.status() == PaymentStatus.REVIEW))) {
                throw paymentInProgress();
            }
            Receipt receipt = finishReceipt(state, owner, token, ticket, hold, now, signals, null);
            return new Action<>(receipt, ticket.sessionId(), "CONFIRMED");
        });
    }

    private Receipt finishReceipt(BookingState state, String owner, String token, Ticket ticket, Hold hold,
                                  long now, List<Signal> signals, ApprovedPayment payment) {
        requireBookingCapacity(state, owner);
        Receipt receipt = new Receipt(UUID.randomUUID().toString(), ticket.sessionId(), hold.flightKey(),
                hold.seats(), now, owner, hold.quote(), null, hold.inventoryLegs(), payment);
        state.receipts().put(hold.holdId(), receipt);
        state.holds().remove(hold.holdId());
        state.tickets().put(token, ticket.withStatus(COMPLETED, now + properties.receiptTtl().toMillis()));
        admitWaiting(state, managed(owner), now, signals);
        return receipt;
    }

    private void requireBookingCapacity(BookingState state, String owner) {
        long count = state.receipts().values().stream()
                .filter(receipt -> managed(receipt.owner()) == managed(owner))
                .count();
        if (count >= properties.maxReservations()) {
            throw new ReservationException(CONFLICT, "BOOKING_LIMIT", "모의 예약 저장 한도에 도달했어요.");
        }
    }

    private <T> T withTicket(String action, String owner, String queueToken, Operation<T> operation) {
        return update(action, owner, queueToken, true, operation);
    }

    private <T> T update(String action, String owner, String queueToken,
                         boolean requiresTicket, Operation<T> operation) {
        Result<T> result = storage.update(state -> {
            long now = clock.millis();
            List<Signal> signals = new ArrayList<>();
            expire(state, signals, now);
            admitWaiting(state, managed(owner), now, signals);

            Ticket ticket = state.tickets().get(queueToken);
            if (ticket != null && !Objects.equals(ticket.owner(), owner)) {
                ticket = null;
            }
            try {
                if (requiresTicket) {
                    if (ticket == null) {
                        throw new ReservationException(UNAUTHORIZED, "QUEUE_TOKEN_INVALID",
                                "유효한 대기열 토큰이 필요해요.");
                    }
                    ticket = countRequest(state, queueToken, ticket, now);
                }
                Action<T> performed = operation.run(state, queueToken, ticket, now, signals);
                if (performed.sessionId() != null) {
                    signals.add(new Signal(performed.sessionId(), action, performed.outcome()));
                }
                return new Result<>(performed.value(), null, signals, Instant.ofEpochMilli(now));
            } catch (ReservationException exception) {
                if (ticket != null) {
                    signals.add(new Signal(ticket.sessionId(), action, exception.code()));
                }
                return new Result<>(null, exception, signals, Instant.ofEpochMilli(now));
            }
        });
        for (Signal signal : result.signals()) {
            events.record(signal.sessionId(), signal.action(), signal.outcome(), result.timestamp(), signal.score());
        }
        if (result.failure() != null) {
            throw result.failure();
        }
        return result.value();
    }

    private Ticket countRequest(BookingState state, String token, Ticket ticket, long now) {
        if (now - ticket.requestWindowStart() < REQUEST_WINDOW_MS && ticket.requests() >= properties.requestLimit()) {
            throw new ReservationException(TOO_MANY_REQUESTS, "RATE_LIMITED", "요청이 많아요. 잠시 후 다시 시도해 주세요.");
        }
        Ticket updated = ticket.withRequest(now, REQUEST_WINDOW_MS);
        state.tickets().put(token, updated);
        return updated;
    }

    private void expire(BookingState state, List<Signal> signals, long now) {
        state.tickets().values().removeIf(ticket -> ticket.expiresAt() <= now);
        state.holds().values().removeIf(hold -> {
            if (hold.expiresAt() > now) {
                return false;
            }
            signals.add(new Signal(hold.sessionId(), "HOLD_EXPIRED", "EXPIRED"));
            return true;
        });
        state.payments().replaceAll((id, order) -> {
            if (order.status() == PaymentStatus.PENDING) {
                if (order.expiresAt() <= now) {
                    return order.withStatus(PaymentStatus.EXPIRED, now);
                }
                if (!state.holds().containsKey(order.holdId())) {
                    return order.withStatus(PaymentStatus.FAILED, now);
                }
            }
            if (order.status() == PaymentStatus.PROCESSING && now - order.updatedAt() >= PAYMENT_REVIEW_MS) {
                return order.withStatus(PaymentStatus.REVIEW, now);
            }
            return order;
        });
        state.payments().values().removeIf(order -> now - order.updatedAt() >= PAYMENT_HISTORY_MS);
    }

    private void admitWaiting(BookingState state, boolean managed, long now, List<Signal> signals) {
        int active = (int) state.tickets().values().stream()
                .filter(ticket -> managed(ticket.owner()) == managed && ticket.status() == ADMITTED)
                .count();
        for (var entry : state.tickets().entrySet()) {
            if (active >= properties.admissionCapacity()) {
                break;
            }
            Ticket ticket = entry.getValue();
            if (managed(ticket.owner()) == managed && ticket.status() == WAITING) {
                entry.setValue(ticket.withStatus(ADMITTED, now + properties.admissionTtl().toMillis()));
                signals.add(new Signal(ticket.sessionId(), "QUEUE_ADMIT", "ADMITTED"));
                active++;
            }
        }
    }

    private static QueueView queueView(BookingState state, String token) {
        Ticket ticket = state.tickets().get(token);
        int position = 0;
        if (ticket.status() == WAITING) {
            for (var entry : state.tickets().entrySet()) {
                Ticket prior = entry.getValue();
                if (managed(prior.owner()) == managed(ticket.owner()) && prior.status() == WAITING) {
                    position++;
                }
                if (entry.getKey().equals(token)) {
                    break;
                }
            }
        }
        return new QueueView(token, ticket.status(), position, Instant.ofEpochMilli(ticket.expiresAt()), ticket.sessionId());
    }

    private static void requireAdmission(Ticket ticket) {
        if (ticket.status() != ADMITTED) {
            throw new ReservationException(FORBIDDEN, "NOT_ADMITTED", "대기열 입장 허용 후 다시 시도해 주세요.");
        }
    }

    private static void requireFutureFlight(FlightOfferCatalog.Offer offer, long now) {
        if (offer.departureAt().toEpochMilli() <= now) {
            throw new ReservationException(GONE, "OFFER_EXPIRED", "출발 시간이 지나 예약할 수 없어요.");
        }
    }

    private Hold createHold(BookingState state, Ticket ticket, List<Leg> legs, long now, List<Signal> signals) {
        Hold current = currentHold(state, ticket);
        if (current != null) {
            if (current.inventoryLegs().equals(legs)) {
                return current;
            }
            throw new ReservationException(CONFLICT, "HOLD_EXISTS", "기존 좌석 선점을 먼저 해제해 주세요.");
        }
        long expiresAt = Math.min(ticket.expiresAt(), now + properties.holdTtl().toMillis());
        for (Leg leg : legs) {
            TreeSet<String> occupied = occupiedSeats(state, leg.flightKey(), managed(ticket.owner()), ticket.sessionId());
            if (leg.seats().stream().anyMatch(occupied::contains)) {
                throw new ReservationException(CONFLICT, "SEAT_UNAVAILABLE", "선택한 좌석을 이용할 수 없어요.");
            }
            if (leg.quote() != null) {
                expiresAt = Math.min(expiresAt, leg.quote().departureAt());
            }
        }
        if (traffic != null) {
            TrafficPolicy.Decision decision = traffic.evaluate(
                    ticket.sessionId(), ticket.hasRepeatedReleases(now), Instant.ofEpochMilli(now));
            if (decision != null) {
                signals.add(new Signal(ticket.sessionId(), "AI_DECISION", decision.outcome(), decision.score()));
                if (decision.restrict()) {
                    throw new ReservationException(TOO_MANY_REQUESTS, "AI_HOLD_RESTRICTED",
                            "좌석 선점·해제가 반복되어 잠시 후 다시 좌석을 선점할 수 있어요.");
                }
            }
        }
        Leg first = legs.get(0);
        Hold hold = new Hold(UUID.randomUUID().toString(), ticket.sessionId(), first.flightKey(), first.seats(),
                expiresAt, first.quote(), legs);
        state.holds().put(hold.holdId(), hold);
        return hold;
    }

    private static Hold currentHold(BookingState state, Ticket ticket) {
        return state.holds().values().stream()
                .filter(hold -> hold.sessionId().equals(ticket.sessionId()))
                .findFirst()
                .orElse(null);
    }

    private static TreeSet<String> occupiedSeats(BookingState state, String flight, boolean managed, String sessionId) {
        TreeSet<String> occupied = new TreeSet<>();
        for (Hold hold : state.holds().values()) {
            if (managed == (hold.quote() != null) && !sessionId.equals(hold.sessionId())) {
                for (Leg leg : hold.inventoryLegs()) {
                    if (flight.equals(leg.flightKey())) {
                        occupied.addAll(leg.seats());
                    }
                }
            }
        }
        for (Receipt receipt : state.receipts().values()) {
            if (managed == managed(receipt.owner()) && receipt.canceledAt() == null) {
                for (Leg leg : receipt.inventoryLegs()) {
                    if (flight.equals(leg.flightKey())) {
                        occupied.addAll(leg.seats());
                    }
                }
            }
        }
        return occupied;
    }

    private static Hold requireHold(BookingState state, String holdId, Ticket ticket) {
        Hold hold = state.holds().get(holdId);
        if (hold == null || !hold.sessionId().equals(ticket.sessionId())) {
            throw new ReservationException(NOT_FOUND, "HOLD_NOT_FOUND", "유효한 좌석 선점을 찾을 수 없어요.");
        }
        return hold;
    }

    private static String normalizeFlight(String flightKey) {
        if (flightKey == null || !FLIGHT_KEY.matcher(flightKey).matches()) {
            throw new ReservationException(BAD_REQUEST, "INVALID_FLIGHT", "항공편 식별자를 확인해 주세요.");
        }
        return flightKey.toUpperCase(Locale.ROOT);
    }

    private static List<String> normalizeSeats(List<String> seats) {
        if (seats == null || seats.isEmpty() || seats.size() > 9) {
            throw new ReservationException(BAD_REQUEST, "INVALID_SEATS", "좌석을 1~9개 선택해 주세요.");
        }
        TreeSet<String> unique = new TreeSet<>();
        for (String seat : seats) {
            String normalized = seat == null ? "" : seat.toUpperCase(Locale.ROOT);
            if (!SEAT.matcher(normalized).matches() || !unique.add(normalized)) {
                throw new ReservationException(BAD_REQUEST, "INVALID_SEATS", "좌석 번호가 잘못되었거나 중복돼요.");
            }
        }
        return List.copyOf(unique);
    }

    private static boolean managed(String owner) {
        return owner != null;
    }

    private static HoldView holdView(Hold hold) {
        return new HoldView(hold.holdId(), hold.flightKey(), hold.seats(), Instant.ofEpochMilli(hold.expiresAt()));
    }

    private static ReceiptView receiptView(Receipt receipt) {
        return new ReceiptView(receipt.reservationId(), receipt.flightKey(), receipt.seats(),
                Instant.ofEpochMilli(receipt.confirmedAt()));
    }

    private static HoldPriceView holdPriceView(Hold hold) {
        Quote quote = hold.quote();
        List<LegView> legs = legViews(hold.inventoryLegs());
        return new HoldPriceView(hold.holdId(), Instant.ofEpochMilli(hold.expiresAt()),
                sum(legs, LegView::total), sum(legs, LegView::seatFee), sum(legs, LegView::fare), quote.currency(), legs);
    }

    private static BookingView bookingView(Receipt receipt, long now) {
        Quote quote = receipt.quote();
        Long canceledAt = receipt.canceledAt();
        List<LegView> legs = legViews(receipt.inventoryLegs());
        return new BookingView(receipt.reservationId(), canceledAt == null ? "confirmed" : "canceled",
                Instant.ofEpochMilli(receipt.confirmedAt()), canceledAt == null ? null : Instant.ofEpochMilli(canceledAt),
                quote.kind(), quote.flightId(), quote.airline(), quote.flightNums(), quote.route(), quote.date(),
                quote.depTime(), quote.arrTime(), quote.dayDiff(), quote.durationMin(), quote.cabin(),
                quote.passengers(), receipt.seats(), sum(legs, LegView::fare), sum(legs, LegView::seatFee),
                sum(legs, LegView::total), quote.currency(), canceledAt == null && quote.departureAt() > now, legs,
                receipt.payment() == null ? null : receipt.payment().provider().name().toLowerCase(Locale.ROOT),
                receipt.payment() == null ? null : receipt.payment().amount());
    }

    private static PaymentView paymentView(BookingState state, PaymentOrder order, long now) {
        Receipt receipt = order.status() == PaymentStatus.CONFIRMED ? state.receipts().get(order.holdId()) : null;
        String message = switch (order.status()) {
            case FAILED -> "테스트 결제가 완료되지 않았어요. 좌석 선점 시간이 남아 있으면 다시 시도해 주세요.";
            case EXPIRED -> "결제 시간이 끝나 좌석이 해제됐어요. 좌석을 다시 선택해 주세요.";
            case REVIEW -> "카드 승인 또는 취소 결과를 확인해야 해요. 같은 결제를 다시 시도하지 마세요.";
            default -> null;
        };
        return new PaymentView(order.orderId(), Instant.ofEpochMilli(order.expiresAt()),
                order.status().name().toLowerCase(Locale.ROOT),
                receipt == null ? null : bookingView(receipt, now), message);
    }

    private static List<LegView> legViews(List<Leg> legs) {
        return legs.stream().map(leg -> {
            Quote quote = leg.quote();
            return new LegView(quote.offerId(), quote.kind(), quote.flightId(), quote.route(), quote.date(),
                    quote.depTime(), quote.arrTime(), quote.dayDiff(), quote.durationMin(), quote.airline(),
                    quote.flightNums(), quote.cabin(), quote.passengers(), leg.seats(), quote.fare(),
                    quote.seatFee(), quote.total(), quote.currency(), Instant.ofEpochMilli(quote.departureAt()),
                    quote.arrivalAt() == null ? null : Instant.ofEpochMilli(quote.arrivalAt()));
        }).toList();
    }

    private static BigDecimal sum(List<LegView> legs, Function<LegView, BigDecimal> amount) {
        return legs.stream().map(amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    public record QueueView(String token, Status state, int position, Instant expiresAt, String sessionId) {}
    public record HoldView(String holdId, String flightKey, List<String> seats, Instant expiresAt) {}
    public record ReceiptView(String reservationId, String flightKey, List<String> seats, Instant confirmedAt) {}
    public record AvailabilityView(List<String> occupiedSeats, Map<String, Integer> seatFees) {}
    public record HoldSelection(String offerId, List<String> seats) {}
    public record PaymentAttempt(int amount) {}
    public record PaymentView(String orderId, Instant expiresAt, String status, BookingView booking, String message) {}
    public record HoldPriceView(String holdId, Instant expiresAt, BigDecimal total,
                                BigDecimal seatFee, BigDecimal fare, String currency, List<LegView> legs) {
        public HoldPriceView(String holdId, Instant expiresAt, BigDecimal total,
                             BigDecimal seatFee, BigDecimal fare, String currency) {
            this(holdId, expiresAt, total, seatFee, fare, currency, List.of());
        }
    }
    public record LegView(String offerId, String kind, String flightId, String route, String date,
                          String depTime, String arrTime, int dayDiff, Integer durationMin, String airline,
                          String flightNums, String cabin, int passengers, List<String> seats,
                          BigDecimal fare, BigDecimal seatFee, BigDecimal total, String currency,
                          Instant departureAt, Instant arrivalAt) {}
    public record BookingView(String code, String status, Instant bookedAt, Instant canceledAt,
                              String kind, String flightId, String airline, String flightNums, String route,
                              String date, String depTime, String arrTime, int dayDiff, Integer durationMin,
                              String cabin, int passengers, List<String> seats, BigDecimal fare,
                              BigDecimal seatFee, BigDecimal total, String currency, boolean canCancel,
                              List<LegView> legs, String paymentProvider, Integer paymentAmount) {
        public BookingView(String code, String status, Instant bookedAt, Instant canceledAt,
                           String kind, String flightId, String airline, String flightNums, String route,
                           String date, String depTime, String arrTime, int dayDiff, Integer durationMin,
                           String cabin, int passengers, List<String> seats, BigDecimal fare,
                           BigDecimal seatFee, BigDecimal total, String currency, boolean canCancel) {
            this(code, status, bookedAt, canceledAt, kind, flightId, airline, flightNums, route, date,
                    depTime, arrTime, dayDiff, durationMin, cabin, passengers, seats, fare, seatFee,
                    total, currency, canCancel, List.of(), null, null);
        }
    }

    private record Action<T>(T value, String sessionId, String outcome) {}
    private record Signal(String sessionId, String action, String outcome, Double score) {
        Signal(String sessionId, String action, String outcome) {
            this(sessionId, action, outcome, null);
        }
    }
    private record Result<T>(T value, ReservationException failure, List<Signal> signals, Instant timestamp) {}

    @FunctionalInterface
    private interface Operation<T> {
        Action<T> run(BookingState state, String token, Ticket ticket, long now, List<Signal> signals);
    }
}
