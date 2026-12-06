package com.alliswell.booking;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.function.BiConsumer;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class PortOneWebhookController {
    private static final String HMAC = "HmacSHA256";
    private static final String SECRET_PREFIX = "whsec_";
    private static final int MAX_BODY_BYTES = 64 * 1024;
    private static final long TIMESTAMP_TOLERANCE = Duration.ofMinutes(5).toSeconds();

    private final BiConsumer<String, String> acceptPaidEvent;
    private final ObjectMapper json;
    private final Clock clock;
    private final byte[] secret;

    @Autowired
    PortOneWebhookController(PortOnePayments payments, ObjectMapper json,
                              @Value("${app.portone.webhook-secret:}") String secret) {
        this(payments::acceptWebhook, json, secret, Clock.systemUTC());
    }

    PortOneWebhookController(BiConsumer<String, String> acceptPaidEvent, ObjectMapper json,
                              String secret, Clock clock) {
        this.acceptPaidEvent = acceptPaidEvent;
        this.json = json;
        this.clock = clock;
        this.secret = decodeSecret(secret);
    }

    @PostMapping(value = "/api/payments/portone/webhook", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> receive(HttpServletRequest request) throws IOException {
        if (secret.length == 0) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        String eventId = request.getHeader("webhook-id");
        String timestamp = request.getHeader("webhook-timestamp");
        String signatures = request.getHeader("webhook-signature");
        if (eventId == null || eventId.isBlank() || eventId.indexOf('.') >= 0
                || !isRecent(timestamp) || signatures == null || signatures.isBlank()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }

        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build();
        }
        if (!hasValidSignature(eventId, timestamp, body, signatures)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }

        JsonNode event;
        try {
            event = json.readTree(body);
        } catch (IOException invalidJson) {
            return ResponseEntity.badRequest().build();
        }
        if (event == null || !event.isObject() || !event.path("type").isTextual()) {
            return ResponseEntity.badRequest().build();
        }
        if ("Transaction.Paid".equals(event.path("type").textValue())) {
            JsonNode data = event.path("data");
            String orderId = data.path("paymentId").textValue();
            String storeId = data.path("storeId").textValue();
            if (orderId == null || orderId.isBlank() || storeId == null || storeId.isBlank()) {
                return ResponseEntity.badRequest().build();
            }
            acceptPaidEvent.accept(orderId, storeId);
        }
        return ResponseEntity.noContent().build();
    }

    private boolean isRecent(String timestamp) {
        if (timestamp == null) {
            return false;
        }
        try {
            long sentAt = Long.parseLong(timestamp);
            long now = clock.instant().getEpochSecond();
            return sentAt >= now - TIMESTAMP_TOLERANCE && sentAt <= now + TIMESTAMP_TOLERANCE;
        } catch (NumberFormatException invalidTimestamp) {
            return false;
        }
    }

    private boolean hasValidSignature(String eventId, String timestamp, byte[] body, String signatures) {
        // Standard Webhooks signs the exact request bytes after the two header values.
        byte[] expected;
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(secret, HMAC));
            mac.update((eventId + "." + timestamp + ".").getBytes(UTF_8));
            expected = mac.doFinal(body);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("웹훅 서명을 확인할 수 없어요.", failure);
        }

        for (String signature : signatures.split(" +")) {
            if (!signature.startsWith("v1,")) {
                continue;
            }
            try {
                if (MessageDigest.isEqual(expected, Base64.getDecoder().decode(signature.substring(3)))) {
                    return true;
                }
            } catch (IllegalArgumentException malformedSignature) {
                // A header can contain more than one signature during key rotation.
            }
        }
        return false;
    }

    private static byte[] decodeSecret(String secret) {
        if (secret.isBlank()) {
            return new byte[0];
        }
        String encoded = secret.startsWith(SECRET_PREFIX) ? secret.substring(SECRET_PREFIX.length()) : secret;
        try {
            byte[] key = Base64.getDecoder().decode(encoded);
            if (key.length > 0) {
                return key;
            }
        } catch (IllegalArgumentException malformedSecret) {
            // Keep the configured secret out of startup error messages.
        }
        throw new IllegalArgumentException("PORTONE_WEBHOOK_SECRET에 PortOne 웹훅 시크릿을 설정해 주세요.");
    }
}
