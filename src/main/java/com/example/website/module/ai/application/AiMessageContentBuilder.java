package com.example.website.module.ai.application;

import com.example.website.common.BusinessException;
import com.example.website.module.ai.domain.AiChatMessage;
import lombok.AllArgsConstructor;
import lombok.Getter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.example.website.module.ai.application.AiText.hasText;
import static com.example.website.module.ai.application.AiText.trimToNull;

final class AiMessageContentBuilder {

    private static final String AUDIO_ONLY_PLACEHOLDER = "[Audio message]";

    List<AiChatUpstreamClient.ChatMessage> buildMessages(List<AiChatMessage> existingMessages,
                                                        String text,
                                                        InputAudioPayload inputAudio,
                                                        boolean includeAudioInputs) {
        List<AiChatUpstreamClient.ChatMessage> messages = new ArrayList<>();
        for (AiChatMessage message : existingMessages) {
            boolean attachAudio = includeAudioInputs && AiChatMessage.ROLE_USER.equals(message.getRole()) && hasStoredAudio(message);
            messages.add(new AiChatUpstreamClient.ChatMessage(
                    message.getRole(),
                    buildStoredMessageContent(message, attachAudio)
            ));
        }
        messages.add(new AiChatUpstreamClient.ChatMessage(
                AiChatMessage.ROLE_USER, buildUserContent(text, inputAudio, includeAudioInputs)
        ));
        return messages;
    }

    private Object buildStoredMessageContent(AiChatMessage message, boolean attachAudio) {
        String text = trimToNull(message.getContent());
        if (!attachAudio) {
            return text == null ? (hasStoredAudio(message) ? AUDIO_ONLY_PLACEHOLDER : "") : text;
        }
        List<Map<String, Object>> parts = new ArrayList<>();
        if (text != null) {
            parts.add(textPart(text));
        }
        parts.add(inputAudioPart(buildStoredAudioInputData(message)));
        return parts;
    }

    private Object buildUserContent(String text, InputAudioPayload inputAudio, boolean supportsAudioInput) {
        if (inputAudio == null) {
            return text == null ? "" : text;
        }
        if (!supportsAudioInput) {
            return text == null ? AUDIO_ONLY_PLACEHOLDER : text;
        }
        List<Map<String, Object>> parts = new ArrayList<>();
        if (text != null) {
            parts.add(textPart(text));
        }
        parts.add(inputAudioPart(inputAudio.getUpstreamData()));
        return parts;
    }

    private Map<String, Object> textPart(String text) {
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("type", "text");
        part.put("text", text);
        return part;
    }

    private Map<String, Object> inputAudioPart(String data) {
        Map<String, Object> inputAudio = new LinkedHashMap<>();
        inputAudio.put("data", data);
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("type", "input_audio");
        part.put("input_audio", inputAudio);
        return part;
    }

    InputAudioPayload parseInputAudio(String raw) {
        String value = trimToNull(raw);
        if (value == null) {
            return null;
        }
        if (value.startsWith("http://") || value.startsWith("https://")) {
            return new InputAudioPayload(value, null, null, value);
        }
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.startsWith("data:audio/")) {
            int comma = value.indexOf(',');
            int base64Marker = lower.indexOf(";base64,");
            if (comma < 0 || base64Marker < 0 || base64Marker > comma) {
                throw new BusinessException(400, "inputAudioData must be a valid data:audio/...;base64,... value");
            }
            String mimeType = value.substring("data:".length(), base64Marker);
            String data = value.substring(comma + 1);
            if (!hasText(data)) {
                throw new BusinessException(400, "inputAudioData must contain base64 audio data");
            }
            return new InputAudioPayload(null, data, mimeType, value);
        }
        throw new BusinessException(400, "inputAudioData must be a public URL or data:audio/...;base64,...");
    }

    private boolean hasStoredAudio(AiChatMessage message) {
        return hasText(message.getAudioSourceUrl()) || hasText(message.getAudioData());
    }

    private String buildStoredAudioInputData(AiChatMessage message) {
        if (hasText(message.getAudioSourceUrl())) {
            return message.getAudioSourceUrl().trim();
        }
        if (hasText(message.getAudioData()) && hasText(message.getAudioMimeType())) {
            return "data:" + message.getAudioMimeType().trim() + ";base64," + message.getAudioData().trim();
        }
        throw new BusinessException(500, "Stored audio message is incomplete");
    }

    @Getter
    @AllArgsConstructor
    static class InputAudioPayload {
        private final String sourceUrl;
        private final String base64Data;
        private final String mimeType;
        private final String upstreamData;
    }
}
