package com.example.website.module.ai.application;

import com.example.website.common.BusinessException;
import com.example.website.module.ai.application.AiChatUpstreamClient.ChatAudioRequest;
import com.example.website.module.ai.application.AiChatUpstreamClient.ChatAudioResult;
import com.example.website.module.ai.application.AiChatUpstreamClient.ChatCompletionResult;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;

import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.example.website.module.ai.application.AiText.hasText;

@RequiredArgsConstructor
final class AiChatResponseParser {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<Map<String, Object>>() {};

    private final ObjectMapper objectMapper;

    ChatCompletionResult parseCompletion(String rawBody, int status, String model, ChatAudioRequest audioRequest) {
        if (!hasText(rawBody)) {
            throw new BusinessException(502, "Empty response from upstream AI API (status=" + status + ")");
        }

        Map<String, Object> raw = readJsonOrThrow(rawBody, status);
        throwIfUpstreamError(raw);
        if (status >= 400) {
            throw new BusinessException(502, "Upstream AI API returned " + status);
        }

        String content = extractAssistantContent(raw);
        ChatAudioResult audio = extractAssistantAudio(raw, audioRequest);
        if (!hasText(content)) {
            content = extractAssistantReasoningContent(raw);
        }
        if (!hasText(content) && audio == null) {
            throw new BusinessException(502, "Upstream returned no assistant content");
        }

        return new ChatCompletionResult(
                firstText(raw.get("model"), model),
                content == null ? "" : content,
                extractFinishReason(raw),
                extractUsageValue(raw, "prompt_tokens"),
                extractUsageValue(raw, "completion_tokens"),
                extractUsageValue(raw, "total_tokens"),
                audio
        );
    }

    ChatAudioResult parseSpeech(byte[] rawBytes, int status, String contentType, String normalizedFormat) {
        if (rawBytes == null || rawBytes.length == 0) {
            throw new BusinessException(502, "Empty response from upstream speech API (status=" + status + ")");
        }
        if (status >= 400 || isJsonContentType(contentType)) {
            String rawText = new String(rawBytes, java.nio.charset.StandardCharsets.UTF_8);
            Map<String, Object> raw = tryReadJson(rawText);
            if (raw != null) {
                throwIfUpstreamError(raw);
            }
            if (status >= 400) {
                throw new BusinessException(502, "Upstream speech API returned " + status);
            }
            throw new BusinessException(502, "Upstream speech API returned JSON instead of audio");
        }

        return new ChatAudioResult(
                null,
                Base64.getEncoder().encodeToString(rawBytes),
                hasText(contentType) ? contentType : inferAudioMimeType(normalizedFormat, null),
                null,
                null
        );
    }

