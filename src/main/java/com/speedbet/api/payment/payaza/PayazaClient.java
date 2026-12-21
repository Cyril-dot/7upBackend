package com.speedbet.api.payment.payaza;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiException;
import com.speedbet.api.gateway.GatewayService.PayazaCredentials;
import io.netty.channel.ChannelOption;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLException;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

/**
 * Payaza HTTP client (v276; checkout v278) — from the official docs
 * (docs.payaza.africa, evidence in fwng-fe/payaza-checkout-docs-v278.md):
 * hosted Payment Page checkout at https://payment.payaza.africa/
 * (redirect URL built with the raw public key as merchant_key),
 * server verify by merchant reference on
 * https://api.payaza.africa/live (fixed /live segment; test vs live
 * is the key + X-TenantID), Authorization:
 * Payaza &lt;base64(public key)&gt; (not Bearer). Webhook signature is
 * HMAC-SHA512(raw body, secret key), Base64, header
 * x-payaza-signature, verified constant-time.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PayazaClient {

    public static final String BASE_URL = "https://api.payaza.africa/live";
    public static final String CHECKOUT_PAGE_URL = "https://payment.payaza.africa/";
    public static final String MERCHANT_STATUS_PATH =
            "/merchant-collection/transfer_notification_controller/merchant/transaction-query";
    /** Legacy push-era (pre-v278) in-flight orders only. */
    public static final String COLLECTION_STATUS_PATH = "/subsidiary/collections/v1/check-status";
    public static final String RETURN_URL = "https://7up-six.vercel.app/#/wallet";
    public static final String ACCOUNTS_PATH = "/payaza-account/api/v1/mainaccounts/merchant/enquiry/main";

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final int CONNECT_TIMEOUT_MS = 10_000;

    private final ObjectMapper objectMapper;

    public record CallResult(int status, Map<String, Object> body, String rawBody) {}

    private WebClient client() {
        var http = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, CONNECT_TIMEOUT_MS);
        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(http))
                .build();
    }

    /** Authorization header value: Payaza + base64(public key). */
    public static String authHeader(String publicKey) {
        return "Payaza " + Base64.getEncoder()
                .encodeToString(publicKey.trim().getBytes(StandardCharsets.UTF_8));
    }

    /** HMAC-SHA512(rawBody, secretKey) as Base64 — the webhook signature. */
    public static String signature(String rawBody, String secretKey) {
        try {
            var mac = Mac.getInstance("HmacSHA512");
            mac.init(new SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
            return Base64.getEncoder()
                    .encodeToString(mac.doFinal(rawBody.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Could not compute Payaza signature", e);
        }
    }

    /** Constant-time webhook signature check. */
    public static boolean signatureValid(String rawBody, String secretKey, String header) {
        if (rawBody == null || secretKey == null || secretKey.isBlank()
                || header == null || header.isBlank()) return false;
        var expected = signature(rawBody, secretKey);
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                header.trim().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Collection credit rule: response_code 00 AND transaction_status
     * Completed AND exact amount AND GHS. 09 (prompt sent) never
     * credits; under/overpayment never credits.
     */
    public static boolean collectionCreditable(Map<String, Object> body, BigDecimal expected) {
        if (body == null || expected == null) return false;
        if (!"00".equals(str(body, "response_code"))) return false;
        var status = str(body, "transaction_status", "status");
        if (status == null || !status.equalsIgnoreCase("Completed")) return false;
        var currency = str(body, "currency_code", "currency");
        if (currency != null && !currency.equalsIgnoreCase("GHS")) return false;
        var validation = str(body, "amount_validation");
        if (validation != null && !validation.equalsIgnoreCase("EXACT")) return false;
        var amount = decimal(body, "transaction_amount", "amount_received", "amount");
        return amount != null && amount.compareTo(expected) == 0;
    }

    /**
     * Checkout credit rule (merchant-reference status query):
     * transaction_status Completed AND GHS AND the exact amount —
     * amount_received equals the expected amount, or equals it plus
     * the provider fee (docs example: received 20.28, fee 0.28).
     * Underpayment never credits; Initialized/Failed never credit.
     */
    public static boolean checkoutCreditable(Map<String, Object> body, BigDecimal expected) {
        if (body == null || expected == null) return false;
        var status = str(body, "transaction_status", "status");
        if (status == null || !status.equalsIgnoreCase("Completed")) return false;
        var currency = str(body, "currency_code", "currency");
        if (currency != null && !currency.equalsIgnoreCase("GHS")) return false;
        var validation = str(body, "amount_validation");
        if (validation != null && !validation.equalsIgnoreCase("EXACT")) return false;
        var received = decimal(body, "amount_received", "transaction_amount", "amount");
        if (received == null || received.compareTo(expected) < 0) return false;
        if (received.compareTo(expected) == 0) return true;
        var fee = decimal(body, "transaction_fee", "fee");
        return fee != null && received.subtract(fee).compareTo(expected) == 0;
    }

    /**
     * Hosted Payment Page checkout URL, parameters exactly per the
     * official Payment Page docs; redirect_url last, encoded.
     * merchant_key is the raw public key (base64 is REST-only).
     */
    public static String checkoutUrl(PayazaCredentials creds, BigDecimal amount,
                                     String reference, String email, String firstName,
                                     String lastName, String phone233) {
        var mode = "test".equalsIgnoreCase(creds.tenant()) ? "Test" : "Live";
        return CHECKOUT_PAGE_URL
                + "?merchant_key=" + enc(creds.publicKey().trim())
                + "&connection_mode=" + mode
                + "&checkout_amount=" + enc(amount.toPlainString())
                + "&currency_code=GHS"
                + "&country_code=GHA"
                + "&email_address=" + enc(email)
                + "&first_name=" + enc(firstName)
                + "&last_name=" + enc(lastName)
                + "&phone_number=" + enc(phone233 == null ? "" : phone233)
                + "&transaction_reference=" + enc(reference)
                + "&redirect_url=" + enc(RETURN_URL);
    }

    private static String enc(String v) {
        return java.net.URLEncoder.encode(v == null ? "" : v, StandardCharsets.UTF_8);
    }

    /** 233… 12 digits from any Ghana input shape, or null. */
    public static String ghana233(String raw) {
        if (raw == null) return null;
        var digits = raw.replaceAll("\\D", "");
        if (digits.startsWith("233") && digits.length() == 12) return digits;
        if (digits.startsWith("0") && digits.length() == 10) return "233" + digits.substring(1);
        if (digits.length() == 9) return "233" + digits;
        return null;
    }

    /**
     * One Payaza call. collections=true adds X-ProductID: app (MoMo
     * collections only, per the guide). HTTP statuses return for the
     * caller; network/timeout failures throw a plain 502.
     */
    public CallResult call(HttpMethod method, String path, Map<String, Object> body,
                           PayazaCredentials creds, boolean collections, String tag) {
        try {
            var spec = client().method(method)
                    .uri(BASE_URL + path)
                    .header(HttpHeaders.AUTHORIZATION, authHeader(creds.publicKey()))
                    .header("X-TenantID", creds.tenant() == null ? "live" : creds.tenant())
                    .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE);
            if (collections) spec = spec.header("X-ProductID", "app");
            WebClient.RequestHeadersSpec<?> request = body == null
                    ? spec
                    : spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body);
            var result = request.exchangeToMono(response ->
                    response.bodyToMono(String.class).defaultIfEmpty("")
                            .map(raw -> new CallResult(response.statusCode().value(),
                                    parseQuiet(raw), raw)))
                    .timeout(TIMEOUT)
                    .block();
            if (result == null) throw ApiException.internal("Payaza is currently unavailable");
            log.info("[Payaza][{}] {} -> HTTP {}", tag, method, result.status());
            return result;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            var reason = upstreamReason(e);
            log.error("[Payaza][{}] call failed: {}", tag, reason, e);
            throw new ApiException(reason, HttpStatus.BAD_GATEWAY);
        }
    }

    private String upstreamReason(Throwable e) {
        Throwable t = e;
        while (t != null) {
            if (t instanceof java.net.UnknownHostException)
                return "Could not reach Payaza — could not resolve api.payaza.africa";
            if (t instanceof ConnectException)
                return "Could not reach Payaza — connection refused";
            if (t instanceof SocketTimeoutException || t instanceof TimeoutException)
                return "Payaza did not answer in time";
            if (t instanceof SSLException)
                return "Could not reach Payaza — secure connection failed";
            t = t.getCause();
        }
        return "Payaza is currently unavailable";
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> parseQuiet(String raw) {
        try {
            if (raw == null || raw.isBlank()) return Map.of();
            var parsed = objectMapper.readValue(raw, Object.class);
            if (parsed instanceof Map<?, ?> map) return (Map<String, Object>) map;
            var wrap = new LinkedHashMap<String, Object>();
            wrap.put("data", parsed);
            return wrap;
        } catch (Exception e) {
            return Map.of();
        }
    }

    // ─── Response field helpers (guide field names first) ──────────────

    @SuppressWarnings("unchecked")
    public static Map<String, Object> nested(Map<String, Object> body, String... keys) {
        if (body == null) return null;
        for (var key : keys) {
            var v = body.get(key);
            if (v instanceof Map<?, ?> map) return (Map<String, Object>) map;
        }
        return null;
    }

    /** First present value, searching body then response_content/data. */
    public static Object field(Map<String, Object> body, String... names) {
        if (body == null) return null;
        for (var name : names) {
            var v = body.get(name);
            if (v != null && !v.toString().isBlank()) return v;
        }
        for (var nestKey : List.of("response_content", "data", "response_data")) {
            var nest = nested(body, nestKey);
            if (nest == null) continue;
            for (var name : names) {
                var v = nest.get(name);
                if (v != null && !v.toString().isBlank()) return v;
            }
        }
        return null;
    }

    public static String str(Map<String, Object> body, String... names) {
        var v = field(body, names);
        return v == null ? null : v.toString().trim();
    }

    public static BigDecimal decimal(Map<String, Object> body, String... names) {
        var v = field(body, names);
        if (v == null) return null;
        try {
            return new BigDecimal(v.toString().replace(",", "").trim());
        } catch (Exception e) {
            return null;
        }
    }

    /** Provider message verbatim, whichever field carries it. */
    public static String providerMessage(Map<String, Object> body, String rawBody) {
        var msg = str(body, "response_message", "message", "status_reason",
                "error_message", "error", "description", "reason");
        if (msg != null && !msg.isBlank()) return msg;
        return null;
    }

    /**
     * Finds the GHS account object in the accounts-enquiry response
     * (list under response_content/data, or a single object): the one
     * carrying payazaAccountReference with currency GHS.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> ghsAccount(Map<String, Object> body) {
        if (body == null) return null;
        var candidates = new java.util.ArrayList<Map<String, Object>>();
        collectAccounts(body, candidates, 0);
        Map<String, Object> first = null;
        for (var c : candidates) {
            if (first == null) first = c;
            var currency = str(c, "currency", "currency_code", "currencyCode");
            if (currency != null && currency.equalsIgnoreCase("GHS")) return c;
        }
        return candidates.size() == 1 ? first : null;
    }

    @SuppressWarnings("unchecked")
    private static void collectAccounts(Object node, List<Map<String, Object>> out, int depth) {
        if (node == null || depth > 4) return;
        if (node instanceof Map<?, ?> map) {
            var m = (Map<String, Object>) map;
            if (m.containsKey("payazaAccountReference")) out.add(m);
            for (var v : m.values()) collectAccounts(v, out, depth + 1);
        } else if (node instanceof List<?> list) {
            for (var v : list) collectAccounts(v, out, depth + 1);
        }
    }
}
