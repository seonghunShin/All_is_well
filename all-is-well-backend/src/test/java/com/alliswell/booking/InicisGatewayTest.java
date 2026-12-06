package com.alliswell.booking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

class InicisGatewayTest {
    private static final String KEY = "fixture-key-not-a-provider-secret";
    private static final String APPROVE = "https://stgstdpay.inicis.com/api/payAuth";
    private static final String CANCEL = "https://stgstdpay.inicis.com/api/netCancel";
    private final InicisGateway gateway = new InicisGateway(new ObjectMapper(), true,
            "http://localhost:5173/", KEY, 1_000);

    @Test
    void cardFormSignsTheFixedTestAmountWithoutSendingTheSignKeyToTheBrowser() throws Exception {
        var form = gateway.form("aw_example_123", "시연사용자테스트시연사용자", "010-0000-0000", "test+booking@example.com");
        var fields = form.fields();
        String orderAndPrice = "oid=aw_example_123&price=1000";
        String timestamp = "&timestamp=" + fields.get("timestamp");

        assertThat(form.scriptUrl()).isEqualTo("https://stgstdpay.inicis.com/stdjs/INIStdPay.js");
        assertThat(fields).containsEntry("mid", "INIpayTest").containsEntry("gopaymethod", "Card")
                .containsEntry("price", "1000").containsEntry("payViewType", "overlay")
                .containsEntry("returnUrl", "http://localhost:5173/api/payments/inicis/return/aw_example_123")
                .containsEntry("closeUrl", "http://localhost:5173/api/payments/inicis/close/aw_example_123")
                .containsEntry("merchantData", "aw_example_123").containsEntry("buyeremail", "test@example.com")
                .containsEntry("mKey", sha256(KEY))
                .containsEntry("signature", sha256(orderAndPrice + timestamp))
                .containsEntry("verification", sha256(orderAndPrice + "&signKey=" + KEY + timestamp))
                .doesNotContainKeys("signKey");
        assertThat(fields.values()).noneMatch(value -> value.contains(KEY));
        assertThat(fields.get("buyername").getBytes(StandardCharsets.UTF_8)).hasSize(30);
    }

    @Test
    void rejectsUnexpectedDomainsActionsAndAmountsBeforeAnyNetworkRequest() {
        gateway.validateCallback("stg", APPROVE, CANCEL, "sample-token");

        for (String authUrl : new String[] {
            "http://stgstdpay.inicis.com/api/payAuth",
            "https://stgstdpay.inicis.com.evil.example/api/payAuth",
            "https://evil.example@stgstdpay.inicis.com/api/payAuth",
            "https://stgstdpay.inicis.com/api/payAuth?forward=1",
            "https://stgstdpay.inicis.com/api/netCancel",
            "https://fcstdpay.inicis.com/api/payAuth"
        }) {
            assertThatThrownBy(() -> gateway.validateCallback("stg", authUrl, CANCEL, "sample-token"))
                    .isInstanceOf(InicisGateway.InvalidCallback.class);
        }
        assertThatThrownBy(() -> gateway.validateCallback("fc", APPROVE, CANCEL, "sample-token"))
                .isInstanceOf(InicisGateway.InvalidCallback.class);
        assertThatThrownBy(() -> gateway.approve("stg", APPROVE, "sample-token", 200_000))
                .isInstanceOf(InicisGateway.InvalidCallback.class);
        assertThatThrownBy(() -> gateway.cancel("stg", APPROVE, "sample-token", 1_000))
                .isInstanceOf(InicisGateway.InvalidCallback.class);
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
