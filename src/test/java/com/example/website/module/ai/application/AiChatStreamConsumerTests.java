package com.example.website.module.ai.application;

import com.example.website.module.ai.application.AiChatUpstreamClient.StreamHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.io.IOException;

import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class AiChatStreamConsumerTests {
    private final AiChatStreamConsumer consumer = new AiChatStreamConsumer(new AiChatResponseParser(new ObjectMapper()));
    private final StreamHandler handler = mock(StreamHandler.class);

    @Test
    void forwardsOnlyContentIncludingWhitespaceAndMergesUsageAcrossChunks() throws IOException {
        consume(": ping\n\ndata: malformed\n"
                + "data: {\"model\":\" actual \",\"choices\":[{\"delta\":{\"reasoning_content\":\"hidden\"}}]}\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"  \"}}],\"usage\":{\"prompt_tokens\":2}}\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":[{\"text\":\"hi\"}]},\"finish_reason\":\" stop \"}]}\n"
                + "data: {\"choices\":[],\"usage\":{\"completion_tokens\":\"3\",\"total_tokens\":5}}\n"
                + "data: [DONE]\ndata: {\"choices\":[{\"delta\":{\"content\":\"ignored\"}}]}\n");
        InOrder order = inOrder(handler);
        order.verify(handler).onDelta("  ");
        order.verify(handler).onDelta("hi");
        order.verify(handler).onUsage(2, 3, 5);
        order.verify(handler).onFinish("stop", "  hi", "actual");
        verifyNoMoreInteractions(handler);
    }

    @Test
    void reasoningOnlyBecomesFinalContentWithoutForwardingDeltasAtEof() throws IOException {
        consume("data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"a \"}}]}\n"
                + "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"b\"}}]}\n");
        verify(handler).onUsage(null, null, null);
        verify(handler).onFinish(null, "a b", "requested");
        verifyNoMoreInteractions(handler);
    }

    private void consume(String events) throws IOException {
        try (Response response = new Response.Builder()
                .request(new Request.Builder().url("https://example.com/chat/completions").build())
                .protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(ResponseBody.create(events, MediaType.get("text/event-stream")))
                .build()) {
            consumer.consumeStream(response, "requested", handler);
        }
    }
}
