package com.alliswell.booking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class PortOneGatewayTest {
    private static final String ORDER_ID = "order-fixture";
    private static final String PAID_CARD = """
            {
              "status": "PAID",
              "id": "order-fixture",
              "transactionId": "txn-fixture",
              "storeId": "store-fixture",
              "version": "V2",
              "amount": {"total": 1000, "taxFree": 0, "paid": 1000, "cancelled": 0},
              "currency": "KRW",
              "channel": {
                "type": "TEST",
                "key": "channel-key-fixture",
                "pgProvider": "INICIS_V2",
                "pgMerchantId": "INIpayTest"
              },
              "method": {"type": "PaymentMethodCard"},
              "pgTxId": "inicis-transaction-fixture"
            }
            """;

    private final PortOneGateway gateway = new PortOneGateway(new ObjectMapper(), "store-fixture",
            "channel-key-fixture", "server-only-secret", "http://localhost:5173/");

    @Test
    void sendsServerCredentialsOnlyToTheFixedLookupEndpoint() {
        var request = gateway.lookupRequest(ORDER_ID);
        assertThat(request.uri().toString()).isEqualTo("https://api.portone.io/payments/order-fixture?storeId=store-fixture");
        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.headers().firstValue("Authorization")).contains("PortOne server-only-secret");
        assertThat(request.bodyPublisher()).isEmpty();
        assertThat(gateway.origin()).isEqualTo("http://localhost:5173");
        assertThatThrownBy(() -> gateway.lookupRequest("../other")).isInstanceOf(PortOneGateway.Unavailable.class);
        assertThatThrownBy(() -> gateway.lookupRequest("order?storeId=other"))
                .isInstanceOf(PortOneGateway.Unavailable.class);
    }

    @Test
    void acceptsOnlyTheMatchingPaidKoreanCardTransactionFromTheConfiguredTestChannel() throws Exception {
        var payment = gateway.decodeResponse(200, PAID_CARD);
        assertThat(gateway.isExpectedTestCard(payment, ORDER_ID)).isTrue();
        assertThat(payment.transactionId()).isEqualTo("txn-fixture");
        assertThat(payment.pgTxId()).isEqualTo("inicis-transaction-fixture");
        assertThat(gateway.isExpectedTestCard(payment, "other-order")).isFalse();
        for (String invalid : new String[]{
                PAID_CARD.replace("\"TEST\"", "\"LIVE\""),
                PAID_CARD.replace("\"V2\"", "\"V1\""),
                PAID_CARD.replace("\"INICIS_V2\"", "\"HTML5_INICIS\""),
                PAID_CARD.replace("\"PaymentMethodCard\"", "\"PaymentMethodTransfer\""),
                PAID_CARD.replace("\"channel-key-fixture\"", "\"channel-key-other\""),
                PAID_CARD.replace("\"store-fixture\"", "\"store-other\""),
                PAID_CARD.replace("\"KRW\"", "\"USD\""),
                PAID_CARD.replace("\"PAID\"", "\"READY\""),
                PAID_CARD.replace("\"txn-fixture\"", "\"\""),
                PAID_CARD.replace("\"total\": 1000", "\"total\": 999"),
                PAID_CARD.replace("\"total\": 1000", "\"total\": \"1000\""),
                PAID_CARD.replace("\"paid\": 1000", "\"paid\": 500"),
                PAID_CARD.replace("\"cancelled\": 0", "\"cancelled\": 1")
        }) {
            assertThat(gateway.isExpectedTestCard(gateway.decodeResponse(200, invalid), ORDER_ID)).isFalse();
        }
    }

    @Test
    void distinguishesAnUncreatedPaymentFromAnUnavailableProvider() throws Exception {
        assertThat(gateway.decodeResponse(404, "{}")).isNull();
        assertThatThrownBy(() -> gateway.decodeResponse(401, "{}")).isInstanceOf(PortOneGateway.Unavailable.class);
        assertThatThrownBy(() -> gateway.decodeResponse(429, "{}")).isInstanceOf(PortOneGateway.Unavailable.class);
        assertThatThrownBy(() -> gateway.decodeResponse(503, "{}")).isInstanceOf(PortOneGateway.Unavailable.class);
        assertThatThrownBy(() -> gateway.decodeResponse(200, "{}")).isInstanceOf(PortOneGateway.Unavailable.class);
    }

    @Test
    void leavesPaymentDisabledWithoutTheCompletePortOneConfiguration() {
        var disabled = new PortOneGateway(new ObjectMapper(), "store-fixture", "channel-key-fixture", "",
                "https://booking.example.test");
        assertThat(disabled.enabled()).isFalse();
        assertThatThrownBy(() -> disabled.lookupRequest(ORDER_ID)).isInstanceOf(PortOneGateway.Unavailable.class);
    }
}
