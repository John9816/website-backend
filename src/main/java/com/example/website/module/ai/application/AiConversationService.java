package com.example.website.module.ai.application;

import com.example.website.common.BusinessException;
import com.example.website.module.ai.api.dto.AiChatMessageView;
import com.example.website.module.ai.api.dto.AiConversationCreateRequest;
import com.example.website.module.ai.api.dto.AiConversationReplyView;
import com.example.website.module.ai.api.dto.AiConversationSendRequest;
import com.example.website.module.ai.api.dto.AiConversationView;
import com.example.website.module.ai.api.dto.AiModelView;
import com.example.website.module.ai.api.dto.AiTtsRequest;
import com.example.website.module.ai.api.dto.AiVoiceView;
import com.example.website.module.ai.api.dto.MessageAudioRegenerateRequest;
import com.example.website.module.ai.application.AiMessageContentBuilder.InputAudioPayload;
import com.example.website.module.ai.domain.AiChatMessage;
import com.example.website.module.ai.domain.AiConversation;
import com.example.website.module.ai.infrastructure.persistence.AiChatMessageRepository;
import com.example.website.module.ai.infrastructure.persistence.AiConversationRepository;
import com.example.website.module.settings.application.SysConfigService;
import com.example.website.shared.dto.PageView;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;

import static com.example.website.module.ai.application.AiText.hasText;
import static com.example.website.module.ai.application.AiText.trimToNull;

@Service
@Slf4j
public class AiConversationService {

    public static final String CFG_BASE_URL = "ai.chat.baseUrl";
    public static final String CFG_API_KEY = "ai.chat.apiKey";
    public static final String CFG_DEFAULT_MODEL = "ai.chat.defaultModel";
    public static final String CFG_DEFAULT_AUDIO_MODEL = "ai.chat.defaultAudioModel";
    public static final String CFG_MODELS = "ai.chat.models";
    public static final String CFG_VOICES = "ai.chat.voices";

    private static final int MAX_PAGE_SIZE = 100;
    private static final int HISTORY_WINDOW_SIZE = 20;
    private static final String DEFAULT_TITLE = "\u65B0\u5BF9\u8BDD";
    private static final String AUDIO_ONLY_TITLE = "\u8BED\u97F3\u6D88\u606F";
    private static final int TITLE_PREVIEW_LENGTH = 40;
    private static final int MESSAGE_PREVIEW_LENGTH = 160;

    private final AiConversationRepository conversationRepository;
    private final AiChatMessageRepository messageRepository;
    private final SysConfigService configService;
    private final AiChatUpstreamClient upstreamClient;
    private final TransactionTemplate transactionTemplate;
    private final AiModelCatalog modelCatalog;
    private final AiAudioService audioService;
    private final AiMessageContentBuilder contentBuilder = new AiMessageContentBuilder();

    public AiConversationService(AiConversationRepository conversationRepository,
                                 AiChatMessageRepository messageRepository,
                                 SysConfigService configService,
                                 AiChatUpstreamClient upstreamClient,
                                 TransactionTemplate transactionTemplate) {
        this.conversationRepository = conversationRepository;
        this.messageRepository = messageRepository;
        this.configService = configService;
        this.upstreamClient = upstreamClient;
        this.transactionTemplate = transactionTemplate;
        this.modelCatalog = new AiModelCatalog(configService);
        this.audioService = new AiAudioService(configService, upstreamClient, modelCatalog);
    }

    public List<AiModelView> listModels() {
        return modelCatalog.listModels();
    }

    public PageView<AiConversationView> listConversations(Long userId, int page, int size) {
        Pageable pageable = PageRequest.of(safePage(page), safeSize(size));
        Page<AiConversation> result = conversationRepository.findByUserIdOrderByLastMessageAtDescIdDesc(userId, pageable);
        return PageView.from(result, AiConversationView::from);
    }

    public AiConversationView getConversation(Long userId, Long conversationId) {
        return AiConversationView.from(requireConversation(userId, conversationId));
    }

    public void deleteConversation(Long userId, Long conversationId) {
        transactionTemplate.execute(status -> {
            AiConversation conversation = requireConversation(userId, conversationId);
            messageRepository.deleteByConversationId(conversationId);
            conversationRepository.delete(conversation);
            return null;
        });
    }

