package com.example.website.module.ai.application;

import com.example.website.common.BusinessException;
import com.example.website.module.ai.api.dto.AiModelView;
import com.example.website.module.settings.application.SysConfigService;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import static com.example.website.module.ai.application.AiConversationService.CFG_DEFAULT_AUDIO_MODEL;
import static com.example.website.module.ai.application.AiConversationService.CFG_DEFAULT_MODEL;
import static com.example.website.module.ai.application.AiConversationService.CFG_MODELS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AiModelCatalogTests {
    private final SysConfigService config = mock(SysConfigService.class);
    private final AiModelCatalog catalog = new AiModelCatalog(config);

    @Test
    void preservesBuiltInOrderAndDefaultsWhenConfigIsAbsent() {
        List<AiModelView> models = catalog.listModels();
        assertEquals(Arrays.asList("mimo-v2.5-pro", "mimo-v2.5", "mimo-v2.5-tts", "mimo-v2.5-tts-voicedesign",
                        "mimo-v2.5-tts-voiceclone", "mimo-v2-pro", "mimo-v2-flash", "mimo-v2-omni", "mimo-v2-tts"),
                models.stream().map(AiModelView::getModel).collect(Collectors.toList()));
        assertTrue(models.get(0).isDefaultModel());
        assertEquals("mimo-v2.5-pro", catalog.resolveRequestedChatModel(null, null));
        assertEquals("mimo-v2.5-tts", catalog.resolveRequestedAudioModel(null));
    }

    @Test
    void normalizesCapabilitiesAndDeduplicatesInConfigurationOrder() {
        when(config.getValue(CFG_MODELS)).thenReturn(Optional.of(" plain, MIMO-V2-OMNI\nplain,custom-TTS-VoiceClone"));
        assertEquals(Arrays.asList(
                new AiModelView("plain", false, Collections.singletonList("text_chat")),
                new AiModelView("MIMO-V2-OMNI", false, Arrays.asList("text_chat", "audio_input")),
                new AiModelView("custom-TTS-VoiceClone", false, Arrays.asList("audio_output", "voice_customization"))
        ), catalog.listModels());
        assertTrue(catalog.supportsAudioInput(" mimo-v2.5 "));
    }

    @Test
    void chatUsesRequestThenConversationThenDefaultButRejectsExplicitTts() {
        when(config.getValue(CFG_MODELS)).thenReturn(Optional.of("a,b,c,tts"));
        when(config.getValue(CFG_DEFAULT_MODEL)).thenReturn(Optional.of("c"));
        assertEquals("a", catalog.resolveRequestedChatModel(" a ", "b"));
        assertEquals("b", catalog.resolveRequestedChatModel(" ", "b"));
        assertEquals("c", catalog.resolveRequestedChatModel(null, "tts"));
        assertEquals("c", catalog.resolveRequestedChatModel(null, "removed"));
        BusinessException error = assertThrows(BusinessException.class,
                () -> catalog.resolveRequestedChatModel("tts", "b"));
        assertEquals(400, error.getCode());
        assertEquals("Model does not support text dialogue: tts", error.getMessage());
    }

    @Test
    void audioUsesRequestThenConfiguredDefaultThenFirstCapableModel() {
        when(config.getValue(CFG_MODELS)).thenReturn(Optional.of("chat,first-tts,second-tts"));
        assertEquals("first-tts", catalog.resolveRequestedAudioModel(null));
        when(config.getValue(CFG_DEFAULT_AUDIO_MODEL)).thenReturn(Optional.of("second-tts"));
        assertEquals("second-tts", catalog.resolveRequestedAudioModel(" "));
        assertEquals("first-tts", catalog.resolveRequestedAudioModel("first-tts"));
        when(config.getValue(CFG_DEFAULT_AUDIO_MODEL)).thenReturn(Optional.of("chat"));
        BusinessException error = assertThrows(BusinessException.class, () -> catalog.resolveRequestedAudioModel(null));
        assertEquals(500, error.getCode());
        assertEquals("Configured default audio model does not support audio output: chat", error.getMessage());
    }
}
