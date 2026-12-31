package com.example.website.module.images.application;

import com.example.website.common.BusinessException;
import com.example.website.module.images.api.dto.ImageGenerationsResponse;
import com.example.website.module.images.api.dto.ImageModelView;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@RequiredArgsConstructor
final class ImageResponseParser {
    private static final Pattern MARKDOWN_IMAGE_PATTERN =
            Pattern.compile("!\\[[^\\]]*]\\(((?:https?://|data:image/)[^)\\s]+)\\)");
    private static final Pattern DATA_URL_PATTERN =
            Pattern.compile("data:image/[a-zA-Z0-9.+-]+;base64,[A-Za-z0-9+/=]+");
    private static final Pattern URL_PATTERN = Pattern.compile("https?://[^\\s)\"']+");
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<Map<String, Object>>() {};

    private final ObjectMapper objectMapper;

    List<ImageModelView> parseModels(String rawBody, int status) {
        Map<String, Object> raw = readJsonOrThrow(rawBody, status);
        throwIfUpstreamError(raw);
        if (status >= 400) {
            throw new BusinessException(502, "Upstream image model API returned " + status);
        }

        Object dataObj = raw.get("data");
        if (!(dataObj instanceof List)) {
            throw new BusinessException(502, "Upstream image model API returned no data array");
        }
        List<ImageModelView> models = new ArrayList<>();
        for (Object item : (List<?>) dataObj) {
            if (!(item instanceof Map)) continue;
            Map<?, ?> model = (Map<?, ?>) item;
            String id = model.get("id") == null ? null : model.get("id").toString();
            if (id == null || id.trim().isEmpty()) continue;
            Long created = model.get("created") instanceof Number
                    ? ((Number) model.get("created")).longValue() : null;
            String object = model.get("object") == null ? "model" : model.get("object").toString();
            String ownedBy = model.get("owned_by") == null ? null : model.get("owned_by").toString();
            models.add(new ImageModelView(id, object, created, ownedBy));
        }
        if (models.isEmpty()) {
            throw new BusinessException(502, "Upstream image model API returned no models");
        }
        return models;
    }

    ImageGenerationsResponse.ImageDataItem parseChatResponse(String rawBody, int status) {
        String trimmed = rawBody.trim();
        if (trimmed.startsWith("data:")) {
            return new ImageGenerationsResponse.ImageDataItem(parseChatSse(trimmed), null, null);
        }
        Map<String, Object> json = readJsonOrThrow(rawBody, status);
        throwIfUpstreamError(json);
        if (status >= 400) {
            log.warn("Chat image upstream returned status {}: {}", status, truncate(rawBody));
            return new ImageGenerationsResponse.ImageDataItem();
        }
        String content = extractChatContent(json);
        if (content == null || content.isEmpty()) {
            log.warn("Chat image upstream returned no content: {}", truncate(rawBody));
            return new ImageGenerationsResponse.ImageDataItem();
        }
        String url = extractUrlFromText(content);
        return new ImageGenerationsResponse.ImageDataItem(url, null, null);
    }

    @SuppressWarnings("unchecked")
    ImageGenerationsResponse parseImagesResponse(String model, String rawBody, int status) {
        Map<String, Object> raw = readJsonOrThrow(rawBody, status);
        throwIfUpstreamError(raw);
        if (status >= 400) {
            throw new BusinessException(502, "Upstream image API returned " + status);
        }

        Object dataObj = raw.get("data");
        if (!(dataObj instanceof List)) {
            log.warn("Images endpoint returned no data array: {}", truncate(rawBody));
            return null;
        }
        List<Object> dataList = (List<Object>) dataObj;
        if (dataList.isEmpty()) {
            log.warn("Images endpoint returned empty data array: {}", truncate(rawBody));
            return null;
        }

        List<ImageGenerationsResponse.ImageDataItem> items = new ArrayList<>();
        for (Object item : dataList) {
            if (!(item instanceof Map)) continue;
            Map<String, Object> map = (Map<String, Object>) item;
            String url = null;
            Object urlVal = map.get("url");
            if (urlVal instanceof String && !((String) urlVal).isEmpty()) {
                url = (String) urlVal;
            }
            String b64 = null;
            Object b64Val = map.get("b64_json");
            if (b64Val instanceof String && !((String) b64Val).isEmpty()) {
                b64 = (String) b64Val;
            }
            if (url == null && b64 == null) continue;
            if (url == null && b64 != null) {
                url = "data:image/png;base64," + b64;
            }
            String revised = map.get("revised_prompt") instanceof String
                    ? (String) map.get("revised_prompt") : null;
            items.add(new ImageGenerationsResponse.ImageDataItem(url, b64, revised));
        }

        if (items.isEmpty()) {
            log.warn("Images endpoint data array had no recognizable image items: {}", truncate(rawBody));
            return null;
        }

        Object createdObj = raw.get("created");
        Long created = createdObj instanceof Number ? ((Number) createdObj).longValue() : Instant.now().getEpochSecond();

        Object usageObj = raw.get("usage");
        Map<String, Object> usage = usageObj instanceof Map ? (Map<String, Object>) usageObj : null;

        return new ImageGenerationsResponse(created, model, items, usage);
    }