    public PageView<AiChatMessageView> listMessages(Long userId, Long conversationId, int page, int size) {
        requireConversation(userId, conversationId);
        Pageable pageable = PageRequest.of(safePage(page), safeSize(size));
        Page<AiChatMessageRepository.AiChatMessageSummary> result =
                messageRepository.findSummariesByConversationId(conversationId, pageable);
        return PageView.from(result, AiChatMessageView::from);
    }

    public MessageAudioResponse getMessageAudio(Long userId, Long messageId) {
        AiChatMessage message = messageRepository.findById(messageId)
                .orElseThrow(() -> new BusinessException(404, "Message not found"));
        requireConversation(userId, message.getConversationId());
        return audioService.decodeMessageAudio(message, messageId);
    }

    public AiConversationView createConversation(Long userId, AiConversationCreateRequest req) {
        return transactionTemplate.execute(status -> {
            LocalDateTime now = LocalDateTime.now();
            AiConversation conversation = new AiConversation();
            conversation.setUserId(userId);
            conversation.setTitle(hasText(req.getTitle()) ? req.getTitle().trim() : DEFAULT_TITLE);
            conversation.setModel(modelCatalog.resolveRequestedChatModel(req.getModel(), null));
            conversation.setLastMessageAt(now);
            return AiConversationView.from(conversationRepository.save(conversation));
        });
    }

    public AiConversationReplyView sendMessage(Long userId, Long conversationId, AiConversationSendRequest req) {
        AiConversation current = requireConversation(userId, conversationId);
        String requestedContent = trimToNull(req.getContent());
        InputAudioPayload inputAudio = contentBuilder.parseInputAudio(req.getInputAudioData());
        String chatModel = modelCatalog.resolveRequestedChatModel(req.getModel(), current.getModel());

        if (inputAudio != null && !modelCatalog.supportsAudioInput(chatModel)) {
            throw new BusinessException(400, "Model does not support audio input: " + chatModel);
        }

        List<AiChatUpstreamClient.ChatMessage> upstreamMessages = contentBuilder.buildMessages(
                loadRecentHistory(conversationId), requestedContent, inputAudio, modelCatalog.supportsAudioInput(chatModel)
        );

        AiChatUpstreamClient.ChatCompletionResult chatResult = upstreamClient.complete(
                configService.getValueOrThrow(CFG_BASE_URL),
                configService.getValue(CFG_API_KEY).orElse(""),
                chatModel,
                upstreamMessages
        );

        String assistantText = trimToNull(chatResult.getContent());
        if (assistantText == null) {
            throw new BusinessException(502, "Upstream returned no assistant content");
        }

        String ttsModel = null;
        AiChatUpstreamClient.ChatAudioResult responseAudio = null;
        if (req.isResponseAudio() || hasText(req.getTtsModel())) {
            ttsModel = modelCatalog.resolveRequestedAudioModel(req.getTtsModel());
            responseAudio = audioService.synthesizeAssistantAudio(assistantText, ttsModel, req);
        }

        boolean firstTurn = messageRepository.countByConversationId(conversationId) == 0;
        PersistedTurn persisted = persistSuccessfulTurn(
                userId,
                conversationId,
                requestedContent,
                chatModel,
                inputAudio,
                assistantText,
                chatResult,
                ttsModel,
                responseAudio,
                firstTurn
        );

        return new AiConversationReplyView(
                AiConversationView.from(persisted.getConversation()),
                AiChatMessageView.from(persisted.getUserMessage()),
                AiChatMessageView.from(persisted.getAssistantMessage())
        );
    }

