package com.alliswell.booking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class PortOneGateway {
    static final int TEST_AMOUNT = 1_000;
    private static final String PAYMENT_URL = "https://api.portone.io/payments/";
    private static final Pattern PAYMENT_ID = Pattern.compile("[a-zA-Z0-9_-]{1,64}");
    private static final Pattern CONFIG_ID = Pattern.compile("[a-zA-Z0-9_-]{1,128}");
    private static final Pattern API_SECRET = Pattern.compile("[!-~]{1,512}");
    private static final int MAX_RESPONSE_LENGTH = 256 * 1024;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(6);

    private final ObjectMapper json;
    private final String storeId;
    private final String channelKey;
    private final String apiSecret;
    private final String origin;

    private static final class ClientHolder {
        private static final HttpClient CLIENT = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    PortOneGateway(ObjectMapper json, @Value("${app.portone.store-id:}") String storeId,
            @Value("${app.portone.channel-key:}") String channelKey,
            @Value("${app.portone.api-secret:}") String apiSecret,
            @Value("${app.portone.origin:http://localhost:5173}") String origin) {
        this.json = json;
        this.storeId = storeId;
        this.channelKey = channelKey;
        this.apiSecret = apiSecret;
        this.origin = normalizeOrigin(origin);
    }

    boolean enabled() {
        return CONFIG_ID.matcher(storeId).matches() && CONFIG_ID.matcher(channelKey).matches()
                && API_SECRET.matcher(apiSecret).matches();
    }

    String storeId() {
        return storeId;
    }

    String channelKey() {
        return channelKey;
    }

    String origin() {
        return origin;
    }

    Payment lookup(String orderId) {
        HttpRequest request = lookupRequest(orderId);
        try {
            HttpResponse<String> response = ClientHolder.CLIENT.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return decodeResponse(response.statusCode(), response.body());
        } catch (IOException failure) {
            throw new Unavailable();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new Unavailable();
        }
    }

    HttpRequest lookupRequest(String orderId) {
        if (!enabled() || orderId == null || !PAYMENT_ID.matcher(orderId).matches()) {
            throw new Unavailable();
        }
        URI uri = URI.create(PAYMENT_URL + orderId + "?storeId=" + storeId);
        return HttpRequest.newBuilder(uri)
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "PortOne " + apiSecret)
                .header("Accept", "application/json")
                .GET()
                .build();
    }

    Payment decodeResponse(int statusCode, String body) throws IOException {
        if (statusCode == 404) {
            return null;
        }
        if (statusCode != 200 || body == null || body.length() > MAX_RESPONSE_LENGTH) {
            throw new Unavailable();
        }
        JsonNode data = json.readTree(body);
        if (data == null || !data.isObject() || !data.path("status").isTextual() || !data.path("id").isTextual()) {
            throw new Unavailable();
        }
        JsonNode amount = data.path("amount");
        JsonNode channel = data.path("channel");
        return new Payment(data.path("id").asText(), data.path("storeId").asText(), data.path("status").asText(),
                integerAmount(amount.path("total")),
                data.path("currency").asText(), data.path("version").asText(),
                data.path("transactionId").asText(), data.path("pgTxId").asText(null),
                channel.path("type").asText(), channel.path("key").asText(), channel.path("pgProvider").asText(),
                data.path("method").path("type").asText(), integerAmount(amount.path("paid")),
                integerAmount(amount.path("cancelled")));
    }

    boolean isExpectedTestCard(Payment payment, String orderId) {
        return payment != null && orderId.equals(payment.id()) && storeId.equals(payment.storeId())
                && "PAID".equals(payment.status()) && Long.valueOf(TEST_AMOUNT).equals(payment.total())
                && Long.valueOf(TEST_AMOUNT).equals(payment.paid()) && Long.valueOf(0).equals(payment.cancelled())
                && "KRW".equals(payment.currency()) && "V2".equals(payment.version())
                && "TEST".equals(payment.channelType()) && channelKey.equals(payment.channelKey())
                && "INICIS_V2".equals(payment.pgProvider()) && "PaymentMethodCard".equals(payment.methodType())
                && payment.transactionId() != null && !payment.transactionId().isBlank();
    }

    private static Long integerAmount(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() ? value.longValue() : null;
    }

    private static String normalizeOrigin(String value) {
        URI uri = URI.create(value);
        String host = uri.getHost();
        boolean loopback = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host);
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || (!"".equals(uri.getPath()) && !"/".equals(uri.getPath()))
                || (!https && !(loopback && "http".equalsIgnoreCase(uri.getScheme())))) {
            throw new IllegalArgumentException("PortOne 결제창 주소는 도메인과 포트까지만 지정해 주세요.");
        }
        int port = uri.getPort();
        boolean defaultPort = port < 0 || (https ? port == 443 : port == 80);
        return (https ? "https://" : "http://") + host.toLowerCase(Locale.ROOT) + (defaultPort ? "" : ":" + port);
    }

    record Payment(String id, String storeId, String status, Long total, String currency, String version,
                   String transactionId, String pgTxId, String channelType, String channelKey, String pgProvider,
                   String methodType, Long paid, Long cancelled) {}

    static final class Unavailable extends RuntimeException {}
}
