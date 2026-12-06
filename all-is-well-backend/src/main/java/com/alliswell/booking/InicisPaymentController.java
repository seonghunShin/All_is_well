package com.alliswell.booking;

import java.util.Map;

import com.alliswell.auth.AccountSession;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class InicisPaymentController {
    private static final String BRIDGE_PAGE = """
            <!doctype html>
            <html lang="ko">
            <head><meta charset="utf-8"><title>테스트 결제 확인</title></head>
            <body>
            <p>예매 화면으로 테스트 결제 결과를 전달하고 있어요.</p>
            <script>
              const message = { type: 'alliswell:inicis', orderId: '%s' };
              const origin = window.location.origin;
              if (window.opener) window.opener.postMessage(message, origin);
              if (window.parent !== window) window.parent.postMessage(message, origin);
              if (window.top !== window.parent) window.top.postMessage(message, origin);
            </script>
            """;
    private static final String CLOSE_SCRIPT = "<script charset=\"UTF-8\" src=\""
            + InicisGateway.CLOSE_SCRIPT_URL + "\"></script>";

    private final InicisPayments payments;

    InicisPaymentController(InicisPayments payments) {
        this.payments = payments;
    }

    @GetMapping("/api/bookings/payments/inicis/config")
    ResponseEntity<InicisPayments.Config> config() {
        return localResponse(payments.config());
    }

    @PostMapping("/api/bookings/holds/{holdId}/inicis")
    ResponseEntity<InicisPayments.Start> prepare(HttpServletRequest request,
            @RequestHeader(name = "X-Queue-Token", required = false) String token,
            @PathVariable("holdId") String holdId, @RequestBody StartRequest body) {
        AccountSession.Buyer buyer = AccountSession.requireBuyer(request.getSession(false));
        return localResponse(payments.prepare(buyer, token, holdId, body.buyerTel(),
                request.getScheme() + "://" + request.getHeader("Host")));
    }

    @GetMapping("/api/bookings/payments/{orderId}")
    ResponseEntity<ReservationService.PaymentView> status(HttpServletRequest request,
            @PathVariable("orderId") String orderId) {
        return localResponse(payments.payment(AccountSession.requireOwner(request.getSession(false)), orderId));
    }

    // The provider posts without an application session cookie. Booking confirmation
    // only happens after the Spring backend verifies the provider approval directly.
    @PostMapping(value = {"/api/payments/inicis/return/{orderId}", "/api/payments/inicis/return"},
            consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    ResponseEntity<String> providerReturn(@PathVariable(name = "orderId", required = false) String orderId,
            @RequestParam(name = "orderId", required = false) String legacyOrderId,
            @RequestParam Map<String, String> form) {
        return bridge(payments.receive(orderId == null ? legacyOrderId : orderId, form), false);
    }

    @GetMapping({"/api/payments/inicis/close/{orderId}", "/api/payments/inicis/close"})
    ResponseEntity<String> providerClose(@PathVariable(name = "orderId", required = false) String orderId,
            @RequestParam(name = "orderId", required = false) String legacyOrderId) {
        return bridge(payments.close(orderId == null ? legacyOrderId : orderId), true);
    }

    @ExceptionHandler(ReservationException.class)
    ResponseEntity<Map<String, String>> invalidReservation(ReservationException error) {
        return ResponseEntity.status(error.status()).cacheControl(CacheControl.noStore())
                .body(Map.of("error", error.getMessage(), "code", error.code()));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> invalidSession(ResponseStatusException error) {
        return invalidReservation(new ReservationException(HttpStatus.valueOf(error.getStatusCode().value()),
                "LOGIN_REQUIRED", "로그인이 필요해요."));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Map<String, String>> invalidPayload() {
        return invalidReservation(new ReservationException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                "결제 요청 형식을 확인해 주세요."));
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Map<String, String>> storeUnavailable() {
        return invalidReservation(new ReservationException(HttpStatus.SERVICE_UNAVAILABLE, "BOOKING_STORE_UNAVAILABLE",
                "예약 저장소에 연결할 수 없어요."));
    }

    private static ResponseEntity<String> bridge(String orderId, boolean close) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                .header("Referrer-Policy", "no-referrer")
                .header("X-Content-Type-Options", "nosniff")
                .body(BRIDGE_PAGE.formatted(orderId == null ? "" : orderId)
                        + (close ? CLOSE_SCRIPT : "") + "</body></html>");
    }

    private static <T> ResponseEntity<T> localResponse(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    record StartRequest(String buyerTel) {}
}
