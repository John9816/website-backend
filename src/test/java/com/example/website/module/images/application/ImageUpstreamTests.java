package com.example.website.module.images.application;

import com.example.website.common.BusinessException;
import com.example.website.module.images.api.dto.ImageEditRequest;
import com.example.website.module.images.api.dto.ImageGenerationsResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

class ImageUpstreamTests {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ImageRequestFactory requests = new ImageRequestFactory(mapper);
    private final ImageResponseParser parser = new ImageResponseParser(mapper);

    @Test
    void minimalRetryDropsSizeAndAutoQualityButKeepsCountAndFormat() throws IOException {
        JsonNode full = mapper.readTree(requests.buildImagesBody("gpt-image-2", "sky", 2, "512x512"));
        JsonNode retry = mapper.readTree(requests.buildMinimalImagesBody("gpt-image-2", "sky", 2));
        assertEquals("512x512", full.path("size").asText());
        assertEquals("auto", full.path("quality").asText());
        assertFalse(retry.has("size"));
        assertFalse(retry.has("quality"));
        assertEquals(2, retry.path("n").asInt());
        assertEquals("url", retry.path("response_format").asText());
    }

    @Test
    void editSanitizesFilenameAndOmitsEmptyMask() throws IOException {
        ImageEditRequest edit = new ImageEditRequest();
        edit.setPrompt("sky");
        edit.setImageBytes(new byte[]{1});
        edit.setImageFilename("folder/sub\\input.png");
        edit.setMaskBytes(new byte[0]);
        Buffer buffer = new Buffer();
        requests.buildEditMultipartBody("model", edit, 1).writeTo(buffer);
        String body = buffer.readUtf8();
        assertTrue(body.contains("filename=\"folder_sub_input.png\""));
        assertTrue(body.contains("Content-Type: image/png"));
        assertFalse(body.contains("name=\"mask\""));
    }

    @Test
    void chatJoinsSplitMarkdownAndSkipsMalformedEvents() {
        String stream = "data: {\"choices\":[{\"delta\":{\"content\":\"![a](https://example.test/\"}}]}\n"
                + "data: malformed\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"sky.png)\"}}]}\ndata: [DONE]";
        assertEquals("https://example.test/sky.png", parser.parseChatResponse(stream, 200).getUrl());
    }

    @Test
    void imageItemsPreferUrlAndKeepBase64ForStorage() {
        ImageGenerationsResponse response = parser.parseImagesResponse("model",
                "{\"data\":[{\"url\":\"remote\",\"b64_json\":\"YQ==\"},{\"b64_json\":\"Yg==\"}]}", 200);
        assertEquals("remote", response.getData().get(0).getUrl());
        assertEquals("YQ==", response.getData().get(0).getB64Json());
        assertEquals("data:image/png;base64,Yg==", response.getData().get(1).getUrl());
    }

    @Test
    void modelListPreservesUpstreamErrorBeforeGenericHttpStatus() {
        OkHttpClient http = new OkHttpClient.Builder().addInterceptor(chain -> {
            assertEquals("GET", chain.request().method());
            assertEquals("/v1/models", chain.request().url().encodedPath());
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(403).message("Denied")
                    .body(ResponseBody.create("{\"error\":{\"message\":\"denied\"}}", null)).build();
        }).build();
        ImageUpstreamClient upstream = new ImageUpstreamClient(http, parser);
        String url = requests.deriveModelsEndpoint("https://example.test/v1/chat/completions");
        BusinessException error = assertThrows(BusinessException.class, () -> upstream.listModels(url, ""));
        assertEquals("Upstream error: denied", error.getMessage());
    }
}
