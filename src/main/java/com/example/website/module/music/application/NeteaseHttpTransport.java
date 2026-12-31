package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.config.OkHttpConfig;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Map;

import static com.example.website.module.music.application.MusicValueUtils.asInt;
import static com.example.website.module.music.application.MusicValueUtils.truncate;

@Slf4j
@Component
public class NeteaseHttpTransport {
    private static final String REFERER    = "https://music.163.com";
    private static final String COOKIE     = "os=pc";
    private static final String USER_AGENT = "Mozilla/5.0";
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<Map<String, Object>>() {};

    private final OkHttpClient okHttpClient;
    private final ObjectMapper objectMapper;

    public NeteaseHttpTransport(@Qualifier(OkHttpConfig.CLIENT_MUSIC) OkHttpClient okHttpClient,
            ObjectMapper objectMapper) {
        this.okHttpClient = okHttpClient;
        this.objectMapper = objectMapper;
    }

    Request searchRequest(String baseUrl, String keyword, String type, int offset, int pageSize) {
        HttpUrl url = HttpUrl.parse(baseUrl).newBuilder()
                .addQueryParameter("s", keyword)
                .addQueryParameter("type", type)
                .addQueryParameter("offset", String.valueOf(offset))
                .addQueryParameter("limit", String.valueOf(pageSize))
                .build();
        return new Request.Builder()
                .url(url)
                .header("Referer", REFERER + "/")
                .header("Cookie", COOKIE)
                .header("User-Agent", USER_AGENT)
                .get()
                .build();
    }

    Request officialGet(String url) {
        return new Request.Builder().url(url).header("Referer", REFERER)
                .header("Cookie", COOKIE).header("User-Agent", USER_AGENT).get().build();
    }

    Request officialGet(HttpUrl url) {
        return new Request.Builder().url(url).header("Referer", REFERER)
                .header("Cookie", COOKIE).header("User-Agent", USER_AGENT).get().build();
    }

    /**
     * POSTs {@code payload} to a NetEase endpoint that requires client
     * encryption: eapi first ({@code interface.music.163.com/eapi<path>}),
     * then linuxapi forward. Throws only when both fail.
     */
    Map<String, Object> encryptedPost(String path, Map<String, Object> payload) {
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (IOException | RuntimeException e) {
            // Payload serialization can also fail inside a custom serializer.
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_SEARCH_FAILED,
                    "failed to build netease payload: " + e.getMessage(), e);
        }
        try {
            Request req = new Request.Builder()
                    .url("https://interface.music.163.com/eapi" + path)
                    .header("Referer", REFERER)
                    .header("Cookie", COOKIE)
                    .header("User-Agent", USER_AGENT)
                    .post(new okhttp3.FormBody.Builder()
                            .add("params", NeteaseCrypto.eapiParams(path, json))
                            .build())
                    .build();
            Map<String, Object> result = callJson(req, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
            ensureUpstreamOk(result);
            return result;
        } catch (RuntimeException e) {
            log.warn("Netease eapi {} failed, trying linuxapi: {}", path, e.getMessage());
        }
        Request req = new Request.Builder()
                .url("https://music.163.com/api/linux/forward")
                .header("Referer", REFERER)
                .header("Cookie", COOKIE)
                .header("User-Agent", USER_AGENT)
                .post(new okhttp3.FormBody.Builder()
                        .add("eparams", NeteaseCrypto.linuxApiEparams(path, json))
                        .build())
                .build();
        Map<String, Object> result = callJson(req, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
        ensureUpstreamOk(result);
        return result;
    }

    private void ensureUpstreamOk(Map<String, Object> json) {
        Integer code = json == null ? null : asInt(json.get("code"));
        if (code != null && code != 200) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_SEARCH_FAILED,
                    "netease upstream business error code=" + code);
        }
    }

    Map<String, Object> callJson(Request req, MusicErrorCode onFail) {
        Call call = okHttpClient.newCall(req);
        MusicRequestBudget.constrainToRemaining(call);
        try (Response resp = call.execute()) {
            ResponseBody rb = resp.body();
            String raw = rb == null ? "" : rb.string();
            if (!resp.isSuccessful()) {
                log.warn("Netease upstream non-2xx status={} body={}", resp.code(), truncate(raw));
                throw new MusicBusinessException(onFail,
                        "netease upstream returned " + resp.code());
            }
            return objectMapper.readValue(raw, MAP_TYPE);
        } catch (IOException e) {
            log.warn("Netease upstream I/O failed: {}", e.getMessage());
            throw new MusicBusinessException(onFail, "netease upstream I/O failed: " + e.getMessage(), e);
        } catch (MusicBusinessException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("Netease upstream parse failed: {}", e.getMessage());
            throw new MusicBusinessException(onFail, "netease upstream parse failed: " + e.getMessage(), e);
        }
    }
}