    public void streamMessage(Long userId,
                              Long conversationId,
                              AiConversationSendRequest req,
                              SseEmitter emitter,
                              Executor executor) {
        AiConversation current = requireConversation(userId, conversationId);
        String requestedContent = trimToNull(req.getContent());
        InputAudioPayload inputAudio = contentBuilder.parseInputAudio(req.getInputAudioData());
        String chatModel = modelCatalog.resolveRequestedChatModel(req.getModel(), current.getModel());
        if (inputAudio != null && !modelCatalog.supportsAudioInput(chatModel)) {
            throw new BusinessException(400, "Model does not support audio input: " + chatModel);
        }

        boolean wantsAudio = req.isResponseAudio() || hasText(req.getTtsModel());
        String resolvedTtsModel = wantsAudio ? modelCatalog.resolveRequestedAudioModel(req.getTtsModel()) : null;

        List<AiChatUpstreamClient.ChatMessage> upstreamMessages = contentBuilder.buildMessages(
                loadRecentHistory(conversationId), requestedContent, inputAudio, modelCatalog.supportsAudioInput(chatModel)
        );

        boolean firstTurn = messageRepository.countByConversationId(conversationId) == 0;
        String baseUrl = configService.getValueOrThrow(CFG_BASE_URL);
        String apiKey = configService.getValue(CFG_API_KEY).orElse("");

        AtomicReference<okhttp3.Call> callRef = new AtomicReference<>();
        Runnable cancelCall = () -> {
            okhttp3.Call call = callRef.get();
            if (call != null && !call.isCanceled()) {
                call.cancel();
            }
        };
        emitter.onTimeout(cancelCall);
        emitter.onCompletion(cancelCall);
        emitter.onError(t -> cancelCall.run());

        executor.execute(() -> {
            try {
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("conversationId", conversationId);
                meta.put("model", chatModel);
                emitter.send(SseEmitter.event().name("meta").data(meta));
            } catch (IOException e) {
                emitter.completeWithError(e);
                return;
            }

            StreamAccumulator acc = new StreamAccumulator();
            AiChatUpstreamClient.StreamHandler handler = new AiChatUpstreamClient.StreamHandler() {
                @Override
                public void onDelta(String contentDelta) {
                    if (acc.failure != null || acc.clientGone) {
                        return;
                    }
                    try {
                        Map<String, Object> data = new LinkedHashMap<>();
                        data.put("content", contentDelta);
                        emitter.send(SseEmitter.event().name("delta").data(data));
                    } catch (IOException e) {
                        acc.clientGone = true;
                        cancelCall.run();
                    }
                }

                @Override
                public void onUsage(Integer prompt, Integer completion, Integer total) {
                    acc.promptTokens = prompt;
                    acc.completionTokens = completion;
                    acc.totalTokens = total;
                }

                @Override
                public void onFinish(String finishReason, String fullContent, String resolvedModel) {
                    acc.finishReason = finishReason;
                    acc.fullContent = fullContent;
                    acc.resolvedModel = resolvedModel;
                }

                @Override
                public void onError(BusinessException ex) {
                    acc.failure = ex;
                }
            };

            okhttp3.Call call = upstreamClient.streamComplete(baseUrl, apiKey, chatModel, upstreamMessages, handler);
            callRef.set(call);

            if (acc.clientGone) {
                emitter.complete();
                return;
            }
            if (acc.failure != null) {
                sendErrorEvent(emitter, acc.failure);
                return;
            }

            String assistantText = trimToNull(acc.fullContent);
            if (assistantText == null) {
                sendErrorEvent(emitter, new BusinessException(502, "Upstream returned no assistant content"));
                return;
            }

            try {
                AiChatUpstreamClient.ChatCompletionResult chatResult = new AiChatUpstreamClient.ChatCompletionResult(
                        acc.resolvedModel == null ? chatModel : acc.resolvedModel,
                        assistantText,
                        acc.finishReason,
                        acc.promptTokens,
                        acc.completionTokens,
                        acc.totalTokens,
                        null
                );

                String ttsModel = null;
                AiChatUpstreamClient.ChatAudioResult responseAudio = null;
                BusinessException ttsFailure = null;
                if (wantsAudio) {
                    ttsModel = resolvedTtsModel;
                    try {
                        responseAudio = audioService.synthesizeAssistantAudio(assistantText, ttsModel, req);
                    } catch (BusinessException ex) {
                        ttsFailure = ex;
                    } catch (RuntimeException ex) {
                        // Audio is optional and must not discard the completed text reply.
                        ttsFailure = new BusinessException(502, "Audio synthesis failed: " + ex.getMessage());
                    }
                }

                PersistedTurn persisted = persistSuccessfulTurn(
                        userId,
                        conversationId,
                        requestedContent,
                        chatModel,
                        inputAudio,
                        assistantText,
                        chatResult,
                        responseAudio == null ? null : ttsModel,
                        responseAudio,
                        firstTurn
                );
                AiConversationReplyView reply = new AiConversationReplyView(
                        AiConversationView.from(persisted.getConversation()),
                        AiChatMessageView.from(persisted.getUserMessage()),
                        AiChatMessageView.from(persisted.getAssistantMessage())
                );

                if (responseAudio != null) {
                    AiChatMessageView assistantView = reply.getAssistantMessage();
                    Map<String, Object> audioData = new LinkedHashMap<>();
                    audioData.put("messageId", assistantView.getId());
                    audioData.put("audioUrl", assistantView.getAudioUrl());
                    audioData.put("audioMimeType", assistantView.getAudioMimeType());
                    audioData.put("audioModel", assistantView.getAudioModel());
                    emitter.send(SseEmitter.event().name("audio").data(audioData));
                } else if (ttsFailure != null) {
                    Map<String, Object> err = new LinkedHashMap<>();
                    err.put("code", ttsFailure.getCode());
                    err.put("message", ttsFailure.getMessage());
                    emitter.send(SseEmitter.event().name("audio_error").data(err));
                }

                emitter.send(SseEmitter.event().name("done").data(reply));
                emitter.complete();
            } catch (BusinessException e) {
                sendErrorEvent(emitter, e);
            } catch (Exception e) {
                log.error("Failed to persist streamed AI turn", e);
                sendErrorEvent(emitter, new BusinessException(500, "Failed to persist streamed turn: " + e.getMessage()));
            }
        });
    }

