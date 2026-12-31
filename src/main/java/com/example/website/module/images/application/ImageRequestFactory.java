package com.example.website.module.images.application;

import com.example.website.common.BusinessException;
import com.example.website.module.images.api.dto.ImageEditRequest;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.RequestBody;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

@RequiredArgsConstructor
final class ImageRequestFactory {
    private static final Pattern GPT_IMAGE_MODEL_PATTERN =
            Pattern.compile("^gpt-image(?:[-_].+)?$", Pattern.CASE_INSENSITIVE);

    private final ObjectMapper objectMapper;

    String buildChatBody(String model, String prompt) {
        Map<String, Object> message = new HashMap<>();
        message.put("role", "user");
        message.put("content", prompt);
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(message);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("messages", messages);
        payload.put("stream", false);
        return writeJson(payload);
    }

    String buildPromptWithSize(String prompt, String size) {
        if (size == null || size.isEmpty()) {
            return prompt;
        }
        String[] parts = size.split("x");
        if (parts.length == 2) {
            return String.format("%s×%s %s", parts[0], parts[1], prompt);
        }
        return prompt + " " + size;
    }

    String buildImagesBody(String model, String prompt, int n, String size) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("prompt", prompt);
        payload.put("n", n);
        if (size != null && !size.isEmpty()) {
            payload.put("size", size);
        }
        // WisArt / OpenAI Images: prefer URL to avoid huge b64 payloads; gpt-image-* defaults to b64_json.
        payload.put("response_format", "url");
        if (isGptImageModel(model)) {
            payload.put("quality", "auto");
        }
        return writeJson(payload);
    }

    String buildMinimalImagesBody(String model, String prompt, int n) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("prompt", prompt);
        payload.put("n", n);
        payload.put("response_format", "url");
        return writeJson(payload);
    }

    private String writeJson(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new BusinessException(500, "Failed to serialize request: " + e.getOriginalMessage());
        }
    }

    boolean isImagesEndpoint(String baseUrl) {
        return baseUrl != null && baseUrl.contains("/images/");
    }

    boolean isChatCompletionsEndpoint(String baseUrl) {
        return baseUrl != null && baseUrl.contains("/chat/completions");
    }

    boolean isGptImageModel(String model) {
        return model != null && GPT_IMAGE_MODEL_PATTERN.matcher(model).matches();
    }

    String deriveImagesEndpoint(String baseUrl) {
        return baseUrl.replace("/chat/completions", "/images/generations");
    }

    String deriveModelsEndpoint(String baseUrl) {
        if (baseUrl == null || baseUrl.trim().isEmpty()) {
            throw new BusinessException(500, "image.api.baseUrl is not configured");
        }
        String trimmed = baseUrl.trim();
        int v1Index = trimmed.indexOf("/v1/");
        if (v1Index >= 0) {
            return trimmed.substring(0, v1Index) + "/v1/models";
        }
        if (trimmed.endsWith("/v1")) {
            return trimmed + "/models";
        }
        return trimmed.replaceAll("/+$", "") + "/v1/models";
    }

    String deriveEditsEndpoint(String baseUrl) {
        if (baseUrl == null || baseUrl.trim().isEmpty()) {
            throw new BusinessException(500, "image.api.baseUrl is not configured");
        }
        String trimmed = baseUrl.trim();
        if (trimmed.contains("/images/edits")) {
            return trimmed;
        }
        if (trimmed.contains("/images/generations")) {
            return trimmed.replace("/images/generations", "/images/edits");
        }
        if (trimmed.contains("/chat/completions")) {
            return trimmed.replace("/chat/completions", "/images/edits");
        }
        if (trimmed.endsWith("/")) {
            return trimmed + "images/edits";
        }
        return trimmed + "/images/edits";
    }

    RequestBody buildEditMultipartBody(String model, ImageEditRequest req, int n) {
        MultipartBody.Builder builder = new MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model", model)
                .addFormDataPart("prompt", req.getPrompt())
                .addFormDataPart("n", String.valueOf(n))
                .addFormDataPart("response_format", "url");
        if (req.getSize() != null && !req.getSize().isEmpty()) {
            builder.addFormDataPart("size", req.getSize());
        }
        builder.addFormDataPart(
                "image",
                safeFilename(req.getImageFilename(), "image.png"),
                RequestBody.create(req.getImageBytes(), mediaTypeOrDefault(req.getImageContentType()))
        );
        if (req.getMaskBytes() != null && req.getMaskBytes().length > 0) {
            builder.addFormDataPart(
                    "mask",
                    safeFilename(req.getMaskFilename(), "mask.png"),
                    RequestBody.create(req.getMaskBytes(), mediaTypeOrDefault(req.getMaskContentType()))
            );
        }
        return builder.build();
    }

    private MediaType mediaTypeOrDefault(String contentType) {
        if (contentType == null || contentType.trim().isEmpty()) {
            return MediaType.get("image/png");
        }
        MediaType parsed = MediaType.parse(contentType);
        return parsed != null ? parsed : MediaType.get("image/png");
    }

    private String safeFilename(String filename, String fallback) {
        if (filename == null || filename.trim().isEmpty()) {
            return fallback;
        }
        return filename.replace("\\", "_").replace("/", "_");
    }
}
