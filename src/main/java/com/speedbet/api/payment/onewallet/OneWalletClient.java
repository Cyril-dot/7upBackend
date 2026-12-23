package com.speedbet.api.payment.onewallet;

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

import javax.net.ssl.SSLException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;

/**
 * One Wallet HTTP client (v279) — implemented literally from the
 * One Wallet API guide Chuks pasted 23 Dec 2026:
 * base https://www.onenwallet.com/v1, Authorization: Bearer
 * ok_test_.../ok_live_... (secret key, server-only), amounts are
 * integer minor units (pesewas/kobo), Idempotency-Key UUID on
 * POST /v1/payment_intents, errors are
 * {error:{code,message}} — branch on code, show message verbatim.
 * Webhooks are Ed25519-signed: header x-onewallet-signature
 * "kid=wk_...,v1=<base64url>", signed bytes
 * "<timestamp>.<event id>.<raw body>", public keys from
 * https://www.onenwallet.com/.well-known/onewallet-webhook-keys.json
 * (cached, verified by kid, refetched once on an unknown kid).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OneWalletClient {

    public static final String BASE_URL = "https://www.onenwallet.com/v1";
    public static final String WEBHOOK_KEYS_URL =
            "https://www.onenwallet.com/.well-known/onewallet-webhook-keys.json";
    public static final String RETURN_URL = "https://7up-six.vercel.app/#/wallet";
    public static final String WEBHOOK_URL =
            "https://sevenupbackend-v59c.onrender.com/api/webhooks/onewallet";

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    /** X.509 SubjectPublicKeyInfo prefix for a raw Ed25519 key. */
    private static final byte[] ED25519_X509_PREFIX = {
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00 };

    private final ObjectMapper objectMapper;

    /** kid -> raw 32-byte Ed25519 public key, from the well-known doc. */
    private final Map<String, byte[]> webhookKeys = new ConcurrentHashMap<>();

    public record CallResult(int status, Map<String, Object> body, String rawBody) {}

    private WebClient client() {
        var http = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, CONNECT_TIMEOUT_MS);
        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(http))
                .build();
    }

    /** test | live from the ok_test_ / ok_live_ prefix, else null. */
    public static String modeForSecret(String secretKey) {
        if (secretKey == null) return null;
        var v = secretKey.trim();
        if (v.startsWith("ok_test_") && v.length() > 8) return "test";
        if (v.startsWith("ok_live_") && v.length() > 8) return "live";
        return null;
    }

    /** Major amount -> integer minor units (pesewas/kobo). */
    public static long toMinor(BigDecimal major) {
        return major.movePointRight(2).setScale(0, RoundingMode.UNNECESSARY).longValueExact();
    }

    /** Integer minor units -> major amount with 2dp. */
    public static BigDecimal fromMinor(long minor) {
        return BigDecimal.valueOf(minor).movePointLeft(2).setScale(2, RoundingMode.UNNECESSARY);
    }

    /**
     * One One Wallet call. idempotencyKey (nullable) is sent as the
     * Idempotency-Key header — required by the guide on create
     * intent. HTTP statuses return for the caller
     * (error code/message verbatim); network/timeout failures throw
     * a plain 502 — the caller treats that as unknown, never a
     * blind re-charge.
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
            log.info("[7UP-OW][{}] {} {} -> HTTP {}", tag, method, path, result.status());
            return result;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            var reason = upstreamReason(e);
            log.error("[7UP-OW][{}] call failed: {}", tag, reason, e);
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

    /** Integer minor-unit field, or null when absent/unparseable. */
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

    /** Boolean field (true/false, "true"/"false", 1/0), or null. */
    public static Boolean bool(Map<String, Object> body, String... names) {
        var v = field(body, names);
        if (v == null) return null;
        if (v instanceof Boolean b) return b;
        var s = v.toString().trim().toLowerCase();
        if (s.equals("true") || s.equals("1")) return Boolean.TRUE;
        if (s.equals("false") || s.equals("0")) return Boolean.FALSE;
        return null;
    }

    /** next_action object, top-level or nested under data. */
    public static Map<String, Object> nextAction(Map<String, Object> body) {
        var next = nested(body, "next_action");
        if (next != null) return next;
        var data = nested(body, "data");
        return data == null ? null : nested(data, "next_action");
    }

    /**
     * v281 direct embed: intent-scoped client secret for
     * OneWallet.confirm in the browser —
     * next_action.client_secret, else top-level client_secret.
     * Scoped to this intent only; callers must never log it.
     */
    public static String clientSecret(Map<String, Object> body) {
        var next = nextAction(body);
        if (next != null) {
            var v = str(next, "client_secret", "clientSecret");
            if (v != null && !v.isBlank()) return v;
        }
        return str(body, "client_secret", "clientSecret");
    }

    /**
     * v281: prompt_sent / auto_prompt, top-level or inside
     * next_action (guide §8: instant accounts prompt_sent:true,
     * next-day accounts auto_prompt:true + embedded next_action).
     */
    public static Boolean promptFlag(Map<String, Object> body, String name) {
        var v = bool(body, name);
        if (v != null) return v;
        var next = nextAction(body);
        return next == null ? null : bool(next, name);
    }

    /** The guide error object {error:{code,message,...}}, or null. */
    public static Map<String, Object> errorOf(Map<String, Object> body) {
        return nested(body, "error");
    }

    public static String errorCode(Map<String, Object> body) {
        var err = errorOf(body);
        return err == null ? null : str(err, "code");
    }

    /** Provider error message verbatim (guide: show it as-is). */
    public static String errorMessage(Map<String, Object> body) {
        var err = errorOf(body);
        if (err != null) {
            var msg = str(err, "message");
            if (msg != null && !msg.isBlank()) return msg;
        }
        var msg = str(body, "message");
        if (msg != null && !msg.isBlank()) return msg;
        // Re-queried failed intent carries failure_reason (guide §10).
        return str(body, "failure_reason", "failureReason");
    }

    /** Extra guide error field (retry_after_seconds, next_opens_at...). */
    public static Object errorField(Map<String, Object> body, String name) {
        var err = errorOf(body);
        if (err != null && err.get(name) != null) return err.get(name);
        return field(body, name);
    }

    /** 233... 12 digits from any Ghana input shape, or null. */
    public static String ghana233(String raw) {
        if (raw == null) return null;
        var digits = raw.replaceAll("\\D", "");
        if (digits.startsWith("233") && digits.length() == 12) return digits;
        if (digits.startsWith("0") && digits.length() == 10) return "233" + digits.substring(1);
        if (digits.length() == 9) return "233" + digits;
        return null;
    }

    // ─── Webhook Ed25519 verification (guide-literal) ──────────────────

    /** Parsed x-onewallet-signature header: kid=wk_...,v1=<base64url>. */
    public record SignatureHeader(String kid, String v1) {}

    public static SignatureHeader parseSignatureHeader(String header) {
        if (header == null || header.isBlank()) return null;
        String kid = null, v1 = null;
        for (var part : header.split(",")) {
            var kv = part.trim().split("=", 2);
            if (kv.length != 2) continue;
            if (kv[0].trim().equals("kid")) kid = kv[1].trim();
            if (kv[0].trim().equals("v1")) v1 = kv[1].trim();
        }
        return (kid == null || v1 == null) ? null : new SignatureHeader(kid, v1);
    }

    /** Ed25519 verify over "<timestamp>.<event id>.<raw body>". */
    public static boolean ed25519Valid(byte[] rawPublicKey, String timestamp,
                                       String eventId, String rawBody, String v1Base64Url) {
        try {
            if (rawPublicKey == null || rawPublicKey.length != 32
                    || timestamp == null || eventId == null
                    || rawBody == null || v1Base64Url == null) return false;
            var x509 = new byte[ED25519_X509_PREFIX.length + 32];
            System.arraycopy(ED25519_X509_PREFIX, 0, x509, 0, ED25519_X509_PREFIX.length);
            System.arraycopy(rawPublicKey, 0, x509, ED25519_X509_PREFIX.length, 32);
            PublicKey key = KeyFactory.getInstance("Ed25519")
                    .generatePublic(new X509EncodedKeySpec(x509));
            var sig = Signature.getInstance("Ed25519");
            sig.initVerify(key);
            sig.update((timestamp + "." + eventId + "." + rawBody)
                    .getBytes(StandardCharsets.UTF_8));
            return sig.verify(Base64.getUrlDecoder().decode(v1Base64Url));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Full webhook signature check: parse the header, resolve the
     * kid from the cached well-known keys (refetch once on an
     * unknown kid), then Ed25519-verify. Any failure is false —
     * the caller rejects before processing anything.
     */
    public boolean webhookSignatureValid(String signatureHeader, String timestamp,
                                         String eventId, String rawBody) {
        var parsed = parseSignatureHeader(signatureHeader);
        if (parsed == null) return false;
        var key = webhookKey(parsed.kid());
        if (key == null) {
            refreshWebhookKeys();
            key = webhookKey(parsed.kid());
        }
        return ed25519Valid(key, timestamp, eventId, rawBody, parsed.v1());
    }

    /** Cached raw key for a kid, or null. Test hook: seedWebhookKey. */
    public byte[] webhookKey(String kid) {
        return kid == null ? null : webhookKeys.get(kid);
    }

    /** Seeds the key cache (tests; production fills via refresh). */
    public void seedWebhookKey(String kid, byte[] rawPublicKey) {
        if (kid != null && rawPublicKey != null) webhookKeys.put(kid, rawPublicKey);
    }

    /**
     * Fetches the well-known webhook keys document and caches every
     * kid. Guide §12 shape: {keys:[{kid, algorithm:"ed25519",
     * public_key:"-----BEGIN PUBLIC KEY-----..."}]} — retired keys
     * stay published during rotation, so every listed key is cached
     * and matched by kid. JWK x / plain-map shapes also read.
     */
    public void refreshWebhookKeys() {
        try {
            var raw = client().get().uri(WEBHOOK_KEYS_URL)
                    .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
                    .retrieve().bodyToMono(String.class)
                    .timeout(TIMEOUT).block();
            var found = parseWebhookKeys(parseQuiet(raw));
            if (!found.isEmpty()) {
                webhookKeys.putAll(found);
                log.info("[7UP-OW][webhook] cached {} webhook key(s)", found.size());
            }
        } catch (Exception e) {
            log.warn("[7UP-OW][webhook] could not fetch webhook keys: {}", e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, byte[]> parseWebhookKeys(Map<String, Object> doc) {
        var out = new LinkedHashMap<String, byte[]>();
        if (doc == null) return out;
        var keys = doc.get("keys");
        if (keys instanceof List<?> list) {
            for (var item : list) {
                if (!(item instanceof Map<?, ?> map)) continue;
                var m = (Map<String, Object>) map;
                var kid = str(m, "kid", "id");
                var x = str(m, "x", "public_key", "publicKey", "key");
                var raw = decodeRawKey(x);
                if (kid != null && raw != null) out.put(kid, raw);
            }
        }
        for (var e : doc.entrySet()) {
            if (e.getValue() instanceof String s) {
                var raw = decodeRawKey(s);
                if (raw != null) out.put(e.getKey(), raw);
            } else if (e.getValue() instanceof Map<?, ?> map) {
                var m = (Map<String, Object>) map;
                var raw = decodeRawKey(str(m, "x", "public_key", "publicKey", "key"));
                if (raw != null) out.put(e.getKey(), raw);
            }
        }
        return out;
    }

    private static byte[] decodeRawKey(String v) {
        if (v == null || v.isBlank()) return null;
        // Guide §12: public_key is a PEM ("-----BEGIN PUBLIC KEY-----"
        // SPKI). Strip armour/whitespace, decode, and take the raw
        // 32-byte Ed25519 key (last 32 bytes of the 44-byte SPKI).
        var cleaned = v.replaceAll("-----[^-]+-----", "")
                .replaceAll("\\s", "").trim();
        for (var decoder : new Base64.Decoder[]{
                Base64.getUrlDecoder(), Base64.getDecoder()}) {
            try {
                var raw = decoder.decode(cleaned);
                if (raw.length == 32) return raw;
                if (raw.length > 32) {
                    var tail = new byte[32];
                    System.arraycopy(raw, raw.length - 32, tail, 0, 32);
                    return tail;
                }
            } catch (Exception ignored) {
                // try the next decoder
            }
        }
        return null;
    }
}
