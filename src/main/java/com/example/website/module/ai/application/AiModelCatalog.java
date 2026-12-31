package com.example.website.module.ai.application;

import com.example.website.common.BusinessException;
import com.example.website.module.ai.api.dto.AiModelView;
import com.example.website.module.settings.application.SysConfigService;
import lombok.RequiredArgsConstructor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import static com.example.website.module.ai.application.AiConversationService.CFG_DEFAULT_AUDIO_MODEL;
import static com.example.website.module.ai.application.AiConversationService.CFG_DEFAULT_MODEL;
import static com.example.website.module.ai.application.AiConversationService.CFG_MODELS;
import static com.example.website.module.ai.application.AiText.hasText;
import static com.example.website.module.ai.application.AiText.trimToNull;

@RequiredArgsConstructor
final class AiModelCatalog {

    private static final List<String> FALLBACK_MODELS = Arrays.asList(
            "mimo-v2.5-pro",
            "mimo-v2.5",
            "mimo-v2.5-tts",
            "mimo-v2.5-tts-voicedesign",
            "mimo-v2.5-tts-voiceclone",
            "mimo-v2-pro",
            "mimo-v2-flash",
            "mimo-v2-omni",
            "mimo-v2-tts"
    );

    private final SysConfigService configService;

    List<AiModelView> listModels() {
        String defaultModel = getDefaultModel();
        return getSupportedModels().stream()
                .map(model -> new AiModelView(model, model.equals(defaultModel), describeCapabilities(model)))
                .collect(Collectors.toList());
    }

    String resolveRequestedChatModel(String requestedModel, String fallbackModel) {
        String requested = trimToNull(requestedModel);
        if (requested != null) {
            if (!getSupportedModels().contains(requested)) {
                throw new BusinessException(400, "Unsupported model: " + requested);
            }
            if (!supportsTextChat(requested)) {
                throw new BusinessException(400, "Model does not support text dialogue: " + requested);
            }
            return requested;
        }

        String fallback = trimToNull(fallbackModel);
        if (fallback != null && getSupportedModels().contains(fallback) && supportsTextChat(fallback)) {
            return fallback;
        }

        String configured = resolveConfiguredModel();
        if (!supportsTextChat(configured)) {
            throw new BusinessException(500, "Configured default model does not support text dialogue: " + configured);
        }
        return configured;
    }

    String resolveRequestedAudioModel(String requestedModel) {
        String model = trimToNull(requestedModel);
        if (model == null) {
            String configured = getDefaultAudioModel();
            if (!getSupportedModels().contains(configured)) {
                throw new BusinessException(500, "Configured default audio model is not allowed: " + configured);
            }
            if (!supportsAudioOutput(configured)) {
                throw new BusinessException(500, "Configured default audio model does not support audio output: " + configured);
            }
            model = configured;
        }
        if (!getSupportedModels().contains(model)) {
            throw new BusinessException(400, "Unsupported model: " + model);
        }
        if (!supportsAudioOutput(model)) {
            throw new BusinessException(400, "Model does not support audio output: " + model);
        }
        return model;
    }

    private String resolveConfiguredModel() {
        List<String> supportedModels = getSupportedModels();
        String model = getDefaultModel();
        if (!supportedModels.contains(model)) {
            throw new BusinessException(500, "Configured default model is not allowed: " + model);
        }
        return model;
    }

    private List<String> getSupportedModels() {
        String configured = configService.getValue(CFG_MODELS).orElse(String.join(",", FALLBACK_MODELS));
        List<String> models = Arrays.stream(configured.split("[,\\r\\n]+"))
                .map(AiText::trimToNull)
                .filter(AiText::hasText)
                .distinct()
                .collect(Collectors.toList());
        if (models.isEmpty()) {
            throw new BusinessException(500, "No AI models configured");
        }
        return models;
    }

    private String getDefaultModel() {
        String configured = trimToNull(configService.getValue(CFG_DEFAULT_MODEL).orElse(null));
        if (configured != null) {
            return configured;
        }
        return FALLBACK_MODELS.get(0);
    }

    private String getDefaultAudioModel() {
        String configured = trimToNull(configService.getValue(CFG_DEFAULT_AUDIO_MODEL).orElse(null));
        if (configured != null) {
            return configured;
        }
        for (String model : getSupportedModels()) {
            if (supportsAudioOutput(model)) {
                return model;
            }
        }
        throw new BusinessException(500, "No audio output model configured");
    }

    private List<String> describeCapabilities(String model) {
        if (!hasText(model)) {
            return Collections.singletonList("text_chat");
        }
        Set<String> capabilities = new LinkedHashSet<>();
        if (supportsTextChat(model)) {
            capabilities.add("text_chat");
        }
        if (supportsAudioInput(model)) {
            capabilities.add("audio_input");
        }
        if (supportsAudioOutput(model)) {
            capabilities.add("audio_output");
        }
        if (supportsVoiceCustomization(model)) {
            capabilities.add("voice_customization");
        }
        return new ArrayList<>(capabilities);
    }

    private boolean supportsTextChat(String model) {
        String normalized = normalizeModel(model);
        return normalized != null && !normalized.contains("tts");
    }

    boolean supportsAudioInput(String model) {
        String normalized = normalizeModel(model);
        return "mimo-v2-omni".equals(normalized) || "mimo-v2.5".equals(normalized);
    }

    private boolean supportsAudioOutput(String model) {
        String normalized = normalizeModel(model);
        return normalized != null && normalized.contains("tts");
    }

    private boolean supportsVoiceCustomization(String model) {
        String normalized = normalizeModel(model);
        return normalized != null
                && (normalized.contains("voiceclone") || normalized.contains("voicedesign"));
    }

    private String normalizeModel(String model) {
        return model == null ? null : model.trim().toLowerCase(Locale.ROOT);
    }
}