    private String parseChatSse(String rawBody) {
        StringBuilder content = new StringBuilder();
        String embeddedError = null;

        for (String line : rawBody.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            if (!trimmed.startsWith("data:")) {
                if (trimmed.startsWith("{") && trimmed.contains("\"error\"")) {
                    embeddedError = extractErrorMessage(trimmed);
                }
                continue;
            }
            String payload = trimmed.substring(5).trim();
            if (payload.isEmpty() || "[DONE]".equals(payload)) continue;

            Map<String, Object> chunk;
            try {
                chunk = objectMapper.readValue(payload, MAP_TYPE);
            } catch (JsonProcessingException e) {
                log.warn("Skipping unparseable SSE chunk: {}", payload);
                continue;
            }
            Object choicesObj = chunk.get("choices");
            if (!(choicesObj instanceof List)) continue;
            List<?> choices = (List<?>) choicesObj;
            if (choices.isEmpty() || !(choices.get(0) instanceof Map)) continue;
            Object deltaObj = ((Map<?, ?>) choices.get(0)).get("delta");
            if (!(deltaObj instanceof Map)) continue;
            Object text = ((Map<?, ?>) deltaObj).get("content");
            if (text != null) content.append(text);
        }

        String full = content.toString();
        String imageUrl = extractUrlFromText(full);
        if (embeddedError != null && imageUrl == null && full.isEmpty()) {
            throw new BusinessException(502, "Upstream error: " + embeddedError);
        }
        if (full.isEmpty() && imageUrl == null) {
            throw new BusinessException(502, "Upstream returned no content (unstable). Retry.");
        }
        return imageUrl;
    }

    private Map<String, Object> readJsonOrThrow(String rawBody, int status) {
        try {
            return objectMapper.readValue(rawBody, MAP_TYPE);
        } catch (JsonProcessingException e) {
            log.error("Non-JSON upstream response (status={}): {}", status, truncate(rawBody));
            throw new BusinessException(502, "Invalid JSON from upstream (status=" + status + ")");
        }
    }

    private void throwIfUpstreamError(Map<String, Object> raw) {
        Object errorObj = raw.get("error");
        if (errorObj instanceof Map) {
            Object msg = ((Map<?, ?>) errorObj).get("message");
            throw new BusinessException(502, "Upstream error: " + (msg != null ? msg : errorObj));
        }
    }

    @SuppressWarnings("unchecked")
    private String extractChatContent(Map<String, Object> raw) {
        Object choicesObj = raw.get("choices");
        if (!(choicesObj instanceof List)) return null;
        List<Object> choices = (List<Object>) choicesObj;
        if (choices.isEmpty() || !(choices.get(0) instanceof Map)) return null;
        Object messageObj = ((Map<String, Object>) choices.get(0)).get("message");
        if (!(messageObj instanceof Map)) return null;
        Object content = ((Map<String, Object>) messageObj).get("content");
        return content == null ? null : content.toString();
    }

    private String extractUrlFromText(String content) {
        if (content == null) return null;
        Matcher md = MARKDOWN_IMAGE_PATTERN.matcher(content);
        String last = null;
        while (md.find()) last = md.group(1);
        if (last != null) return last;
        Matcher data = DATA_URL_PATTERN.matcher(content);
        while (data.find()) last = data.group();
        if (last != null) return last;
        Matcher m = URL_PATTERN.matcher(content);
        while (m.find()) last = m.group();
        return last;
    }

    private String extractErrorMessage(String json) {
        try {
            Map<String, Object> m = objectMapper.readValue(json, MAP_TYPE);
            Object errObj = m.get("error");
            if (errObj instanceof Map) {
                Object msg = ((Map<?, ?>) errObj).get("message");
                if (msg != null) return msg.toString();
            }
        } catch (JsonProcessingException ignore) {
            // fall through
        }
        return json;
    }

    private String truncate(String s) {
        return s.length() > 500 ? s.substring(0, 500) + "..." : s;
    }
}
