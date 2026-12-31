package com.example.website.module.ai.application;

import com.example.website.common.BusinessException;
import com.example.website.config.OkHttpConfig;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.AllArgsConstructor;
import lombok.Data;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.example.website.module.ai.application.AiText.hasText;

@Service
public class AiChatUpstreamClient {

    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private final OkHttpClient okHttpClient;
    private final OkHttpClient quickHttpClient;
    private final ObjectMapper objectMapper;
    private final AiChatResponseParser parser;
    private final AiChatStreamConsumer streamConsumer;

    public AiChatUpstreamClient(@Qualifier(OkHttpConfig.CLIENT_AI_UPSTREAM) OkHttpClient okHttpClient,
                                @Qualifier(OkHttpConfig.CLIENT_QUICK) OkHttpClient quickHttpClient,
                                ObjectMapper objectMapper) {
        this.okHttpClient = okHttpClient;
        this.quickHttpClient = quickHttpClient;
        this.objectMapper = objectMapper;
        this.parser = new AiChatResponseParser(objectMapper);
        this.streamConsumer = new AiChatStreamConsumer(parser);
    }

    public ChatCompletionResult complete(String baseUrl,
                                         String apiKey,
                                         String model,
                                         List<ChatMessage> messages) {
        return complete(baseUrl, apiKey, model, messages, null);
    }

    public ChatCompletionResult complete(String baseUrl,
                                         String apiKey,
                                         String model,
                                         List<ChatMessage> messages,
                                         ChatAudioRequest audioRequest) {
        return completeWithClient(okHttpClient, baseUrl, apiKey, model, messages, audioRequest);
    }

    public ChatCompletionResult completeQuick(String baseUrl,
                                              String apiKey,
                                              String model,
                                              List<ChatMessage> messages) {
        return completeWithClient(quickHttpClient, baseUrl, apiKey, model, messages, null);
    }

    private ChatCompletionResult completeWithClient(OkHttpClient client,
                                                    String baseUrl,
                                                    String apiKey,
                                                    String model,
                                                    List<ChatMessage> messages,
                                                    ChatAudioRequest audioRequest) {
        // Audio needs non-stream JSON. Writers prefer SSE (readTimeout resets per chunk); if SSE
        // fails on a flaky relay, fall back to a single JSON completion on the same long client.
        if (audioRequest == null) {
            try {
                return completeViaStream(client, baseUrl, apiKey, model, messages);
            } catch (RuntimeException streamError) {
                // Retry without streaming even when the response handler fails.
                try {
                    return completeNonStream(client, baseUrl, apiKey, model, messages, null);
                } catch (RuntimeException nonStreamError) {
                    // Prefer the original stream error (more common for long drafts).
                    if (streamError instanceof BusinessException) {
                        throw streamError;
                    }
                    throw new BusinessException(502, "Upstream AI failed (stream+json): "
                            + safeErrorDetail(streamError) + " | " + safeErrorDetail(nonStreamError));
                }
            }
        }
        return completeNonStream(client, baseUrl, apiKey, model, messages, audioRequest);
    }

    private ChatCompletionResult completeNonStream(OkHttpClient client,
                                                   String baseUrl,
                                                   String apiKey,
                                                   String model,
                                                   List<ChatMessage> messages,
                                                   ChatAudioRequest audioRequest) {
        Request.Builder requestBuilder = new Request.Builder()
                .url(resolveChatCompletionsUrl(baseUrl))
                .header("Accept", "application/json")
                .post(jsonBody(buildPayload(model, messages, audioRequest)));

        if (hasText(apiKey)) {
            requestBuilder.header("Authorization", "Bearer " + apiKey.trim());
        }

        String rawBody;
        int status;
        try (Response response = client.newCall(requestBuilder.build()).execute()) {
            status = response.code();
            ResponseBody body = response.body();
            rawBody = body == null ? "" : body.string();
        } catch (IOException e) {
            throw new BusinessException(502, "Upstream AI API I/O failed: " + safeErrorDetail(e));
        }

        return parser.parseCompletion(rawBody, status, model, audioRequest);
    }

    private RequestBody jsonBody(Map<String, Object> payload) {
        // OkHttp 4 preferred order: (MediaType, String). Avoid ambiguous overloads.
        return RequestBody.create(JSON, writeJson(payload));
    }

    private static String safeErrorDetail(Throwable e) {
        if (e == null) {
            return "unknown";
        }
        String msg = e.getMessage();
        if (msg == null || msg.trim().isEmpty()) {
            msg = e.getClass().getSimpleName();
        }
        if (e.getCause() != null && e.getCause().getMessage() != null
                && !e.getCause().getMessage().trim().isEmpty()) {
            msg = msg + " causedBy=" + e.getCause().getClass().getSimpleName()
                    + ":" + e.getCause().getMessage();
        }
        return msg.length() <= 220 ? msg : msg.substring(0, 220) + "...";
    }

