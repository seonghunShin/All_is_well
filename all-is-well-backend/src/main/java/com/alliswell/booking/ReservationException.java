package com.alliswell.booking;

import org.springframework.http.HttpStatus;

final class ReservationException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    ReservationException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    static ReservationException paymentRequired() {
        return new ReservationException(HttpStatus.FORBIDDEN, "PAYMENT_REQUIRED",
                "KG이니시스 카드 테스트 결제 승인이 있어야 예약을 확정할 수 있어요.");
    }

    HttpStatus status() {
        return status;
    }

    String code() {
        return code;
    }
}