    private void sendErrorEvent(SseEmitter emitter, BusinessException ex) {
        try {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("code", ex.getCode());
            err.put("message", ex.getMessage());
            emitter.send(SseEmitter.event().name("error").data(err));
        } catch (IOException ignore) {
            // client likely gone
        } finally {
            emitter.complete();
        }
    }

    private static class StreamAccumulator {
        String fullContent;
        String resolvedModel;
        String finishReason;
        Integer promptTokens;
        Integer completionTokens;
        Integer totalTokens;
        BusinessException failure;
        volatile boolean clientGone;
    }

    public List<AiVoiceView> listVoices() {
        return audioService.listVoices();
    }

    public MessageAudioResponse synthesizeText(AiTtsRequest req) {
        return audioService.synthesizeText(req);
    }

    public AiChatMessageView regenerateMessageAudio(Long userId,
                                                    Long messageId,
                                                    MessageAudioRegenerateRequest req) {
        AiChatMessage message = messageRepository.findById(messageId)
                .orElseThrow(() -> new BusinessException(404, "Message not found"));
        requireConversation(userId, message.getConversationId());
        if (!AiChatMessage.ROLE_ASSISTANT.equals(message.getRole())) {
            throw new BusinessException(400, "Only assistant messages support audio regeneration");
        }
        String text = trimToNull(message.getContent());
        if (text == null) {
            throw new BusinessException(400, "Message has no text content to synthesize");
        }
        MessageAudioRegenerateRequest payload = req == null ? new MessageAudioRegenerateRequest() : req;
        String ttsModel = modelCatalog.resolveRequestedAudioModel(payload.getTtsModel());
        AiChatUpstreamClient.ChatAudioResult audio = audioService.synthesizeAudio(
                text, ttsModel, payload.getTtsVoice(), payload.getTtsFormat(), payload.getTtsPrompt()
        );
        AiChatMessage saved = transactionTemplate.execute(status -> {
            AiChatMessage current = messageRepository.findById(messageId)
                    .orElseThrow(() -> new BusinessException(404, "Message not found"));
            requireConversation(userId, current.getConversationId());
            current.setAudioModel(ttsModel);
            current.setAudioData(audio.getData());
            current.setAudioMimeType(audio.getMimeType());
            current.setAudioExternalId(audio.getId());
            return messageRepository.save(current);
        });
        return AiChatMessageView.from(saved);
    }

