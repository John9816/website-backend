package com.example.website.module.images.application;

import com.example.website.module.settings.application.SysConfigService;
import com.example.website.common.BusinessException;
import com.example.website.config.OkHttpConfig;
import com.example.website.module.images.api.dto.ImageEditRequest;
import com.example.website.module.images.api.dto.ImageGenerateRequest;
import com.example.website.module.images.api.dto.ImageGenerationsResponse;
import com.example.website.module.images.api.dto.ImageModelView;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;

@Slf4j
@Service
public class ImageService {

    public static final String CFG_BASE_URL    = "image.api.baseUrl";
    public static final String CFG_API_KEY     = "image.api.key";
    public static final String CFG_MODEL       = "image.api.model";
    public static final String CFG_EDIT_BASE_URL = "image.edit.api.baseUrl";
    public static final String CFG_UPLOAD_DIR  = "image.upload.dir";
    public static final String CFG_REMOTE_URL_MODE = "image.persist.remote-url-mode";

    private final SysConfigService configService;
    private final Executor imageGenSubExecutor;
    private final ImageRequestFactory requests;
    private final ImageUpstreamClient upstream;

    public ImageService(SysConfigService configService,
            @Qualifier(OkHttpConfig.CLIENT_IMAGE_UPSTREAM) OkHttpClient okHttpClient,
            ObjectMapper objectMapper, @Qualifier("imageGenSubExecutor") Executor imageGenSubExecutor) {
        this.configService = configService;
        this.imageGenSubExecutor = imageGenSubExecutor;
        this.requests = new ImageRequestFactory(objectMapper);
        this.upstream = new ImageUpstreamClient(okHttpClient, new ImageResponseParser(objectMapper));
    }

    public String resolveModel(String requestedModel) {
        if (requestedModel != null && !requestedModel.trim().isEmpty()) {
            return requestedModel.trim();
        }
        return configService.getValueOrThrow(CFG_MODEL);
    }

    public List<ImageModelView> listModels() {
        String baseUrl = configService.getValueOrThrow(CFG_BASE_URL);
        String apiKey = configService.getValueOrThrow(CFG_API_KEY);
        return upstream.listModels(requests.deriveModelsEndpoint(baseUrl), apiKey);
    }

    public ImageGenerationsResponse generate(ImageGenerateRequest req) {
        String baseUrl = configService.getValueOrThrow(CFG_BASE_URL);
        String apiKey  = configService.getValueOrThrow(CFG_API_KEY);
        String model   = resolveModel(req.getModel());
        int n = req.getN() != null ? req.getN() : 1;

        boolean imagesEndpoint = requests.isImagesEndpoint(baseUrl);
        String requestUrl = baseUrl;
        if (!imagesEndpoint && requests.isChatCompletionsEndpoint(baseUrl) && requests.isGptImageModel(model)) {
            requestUrl = requests.deriveImagesEndpoint(baseUrl);
            imagesEndpoint = true;
            log.info("Auto-routing image model {} from {} to {}", model, baseUrl, requestUrl);
        }

        if (imagesEndpoint) {
            return generateImagesEndpoint(requestUrl, apiKey, model, req.getPrompt(), n, req.getSize());
        }
        return generateChatEndpoint(requestUrl, apiKey, model, req.getPrompt(), n, req.getSize());
    }

    public ImageGenerationsResponse edit(ImageEditRequest req) {
        String baseUrl = configService.getValue(CFG_EDIT_BASE_URL)
                .filter(v -> v != null && !v.trim().isEmpty())
                .orElseGet(() -> requests.deriveEditsEndpoint(configService.getValueOrThrow(CFG_BASE_URL)));
        String apiKey = configService.getValueOrThrow(CFG_API_KEY);
        String model = resolveModel(req.getModel());
        int n = req.getN() != null ? req.getN() : 1;

        ImageGenerationsResponse parsed = upstream.edit(baseUrl, apiKey, model,
                requests.buildEditMultipartBody(model, req, n));
        if (parsed != null) {
            return parsed;
        }
        throw new BusinessException(502, "Upstream returned no edited image URL");
    }

    private ImageGenerationsResponse generateImagesEndpoint(String url, String apiKey, String model,
                                                            String prompt, int n, String size) {
        String bodyJson = requests.buildImagesBody(model, prompt, n, size);
        String fallbackBodyJson = requests.buildMinimalImagesBody(model, prompt, n);
        boolean hasSize = size != null && !size.isEmpty();

        try {
            ImageGenerationsResponse parsed = upstream.generate(url, apiKey, model, bodyJson);
            if (parsed != null) return parsed;
        } catch (BusinessException e) {
            // Distributor / model routing failures will not succeed by dropping size — fail fast
            // so content-factory can fall back to open images instead of multi-minute retries.
            if (!hasSize || isNonRetriableImageUpstream(e.getMessage())) {
                throw e;
            }
            log.warn("Primary images request with size failed. Retrying with minimal body: {}", e.getMessage());
            ImageGenerationsResponse parsed = upstream.generate(url, apiKey, model, fallbackBodyJson);
            if (parsed != null) return parsed;
            throw e;
        }

        log.warn("Primary images request returned no image. Retrying with minimal body.");
        ImageGenerationsResponse parsed = upstream.generate(url, apiKey, model, fallbackBodyJson);
        if (parsed != null) return parsed;

        throw new BusinessException(502, "Upstream returned no image URL");
    }

    /** True when retrying a different request body cannot fix the upstream routing error. */
    private boolean isNonRetriableImageUpstream(String message) {
        if (message == null || message.trim().isEmpty()) {
            return false;
        }
        String text = message.toLowerCase();
        return text.contains("无可用渠道")
                || text.contains("model_not_found")
                || text.contains("无效的令牌")
                || text.contains("invalid api key")
                || text.contains("incorrect api key")
                || text.contains("unauthorized")
                || text.contains("authentication");
    }

    private ImageGenerationsResponse generateChatEndpoint(String url, String apiKey, String model,
                                                          String prompt, int n, String size) {
        String effectivePrompt = requests.buildPromptWithSize(prompt, size);
        List<CompletableFuture<ImageGenerationsResponse.ImageDataItem>> futures = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            futures.add(CompletableFuture.supplyAsync(() -> {
                String bodyJson = requests.buildChatBody(model, effectivePrompt);
                return upstream.chat(url, apiKey, bodyJson);
            }, imageGenSubExecutor));
        }

        List<ImageGenerationsResponse.ImageDataItem> data;
        try {
            data = CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                    .thenApply(v -> futures.stream()
                            .map(CompletableFuture::join)
                            .collect(Collectors.toList()))
                    .get();
        } catch (InterruptedException | ExecutionException | CancellationException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.error("Concurrent chat image generation failed", e);
            throw new BusinessException(502, "Concurrent image generation failed: " + e.getMessage());
        }

        long failed = data.stream().filter(d -> d.getUrl() == null).count();
        if (failed == data.size()) {
            throw new BusinessException(502, "All concurrent image requests returned no image URL");
        }
        if (failed > 0) {
            log.warn("{}/{} concurrent image requests returned no URL", failed, data.size());
        }

        return new ImageGenerationsResponse(
                Instant.now().getEpochSecond(), model, data, null);
    }
}