    Map<String, Object> tryReadJson(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.readValue(text, MAP_TYPE);
        } catch (JsonProcessingException ignore) {
            // Non-JSON chunks have no structured response fields.
            return null;
        }
    }

    private Map<String, Object> readJsonOrThrow(String rawBody, int status) {
        try {
            return objectMapper.readValue(rawBody, MAP_TYPE);
        } catch (JsonProcessingException e) {
            throw new BusinessException(502, "Invalid JSON from upstream AI API (status=" + status + ")");
        }
    }

    void throwIfUpstreamError(Map<String, Object> raw) {
        Object errorObj = raw.get("error");
        if (!(errorObj instanceof Map)) {
            return;
        }
        Map<?, ?> error = (Map<?, ?>) errorObj;
        String message = firstText(error.get("message"), error.get("code"), "Unknown upstream error");
        String detail = firstText(error.get("param"), null);
        if (hasText(detail)) {
            message = message + " (" + detail + ")";
        }
        throw new BusinessException(502, "Upstream error: " + message);
    }

    @SuppressWarnings("unchecked")
    private String extractAssistantContent(Map<String, Object> raw) {
        Object messageObj = extractAssistantMessageObject(raw);
        if (!(messageObj instanceof Map)) {
            return null;
        }
        Object contentObj = ((Map<String, Object>) messageObj).get("content");
        return normalizeContent(contentObj);
    }

    @SuppressWarnings("unchecked")
    private String extractAssistantReasoningContent(Map<String, Object> raw) {
        Object messageObj = extractAssistantMessageObject(raw);
        if (!(messageObj instanceof Map)) {
            return null;
        }
        return firstText(((Map<String, Object>) messageObj).get("reasoning_content"), null);
    }

    @SuppressWarnings("unchecked")
    private ChatAudioResult extractAssistantAudio(Map<String, Object> raw, ChatAudioRequest audioRequest) {
        Object messageObj = extractAssistantMessageObject(raw);
        if (!(messageObj instanceof Map)) {
            return null;
        }
        Object audioObj = ((Map<String, Object>) messageObj).get("audio");
        if (!(audioObj instanceof Map)) {
            return null;
        }
        Map<String, Object> audio = (Map<String, Object>) audioObj;
        String data = firstText(audio.get("data"), null);
        if (!hasText(data)) {
            return null;
        }
        String mimeType = inferAudioMimeType(
                audioRequest == null ? null : audioRequest.getFormat(),
                data
        );
        Long expiresAt = null;
        Object expiresAtObj = audio.get("expires_at");
        if (expiresAtObj instanceof Number) {
            expiresAt = ((Number) expiresAtObj).longValue();
        } else if (expiresAtObj instanceof String) {
            try {
                expiresAt = Long.parseLong(((String) expiresAtObj).trim());
            } catch (NumberFormatException ignore) {
                // An invalid expiry leaves the timestamp unknown.
                expiresAt = null;
            }
        }
        return new ChatAudioResult(
                firstText(audio.get("id"), null),
                data,
                mimeType,
                expiresAt,
                firstText(audio.get("transcript"), null)
        );
    }

    @SuppressWarnings("unchecked")
    private String extractFinishReason(Map<String, Object> raw) {
        Object choicesObj = raw.get("choices");
        if (!(choicesObj instanceof List)) {
            return null;
        }
        List<?> choices = (List<?>) choicesObj;
        if (choices.isEmpty() || !(choices.get(0) instanceof Map)) {
            return null;
        }
        return firstText(((Map<String, Object>) choices.get(0)).get("finish_reason"), null);
    }

    private Integer extractUsageValue(Map<String, Object> raw, String key) {
        Object usageObj = raw.get("usage");
        if (!(usageObj instanceof Map)) {
            return null;
        }
        return readUsageInt((Map<?, ?>) usageObj, key);
    }

    Integer readUsageInt(Map<?, ?> usage, String key) {
        Object value = usage.get(key);
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value instanceof String) {
            try {
                return Integer.parseInt(((String) value).trim());
            } catch (NumberFormatException ignore) {
                // Non-numeric optional fields are treated as absent.
                return null;
            }
        }
        return null;
    }

    private String normalizeContent(Object contentObj) {
        return normalizeContent(contentObj, false);
    }

    @SuppressWarnings("unchecked")
    String normalizeContent(Object contentObj, boolean preserveWhitespace) {
        if (contentObj instanceof String) {
            String text = (String) contentObj;
            return preserveWhitespace ? text : text.trim();
        }
        if (!(contentObj instanceof List)) {
            return contentObj == null ? null : contentObj.toString();
        }
        StringBuilder builder = new StringBuilder();
        for (Object item : (List<Object>) contentObj) {
            String text = null;
            if (item instanceof String) {
                text = item.toString();
            } else if (item instanceof Map) {
                Map<String, Object> part = (Map<String, Object>) item;
                text = firstText(part.get("text"), part.get("content"));
            }
            if (hasText(text)) {
                if (builder.length() > 0) {
                    builder.append('\n');
                }
                builder.append(preserveWhitespace ? text : text.trim());
            }
        }
        return builder.length() == 0 ? null : builder.toString();
    }

    @SuppressWarnings("unchecked")
    private Object extractAssistantMessageObject(Map<String, Object> raw) {
        Object choicesObj = raw.get("choices");
        if (!(choicesObj instanceof List)) {
            return null;
        }
        List<?> choices = (List<?>) choicesObj;
        if (choices.isEmpty() || !(choices.get(0) instanceof Map)) {
            return null;
        }
        return ((Map<String, Object>) choices.get(0)).get("message");
    }

    private String firstText(Object primary, Object fallback) {
        return firstText(primary, fallback, null);
    }

    private String firstText(Object primary, Object fallback, String defaultValue) {
        if (primary instanceof String && hasText((String) primary)) {
            return ((String) primary).trim();
        }
        if (primary != null && !(primary instanceof String)) {
            return primary.toString();
        }
        if (fallback instanceof String && hasText((String) fallback)) {
            return ((String) fallback).trim();
        }
        if (fallback != null && !(fallback instanceof String)) {
            return fallback.toString();
        }
        return defaultValue;
    }

    private String inferAudioMimeType(String format, String base64Data) {
        String normalized = format == null ? null : format.trim().toLowerCase(Locale.ROOT);
        if ("wav".equals(normalized)) {
            return "audio/wav";
        }
        if ("mp3".equals(normalized)) {
            return "audio/mpeg";
        }
        if ("flac".equals(normalized)) {
            return "audio/flac";
        }
        if ("ogg".equals(normalized) || "opus".equals(normalized)) {
            return "audio/ogg";
        }
        if (base64Data != null && base64Data.startsWith("UklGR")) {
            return "audio/wav";
        }
        return "application/octet-stream";
    }

    private boolean isJsonContentType(String contentType) {
        return contentType != null && contentType.toLowerCase(Locale.ROOT).contains("json");
    }
}
