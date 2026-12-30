package com.speedbet.api.payment.kevpay;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.speedbet.api.common.ApiException;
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
import reactor.netty.resources.ConnectionProvider;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * kevPay HTTP client (v289) — Ghana MoMo direct push, exactly per
 * the kevPay API reference: base $KEVPAY_API_URL/v1 (host saved in
 * the gateway panel, default https://fastpayapi.onrender.com),
 * Bearer sk_test_/sk_live_ on merchant calls, Idempotency-Key
 * (UUID) on mutating calls, amounts integer pesewas, GHS only.
 * Create POST /v1/payment_intents, then own-UI direct push:
 * POST /v1/checkout/{id}/prepare?cs= (account name, may be null),
 * POST /v1/checkout/{id}/momo?cs= (prompt; next_action
 * await_prompt|submit_otp), OTP POST /v1/checkout/{id}/validate?cs=
 * (wrong code 402 otp_invalid), poll GET /v1/checkout/{id}?cs=.
 * Checkout calls authenticate by client secret only — the secret
 * key is never sent on them and the client secret never leaves
 * this server. Errors {error:{code,message,retryable_by_customer}}
 * verbatim. Statuses created -> requires_action -> processing ->
 * succeeded|failed|unknown; unknown = pending, never fail or
 * re-charge. Webhook X-KevPay-Signature t=..,v1=hex
 * HMAC-SHA256(whsec_, "t.rawBody"), >300s rejected, constant-time.
 * Test connection GET /v1/account -> {merchant_id, mode}.
 * Secrets are never logged.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KevPayClient {

    public static final String RETURN_URL = "https://7up-six.vercel.app/#/wallet";

    // v292 speed: tight per-call timeouts (was flat 30s) and a
    // shared keep-alive connection pool (was a fresh HttpClient per
    // call = new TCP+TLS handshake on every create/momo/status).
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration STATUS_TIMEOUT = Duration.ofSeconds(10);
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final ConnectionProvider POOL = ConnectionProvider.builder("kevpay")
            .maxConnections(20)
            .maxIdleTime(Duration.ofSeconds(60))
            .maxLifeTime(Duration.ofMinutes(5))
            .pendingAcquireTimeout(Duration.ofSeconds(5))
            .build();
    private static final WebClient SHARED = WebClient.builder()
            .clientConnector(new ReactorClientHttpConnector(
                    HttpClient.create(POOL)
                            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS,
                                    CONNECT_TIMEOUT_MS)
                            .keepAlive(true)))
            .build();
    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

    private final ObjectMapper objectMapper;

    public record CallResult(int status, Map<String, Object> body, String rawBody) {}

    private WebClient client() {
        return SHARED;
    }

    /** MTN|TELECEL|AIRTELTIGO as documented, else null. */
    public static String networkCode(String network) {
        if (network == null) return null;
        return switch (network.trim().toUpperCase()) {
            case "MTN" -> "MTN";
            case "TELECEL" -> "TELECEL";
            case "AIRTELTIGO", "AT" -> "AIRTELTIGO";
            default -> null;
        };
    }

    /** 0XXXXXXXXX from any Ghana input shape (233/+233/0/9-digit), or null. */
    public static String ghana0(String raw) {
        if (raw == null) return null;
        var digits = raw.replaceAll("\\D", "");
        if (digits.startsWith("233") && digits.length() == 12)
            return "0" + digits.substring(3);
        if (digits.startsWith("0") && digits.length() == 10) return digits;
        if (digits.length() == 9) return "0" + digits;
        return null;
    }

    public static boolean validEmail(String email) {
        return email != null && email.trim().length() <= 200
                && EMAIL_PATTERN.matcher(email.trim()).matches();
    }

    /** Cedis (2dp) -> integer pesewas. Exact; throws on sub-pesewa. */
    public static long pesewas(BigDecimal cedis) {
        return cedis.setScale(2, RoundingMode.UNNECESSARY)
                .movePointRight(2).longValueExact();
    }

    /** Integer pesewas -> cedis at 2dp. */
    public static BigDecimal cedis(long pesewas) {
        return BigDecimal.valueOf(pesewas, 2);
    }

    /** Documented create-intent body. Amount integer pesewas. */
    public static Map<String, Object> intentBody(long amountPesewas, String reference,
            String phone0, String email, String network) {
        var customer = new LinkedHashMap<String, Object>();
        customer.put("phone", phone0);
        if (email != null && !email.isBlank()) customer.put("email", email);
        var body = new LinkedHashMap<String, Object>();
        body.put("amount", amountPesewas);
        body.put("currency", "GHS");
        body.put("reference", reference);
        body.put("customer", customer);
        body.put("method", "mobile_money");
        body.put("network", networkCode(network));
        body.put("return_url", RETURN_URL);
        return body;
    }

    /**
     * Credit rule for a checkout-status read: status succeeded AND
     * merchant_amount exactly the requested pesewas AND (reference
     * and currency, when present) ours/GHS. The doc's checkout
     * receipt amounts are described in GH₵ terms, so a decimal
     * cedis merchant_amount is also accepted — but only when it
     * converts exactly AND amount_minor (pesewas, grossed total)
     * covers the requested amount, so a small pesewas figure can
     * never pass as cedis. Anything else never credits.
     */
    public static boolean checkoutCreditable(Map<String, Object> body,
            long expectedPesewas, String reference) {
        if (body == null) return false;
        if (!"succeeded".equalsIgnoreCase(statusOf(body))) return false;
        var ref = str(body, "reference");
        if (ref != null && reference != null && !reference.equals(ref)) return false;
        var currency = str(body, "currency");
        if (currency != null && !"GHS".equalsIgnoreCase(currency)) return false;
        var merchant = decimal(body, "merchant_amount");
        if (merchant == null) return false;
        if (merchant.compareTo(BigDecimal.valueOf(expectedPesewas)) == 0) return true;
        var amountMinor = decimal(body, "amount_minor");
        return merchant.movePointRight(2)
                        .compareTo(BigDecimal.valueOf(expectedPesewas)) == 0
                && amountMinor != null
                && amountMinor.compareTo(BigDecimal.valueOf(expectedPesewas)) >= 0;
    }

    /** HMAC-SHA256 hex of "t.rawBody" — X-KevPay-Signature v1. */
    public static String signatureHex(String timestamp, String rawBody,
            String webhookSecret) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(
                    webhookSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(
                    (timestamp + "." + rawBody).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Could not compute signature", e);
        }
    }

    /**
     * Constant-time X-KevPay-Signature check (t=..,v1=hex), rejecting
     * timestamps more than 300 seconds from now (replay window).
     */
    public static boolean signatureValid(String rawBody, String webhookSecret,
            String header, long nowSeconds) {
        if (rawBody == null || webhookSecret == null || webhookSecret.isBlank()
                || header == null || header.isBlank()) return false;
        String t = null, v1 = null;
        for (var part : header.split(",")) {
            var kv = part.trim().split("=", 2);
            if (kv.length != 2) continue;
            if (kv[0].trim().equals("t")) t = kv[1].trim();
            if (kv[0].trim().equals("v1")) v1 = kv[1].trim();
        }
        if (t == null || v1 == null || v1.isBlank()) return false;
        long ts;
        try {
            ts = Long.parseLong(t);
        } catch (NumberFormatException e) {
            return false;
        }
        if (Math.abs(nowSeconds - ts) > 300) return false;
        var expected = signatureHex(t, rawBody, webhookSecret);
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                v1.toLowerCase().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * One kevPay call against the saved API host. Merchant calls
     * pass the secret key (Bearer); checkout calls pass null and
     * authenticate by the ?cs= client secret in the path. Mutating
     * calls carry the caller's Idempotency-Key. HTTP statuses
     * return for the caller (provider error verbatim);
     * network/timeout failures throw a plain 502 — the caller
     * treats that as unknown, never a blind re-charge.
     */
    public CallResult call(HttpMethod method, String apiUrl, String path,
            Map<String, Object> body, String secretKey, String idempotencyKey,
            String tag) {
        long t0 = System.nanoTime();
        try {
            var spec = client().method(method)
                    .uri(apiUrl + path)
                    .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE);
            if (secretKey != null && !secretKey.isBlank())
                spec = spec.header(HttpHeaders.AUTHORIZATION,
                        "Bearer " + secretKey.trim());
            if (idempotencyKey != null && !idempotencyKey.isBlank())
                spec = spec.header("Idempotency-Key", idempotencyKey);
            WebClient.RequestHeadersSpec<?> request = body == null
                    ? spec
                    : spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body);
            var result = request.exchangeToMono(response ->
                    response.bodyToMono(String.class).defaultIfEmpty("")
                            .map(raw -> new CallResult(response.statusCode().value(),
                                    parseQuiet(raw), raw)))
                    .timeout("status".equals(tag) ? STATUS_TIMEOUT : TIMEOUT)
                    .block();
            if (result == null) throw ApiException.internal("Deposits are currently unavailable");
            // Path may carry ?cs= — log the route only, never the secret.
            var route = path.contains("?") ? path.substring(0, path.indexOf('?')) : path;
            log.info("[7UP-KP][{}] {} {} -> HTTP {} in {}ms key={}", tag, method, route,
                    result.status(), (System.nanoTime() - t0) / 1_000_000,
                    idempotencyKey == null ? "-" : keySuffix(idempotencyKey));
            return result;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            var reason = upstreamReason(e);
            log.error("[7UP-KP][{}] call failed after {}ms: {}", tag,
                    (System.nanoTime() - t0) / 1_000_000, reason);
            throw new ApiException(reason, HttpStatus.BAD_GATEWAY);
        }
    }

    private String upstreamReason(Throwable e) {
        Throwable t = e;
        while (t != null) {
            if (t instanceof java.net.UnknownHostException)
                return "Could not reach the payment service";
            if (t instanceof ConnectException)
                return "Could not reach the payment service";
            if (t instanceof SocketTimeoutException || t instanceof TimeoutException)
                return "Payment service did not answer in time";
            if (t instanceof SSLException)
                return "Could not reach the payment service";
            t = t.getCause();
        }
        return "Deposits are currently unavailable";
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

    // ─── Response field helpers ────────────────────────────────────────

    @SuppressWarnings("unchecked")
    public static Map<String, Object> nested(Map<String, Object> body, String... keys) {
        if (body == null) return null;
        for (var key : keys) {
            var v = body.get(key);
            if (v instanceof Map<?, ?> map) return (Map<String, Object>) map;
        }
        return null;
    }

    /** First present value, searching body then data. */
    public static Object field(Map<String, Object> body, String... names) {
        if (body == null) return null;
        for (var name : names) {
            var v = body.get(name);
            if (v != null && !v.toString().isBlank()) return v;
        }
        var nest = nested(body, "data");
        if (nest != null) {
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

    /** Numeric field as BigDecimal (pesewas ints, or GH₵ decimals), or null. */
    public static BigDecimal decimal(Map<String, Object> body, String... names) {
        var v = field(body, names);
        if (v == null) return null;
        try {
            return new BigDecimal(v.toString().replace(",", "").trim());
        } catch (Exception e) {
            return null;
        }
    }

    /** Intent status, parsed defensively: status, else state. */
    public static String statusOf(Map<String, Object> body) {
        var s = str(body, "status", "state");
        return s == null ? null : s.trim().toLowerCase();
    }

    /** next_action.type, or next_action itself when it is a string. */
    public static String nextActionType(Map<String, Object> body) {
        if (body == null) return null;
        var na = field(body, "next_action");
        if (na == null) return null;
        if (na instanceof Map<?, ?> map) {
            var type = map.get("type");
            return type == null ? null : type.toString().trim().toLowerCase();
        }
        return na.toString().trim().toLowerCase();
    }

    /** Provider error message verbatim ({error:{code,message}}). */
    public static String errorMessage(Map<String, Object> body) {
        var error = nested(body, "error");
        if (error != null) {
            var m = str(error, "message");
            if (m != null && !m.isBlank()) return m;
        }
        return str(body, "message");
    }

    /**
     * v293: the provider is still processing an earlier request with
     * this Idempotency-Key ("A request with this Idempotency-Key is
     * still being processed. Retry shortly."). Not a payment failure:
     * the doc says the same key + same body returns the stored
     * response, so the caller waits and replays once, same key+body.
     */
    public static boolean stillProcessing(CallResult res) {
        if (res == null) return false;
        var code = errorCode(res.body());
        var message = errorMessage(res.body());
        var hay = ((code == null ? "" : code) + " "
                + (message == null ? "" : message)).toLowerCase();
        return hay.contains("still being processed")
                || hay.contains("still processing")
                || hay.contains("idempotency_in_progress")
                || hay.contains("request_in_progress")
                || (hay.contains("idempotency") && hay.contains("process"));
    }

    /** Masked key for logs: suffix only, never the full key. */
    public static String keySuffix(String key) {
        return key == null || key.length() < 4 ? "\u2026????"
                : "\u2026" + key.substring(key.length() - 4);
    }

    /** Provider error code verbatim ({error:{code,...}}). */
    public static String errorCode(Map<String, Object> body) {
        var error = nested(body, "error");
        if (error != null) {
            var c = str(error, "code");
            if (c != null && !c.isBlank()) return c;
        }
        return str(body, "code", "error_code");
    }
}