    private ChatCompletionResult completeViaStream(OkHttpClient client,
                                                   String baseUrl,
                                                   String apiKey,
                                                   String model,
                                                   List<ChatMessage> messages) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("messages", toWireMessages(messages));
        payload.put("stream", true);
        // Headroom for long WeChat JSON; avoid relying on stream_options (some relays 4xx it).
        payload.put("max_tokens", 8192);

        Request.Builder requestBuilder = new Request.Builder()
                .url(resolveChatCompletionsUrl(baseUrl))
                .header("Accept", "text/event-stream")
                .post(jsonBody(payload));
        if (hasText(apiKey)) {
            requestBuilder.header("Authorization", "Bearer " + apiKey.trim());
        }

        final StringBuilder content = new StringBuilder();
        final String[] resolvedModel = {model};
        final String[] finishReason = {null};
        final Integer[] promptTokens = {null};
        final Integer[] completionTokens = {null};
        final Integer[] totalTokens = {null};
        final BusinessException[] error = {null};

        try (Response response = client.newCall(requestBuilder.build()).execute()) {
            streamConsumer.consumeStream(response, model, new StreamHandler() {
                @Override
                public void onDelta(String delta) {
                    if (delta != null) {
                        content.append(delta);
                    }
                }

                @Override
                public void onUsage(Integer prompt, Integer completion, Integer total) {
                    if (prompt != null) {
                        promptTokens[0] = prompt;
                    }
                    if (completion != null) {
                        completionTokens[0] = completion;
                    }
                    if (total != null) {
                        totalTokens[0] = total;
                    }
                }

                @Override
                public void onFinish(String reason, String fullContent, String modelName) {
                    if (hasText(reason)) {
                        finishReason[0] = reason;
                    }
                    if (hasText(modelName)) {
                        resolvedModel[0] = modelName.trim();
                    }
                    if (content.length() == 0 && hasText(fullContent)) {
                        content.append(fullContent);
                    }
                }

                @Override
                public void onError(BusinessException ex) {
                    error[0] = ex;
                }
            });
        } catch (IOException e) {
            String detail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            throw new BusinessException(502, "Upstream AI API I/O failed: " + detail);
        } catch (RuntimeException e) {
            // Keep upstream and callback failures on the same API error path.
            if (e instanceof BusinessException) {
                throw e;
            }
            String detail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            throw new BusinessException(502, "Upstream AI streaming failed: " + detail);
        }

