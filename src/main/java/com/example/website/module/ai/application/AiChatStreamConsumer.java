package com.example.website.module.ai.application;

import com.example.website.common.BusinessException;
import com.example.website.module.ai.application.AiChatUpstreamClient.StreamHandler;
import lombok.RequiredArgsConstructor;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSource;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static com.example.website.module.ai.application.AiText.hasText;

@RequiredArgsConstructor
final class AiChatStreamConsumer {

    private final AiChatResponseParser parser;

    void consumeStream(Response response, String requestedModel, StreamHandler handler) throws IOException {
        int status = response.code();
        ResponseBody body = response.body();
        if (status >= 400) {
            String snippet = body == null ? "" : body.string();
            Map<String, Object> raw = parser.tryReadJson(snippet);
            if (raw != null) {
                try {
                    parser.throwIfUpstreamError(raw);
                } catch (BusinessException ex) {
                    handler.onError(ex);
                    return;
                }
            }
            handler.onError(new BusinessException(502, "Upstream AI API returned " + status));
            return;
        }
        if (body == null) {
            handler.onError(new BusinessException(502, "Empty streaming response from upstream AI API"));
            return;
        }

        BufferedSource source = body.source();
        // Keep assistant content and MiMo reasoning separate. Mixing them poisons JSON extraction
        // (reasoning often contains braces before the real JSON object arrives).
        StringBuilder contentAcc = new StringBuilder();
        StringBuilder reasoningAcc = new StringBuilder();
        String resolvedModel = requestedModel;
        String finishReason = null;
        Integer promptTokens = null;
        Integer completionTokens = null;
        Integer totalTokens = null;
        boolean sawDone = false;

        while (!source.exhausted()) {
            String line = source.readUtf8Line();
            if (line == null) {
                break;
            }
            if (line.isEmpty() || line.startsWith(":")) {
                continue;
            }
            if (!line.startsWith("data:")) {
                continue;
            }
            String payload = line.substring("data:".length()).trim();
            if (payload.isEmpty()) {
                continue;
            }
            if ("[DONE]".equals(payload)) {
                sawDone = true;
                break;
            }
            Map<String, Object> chunk = parser.tryReadJson(payload);
            if (chunk == null) {
                continue;
            }
            try {
                parser.throwIfUpstreamError(chunk);
            } catch (BusinessException ex) {
                handler.onError(ex);
                return;
            }
            Object modelField = chunk.get("model");
            if (modelField instanceof String && hasText((String) modelField)) {
                resolvedModel = ((String) modelField).trim();
            }
            DeltaParts parts = extractDeltaParts(chunk);
            // delta 可能是纯空格 token（如代码缩进、表格对齐），hasText 会误判为空而丢弃，
            // 因此这里只跳过 null，空白内容照常累加与转发。
            if (parts.content != null) {
                contentAcc.append(parts.content);
                handler.onDelta(parts.content);
            }
            if (parts.reasoning != null) {
                reasoningAcc.append(parts.reasoning);
            }
            String finish = extractDeltaFinishReason(chunk);
            if (hasText(finish)) {
                finishReason = finish;
            }
            Object usageObj = chunk.get("usage");
            if (usageObj instanceof Map) {
                Integer p = parser.readUsageInt((Map<?, ?>) usageObj, "prompt_tokens");
                Integer c = parser.readUsageInt((Map<?, ?>) usageObj, "completion_tokens");
                Integer t = parser.readUsageInt((Map<?, ?>) usageObj, "total_tokens");
                if (p != null) promptTokens = p;
                if (c != null) completionTokens = c;
                if (t != null) totalTokens = t;
            }
        }

        String finalContent = contentAcc.length() > 0
                ? contentAcc.toString()
                : reasoningAcc.toString();
        if (!sawDone && finalContent.isEmpty()) {
            handler.onError(new BusinessException(502, "Upstream returned no assistant content"));
            return;
        }
        handler.onUsage(promptTokens, completionTokens, totalTokens);
        handler.onFinish(finishReason, finalContent, resolvedModel);
    }

    @SuppressWarnings("unchecked")
    private DeltaParts extractDeltaParts(Map<String, Object> chunk) {
        Object choicesObj = chunk.get("choices");
        if (!(choicesObj instanceof List)) {
            return DeltaParts.empty();
        }
        List<?> choices = (List<?>) choicesObj;
        if (choices.isEmpty() || !(choices.get(0) instanceof Map)) {
            return DeltaParts.empty();
        }
        Object deltaObj = ((Map<String, Object>) choices.get(0)).get("delta");
        if (!(deltaObj instanceof Map)) {
            return DeltaParts.empty();
        }
        Map<String, Object> delta = (Map<String, Object>) deltaObj;
        return new DeltaParts(
                parser.normalizeContent(delta.get("content"), true),
                parser.normalizeContent(delta.get("reasoning_content"), true)
        );
    }

    private static final class DeltaParts {
        private final String content;
        private final String reasoning;

        private DeltaParts(String content, String reasoning) {
            this.content = content;
            this.reasoning = reasoning;
        }

        private static DeltaParts empty() {
            return new DeltaParts(null, null);
        }
    }

    @SuppressWarnings("unchecked")
    private String extractDeltaFinishReason(Map<String, Object> chunk) {
        Object choicesObj = chunk.get("choices");
        if (!(choicesObj instanceof List)) {
            return null;
        }
        List<?> choices = (List<?>) choicesObj;
        if (choices.isEmpty() || !(choices.get(0) instanceof Map)) {
            return null;
        }
        Object finish = ((Map<String, Object>) choices.get(0)).get("finish_reason");
        return finish instanceof String ? ((String) finish).trim() : null;
    }
}
