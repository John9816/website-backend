package com.example.website.module.ai.application;

import com.example.website.common.BusinessException;
import com.example.website.module.ai.application.AiChatUpstreamClient.ChatAudioRequest;
import com.example.website.module.ai.application.AiChatUpstreamClient.ChatAudioResult;
import com.example.website.module.ai.application.AiChatUpstreamClient.ChatCompletionResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AiChatResponseParserTests {
    private final AiChatResponseParser parser = new AiChatResponseParser(new ObjectMapper());

    @Test
    void prefersContentPartsOverReasoningAndReadsFirstChoiceAndUsage() {
        String json = "{\"model\":\" actual \",\"choices\":[{\"message\":{"
                + "\"content\":[\" A \",{\"text\":\" B \"},{\"content\":\"C\"}],\"reasoning_content\":\"hidden\"},"
                + "\"finish_reason\":\" stop \"},{\"message\":{\"content\":\"ignored\"}}],"
                + "\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":\" 3 \",\"total_tokens\":5}}";
        assertEquals(new ChatCompletionResult("actual", "A\nB\nC", "stop", 2, 3, 5, null),
                parser.parseCompletion(json, 200, "requested", null));
    }

    @Test
    void fallsBackToReasoningAndRequestedModelAndIgnoresInvalidUsage() {
        String json = "{\"choices\":[{\"message\":{\"content\":\"  \",\"reasoning_content\":\" answer \"}}],"
                + "\"usage\":{\"prompt_tokens\":\"bad\"}}";
        assertEquals(new ChatCompletionResult("requested", "answer", null, null, null, null, null),
                parser.parseCompletion(json, 200, "requested", null));
    }

    @Test
    void acceptsAudioAloneAndPrefersRequestedFormatOverWavSignature() {
        String json = "{\"choices\":[{\"message\":{\"audio\":{\"id\":\"a\",\"data\":\"UklGRg==\","
                + "\"expires_at\":\" 123 \",\"transcript\":\" hello \"}}}]}";
        ChatCompletionResult result = parser.parseCompletion(json, 200, "m", new ChatAudioRequest("mp3", null));
        assertEquals("", result.getContent());
        assertEquals(new ChatAudioResult("a", "UklGRg==", "audio/mpeg", 123L, "hello"), result.getAudio());
        assertEquals("audio/wav", parser.parseCompletion(json, 200, "m", null).getAudio().getMimeType());
    }

    @Test
    void upstreamErrorTakesPrecedenceOverHttpStatus() {
        BusinessException error = assertThrows(BusinessException.class, () -> parser.parseCompletion(
                "{\"error\":{\"message\":\"invalid\",\"param\":\"model\"}}", 400, "m", null));
        assertEquals(502, error.getCode());
        assertEquals("Upstream error: invalid (model)", error.getMessage());
    }
}
