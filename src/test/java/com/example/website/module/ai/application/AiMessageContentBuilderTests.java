package com.example.website.module.ai.application;

import com.example.website.common.BusinessException;
import com.example.website.module.ai.application.AiChatUpstreamClient.ChatMessage;
import com.example.website.module.ai.application.AiMessageContentBuilder.InputAudioPayload;
import com.example.website.module.ai.domain.AiChatMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AiMessageContentBuilderTests {
    private final AiMessageContentBuilder builder = new AiMessageContentBuilder();

    @Test
    void keepsTextAsStringsAndUsesPlaceholderForUnavailableAudio() {
        AiChatMessage user = message("user", " ");
        user.setAudioSourceUrl("https://example.com/a.wav");
        assertNull(builder.parseInputAudio("  "));
        assertEquals(Arrays.asList(new ChatMessage("user", "[Audio message]"),
                        new ChatMessage("assistant", "answer"), new ChatMessage("user", "next")),
                builder.buildMessages(Arrays.asList(user, message("assistant", " answer ")), "next", null, false));
    }

    @Test
    void attachesOnlyUserAudioAndPreservesPartOrderAndWireKeys() throws IOException {
        AiChatMessage user = message("user", " prior ");
        user.setAudioData(" YQ== ");
        user.setAudioMimeType(" audio/wav ");
        AiChatMessage assistant = message("assistant", "reply");
        assistant.setAudioData("ignored");
        InputAudioPayload input = builder.parseInputAudio(" https://example.com/new.wav ");
        assertEquals("https://example.com/new.wav", input.getSourceUrl());
        List<ChatMessage> messages = builder.buildMessages(Arrays.asList(user, assistant), null, input, true);
        ObjectMapper mapper = new ObjectMapper();
        assertEquals(mapper.readTree("[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"prior\"},"
                + "{\"type\":\"input_audio\",\"input_audio\":{\"data\":\"data:audio/wav;base64,YQ==\"}}]},"
                + "{\"role\":\"assistant\",\"content\":\"reply\"},"
                + "{\"role\":\"user\",\"content\":[{\"type\":\"input_audio\","
                + "\"input_audio\":{\"data\":\"https://example.com/new.wav\"}}]}]"), mapper.valueToTree(messages));
    }

    @Test
    void separatesStorageFieldsFromDataUrlAndRejectsMissingAudio() {
        String url = "data:audio/ogg;base64,YQ==";
        InputAudioPayload input = builder.parseInputAudio(url);
        assertNull(input.getSourceUrl());
        assertEquals("YQ==", input.getBase64Data());
        assertEquals("audio/ogg", input.getMimeType());
        assertEquals(url, input.getUpstreamData());
        BusinessException error = assertThrows(BusinessException.class,
                () -> builder.parseInputAudio("data:audio/ogg;base64,"));
        assertEquals(400, error.getCode());
        assertEquals("inputAudioData must contain base64 audio data", error.getMessage());
    }

    @Test
    void incompleteStoredAudioFailsOnlyWhenAttached() {
        AiChatMessage user = message("user", null);
        user.setAudioData("YQ==");
        BusinessException error = assertThrows(BusinessException.class,
                () -> builder.buildMessages(Collections.singletonList(user), "next", null, true));
        assertEquals(500, error.getCode());
        assertEquals("Stored audio message is incomplete", error.getMessage());
    }

    private AiChatMessage message(String role, String text) {
        AiChatMessage message = new AiChatMessage();
        message.setRole(role);
        message.setContent(text);
        return message;
    }
}
