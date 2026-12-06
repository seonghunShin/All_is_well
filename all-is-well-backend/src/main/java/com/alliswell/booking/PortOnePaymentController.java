package com.alliswell.booking;

import java.util.Map;

import com.alliswell.auth.AccountSession;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/bookings")
class PortOnePaymentController {
    private final PortOnePayments payments;

    PortOnePaymentController(PortOnePayments payments) {
        this.payments = payments;
    }

    @GetMapping("/payments/portone/config")
    ResponseEntity<PortOnePayments.Config> config() {
        return localResponse(payments.config());
    }

    @PostMapping("/holds/{holdId}/portone")
    ResponseEntity<PortOnePayments.Start> prepare(HttpServletRequest request,
            @RequestHeader(name = "X-Queue-Token", required = false) String token,
            @PathVariable String holdId, @RequestBody StartRequest body) {
        AccountSession.Buyer buyer = AccountSession.requireBuyer(request.getSession(false));
        return localResponse(payments.prepare(buyer, token, holdId, body.buyerTel(),
                request.getScheme() + "://" + request.getHeader("Host")));
    }

    @PostMapping("/payments/{orderId}/portone/verify")
    ResponseEntity<ReservationService.PaymentView> verify(HttpServletRequest request, @PathVariable String orderId) {
        String owner = AccountSession.requireOwner(request.getSession(false));
        return localResponse(payments.verify(owner, orderId));
    }

    @ExceptionHandler(ReservationException.class)
    ResponseEntity<Map<String, String>> rejected(ReservationException error) {
        return ResponseEntity.status(error.status()).cacheControl(CacheControl.noStore())
                .body(Map.of("error", error.getMessage(), "code", error.code()));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> unauthenticated(ResponseStatusException error) {
        return rejected(new ReservationException(HttpStatus.valueOf(error.getStatusCode().value()),
                "LOGIN_REQUIRED", "로그인이 필요해요."));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Map<String, String>> invalidRequest() {
        return rejected(new ReservationException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                "결제 요청 형식을 확인해 주세요."));
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Map<String, String>> storeUnavailable() {
        return rejected(new ReservationException(HttpStatus.SERVICE_UNAVAILABLE, "BOOKING_STORE_UNAVAILABLE",
                "예약 저장소에 연결할 수 없어요."));
    }

    private static <T> ResponseEntity<T> localResponse(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    record StartRequest(String buyerTel) {}
}
