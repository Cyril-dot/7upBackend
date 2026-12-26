package com.speedbet.api.payment.zentpay;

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
 * ZentPay HTTP client (v284) — Ghana MoMo direct push, from the
 * provider docs: base https://www.zentpay.dev, auth
 * "Authorization: Bearer sk_test_/sk_live_" (x-api-key also
 * accepted; Bearer is used here), Idempotency-Key (UUID) on
 * writes. Amounts are GHS decimal numbers (>0, 2dp — NOT pesewas).
 * Direct charge POST /v1/charges/charge {amount, email, phone,
 * network MTN|TELECEL|AT, reference} -> {status:true, data:{
 * reference, status PENDING, amount, provider, ussd_fallback,
 * next_action:{type await_prompt|otp}, requires_otp}}. OTP:
 * POST /v1/charges/:reference/verify-otp {otp} -> requires_otp
 * false, await_prompt. Verify GET /v1/charges/verify/:reference
 * -> data{reference, status SUCCESS|FAILED|PENDING, amount, fee,
 * net_amount}. Webhook x-zentpay-signature = HMAC-SHA256 hex of
 * the raw body with the webhook signing secret; events
 * charge.success / charge.failed (payload shape not fully
 * documented — parsed defensively, always re-verified before
 * credit). Errors {status:false, message} verbatim. Health
 * GET /health is unauthenticated. No hosted checkout, no inline
 * SDK — direct push only. Secrets are never logged.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ZentPayClient {

    public static final String BASE_URL = "https://www.zentpay.dev";
    public static final String WEBHOOK_URL =
            "https://sevenupbackend-v59c.onrender.com/api/webhooks/zentpay";

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

    private final ObjectMapper objectMapper;

    public record CallResult(int status, Map<String, Object> body, String rawBody) {}

    private WebClient client() {
        var http = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, CONNECT_TIMEOUT_MS);
        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(http))
                .build();
    }

    /** MTN|TELECEL|AIRTELTIGO -> MTN|TELECEL|AT (documented codes), else null. */
    public static String networkCode(String network) {
        if (network == null) return null;
        return switch (network.trim().toUpperCase()) {
            case "MTN" -> "MTN";
            case "TELECEL" -> "TELECEL";
            case "AIRTELTIGO", "AT" -> "AT";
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

    /**
     * The documented direct-charge body. Amount stays a GHS decimal
     * number at exactly 2dp (e.g. 100.00) — never pesewas, never a
     * string.
     */
    public static Map<String, Object> chargeBody(BigDecimal amount, String email,
            String phone0, String network, String reference) {
        var body = new LinkedHashMap<String, Object>();
        body.put("amount", amount.setScale(2, RoundingMode.UNNECESSARY));
        body.put("email", email);
        body.put("phone", phone0);
        body.put("network", networkCode(network));
        body.put("reference", reference);
        return body;
    }

    /**
     * Credit rule for a verify response: data.status SUCCESS AND
     * the effective provider reference (ZentPay's own
     * data.reference captured at charge time, v286 — our DEP_
     * reference only when none was captured) AND the exact
     * decimal amount. Currency is not in the documented verify
     * shape; when present it must be GHS. Anything else never
     * credits.
     */
    public static boolean verifyCreditable(Map<String, Object> body,
            BigDecimal expected, String reference) {
        var data = nested(body, "data");
        if (data == null || expected == null) return false;
        if (!"SUCCESS".equalsIgnoreCase(str(data, "status"))) return false;
        if (reference == null || !reference.equals(str(data, "reference"))) return false;
        var currency = str(data, "currency");
        if (currency != null && !"GHS".equalsIgnoreCase(currency)) return false;
        var amount = decimal(data, "amount");
        return amount != null && amount.compareTo(expected) == 0;
    }

    /** HMAC-SHA256 hex of the raw body — x-zentpay-signature. */
    public static String signatureHex(String rawBody, String webhookSecret) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(
                    webhookSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(
                    mac.doFinal(rawBody.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Could not compute signature", e);
        }
    }

    /** Constant-time x-zentpay-signature check (signing secret). */
    public static boolean signatureValid(String rawBody, String webhookSecret,
            String header) {
        if (rawBody == null || webhookSecret == null || webhookSecret.isBlank()
                || header == null || header.isBlank()) return false;
        var expected = signatureHex(rawBody, webhookSecret);
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                header.trim().toLowerCase().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * One authenticated ZentPay call. Writes carry the caller's
     * Idempotency-Key (UUID, stored per attempt). HTTP statuses
     * return for the caller (provider message verbatim);
     * network/timeout failures throw a plain 502 — the caller
     * treats that as unknown, never a blind re-charge.
     */
    public CallResult call(HttpMethod method, String path, Map<String, Object> body,
                           String secretKey, String idempotencyKey, String tag) {
        try {
            var spec = client().method(method)
                    .uri(BASE_URL + path)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + secretKey.trim())
                    .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE);
            if (idempotencyKey != null && !idempotencyKey.isBlank())
                spec = spec.header("Idempotency-Key", idempotencyKey);
            WebClient.RequestHeadersSpec<?> request = body == null
                    ? spec
                    : spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body);
            var result = request.exchangeToMono(response ->
                    response.bodyToMono(String.class).defaultIfEmpty("")
                            .map(raw -> new CallResult(response.statusCode().value(),
                                    parseQuiet(raw), raw)))
                    .timeout(TIMEOUT)
                    .block();
            if (result == null) throw ApiException.internal("Deposits are currently unavailable");
            log.info("[7UP-ZP][{}] {} {} -> HTTP {}", tag, method, path, result.status());
            return result;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            var reason = upstreamReason(e);
            log.error("[7UP-ZP][{}] call failed: {}", tag, reason, e);
            throw new ApiException(reason, HttpStatus.BAD_GATEWAY);
        }
    }

    /**
     * Unauthenticated GET /health probe for Test connection. The
     * docs have no key-check endpoint, so this proves reachability
     * only — key validity is proven on the first charge.
     */
    public CallResult health() {
        try {
            var result = client().method(HttpMethod.GET)
                    .uri(BASE_URL + "/health")
                    .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
                    .exchangeToMono(response ->
                            response.bodyToMono(String.class).defaultIfEmpty("")
                                    .map(raw -> new CallResult(
                                            response.statusCode().value(),
                                            parseQuiet(raw), raw)))
                    .timeout(TIMEOUT)
                    .block();
            if (result == null) throw ApiException.internal("Deposits are currently unavailable");
            log.info("[7UP-ZP][health] GET /health -> HTTP {}", result.status());
            return result;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            var reason = upstreamReason(e);
            log.error("[7UP-ZP][health] call failed: {}", reason, e);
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

    /** Decimal GHS field (amount/fee/net_amount), or null. */
    public static BigDecimal decimal(Map<String, Object> body, String... names) {
        var v = field(body, names);
        if (v == null) return null;
        try {
            return new BigDecimal(v.toString().replace(",", "").trim());
        } catch (Exception e) {
            return null;
        }
    }

    /** Boolean field (requires_otp), searching body then data. */
    public static Boolean bool(Map<String, Object> body, String... names) {
        var v = field(body, names);
        if (v == null) return null;
        if (v instanceof Boolean b) return b;
        var s = v.toString().trim().toLowerCase();
        if (s.equals("true")) return Boolean.TRUE;
        if (s.equals("false")) return Boolean.FALSE;
        return null;
    }

    /** Top-level status flag: false means the call was rejected. */
    public static boolean callRejected(Map<String, Object> body) {
        return body != null && Boolean.FALSE.equals(body.get("status"));
    }

    /** Provider message verbatim ({status:false, message}). */
    public static String providerMessage(Map<String, Object> body) {
        return str(body, "message", "error");
    }

    /** Provider error code when present (code, top-level or in data). */
    public static String errorCode(Map<String, Object> body) {
        return str(body, "code", "error_code");
    }

    /** next_action.type (await_prompt | otp), data or top level. */
    public static String nextActionType(Map<String, Object> body) {
        var data = nested(body, "data");
        var na = data == null ? null : nested(data, "next_action");
        if (na == null) na = nested(body, "next_action");
        return na == null ? null : str(na, "type");
    }

    /** True when the charge wants an OTP next (either signal). */
    public static boolean requiresOtp(Map<String, Object> body) {
        if (Boolean.TRUE.equals(bool(body, "requires_otp"))) return true;
        var type = nextActionType(body);
        return type != null && type.trim().equalsIgnoreCase("otp");
    }

    /** USSD fallback string when the provider sends one. */
    public static String ussdFallback(Map<String, Object> body) {
        return str(body, "ussd_fallback", "ussdFallback");
    }
}
