package com.speedbet.api.payment.paystack;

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
 * Paystack HTTP client (v283) — Ghana MoMo direct push, from the
 * official docs (paystack.com/docs/payments/payment-channels +
 * /payments/webhooks, verified 25 Dec 2026):
 * POST https://api.paystack.co/charge, Bearer secret key, body
 * {email, amount (pesewas), currency GHS,
 * mobile_money:{phone 0XXXXXXXXX, provider mtn|vod|atl}, reference}.
 * data.status: pay_offline (prompt sent, show display_text,
 * complete within 180s), send_otp (POST /charge/submit_otp
 * {otp, reference}), pending/ongoing, success, failed.
 * Verify GET /transaction/verify/:reference.
 * Webhook charge.success: x-paystack-signature = HMAC-SHA512 hex of
 * the raw body with the secret key; newer Paystack-Signature
 * "t=...,v1=whk_id:hex" with the whsec_ signing secret over
 * "t.rawbody", 300s window. Both verified constant-time.
 * Test connection: GET /balance with the secret key.
 * Secrets are never logged.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaystackClient {

    public static final String BASE_URL = "https://api.paystack.co";
    public static final String WEBHOOK_URL =
            "https://sevenupbackend-v59c.onrender.com/api/webhooks/paystack";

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

    /** MTN|TELECEL|AIRTELTIGO -> mtn|vod|atl, else null. */
    public static String providerCode(String network) {
        if (network == null) return null;
        return switch (network.trim().toUpperCase()) {
            case "MTN" -> "mtn";
            case "TELECEL" -> "vod";
            case "AIRTELTIGO" -> "atl";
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

    /** Major amount -> pesewas. */
    public static long toPesewas(BigDecimal major) {
        return major.movePointRight(2).setScale(0, RoundingMode.UNNECESSARY).longValueExact();
    }

    /** Pesewas -> major amount with 2dp. */
    public static BigDecimal fromPesewas(long pesewas) {
        return BigDecimal.valueOf(pesewas).movePointLeft(2).setScale(2, RoundingMode.UNNECESSARY);
    }

    /**
     * The documented /charge body for a Ghana MoMo direct push.
     * Amount in pesewas; phone in 0XXXXXXXXX form.
     */
    public static Map<String, Object> chargeBody(String email, BigDecimal amount,
            String phone0, String network, String reference, String userId) {
        var body = new LinkedHashMap<String, Object>();
        body.put("email", email);
        body.put("amount", toPesewas(amount));
        body.put("currency", "GHS");
        var momo = new LinkedHashMap<String, Object>();
        momo.put("phone", phone0);
        momo.put("provider", providerCode(network));
        body.put("mobile_money", momo);
        body.put("reference", reference);
        if (userId != null) body.put("metadata", Map.of("userId", userId));
        return body;
    }

    /**
     * Credit rule for a /transaction/verify response: data.status
     * success AND our reference AND GHS AND the exact pesewas.
     * Anything else never credits.
     */
    public static boolean verifyCreditable(Map<String, Object> body,
            BigDecimal expected, String reference) {
        var data = nested(body, "data");
        if (data == null || expected == null) return false;
        if (!"success".equalsIgnoreCase(str(data, "status"))) return false;
        if (reference == null || !reference.equals(str(data, "reference"))) return false;
        if (!"GHS".equalsIgnoreCase(str(data, "currency"))) return false;
        var amount = minor(data, "amount");
        return amount != null && amount == toPesewas(expected);
    }

    /** HMAC-SHA512 hex of the raw body — x-paystack-signature. */
    public static String signatureHex(String rawBody, String secretKey) {
        try {
            var mac = Mac.getInstance("HmacSHA512");
            mac.init(new SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
            return HexFormat.of().formatHex(
                    mac.doFinal(rawBody.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Could not compute signature", e);
        }
    }

    /** Constant-time x-paystack-signature check (secret key). */
    public static boolean signatureValid(String rawBody, String secretKey, String header) {
        if (rawBody == null || secretKey == null || secretKey.isBlank()
                || header == null || header.isBlank()) return false;
        var expected = signatureHex(rawBody, secretKey);
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                header.trim().toLowerCase().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Constant-time Paystack-Signature check (newer scheme):
     * header "t=<epoch>,v1=<whk_id>:<hex>", signed bytes
     * "t.rawbody" with the whsec_ signing secret, 300s window.
     */
    public static boolean signingSecretValid(String rawBody, String webhookSecret,
            String header, long nowEpochSeconds) {
        if (rawBody == null || webhookSecret == null || webhookSecret.isBlank()
                || header == null || header.isBlank()) return false;
        String t = null, v1 = null;
        for (var part : header.split(",")) {
            var kv = part.trim().split("=", 2);
            if (kv.length != 2) continue;
            if (kv[0].trim().equals("t")) t = kv[1].trim();
            if (kv[0].trim().equals("v1")) v1 = kv[1].trim();
        }
        if (t == null || v1 == null) return false;
        long ts;
        try {
            ts = Long.parseLong(t);
        } catch (NumberFormatException e) {
            return false;
        }
        if (Math.abs(nowEpochSeconds - ts) > 300) return false;
        var hex = v1.contains(":") ? v1.substring(v1.lastIndexOf(':') + 1) : v1;
        var expected = signatureHex(t + "." + rawBody, webhookSecret);
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                hex.trim().toLowerCase().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * One Paystack call with the resolved secret key. HTTP statuses
     * return for the caller (provider message verbatim);
     * network/timeout failures throw a plain 502 — the caller treats
     * that as unknown, never a blind re-charge.
     */
    public CallResult call(HttpMethod method, String path, Map<String, Object> body,
                           String secretKey, String tag) {
        try {
            var spec = client().method(method)
                    .uri(BASE_URL + path)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + secretKey.trim())
                    .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE);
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
            log.info("[7UP-PS][{}] {} {} -> HTTP {}", tag, method, path, result.status());
            return result;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            var reason = upstreamReason(e);
            log.error("[7UP-PS][{}] call failed: {}", tag, reason, e);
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

    /** Integer pesewas field, or null when absent/unparseable. */
    public static Long minor(Map<String, Object> body, String... names) {
        var v = field(body, names);
        if (v == null) return null;
        try {
            return new BigDecimal(v.toString().replace(",", "").trim())
                    .setScale(0, RoundingMode.UNNECESSARY).longValueExact();
        } catch (Exception e) {
            return null;
        }
    }

    /** Top-level status flag: false means the call was rejected. */
    public static boolean callRejected(Map<String, Object> body) {
        return body != null && Boolean.FALSE.equals(body.get("status"));
    }

    /** Provider message verbatim (message, else gateway_response). */
    public static String providerMessage(Map<String, Object> body) {
        var msg = str(body, "message");
        if (msg != null && !msg.isBlank()) return msg;
        return str(body, "gateway_response");
    }

    /** Provider error code when present (code, top-level or in data). */
    public static String errorCode(Map<String, Object> body) {
        return str(body, "code", "error_code");
    }
}