    private PersistedTurn persistSuccessfulTurn(Long userId,
                                                Long conversationId,
                                                String userContent,
                                                String model,
                                                InputAudioPayload inputAudio,
                                                String assistantText,
                                                AiChatUpstreamClient.ChatCompletionResult chatResult,
                                                String ttsModel,
                                                AiChatUpstreamClient.ChatAudioResult responseAudio,
                                                boolean firstTurn) {
        return transactionTemplate.execute(status -> {
            AiConversation conversation = requireConversation(userId, conversationId);
            LocalDateTime now = LocalDateTime.now();

            AiChatMessage userMessage = new AiChatMessage();
            userMessage.setConversationId(conversationId);
            userMessage.setRole(AiChatMessage.ROLE_USER);
            userMessage.setContent(userContent == null ? "" : userContent);
            userMessage.setModel(model);
            applyInputAudio(userMessage, inputAudio);

            AiChatMessage assistantMessage = new AiChatMessage();
            assistantMessage.setConversationId(conversationId);
            assistantMessage.setRole(AiChatMessage.ROLE_ASSISTANT);
            assistantMessage.setContent(assistantText);
            assistantMessage.setModel(chatResult.getModel());
            assistantMessage.setFinishReason(chatResult.getFinishReason());
            assistantMessage.setPromptTokens(chatResult.getPromptTokens());
            assistantMessage.setCompletionTokens(chatResult.getCompletionTokens());
            assistantMessage.setTotalTokens(chatResult.getTotalTokens());
            applyAssistantAudio(assistantMessage, ttsModel, responseAudio);

            if (firstTurn && isDefaultTitle(conversation.getTitle())) {
                conversation.setTitle(buildInitialTitle(userContent, inputAudio));
            }
            conversation.setModel(model);
            conversation.setLastMessagePreview(buildPreview(assistantText, MESSAGE_PREVIEW_LENGTH));
            conversation.setLastMessageAt(now);

            AiChatMessage savedUserMessage = messageRepository.save(userMessage);
            AiChatMessage savedAssistantMessage = messageRepository.save(assistantMessage);
            AiConversation savedConversation = conversationRepository.save(conversation);
            return new PersistedTurn(savedConversation, savedUserMessage, savedAssistantMessage);
        });
    }

    private void applyInputAudio(AiChatMessage message, InputAudioPayload inputAudio) {
        if (inputAudio == null) {
            return;
        }
        message.setAudioSourceUrl(inputAudio.getSourceUrl());
        message.setAudioData(inputAudio.getBase64Data());
        message.setAudioMimeType(inputAudio.getMimeType());
    }

    private void applyAssistantAudio(AiChatMessage message,
                                     String audioModel,
                                     AiChatUpstreamClient.ChatAudioResult responseAudio) {
        if (responseAudio == null) {
            return;
        }
        message.setAudioModel(audioModel);
        message.setAudioData(responseAudio.getData());
        message.setAudioMimeType(responseAudio.getMimeType());
        message.setAudioExternalId(responseAudio.getId());
    }

    private String buildInitialTitle(String userContent, InputAudioPayload inputAudio) {
        if (hasText(userContent)) {
            return buildPreview(userContent, TITLE_PREVIEW_LENGTH);
        }
        if (inputAudio != null) {
            return AUDIO_ONLY_TITLE;
        }
        return DEFAULT_TITLE;
    }

    private AiConversation requireConversation(Long userId, Long conversationId) {
        return conversationRepository.findByIdAndUserId(conversationId, userId)
                .orElseThrow(() -> new BusinessException(404, "Conversation not found"));
    }

    private int safePage(int page) {
        return Math.max(0, page);
    }

    private int safeSize(int size) {
        return Math.min(Math.max(1, size), MAX_PAGE_SIZE);
    }

    /**
     * Loads the most recent N messages of a conversation for inclusion in the
     * upstream chat history. Older messages are dropped to bound payload size
     * and avoid pulling LOB columns (audioData) for every prior turn.
     */
    private List<AiChatMessage> loadRecentHistory(Long conversationId) {
        List<AiChatMessage> recent = messageRepository.findRecentByConversationId(
                conversationId,
                PageRequest.of(0, HISTORY_WINDOW_SIZE)
        );
        java.util.Collections.reverse(recent);
        return recent;
    }

    private boolean isDefaultTitle(String title) {
        return !hasText(title) || DEFAULT_TITLE.equals(title.trim());
    }

    private String buildPreview(String text, int maxLength) {
        String compact = trimToNull(text == null ? null : text.replaceAll("\\s+", " "));
        if (compact == null) {
            return DEFAULT_TITLE;
        }
        if (compact.length() <= maxLength) {
            return compact;
        }
        return compact.substring(0, maxLength) + "...";
    }

    @Getter
    @AllArgsConstructor
    private static class PersistedTurn {
        private final AiConversation conversation;
        private final AiChatMessage userMessage;
        private final AiChatMessage assistantMessage;
    }

    @Getter
    @AllArgsConstructor
    public static class MessageAudioResponse {
        private final byte[] data;
        private final String mimeType;
        private final String filename;
    }
}
