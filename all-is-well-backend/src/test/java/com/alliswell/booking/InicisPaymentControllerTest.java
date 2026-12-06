package com.alliswell.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.alliswell.auth.AccountSession;
import com.alliswell.flights.FlightOfferCatalog.Offer;
import com.alliswell.traffic.ReservationEvents;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class InicisPaymentControllerTest {
    private static final String ORIGIN = "http://localhost:5173";
    private static final String AUTH_URL = "https://stgstdpay.inicis.com/api/payAuth";
    private static final String CANCEL_URL = "https://stgstdpay.inicis.com/api/netCancel";
    private static final String OWNER = "buyer";

    @TempDir Path temporary;
    private ReservationService reservations;
    private InicisPayments payments;
    private FakeGateway gateway;
    private MockMvc mvc;
    private String orderId;

    @BeforeEach
    void setUp() {
        ObjectMapper json = new ObjectMapper().findAndRegisterModules();
        Instant now = Instant.parse("2026-12-06T04:00:00Z");
        var properties = new BookingProperties(3, 20, 100, 200, Duration.ofMinutes(10),
                Duration.ofMinutes(5), Duration.ofMinutes(2), Duration.ofMinutes(10));
        reservations = new ReservationService(new MemoryBookingStorage(), properties,
                new ReservationEvents(json, temporary.resolve("events.jsonl").toString()), Clock.fixed(now, ZoneOffset.UTC));
        gateway = new FakeGateway(json);
        payments = new InicisPayments(reservations, gateway);
        mvc = MockMvcBuilders.standaloneSetup(new InicisPaymentController(payments),
                new ReservationController(reservations)).build();
        var ticket = reservations.join(OWNER);
        Instant departure = now.plus(Duration.ofHours(6));
        var offer = new Offer("offer", "flight", "real", "123", "연습항공", "PR101", "GMP → CJU",
                "2026-12-06", "19:00", "20:00", 0, 60, "economy", 1, new BigDecimal("55000"), "KRW",
                departure, departure, Map.of("13A", 0));
        var hold = reservations.hold(OWNER, ticket.token(), offer.id(), List.of("13A"), () -> offer);
        var buyer = new AccountSession.Buyer(OWNER, "체험", "buyer@example.test");
        assertEquals("PAYMENT_ORIGIN_MISMATCH", assertThrows(ReservationException.class,
                () -> payments.prepare(buyer, ticket.token(), hold.holdId(), "010-1234-5678",
                        "http://localhost:5174")).code());
        var form = payments.prepare(buyer, ticket.token(), hold.holdId(), "010-1234-5678", ORIGIN);
        assertEquals("1000", form.fields().get("price"));
        orderId = form.orderId();
        gateway.approval = new InicisGateway.Approval("0000", InicisGateway.MID, orderId, "test-tid", 1000);
    }

    @Test
    void approvesOnceAndConfirmsEvenWhenTheBrowserHasNoSession() throws Exception {
        assertEquals("pending", payments.payment(OWNER, orderId).status());
        assertEquals(List.of(), reservations.bookings(OWNER));
        mvc.perform(callback(AUTH_URL, orderId))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("alliswell:inicis")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("orderId: '" + orderId + "'")));
        mvc.perform(callback(AUTH_URL, orderId)).andExpect(status().isOk());
        assertEquals(1, gateway.approvals);
        var payment = payments.payment(OWNER, orderId);
        assertEquals("confirmed", payment.status());
        assertEquals(payment.booking(), reservations.bookings(OWNER).get(0));
        assertEquals("inicis", payment.booking().paymentProvider());
        assertEquals(Integer.valueOf(1000), payment.booking().paymentAmount());
    }

    @Test
    void acceptsTheProviderOrderFieldWhenTheReturnUrlHasNoQueryString() throws Exception {
        mvc.perform(callbackFields(post("/api/payments/inicis/return"), AUTH_URL, orderId))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("orderId: '" + orderId + "'")));
        assertEquals(1, gateway.approvals);
        assertEquals("confirmed", payments.payment(OWNER, orderId).status());
    }

    @Test
    void legacyConfirmationRejectsEvenAnAdmittedSessionWithAValidHold() throws Exception {
        var ticket = reservations.join();
        var hold = reservations.hold(ticket.token(), "legacy-flight", List.of("13A"));
        mvc.perform(post("/api/reservations/holds/{holdId}/confirm", hold.holdId())
                        .header("X-Queue-Token", ticket.token()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PAYMENT_REQUIRED"));
        reservations.release(ticket.token(), hold.holdId());
        assertEquals(0, gateway.approvals);
    }

    @Test
    void ignoresWrongOrderAndUntrustedApprovalUrlWithoutClaiming() throws Exception {
        mvc.perform(callback("https://example.test/api/payAuth", orderId)).andExpect(status().isOk());
        mvc.perform(callback(AUTH_URL, "another-order")).andExpect(status().isOk());
        assertEquals(0, gateway.approvals);
        assertEquals("pending", payments.payment(OWNER, orderId).status());
    }

    @Test
    void networkCancelsAnApprovalWithTheWrongAmount() throws Exception {
        gateway.approval = new InicisGateway.Approval("0000", InicisGateway.MID, orderId, "test-tid", 999);
        mvc.perform(callback(AUTH_URL, orderId)).andExpect(status().isOk());
        assertEquals(1, gateway.approvals);
        assertEquals(1, gateway.cancellations);
        assertEquals("failed", payments.payment(OWNER, orderId).status());
        assertEquals(List.of(), reservations.bookings(OWNER));
    }

    @Test
    void recordsUnresolvedApprovalForReviewAndDoesNotApproveAgain() throws Exception {
        gateway.uncertain = true;
        gateway.cancelSucceeded = false;
        mvc.perform(callback(AUTH_URL, orderId)).andExpect(status().isOk());
        mvc.perform(callback(AUTH_URL, orderId)).andExpect(status().isOk());
        assertEquals(1, gateway.approvals);
        assertEquals(1, gateway.cancellations);
        assertEquals("review", payments.payment(OWNER, orderId).status());
        assertEquals(List.of(), reservations.bookings(OWNER));
    }

    @Test
    void closingOrReceivingFailedAuthenticationDoesNotContactTheProvider() throws Exception {
        mvc.perform(post("/api/payments/inicis/return").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .queryParam("orderId", orderId).param("resultCode", "V101"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/payments/inicis/close/{orderId}", orderId))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("orderId: '" + orderId + "'")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString(InicisGateway.CLOSE_SCRIPT_URL)));
        assertEquals(0, gateway.approvals);
        assertEquals("failed", payments.payment(OWNER, orderId).status());
    }

    private MockHttpServletRequestBuilder callback(String authUrl, String responseOrder) {
        return callbackFields(post("/api/payments/inicis/return/{orderId}", orderId), authUrl, responseOrder);
    }

    private MockHttpServletRequestBuilder callbackFields(MockHttpServletRequestBuilder request, String authUrl,
            String responseOrder) {
        return request.contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("resultCode", "0000")
                .param("mid", InicisGateway.MID)
                .param("orderNumber", responseOrder)
                .param("merchantData", orderId)
                .param("idc_name", "stg")
                .param("authToken", "fixture-token")
                .param("authUrl", authUrl)
                .param("netCancelUrl", CANCEL_URL);
    }

    private static class FakeGateway extends InicisGateway {
        private Approval approval;
        private int approvals;
        private int cancellations;
        private boolean uncertain;
        private boolean cancelSucceeded = true;

        FakeGateway(ObjectMapper json) {
            super(json, true, ORIGIN, "test-sign-key", 1000);
        }

        @Override
        Approval approve(String idc, String url, String authToken, int amount) {
            approvals++;
            if (uncertain) {
                throw new UncertainResult();
            }
            return approval;
        }

        @Override
        boolean cancel(String idc, String url, String authToken, int amount) {
            cancellations++;
            return cancelSucceeded;
        }
    }
}