        if (error[0] != null) {
            throw error[0];
        }
        if (content.length() == 0) {
            throw new BusinessException(502, "Upstream returned no assistant content");
        }
        return new ChatCompletionResult(
                resolvedModel[0],
                content.toString(),
                finishReason[0],
                promptTokens[0],
                completionTokens[0],
                totalTokens[0],
                null
        );
    }

    public ChatAudioResult createSpeech(String baseUrl,
                                        String apiKey,
                                        String model,
                                        String input,
                                        String voice,
                                        String responseFormat,
                                        Double speed) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("input", input);
        if (hasText(voice)) {
            payload.put("voice", voice.trim());
        }
        String normalizedFormat = normalizeSpeechFormat(responseFormat);
        payload.put("response_format", normalizedFormat);
        if (speed != null) {
            payload.put("speed", speed);
        }

        Request.Builder requestBuilder = new Request.Builder()
                .url(resolveAudioSpeechUrl(baseUrl))
                .header("Accept", "audio/*, application/json")
                .post(RequestBody.create(writeJson(payload), JSON));

        if (hasText(apiKey)) {
            requestBuilder.header("Authorization", "Bearer " + apiKey.trim());
        }

        int status;
        String contentType;
        byte[] rawBytes;
        try (Response response = okHttpClient.newCall(requestBuilder.build()).execute()) {
            status = response.code();
            ResponseBody body = response.body();
            if (body == null) {
                throw new BusinessException(502, "Empty response from upstream speech API (status=" + status + ")");
            }
            contentType = body.contentType() == null ? null : body.contentType().toString();
            rawBytes = body.bytes();
        } catch (IOException e) {
            throw new BusinessException(502, "Upstream speech API I/O failed: " + e.getMessage());
        }

        return parser.parseSpeech(rawBytes, status, contentType, normalizedFormat);
    }

    private Map<String, Object> buildPayload(String model,
                                            List<ChatMessage> messages,
                                            ChatAudioRequest audioRequest) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("messages", toWireMessages(messages));
        payload.put("stream", false);
        payload.put("max_tokens", 8192);
        if (audioRequest != null) {
            payload.put("audio", audioRequest.toMap());
            // Audio payloads may not need huge completion budgets.
            payload.put("max_tokens", 2048);
        }
        return payload;
    }

    private List<Map<String, Object>> toWireMessages(List<ChatMessage> messages) {
        List<Map<String, Object>> wire = new java.util.ArrayList<>();
        if (messages == null) {
            return wire;
        }
        for (ChatMessage message : messages) {
            if (message == null) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("role", message.getRole() == null ? "user" : message.getRole());
            item.put("content", message.getContent() == null ? "" : message.getContent());
            wire.add(item);
        }
        return wire;
    }

    public okhttp3.Call streamComplete(String baseUrl,
                                       String apiKey,
                                       String model,
                                       List<ChatMessage> messages,
                                       StreamHandler handler) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("messages", toWireMessages(messages));
        payload.put("stream", true);
        payload.put("max_tokens", 8192);

        Request.Builder requestBuilder = new Request.Builder()
                .url(resolveChatCompletionsUrl(baseUrl))
                .header("Accept", "text/event-stream")
                .post(jsonBody(payload));
        if (hasText(apiKey)) {
            requestBuilder.header("Authorization", "Bearer " + apiKey.trim());
        }

        okhttp3.Call call = okHttpClient.newCall(requestBuilder.build());
        try {
            Response response = call.execute();
            try {
                streamConsumer.consumeStream(response, model, handler);
            } finally {
                response.close();
            }
        } catch (IOException e) {
            if (call.isCanceled()) {
                return call;
            }
            handler.onError(new BusinessException(502, "Upstream AI API I/O failed: " + e.getMessage()));
        } catch (BusinessException e) {
            handler.onError(e);
        } catch (RuntimeException e) {
            // Report unexpected streaming failures through the callback as well.
            handler.onError(new BusinessException(502, "Upstream AI streaming failed: " + e.getMessage()));
        }
        return call;
    }

    private String writeJson(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new BusinessException(500, "Failed to serialize AI request: " + e.getOriginalMessage());
        }
    }

    private String resolveChatCompletionsUrl(String baseUrl) {
        if (!hasText(baseUrl)) {
            throw new BusinessException(500, "System config missing: ai.chat.baseUrl");
        }
        String normalized = baseUrl.trim();
        if (normalized.endsWith("/chat/completions")) {
            return normalized;
        }
        if (normalized.endsWith("/")) {
            return normalized + "chat/completions";
        }
        return normalized + "/chat/completions";
    }

    private String resolveAudioSpeechUrl(String baseUrl) {
        if (!hasText(baseUrl)) {
            throw new BusinessException(500, "System config missing: ai.chat.baseUrl");
        }
        String normalized = baseUrl.trim();
        if (normalized.endsWith("/audio/speech")) {
            return normalized;
        }
        if (normalized.endsWith("/chat/completions")) {
            return normalized.substring(0, normalized.length() - "/chat/completions".length()) + "/audio/speech";
        }
        if (normalized.endsWith("/")) {
            return normalized + "audio/speech";
        }
        return normalized + "/audio/speech";
    }

    private String normalizeSpeechFormat(String format) {
        String normalized = format == null ? null : format.trim().toLowerCase(Locale.ROOT);
        if (!hasText(normalized)) {
            return "mp3";
        }
        return normalized;
    }

    @Data
    @AllArgsConstructor
    public static class ChatMessage {
        private String role;
        private Object content;
    }

    public interface StreamHandler {
        void onDelta(String contentDelta);
        void onUsage(Integer promptTokens, Integer completionTokens, Integer totalTokens);
        void onFinish(String finishReason, String fullContent, String resolvedModel);
        void onError(BusinessException ex);
    }

    @Data
    @AllArgsConstructor
    public static class ChatAudioRequest {
        private String format;
        private String voice;

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            if (format != null && !format.trim().isEmpty()) {
                map.put("format", format.trim());
            }
            if (voice != null && !voice.trim().isEmpty()) {
                map.put("voice", voice.trim());
            }
            return map;
        }
    }

    @Data
    @AllArgsConstructor
    public static class ChatAudioResult {
        private String id;
        private String data;
        private String mimeType;
        private Long expiresAt;
        private String transcript;
    }

    @Data
    @AllArgsConstructor
    public static class ChatCompletionResult {
        private String model;
        private String content;
        private String finishReason;
        private Integer promptTokens;
        private Integer completionTokens;
        private Integer totalTokens;
        private ChatAudioResult audio;
    }
}
