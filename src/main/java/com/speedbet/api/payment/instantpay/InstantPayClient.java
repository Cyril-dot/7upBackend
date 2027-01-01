package com.speedbet.api.payment.instantpay;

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
import org.springframework.web.util.UriUtils;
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

/**
 * InstantPay HTTP client (v295) — Ghana MoMo direct push, from the
 * provider docs exactly: base https://fastpay-pi.vercel.app/api,
 * auth "Authorization: Bearer ip_live_... / ip_test_...", amounts
 * are GH₵ decimals. Create POST /api/payments {amount, phone,
 * network MTN|Telecel|AirtelTigo, reference} with a fresh
 * Idempotency-Key per attempt -> status prompt_sent
 * (next_action.type await_prompt) or otp_required (submit_otp),
 * intentId + intentToken (server-side only), fee/net in the
 * response; 503 provider_not_configured is surfaced verbatim.
 * OTP POST /api/payments {intentId, intentToken, otp} (402
 * otp_invalid = re-enter). Status GET
 * /api/payments?intentId=&intentToken= — credit only on
 * succeeded; processing/unknown stays pending, never re-charged.
 * Webhook x-signature = hex HMAC-SHA256 of the raw body with the
 * signing secret; payment_intent.succeeded data{intent_id,
 * reference, merchant_amount (pesewas), amount (pesewas)}.
 * Test connection GET /api/settings (its flag does not prove the
 * key). No payout calls exist here — deposits only. Secrets, the
 * intentToken and OTP codes are never logged (the status path
 * carries the token, so paths with a query are never logged).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InstantPayClient {

    public static final String BASE_URL = "https://fastpay-pi.vercel.app/api";
    public static final String WEBHOOK_URL =
            "https://sevenupbackend-v59c.onrender.com/api/webhooks/instantpay";

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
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

    /** MTN|TELECEL|AIRTELTIGO -> documented MTN|Telecel|AirtelTigo. */
    public static String networkLabel(String network) {
        if (network == null) return null;
        return switch (network.trim().toUpperCase()) {
            case "MTN" -> "MTN";
            case "TELECEL" -> "Telecel";
            case "AIRTELTIGO", "AT" -> "AirtelTigo";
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

    /**
     * The documented create body — exactly {amount, phone, network,
     * reference}. Amount stays a GH₵ decimal at 2dp, never pesewas,
     * never a string.
     */
    public static Map<String, Object> paymentBody(BigDecimal amount, String phone0,
            String network, String reference) {
        var body = new LinkedHashMap<String, Object>();
        body.put("amount", amount.setScale(2, RoundingMode.UNNECESSARY));
        body.put("phone", phone0);
        body.put("network", networkLabel(network));
        body.put("reference", reference);
        return body;
    }

    /** The documented OTP body — exactly {intentId, intentToken, otp}. */
    public static Map<String, Object> otpBody(String intentId, String intentToken,
            String otp) {
        var body = new LinkedHashMap<String, Object>();
        body.put("intentId", intentId);
        body.put("intentToken", intentToken);
        body.put("otp", otp);
        return body;
    }

    /** Documented status path. Carries the intentToken — never log it. */
    public static String statusPath(String intentId, String intentToken) {
        // "+" is left bare by encodeQueryParam but form-decoders
        // read it as a space — force %2B so tokens survive.
        return "/payments?intentId="
                + UriUtils.encodeQueryParam(intentId, StandardCharsets.UTF_8)
                        .replace("+", "%2B")
                + "&intentToken="
                + UriUtils.encodeQueryParam(intentToken, StandardCharsets.UTF_8)
                        .replace("+", "%2B");
    }

    /** Provider status (prompt_sent|otp_required|processing|succeeded|…). */
    public static String statusOf(Map<String, Object> body) {
        var v = str(body, "status");
        return v == null ? null : v.trim().toLowerCase();
    }

    /** next_action.type (await_prompt | submit_otp), data or top level. */
    public static String nextActionType(Map<String, Object> body) {
        var data = nested(body, "data");
        var na = data == null ? null : nested(data, "next_action");
        if (na == null) na = nested(body, "next_action");
        var v = na == null ? null : str(na, "type");
        return v == null ? null : v.trim().toLowerCase();
    }

    /** True when the payment wants an OTP next (either signal). */
    public static boolean requiresOtp(Map<String, Object> body) {
        return "otp_required".equals(statusOf(body))
                || "submit_otp".equals(nextActionType(body));
    }

    /** True on a definitive provider failure status. */
    public static boolean failedStatus(Map<String, Object> body) {
        var s = statusOf(body);
        if (s == null) return false;
        return s.contains("fail") || s.contains("cancel")
                || s.contains("declin") || s.contains("expir")
                || s.contains("reject");
    }

    /**
     * Credit rule for a status/OTP response: status succeeded AND,
     * for every exact figure the provider sent, it matches — our
     * reference, the GH₵ amount, merchant_amount in pesewas. The
     * status query itself is addressed by intentId+intentToken, so
     * a succeeded answer is tied to this pending row; any figure
     * that disagrees never credits.
     */
    public static boolean creditable(Map<String, Object> body,
            BigDecimal expected, String reference) {
        if (body == null || expected == null) return false;
        if (!"succeeded".equals(statusOf(body))) return false;
        var ref = str(body, "reference");
        if (ref != null && !ref.equals(reference)) return false;
        var amount = decimal(body, "amount");
        if (amount != null && amount.compareTo(expected) != 0
                && amount.compareTo(expected.movePointRight(2)) != 0)
            return false;
        var merchant = decimal(body, "merchant_amount");
        if (merchant != null
                && merchant.compareTo(expected.movePointRight(2)) != 0
                && merchant.compareTo(expected) != 0)
            return false;
        return true;
    }

    /** HMAC-SHA256 hex of the raw body — x-signature. */
    public static String signatureHex(String rawBody, String signingSecret) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(
                    signingSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(
                    mac.doFinal(rawBody.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Could not compute signature", e);
        }
    }

    /** Constant-time x-signature check (signing secret). */
    public static boolean signatureValid(String rawBody, String signingSecret,
            String header) {
        if (rawBody == null || signingSecret == null || signingSecret.isBlank()
                || header == null || header.isBlank()) return false;
        var expected = signatureHex(rawBody, signingSecret);
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                header.trim().toLowerCase().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * One authenticated InstantPay call. Writes carry the caller's
     * Idempotency-Key (fresh per attempt). HTTP statuses return for
     * the caller (provider message verbatim, incl. 503
     * provider_not_configured and 402 otp_invalid);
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
            // Never log the path when it carries a query (intentToken).
            var safePath = path.contains("?") ? path.substring(0, path.indexOf('?')) : path;
            log.info("[7UP-IP][{}] {} {} -> HTTP {}", tag, method, safePath, result.status());
            return result;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            var reason = upstreamReason(e);
            log.error("[7UP-IP][{}] call failed: {}", tag, reason, e);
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

    /** Decimal field (amount/fee/net/merchant_amount), or null. */
    public static BigDecimal decimal(Map<String, Object> body, String... names) {
        var v = field(body, names);
        if (v == null) return null;
        try {
            return new BigDecimal(v.toString().replace(",", "").trim());
        } catch (Exception e) {
            return null;
        }
    }

    /** Provider message verbatim. */
    public static String providerMessage(Map<String, Object> body) {
        var v = str(body, "message");
        if (v != null) return v;
        var err = nested(body, "error");
        if (err != null) {
            v = str(err, "message");
            if (v != null) return v;
        }
        v = str(body, "error");
        return v;
    }

    /** Provider error code when present (code / errorCode / error.code). */
    public static String errorCode(Map<String, Object> body) {
        var v = str(body, "code", "errorCode", "error_code");
        if (v != null) return v;
        var err = nested(body, "error");
        return err == null ? null : str(err, "code");
    }
}
