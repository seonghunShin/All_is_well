package com.alliswell.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PortOneWebhookControllerTest {
    private static final String URL = "/api/payments/portone/webhook";
    private static final String SECRET = "whsec_ZXhhbXBsZS1rZXktZm9yLXdlYmhvb2stdGVzdHM=";
    private static final String EVENT_ID = "msg-portone-fixture";
    private static final String SENT_AT = "1767225600";
    private static final String VALID_PAID_SIGNATURE = "v1,bLdF5IWcK/XOrrmQpsdKcgDvybsacbAuA+V5kdaQJJI=";
    private static final String PAID = "{\"type\":\"Transaction.Paid\",\"data\":{"
            + "\"paymentId\":\"payment-123\",\"storeId\":\"store-456\",\"orderName\":\"항공권\"}}";

    private final List<List<String>> accepted = new ArrayList<>();
    private final MockMvc mvc = webhook(SECRET);

    @Test
    void dispatchesSignedPaidEventUsingRawUtf8Payload() throws Exception {
        mvc.perform(request(PAID, SENT_AT, "v1,! " + VALID_PAID_SIGNATURE))
                .andExpect(status().isNoContent());
        assertEquals(List.of(List.of("payment-123", "store-456")), accepted);
    }

    @Test
    void rejectsModifiedPayloadAndMissingSignature() throws Exception {
        mvc.perform(request(PAID + " ", SENT_AT, VALID_PAID_SIGNATURE))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON).content(PAID)
                        .header("webhook-id", EVENT_ID)
                        .header("webhook-timestamp", SENT_AT))
                .andExpect(status().isUnauthorized());
        assertEquals(List.of(), accepted);
    }

    @Test
    void rejectsStaleAndFutureSignedEvents() throws Exception {
        mvc.perform(request(PAID, "1767225299", "v1,zeVXNkgUrQvdDBr1lkxo3iMFwtkt68VkXDHVSRqOKxc="))
                .andExpect(status().isUnauthorized());
        mvc.perform(request(PAID, "1767225901", "v1,LmmACwQ+MF+8/aJZrizOf3z281iMGq1A8XOpjaBYOqo="))
                .andExpect(status().isUnauthorized());
        assertEquals(List.of(), accepted);
    }

    @Test
    void ignoresSignedEventsThatDoNotSignalPaid() throws Exception {
        mvc.perform(request(PAID.replace("Transaction.Paid", "Transaction.Ready"), SENT_AT,
                        "v1,KBFaTIRxXpdudFQB05jXvOQKHAnjYKCtAUMi7Vr7iac="))
                .andExpect(status().isNoContent());
        assertEquals(List.of(), accepted);
    }

    @Test
    void doesNotReceiveWebhooksWhenSecretIsUnconfigured() throws Exception {
        webhook("").perform(request(PAID, SENT_AT, VALID_PAID_SIGNATURE))
                .andExpect(status().isServiceUnavailable());
        assertEquals(List.of(), accepted);
    }

    private MockMvc webhook(String secret) {
        Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        return MockMvcBuilders.standaloneSetup(new PortOneWebhookController(
                (orderId, storeId) -> accepted.add(List.of(orderId, storeId)),
                new ObjectMapper(), secret, clock)).build();
    }

    private static MockHttpServletRequestBuilder request(String body, String sentAt, String signature) {
        return post(URL).contentType(MediaType.APPLICATION_JSON).content(body)
                .header("webhook-id", EVENT_ID)
                .header("webhook-timestamp", sentAt)
                .header("webhook-signature", signature);
    }
}
