package com.example.website.module.images.application;

import com.example.website.common.BusinessException;
import com.example.website.module.images.api.dto.ImageGenerationsResponse;
import com.example.website.module.images.api.dto.ImageModelView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.IOException;
import java.util.List;

@Slf4j
@RequiredArgsConstructor
final class ImageUpstreamClient {
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private final OkHttpClient okHttpClient;
    private final ImageResponseParser parser;

    List<ImageModelView> listModels(String requestUrl, String apiKey) {
        Request request = new Request.Builder()
                .url(requestUrl)
                .header("Authorization", "Bearer " + apiKey)
                .header("Accept", "application/json")
                .get()
                .build();

        String rawBody;
        int status;
        try (Response response = okHttpClient.newCall(request).execute()) {
            status = response.code();
            ResponseBody rb = response.body();
            rawBody = rb == null ? "" : rb.string();
        } catch (IOException e) {
            log.error("Image model list upstream I/O failed", e);
            throw new BusinessException(502, "Upstream image model API I/O failed: " + e.getMessage());
        }

        if (rawBody == null || rawBody.isEmpty()) {
            throw new BusinessException(502, "Empty response from image model API (status=" + status + ")");
        }
        return parser.parseModels(rawBody, status);
    }

    ImageGenerationsResponse generate(String url, String apiKey, String model, String bodyJson) {
        UpstreamCallResult result = callUpstream(url, apiKey, true, bodyJson);
        return parser.parseImagesResponse(model, result.rawBody, result.status);
    }

    ImageGenerationsResponse.ImageDataItem chat(String url, String apiKey, String bodyJson) {
        UpstreamCallResult result = callUpstream(url, apiKey, false, bodyJson);
        return parser.parseChatResponse(result.rawBody, result.status);
    }

    ImageGenerationsResponse edit(String requestUrl, String apiKey, String model, RequestBody body) {
        Request request = new Request.Builder()
                .url(requestUrl)
                .header("Authorization", "Bearer " + apiKey)
                .header("Accept", "application/json")
                .post(body)
                .build();

        String rawBody;
        int status;
        try (Response response = okHttpClient.newCall(request).execute()) {
            status = response.code();
            ResponseBody rb = response.body();
            rawBody = rb == null ? "" : rb.string();
        } catch (IOException e) {
            log.error("Image edit upstream I/O failed", e);
            throw new BusinessException(502, "Upstream image edit API I/O failed: " + e.getMessage());
        }

        if (rawBody == null || rawBody.isEmpty()) {
            throw new BusinessException(502, "Empty response from upstream (status=" + status + ")");
        }
        return parser.parseImagesResponse(model, rawBody, status);
    }

    private UpstreamCallResult callUpstream(String requestUrl, String apiKey, boolean imagesEndpoint, String bodyJson) {
        Request request = new Request.Builder()
                .url(requestUrl)
                .header("Authorization", "Bearer " + apiKey)
                .header("Accept", imagesEndpoint ? "application/json" : "*/*")
                .post(RequestBody.create(bodyJson, JSON))
                .build();

        String rawBody;
        int status;
        try (Response response = okHttpClient.newCall(request).execute()) {
            status = response.code();
            ResponseBody rb = response.body();
            rawBody = rb == null ? "" : rb.string();
        } catch (IOException e) {
            log.error("Image generation upstream I/O failed", e);
            throw new BusinessException(502, "Upstream image API I/O failed: " + e.getMessage());
        }

        if (rawBody == null || rawBody.isEmpty()) {
            throw new BusinessException(502, "Empty response from upstream (status=" + status + ")");
        }
        return new UpstreamCallResult(status, rawBody);
    }

    private static final class UpstreamCallResult {
        private final int status;
        private final String rawBody;

        private UpstreamCallResult(int status, String rawBody) {
            this.status = status;
            this.rawBody = rawBody;
        }
    }
}
