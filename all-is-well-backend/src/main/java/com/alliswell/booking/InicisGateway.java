package com.alliswell.booking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class InicisGateway {
    static final String MID = "INIpayTest";
    static final String SCRIPT_URL = "https://stgstdpay.inicis.com/stdjs/INIStdPay.js";
    static final String CLOSE_SCRIPT_URL = "https://stgstdpay.inicis.com/stdjs/INIStdPay_close.js";
    private static final String STAGING_HOST = "stgstdpay.inicis.com";
    private static final Pattern ORDER_ID = Pattern.compile("[a-zA-Z0-9_-]{1,40}");
    private static final Pattern PROVIDER_CODE = Pattern.compile("[a-zA-Z0-9]{1,10}");
    private static final Pattern BUYER_EMAIL = Pattern.compile("[a-zA-Z0-9.]+@[a-zA-Z0-9.]+");
    private static final int MAX_RESPONSE_LENGTH = 64 * 1024;

    private final boolean enabled;
    private final String origin;
    private final String signKey;
    private final int testAmount;
    private final ObjectMapper json;
    private static final class ClientHolder {
        private static final HttpClient CLIENT = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    InicisGateway(ObjectMapper json, @Value("${app.inicis.enabled:false}") boolean enabled,
            @Value("${app.inicis.origin:http://localhost:5173}") String origin,
            @Value("${app.inicis.sign-key:}") String signKey,
            @Value("${app.inicis.test-amount:1000}") int testAmount) {
        this.json = json;
        this.enabled = enabled;
        this.origin = origin(origin);
        if (enabled && (signKey.isBlank() || testAmount < 1 || testAmount > 1_000)) {
            throw new IllegalStateException("KG이니시스 테스트 키와 1,000원 이하의 테스트 금액을 확인해 주세요.");
        }
        this.signKey = signKey;
        this.testAmount = testAmount;
    }

    boolean enabled() {
        return enabled;
    }

    String origin() {
        return origin;
    }

    int testAmount() {
        return testAmount;
    }

    Form form(String orderId, String buyerName, String buyerTel, String buyerEmail) {
        if (!enabled || orderId == null || !ORDER_ID.matcher(orderId).matches()) {
            throw new IllegalArgumentException("KG이니시스 테스트 결제 요청을 준비할 수 없어요.");
        }
        String timestamp = Long.toString(System.currentTimeMillis());
        String orderAndPrice = "oid=" + orderId + "&price=" + testAmount;
        String timeField = "&timestamp=" + timestamp;
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("version", "1.0");
        fields.put("gopaymethod", "Card");
        fields.put("mid", MID);
        fields.put("oid", orderId);
        fields.put("price", Integer.toString(testAmount));
        fields.put("timestamp", timestamp);
        fields.put("use_chkfake", "Y");
        fields.put("signature", sha256(orderAndPrice + timeField));
        fields.put("verification", sha256(orderAndPrice + "&signKey=" + signKey + timeField));
        fields.put("mKey", sha256(signKey));
        fields.put("currency", "WON");
        fields.put("goodname", "All is well 테스트 결제");
        fields.put("buyername", buyerName(buyerName));
        fields.put("buyertel", buyerTel);
        fields.put("buyeremail", buyerEmail(buyerEmail));
        fields.put("returnUrl", origin + "/api/payments/inicis/return/" + orderId);
        fields.put("closeUrl", origin + "/api/payments/inicis/close/" + orderId);
        fields.put("acceptmethod", "centerCd(Y):popreturn:below1000");
        fields.put("charset", "UTF-8");
        fields.put("payViewType", "overlay");
        fields.put("merchantData", orderId);
        return new Form(SCRIPT_URL, Map.copyOf(fields));
    }

    void validateCallback(String idc, String authUrl, String netCancelUrl, String authToken) {
        endpoint(idc, authUrl, false);
        endpoint(idc, netCancelUrl, true);
        validateAuthToken(authToken);
    }

    Approval approve(String idc, String authUrl, String authToken, int amount) {
        JsonNode result = post(endpoint(idc, authUrl, false), authToken, amount);
        String resultCode = result.path("resultCode").asText();
        return new Approval(resultCode, result.path("mid").asText(), result.path("MOID").asText(),
                result.path("tid").asText(), amount(result.path("TotPrice").asText()));
    }

    boolean cancel(String idc, String netCancelUrl, String authToken, int amount) {
        JsonNode result = post(endpoint(idc, netCancelUrl, true), authToken, amount);
        return "0000".equals(result.path("resultCode").asText()) && MID.equals(result.path("mid").asText());
    }

    private JsonNode post(URI url, String authToken, int amount) {
        validateAuthToken(authToken);
        if (!enabled || amount != testAmount) {
            throw new InvalidCallback();
        }
        String timestamp = Long.toString(System.currentTimeMillis());
        String tokenField = "authToken=" + authToken;
        String timeField = "&timestamp=" + timestamp;
        Map<String, String> fields = Map.of(
                "mid", MID, "authToken", authToken, "timestamp", timestamp,
                "signature", sha256(tokenField + timeField),
                "verification", sha256(tokenField + "&signKey=" + signKey + timeField),
                "charset", "UTF-8", "format", "JSON", "price", Integer.toString(amount));
        String body = fields.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        HttpRequest request = HttpRequest.newBuilder(url)
                .timeout(Duration.ofSeconds(6))
                .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try {
            HttpResponse<String> response = ClientHolder.CLIENT.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200 || response.body().length() > MAX_RESPONSE_LENGTH) {
                throw new UncertainResult();
            }
            JsonNode parsed = json.readTree(response.body());
            if (parsed == null || !parsed.isObject() || !PROVIDER_CODE.matcher(parsed.path("resultCode").asText()).matches()) {
                throw new UncertainResult();
            }
            return parsed;
        } catch (IOException failure) {
            throw new UncertainResult();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new UncertainResult();
        }
    }

    private static URI endpoint(String idc, String received, boolean cancel) {
        URI uri;
        try {
            uri = URI.create(received == null ? "" : received);
        } catch (IllegalArgumentException failure) {
            throw new InvalidCallback();
        }
        String path = uri.getRawPath();
        boolean expectedPath = cancel
                ? "/api/netCancel".equals(path) || "/api/payNetCancel".equals(path)
                : "/api/payAuth".equals(path);
        if (!"stg".equals(idc) || !"https".equalsIgnoreCase(uri.getScheme())
                || !STAGING_HOST.equalsIgnoreCase(uri.getHost()) || !expectedPath
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || (uri.getPort() != -1 && uri.getPort() != 443)) {
            throw new InvalidCallback();
        }
        return uri;
    }

    private static void validateAuthToken(String token) {
        if (token == null || token.isBlank() || token.length() > 4096 || token.chars().anyMatch(code -> code < 33 || code > 126)) {
            throw new InvalidCallback();
        }
    }

    private static String buyerName(String raw) {
        String name = raw == null ? "" : raw.replaceAll("\\p{Cntrl}", "").strip();
        while (name.getBytes(StandardCharsets.UTF_8).length > 30) {
            name = name.substring(0, name.offsetByCodePoints(name.length(), -1));
        }
        return name.isBlank() ? "테스트 고객" : name;
    }

    private static String buyerEmail(String email) {
        // The test gateway limits special characters and recipient length.
        return email != null && email.length() <= 60 && BUYER_EMAIL.matcher(email).matches()
                ? email : "test@example.com";
    }

    private static String origin(String value) {
        URI uri = URI.create(value);
        String host = uri.getHost();
        boolean loopback = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host);
        if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || (!"".equals(uri.getPath()) && !"/".equals(uri.getPath()))
                || (!"https".equalsIgnoreCase(uri.getScheme()) && !(loopback && "http".equalsIgnoreCase(uri.getScheme())))) {
            throw new IllegalArgumentException("KG이니시스 결제창 주소는 도메인과 포트까지만 지정해 주세요.");
        }
        int port = uri.getPort();
        boolean defaultPort = ("http".equalsIgnoreCase(uri.getScheme()) && port == 80)
                || ("https".equalsIgnoreCase(uri.getScheme()) && port == 443);
        return uri.getScheme().toLowerCase(Locale.ROOT) + "://" + host.toLowerCase(Locale.ROOT)
                + (port < 0 || defaultPort ? "" : ":" + port);
    }

    private static Integer amount(String value) {
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException error) {
            return null;
        }
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256을 사용할 수 없어요.", impossible);
        }
    }

    record Form(String scriptUrl, Map<String, String> fields) {}

    record Approval(String resultCode, String mid, String orderId, String tid, Integer amount) {
        boolean succeeded() {
            return "0000".equals(resultCode);
        }
    }

    static final class InvalidCallback extends RuntimeException {}

    static final class UncertainResult extends RuntimeException {}
}
