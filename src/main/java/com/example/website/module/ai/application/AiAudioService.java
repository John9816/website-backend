package com.example.website.module.ai.application;

import com.example.website.common.BusinessException;
import com.example.website.module.ai.api.dto.AiConversationSendRequest;
import com.example.website.module.ai.api.dto.AiTtsRequest;
import com.example.website.module.ai.api.dto.AiVoiceView;
import com.example.website.module.ai.application.AiConversationService.MessageAudioResponse;
import com.example.website.module.ai.domain.AiChatMessage;
import com.example.website.module.settings.application.SysConfigService;
import lombok.RequiredArgsConstructor;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static com.example.website.module.ai.application.AiConversationService.CFG_API_KEY;
import static com.example.website.module.ai.application.AiConversationService.CFG_BASE_URL;
import static com.example.website.module.ai.application.AiConversationService.CFG_VOICES;
import static com.example.website.module.ai.application.AiText.trimToNull;

@RequiredArgsConstructor
final class AiAudioService {

    private static final String DEFAULT_AUDIO_FORMAT = "wav";
    private static final String DEFAULT_VOICES = "alloy|Alloy,nova|Nova,echo|Echo,fable|Fable,onyx|Onyx,shimmer|Shimmer";

    private final SysConfigService configService;
    private final AiChatUpstreamClient upstreamClient;
    private final AiModelCatalog modelCatalog;

    MessageAudioResponse decodeMessageAudio(AiChatMessage message, Long messageId) {
        String audioData = trimToNull(message.getAudioData());
        if (audioData == null) {
            throw new BusinessException(404, "Message audio not found");
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(audioData);
            return new MessageAudioResponse(
                    bytes,
                    trimToNull(message.getAudioMimeType()) == null ? "application/octet-stream" : message.getAudioMimeType(),
                    "message-" + messageId + fileExtension(message.getAudioMimeType())
            );
        } catch (IllegalArgumentException e) {
            throw new BusinessException(500, "Stored audio data is invalid");
        }
    }

    AiChatUpstreamClient.ChatAudioResult synthesizeAssistantAudio(String assistantText,
                                                                  String ttsModel,
                                                                  AiConversationSendRequest req) {
        return synthesizeAudio(assistantText, ttsModel, req.getTtsVoice(), req.getTtsFormat(), req.getTtsPrompt());
    }

    AiChatUpstreamClient.ChatAudioResult synthesizeAudio(String text,
                                                         String ttsModel,
                                                         String ttsVoice,
                                                         String ttsFormat,
                                                         String ttsPrompt) {
        String input = buildSpeechInput(text, ttsPrompt);
        return upstreamClient.createSpeech(
                configService.getValueOrThrow(CFG_BASE_URL),
                configService.getValue(CFG_API_KEY).orElse(""),
                ttsModel,
                input,
                trimToNull(ttsVoice),
                normalizeAudioFormat(ttsFormat),
                null
        );
    }

    MessageAudioResponse synthesizeText(AiTtsRequest req) {
        String text = trimToNull(req.getText());
        if (text == null) {
            throw new BusinessException(400, "text is required");
        }
        String ttsModel = modelCatalog.resolveRequestedAudioModel(req.getTtsModel());
        AiChatUpstreamClient.ChatAudioResult audio = synthesizeAudio(
                text, ttsModel, req.getTtsVoice(), req.getTtsFormat(), req.getTtsPrompt()
        );
        try {
            byte[] bytes = Base64.getDecoder().decode(audio.getData());
            String mimeType = trimToNull(audio.getMimeType()) == null
                    ? "application/octet-stream" : audio.getMimeType();
            String filename = "tts" + fileExtension(mimeType);
            return new MessageAudioResponse(bytes, mimeType, filename);
        } catch (IllegalArgumentException e) {
            throw new BusinessException(502, "Upstream audio data is invalid");
        }
    }

    List<AiVoiceView> listVoices() {
        String configured = configService.getValue(CFG_VOICES).orElse(DEFAULT_VOICES);
        List<AiVoiceView> voices = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String entry : configured.split("[,\\r\\n]+")) {
            String trimmed = trimToNull(entry);
            if (trimmed == null) {
                continue;
            }
            int sep = trimmed.indexOf('|');
            String id = sep < 0 ? trimmed : trimToNull(trimmed.substring(0, sep));
            String label = sep < 0 ? trimmed : trimToNull(trimmed.substring(sep + 1));
            if (id == null) {
                continue;
            }
            if (label == null) {
                label = id;
            }
            if (seen.add(id)) {
                voices.add(new AiVoiceView(id, label));
            }
        }
        if (voices.isEmpty()) {
            throw new BusinessException(500, "No AI voices configured");
        }
        return voices;
    }

    private String normalizeAudioFormat(String audioFormat) {
        String format = trimToNull(audioFormat);
        return format == null ? DEFAULT_AUDIO_FORMAT : format.toLowerCase(Locale.ROOT);
    }

    private String buildSpeechInput(String text, String ttsPrompt) {
        String prompt = trimToNull(ttsPrompt);
        if (prompt == null) {
            return text;
        }
        return prompt + "\n\n" + text;
    }

    private String fileExtension(String mimeType) {
        if (mimeType == null) {
            return ".bin";
        }
        if ("audio/wav".equalsIgnoreCase(mimeType)) {
            return ".wav";
        }
        if ("audio/mpeg".equalsIgnoreCase(mimeType)) {
            return ".mp3";
        }
        if ("audio/flac".equalsIgnoreCase(mimeType)) {
            return ".flac";
        }
        if ("audio/ogg".equalsIgnoreCase(mimeType)) {
            return ".ogg";
        }
        return ".bin";
    }
}
