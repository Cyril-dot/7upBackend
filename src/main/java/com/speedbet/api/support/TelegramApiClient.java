package com.speedbet.api.support;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * v251: thin client over the Telegram Bot API.
 *
 * Base URL is https://api.telegram.org/bot&lt;token&gt;/ — the token is
 * supplied per call (decrypted from the SA's setting) and is NEVER logged
 * or included in any exception message. Only the fields the service needs
 * are mapped out of Telegram's responses; Telegram-side failures surface
 * as TelegramApiException with a plain, token-free message.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TelegramApiClient {

    private static final String BASE = "https://api.telegram.org/bot";

    private final RestTemplate restTemplate;

    /** Thrown for any Telegram API / transport failure. Message never contains a token. */
    public static class TelegramApiException extends RuntimeException {
        public TelegramApiException(String message) { super(message); }
    }

    /** Minimal bot identity from getMe. */
    public record BotInfo(long id, String username, String firstName) {}

    /** Minimal incoming update: only the message fields the webhook needs. */
    public record IncomingMessage(long chatId, long fromId, String fromFirstName, String text) {}

    private String url(String token, String method) {
        return BASE + token + "/" + method;
    }

    /** GET getMe — validates a bot token and returns the bot's identity. */
    public BotInfo getMe(String token) {
        Map<String, Object> res = call(token, "getMe", Map.of());
        Map<String, Object> result = resultOf(res, "getMe");
        Object username = result.get("username");
        if (username == null || username.toString().isBlank()) {
            throw new TelegramApiException("Telegram getMe returned no bot username.");
        }
        Object id = result.get("id");
        long botId = id instanceof Number n ? n.longValue() : -1L;
        Object firstName = result.get("first_name");
        return new BotInfo(botId, username.toString(),
                firstName == null ? null : firstName.toString());
    }

    /**
     * POST sendMessage — returns Telegram's message_id, or null when the
     * response carries none. Plain text only; no parse mode (player text
     * must never be interpreted as markup).
     */
    public Long sendMessage(String token, long chatId, String text) {
        Map<String, Object> body = new HashMap<>();
        body.put("chat_id", chatId);
        body.put("text", text);
        Map<String, Object> res = call(token, "sendMessage", body);
        Map<String, Object> result = resultOf(res, "sendMessage");
        Object messageId = result.get("message_id");
        return messageId instanceof Number n ? n.longValue() : null;
    }

    /** POST setWebhook — points Telegram at this SA's webhook with a secret token. */
    public void setWebhook(String token, String webhookUrl, String secretToken) {
        Map<String, Object> body = new HashMap<>();
        body.put("url", webhookUrl);
        body.put("secret_token", secretToken);
        body.put("allowed_updates", List.of("message"));
        call(token, "setWebhook", body);
    }

    /** POST deleteWebhook — also drops pending updates so a removed bot stops receiving. */
    public void deleteWebhook(String token) {
        Map<String, Object> body = new HashMap<>();
        body.put("drop_pending_updates", true);
        call(token, "deleteWebhook", body);
    }

    /**
     * GET getUpdates — pending updates, oldest first. Only message updates
     * with text are returned (chat id, sender id/first name, text).
     * Called WITHOUT an offset on purpose: the SA's /start is only consumed
     * when the webhook is live, so a pre-connect /start is still findable.
     */
    public List<IncomingMessage> getUpdates(String token) {
        Map<String, Object> res;
        try {
            res = restTemplate.exchange(url(token, "getUpdates"),
                    HttpMethod.GET, null,
                    new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        } catch (RestClientException e) {
            throw new TelegramApiException("Telegram getUpdates failed: " + safeReason(e));
        }
        if (res == null || !Boolean.TRUE.equals(res.get("ok"))) {
            throw new TelegramApiException("Telegram getUpdates was not ok.");
        }
        List<IncomingMessage> out = new ArrayList<>();
        Object result = res.get("result");
        if (!(result instanceof List<?> updates)) return out;
        for (Object u : updates) {
            if (!(u instanceof Map<?, ?> update)) continue;
            Object message = update.get("message");
            if (!(message instanceof Map<?, ?> msg)) continue;
            Map<?, ?> chat = asMap(msg.get("chat"));
            Map<?, ?> from = asMap(msg.get("from"));
            if (chat == null || from == null) continue;
            Object chatId = chat.get("id");
            Object fromId = from.get("id");
            if (!(chatId instanceof Number) || !(fromId instanceof Number)) continue;
            Object text = msg.get("text");
            Object firstName = from.get("first_name");
            out.add(new IncomingMessage(
                    ((Number) chatId).longValue(),
                    ((Number) fromId).longValue(),
                    firstName == null ? null : firstName.toString(),
                    text == null ? null : text.toString()));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> call(String token, String method, Map<String, Object> body) {
        try {
            Map<String, Object> res = restTemplate.postForObject(
                    url(token, method), new HttpEntity<>(body), Map.class);
            if (res == null) throw new TelegramApiException("Telegram " + method + " returned an empty response.");
            if (!Boolean.TRUE.equals(res.get("ok"))) {
                // Telegram error payload: {ok:false, error_code, description}.
                // description is safe to surface; the request itself (with the
                // token in the URL) is never logged or included.
                Object description = res.get("description");
                throw new TelegramApiException("Telegram " + method + " failed"
                        + (description == null ? "." : ": " + description));
            }
            return res;
        } catch (TelegramApiException e) {
            throw e;
        } catch (RestClientException e) {
            throw new TelegramApiException("Telegram " + method + " failed: " + safeReason(e));
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> resultOf(Map<String, Object> res, String method) {
        Object result = res.get("result");
        if (!(result instanceof Map)) {
            throw new TelegramApiException("Telegram " + method + " returned no result.");
        }
        return (Map<String, Object>) result;
    }

    private static Map<?, ?> asMap(Object o) {
        return o instanceof Map<?, ?> m ? m : null;
    }

    /**
     * Short, token-free reason for a transport failure. The raw exception
     * message is NEVER used: RestClientException messages can embed the
     * request URL, and the URL embeds the bot token. Only the exception
     * type (and, for HTTP errors, the status code) is safe to surface.
     */
    private static String safeReason(RestClientException e) {
        if (e instanceof org.springframework.web.client.HttpStatusCodeException http) {
            return http.getClass().getSimpleName() + " (" + http.getStatusCode() + ")";
        }
        return e.getClass().getSimpleName();
    }
}
