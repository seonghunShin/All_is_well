package com.alliswell.booking;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import com.alliswell.auth.AccountSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
class InicisPayments {
    private static final Logger LOG = LoggerFactory.getLogger(InicisPayments.class);
    private static final Pattern ORDER_ID = Pattern.compile("[A-Za-z0-9_-]{1,40}");
    private static final Pattern RESULT_CODE = Pattern.compile("[A-Za-z0-9_-]{1,10}");
    private static final Pattern BUYER_PHONE = Pattern.compile("[0-9-]{9,20}");
    private static final Pattern TID = Pattern.compile("[A-Za-z0-9_-]{1,40}");

    private final ReservationService reservations;
    private final InicisGateway gateway;

    InicisPayments(ReservationService reservations, InicisGateway gateway) {
        this.reservations = reservations;
        this.gateway = gateway;
    }

    Config config() {
        return new Config(gateway.enabled(), gateway.testAmount(), gateway.origin());
    }

    Start prepare(AccountSession.Buyer buyer, String token, String holdId, String buyerTel, String requestOrigin) {
        if (!gateway.enabled()) {
            throw new ReservationException(HttpStatus.SERVICE_UNAVAILABLE, "INICIS_DISABLED",
                    "KG이니시스 테스트 결제가 꺼져 있어요.");
        }
        if (!gateway.origin().equalsIgnoreCase(requestOrigin)) {
            throw new ReservationException(HttpStatus.BAD_REQUEST, "PAYMENT_ORIGIN_MISMATCH",
                    "앱에 설정된 테스트 주소로 접속한 뒤 다시 시도해 주세요.");
        }
        String phone = buyerTel == null ? "" : buyerTel.strip();
        if (!BUYER_PHONE.matcher(phone).matches() || !phone.replace("-", "").matches("0[0-9]{8,10}")) {
            throw new ReservationException(HttpStatus.BAD_REQUEST, "INVALID_BUYER_TEL",
                    "결제에 사용할 연락처를 확인해 주세요.");
        }
        ReservationService.PaymentView payment = reservations.prepareInicis(buyer.id(), token, holdId,
                gateway.testAmount());
        try {
            InicisGateway.Form form = gateway.form(payment.orderId(), buyer.name(), phone, buyer.email());
            return new Start(payment.orderId(), payment.expiresAt(), form.fields(), form.scriptUrl());
        } catch (IllegalArgumentException invalidContact) {
            reservations.closeInicis(payment.orderId());
            throw new ReservationException(HttpStatus.BAD_REQUEST, "INVALID_PAYMENT_CONTACT",
                    "결제창에서 사용할 이름과 이메일을 확인해 주세요.");
        }
    }

    ReservationService.PaymentView payment(String owner, String orderId) {
        return reservations.payment(owner, orderId);
    }

    String receive(String requestedOrder, Map<String, String> payload) {
        String responseOrder = payload.get("orderNumber");
        String responseMid = payload.get("mid");
        String merchantOrder = payload.get("merchantData");
        // INICIS echoes the requested order ID in these form fields.
        String orderId = firstValue(requestedOrder, firstValue(responseOrder, merchantOrder));
        if (!gateway.enabled() || !valid(orderId, ORDER_ID)
                || mismatch(responseOrder, orderId) || mismatch(merchantOrder, orderId)
                || mismatch(responseMid, InicisGateway.MID)) {
            LOG.warn("INICIS return ignored: disabled or invalid order correlation");
            return null;
        }
        String code = payload.get("resultCode");
        if (!"0000".equals(code)) {
            if (valid(code, RESULT_CODE)) {
                reservations.closeInicis(orderId);
                LOG.info("INICIS authentication did not complete: code={}", code);
            } else {
                LOG.warn("INICIS return ignored: missing or invalid result code");
            }
            return orderId;
        }
        if (!orderId.equals(responseOrder) || !InicisGateway.MID.equals(responseMid)) {
            LOG.warn("INICIS return ignored: missing order number or merchant ID");
            return orderId;
        }
        String idc = payload.get("idc_name");
        String authToken = payload.get("authToken");
        String authUrl = payload.get("authUrl");
        String cancelUrl = payload.get("netCancelUrl");
        try {
            gateway.validateCallback(idc, authUrl, cancelUrl, authToken);
        } catch (InicisGateway.InvalidCallback invalid) {
            LOG.warn("INICIS return rejected: invalid approval URL, cancel URL, IDC, or authentication token");
            return orderId;
        }
        ReservationService.PaymentAttempt attempt = reservations.claimInicis(orderId);
        if (attempt == null) {
            LOG.info("INICIS return skipped: order already handled, expired, or unavailable");
            return orderId;
        }
        LOG.info("INICIS authentication accepted; requesting approval");
        InicisGateway.Approval approval;
        try {
            approval = gateway.approve(idc, authUrl, authToken, attempt.amount());
        } catch (InicisGateway.InvalidCallback invalid) {
            reservations.failInicis(orderId, "failed");
            LOG.warn("INICIS approval request rejected by local validation");
            return orderId;
        } catch (InicisGateway.UncertainResult uncertain) {
            reconcile(orderId, idc, cancelUrl, authToken, attempt.amount());
            return orderId;
        }
        if (!approval.succeeded()) {
            reservations.failInicis(orderId, "failed");
            LOG.info("INICIS approval did not complete: code={}",
                    valid(approval.resultCode(), RESULT_CODE) ? approval.resultCode() : "unknown");
            return orderId;
        }
        if (!matchesApproval(orderId, attempt.amount(), approval)) {
            reconcile(orderId, idc, cancelUrl, authToken, attempt.amount());
            return orderId;
        }
        try {
            reservations.confirmInicis(orderId, approval.tid());
            LOG.info("INICIS approval verified and reservation confirmed");
        } catch (ReservationException | DataAccessException bookingFailed) {
            reconcile(orderId, idc, cancelUrl, authToken, attempt.amount());
        }
        return orderId;
    }

    String close(String orderId) {
        if (gateway.enabled() && valid(orderId, ORDER_ID)) {
            reservations.closeInicis(orderId);
            LOG.info("INICIS close page received");
            return orderId;
        }
        LOG.warn("INICIS close page received without a valid order");
        return null;
    }

    private void reconcile(String orderId, String idc, String cancelUrl, String authToken, int amount) {
        boolean canceled;
        try {
            // The approval might already exist when the response or booking write failed.
            canceled = gateway.cancel(idc, cancelUrl, authToken, amount);
        } catch (InicisGateway.InvalidCallback | InicisGateway.UncertainResult uncertain) {
            canceled = false;
        }
        reservations.failInicis(orderId, canceled ? "failed" : "review");
        LOG.warn("INICIS could not confirm reservation; network cancellation confirmed={}", canceled);
    }

    private static boolean matchesApproval(String orderId, int amount, InicisGateway.Approval approval) {
        return InicisGateway.MID.equals(approval.mid()) && orderId.equals(approval.orderId())
                && Objects.equals(amount, approval.amount()) && valid(approval.tid(), TID);
    }

    private static boolean mismatch(String value, String expected) {
        return value != null && !value.isBlank() && !expected.equals(value);
    }

    private static String firstValue(String primary, String fallback) {
        return primary == null || primary.isBlank() ? fallback : primary;
    }

    private static boolean valid(String value, Pattern pattern) {
        return value != null && pattern.matcher(value).matches();
    }

    record Config(boolean enabled, int amount, String origin) {}

    record Start(String orderId, Instant expiresAt, Map<String, String> fields, String scriptUrl) {}
}
