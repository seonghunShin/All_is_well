package com.alliswell.booking;

import java.time.Instant;
import java.util.regex.Pattern;

import com.alliswell.auth.AccountSession;
import com.alliswell.booking.BookingState.PaymentOrder;
import com.alliswell.booking.BookingState.PaymentProvider;
import com.alliswell.booking.BookingState.PaymentStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
class PortOnePayments {
    private static final Logger LOG = LoggerFactory.getLogger(PortOnePayments.class);
    private static final Pattern ORDER_ID = Pattern.compile("[A-Za-z0-9_-]{6,40}");
    private static final Pattern PHONE = Pattern.compile("0[0-9]{8,10}");
    private static final Pattern EMAIL = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");

    private final ReservationService reservations;
    private final PortOneGateway gateway;

    PortOnePayments(ReservationService reservations, PortOneGateway gateway) {
        this.reservations = reservations;
        this.gateway = gateway;
    }

    Config config() {
        return new Config(gateway.enabled(), PortOneGateway.TEST_AMOUNT, gateway.origin());
    }

    Start prepare(AccountSession.Buyer buyer, String token, String holdId, String buyerTel, String requestOrigin) {
        requireConfigured();
        if (!gateway.origin().equalsIgnoreCase(requestOrigin)) {
            throw new ReservationException(HttpStatus.BAD_REQUEST, "PAYMENT_ORIGIN_MISMATCH",
                    "서버에 설정된 주소에서 테스트 결제를 시작해 주세요.");
        }
        String phone = buyerTel == null ? "" : buyerTel.strip().replace("-", "");
        if (!PHONE.matcher(phone).matches()) {
            throw new ReservationException(HttpStatus.BAD_REQUEST, "INVALID_BUYER_TEL",
                    "결제에 사용할 휴대전화 번호를 확인해 주세요.");
        }
        if (buyer.email() == null || !EMAIL.matcher(buyer.email()).matches()) {
            throw new ReservationException(HttpStatus.BAD_REQUEST, "INVALID_PAYMENT_CONTACT",
                    "KG이니시스 결제에는 구매자 이메일이 필요해요. 이메일 주소가 있는 계정으로 로그인해 주세요.");
        }
        var order = reservations.preparePayment(buyer.id(), token, holdId, PortOneGateway.TEST_AMOUNT,
                PaymentProvider.PORTONE);
        var request = new CheckoutRequest(gateway.storeId(), gateway.channelKey(), order.orderId(),
                "All is well 테스트 결제", PortOneGateway.TEST_AMOUNT, "CURRENCY_KRW", "CARD",
                new Customer(buyer.name(), buyer.email(), phone));
        return new Start(order.orderId(), order.expiresAt(), request);
    }

    ReservationService.PaymentView verify(String owner, String orderId) {
        requireConfigured();
        PaymentOrder order = validOrderId(orderId) ? reservations.portOneOrder(owner, orderId) : null;
        if (order == null) {
            throw new ReservationException(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "결제 요청을 찾을 수 없어요.");
        }
        return verifyOrder(order, false);
    }

    void acceptWebhook(String orderId, String storeId) {
        requireConfigured();
        if (!gateway.storeId().equals(storeId) || !validOrderId(orderId)) {
            return;
        }
        PaymentOrder order = reservations.portOneOrder(null, orderId);
        if (order != null && (order.status() == PaymentStatus.PENDING || order.status() == PaymentStatus.EXPIRED
                || order.status() == PaymentStatus.FAILED)) {
            verifyOrder(order, true);
        }
    }

    private ReservationService.PaymentView verifyOrder(PaymentOrder order, boolean webhook) {
        String orderId = order.orderId();
        if (order.status() != PaymentStatus.PENDING && order.status() != PaymentStatus.EXPIRED
                && !(webhook && order.status() == PaymentStatus.FAILED)) {
            return reservations.payment(order.owner(), orderId);
        }
        PortOneGateway.Payment result;
        try {
            result = gateway.lookup(orderId);
        } catch (PortOneGateway.Unavailable unavailable) {
            LOG.warn("PortOne payment lookup unavailable");
            throw lookupUnavailable();
        }
        if (result != null && "PAID".equals(result.status())) {
            if (gateway.isExpectedTestCard(result, orderId)) {
                return reservations.confirmPortOne(orderId, result.transactionId());
            }
            LOG.warn("PortOne approval does not match the expected test card transaction");
            reservations.failPortOne(orderId, PaymentStatus.REVIEW);
        } else if (result != null && isTerminalFailure(result.status())) {
            if (!orderId.equals(result.id()) || !gateway.storeId().equals(result.storeId())) {
                throw lookupUnavailable();
            }
            reservations.failPortOne(orderId, PaymentStatus.FAILED);
        } else if (webhook) {
            // The paid event can arrive before its updated status is visible via the lookup API.
            throw lookupUnavailable();
        }
        return reservations.payment(order.owner(), orderId);
    }

    private static boolean isTerminalFailure(String status) {
        return "FAILED".equals(status) || "CANCELLED".equals(status);
    }

    private void requireConfigured() {
        if (!gateway.enabled()) {
            throw new ReservationException(HttpStatus.SERVICE_UNAVAILABLE, "PORTONE_DISABLED",
                    "PortOne의 KG이니시스 테스트 채널을 서버에 설정해 주세요.");
        }
    }

    private static ReservationException lookupUnavailable() {
        return new ReservationException(HttpStatus.SERVICE_UNAVAILABLE, "PORTONE_LOOKUP_UNAVAILABLE",
                "PortOne에서 결제 상태를 확인하지 못했어요. 잠시 후 결제 결과를 다시 확인해 주세요.");
    }

    private static boolean validOrderId(String orderId) {
        return orderId != null && ORDER_ID.matcher(orderId).matches();
    }

    record Config(boolean enabled, int amount, String origin) {}

    record Start(String orderId, Instant expiresAt, CheckoutRequest request) {}

    record CheckoutRequest(String storeId, String channelKey, String paymentId, String orderName,
                           int totalAmount, String currency, String payMethod, Customer customer) {}

    record Customer(String fullName, String email, String phoneNumber) {}
}
