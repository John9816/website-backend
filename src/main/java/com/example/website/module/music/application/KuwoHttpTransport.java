package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.config.OkHttpConfig;
import com.example.website.module.music.api.dto.LyricInfo;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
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
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.example.website.module.music.application.MusicValueUtils.truncate;

@Slf4j
@Component
public class KuwoHttpTransport {
    private static final String SEARCH_URL = "http://search.kuwo.cn/r.s";
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<Map<String, Object>>() {};

    private final OkHttpClient okHttpClient;
    private final ObjectMapper objectMapper;

    public KuwoHttpTransport(@Qualifier(OkHttpConfig.CLIENT_MUSIC) OkHttpClient okHttpClient,
            ObjectMapper objectMapper) {
        this.okHttpClient = okHttpClient;
        this.objectMapper = objectMapper;
    }

    KuwoCoverResolver createCoverResolver(MusicMetrics metrics) {
        return new KuwoCoverResolver(okHttpClient, metrics);
    }

    LyricInfo enhancedLyric(String id) throws IOException {
        HttpUrl url = HttpUrl.parse("https://newlyric.kuwo.cn/newlyric.lrc").newBuilder()
                .query(WordLyricCodec.kuwoQuery(id)).build();
        Request request = new Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").get().build();
        Call call = okHttpClient.newCall(request);
        MusicRequestBudget.constrain(call, 5, TimeUnit.SECONDS);
        try (Response response = call.execute()) {
            if (response.isSuccessful() && response.body() != null) {
                return WordLyricCodec.decodeKuwo(WordLyricCodec.readLimited(response.body().byteStream()));
            }
            return null;
        }
    }

    Request searchRequest(String keyword, String type, int page, int pageSize) {
        int pn = Math.max(0, page - 1);
        HttpUrl url = HttpUrl.parse(SEARCH_URL).newBuilder()
                .addQueryParameter("client", "kt")
                .addQueryParameter("all", keyword)
                .addQueryParameter("pn", String.valueOf(pn))
                .addQueryParameter("rn", String.valueOf(pageSize))
                .addQueryParameter("ft", type)
                .addQueryParameter("encoding", "utf8")
                .addQueryParameter("rformat", "json")
                .addQueryParameter("vipver", "MUSIC_9.0.5.0_W1")
                .addQueryParameter("newver", "1")
                .build();

        return jsonRequest(url);
    }

    Request jsonRequest(HttpUrl url) {
        return new Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("User-Agent", "Mozilla/5.0")
                .get()
                .build();
    }

    Request catalogRequest(String type, String albumId, String artistId, int page, int pageSize) {
        HttpUrl.Builder url = HttpUrl.parse(SEARCH_URL).newBuilder()
                .addQueryParameter("stype", type)
                .addQueryParameter("pn", String.valueOf(Math.max(0, page - 1)))
                .addQueryParameter("rn", String.valueOf(pageSize))
                .addQueryParameter("encoding", "utf8")
                .addQueryParameter("rformat", "json")
                .addQueryParameter("vipver", "MUSIC_9.0.5.0_W1")
                .addQueryParameter("newver", "1");
        if (albumId != null) url.addQueryParameter("albumid", albumId);
        if (artistId != null) url.addQueryParameter("artistid", artistId);
        return jsonRequest(url.build());
    }

    Map<String, Object> collectionSearch(Request req) {
        Call call = okHttpClient.newCall(req);
        MusicRequestBudget.constrainToRemaining(call);
        try (Response resp = call.execute()) {
            String raw = resp.body() == null ? "" : resp.body().string();
            if (!resp.isSuccessful()) throw new MusicBusinessException(MusicErrorCode.UPSTREAM_SEARCH_FAILED, "kuwo upstream returned " + resp.code());
            return decodePayload(raw);
        } catch (IOException e) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_SEARCH_FAILED, "kuwo collection search failed: " + e.getMessage(), e);
        }
    }

    Map<String, Object> artistSearch(String name) throws IOException {
        Request request = searchRequest(name, "artist", 1, 5);
        Call call = okHttpClient.newCall(request);
        MusicRequestBudget.constrainToRemaining(call);
        try (Response response = call.execute()) {
            String raw = response.body() == null ? "" : response.body().string();
            if (!response.isSuccessful()) return Collections.emptyMap();
            return decodePayload(raw);
        }
    }

    // Song info uses strict JSON only. Missing metadata is non-fatal.
    Map<String, Object> songInfo(Request req, String id) {
        String raw;
        Call call = okHttpClient.newCall(req);
        MusicRequestBudget.constrainToRemaining(call);
        try (Response resp = call.execute()) {
            ResponseBody rb = resp.body();
            raw = rb == null ? "" : rb.string();
            if (!resp.isSuccessful()) {
                log.debug("Kuwo songInfo non-2xx for id={}: status={}", id, resp.code());
                return Collections.emptyMap();
            }
        } catch (IOException e) {
            log.debug("Kuwo songInfo I/O failed for id={}: {}", id, e.getMessage());
            return Collections.emptyMap();
        }

        try {
            return objectMapper.readValue(raw, MAP_TYPE);
        } catch (JsonProcessingException e) {
            log.debug("Kuwo song metadata unavailable: {}", e.getClass().getSimpleName());
            return Collections.emptyMap();
        }
    }

    Map<String, Object> callJson(Request req, MusicErrorCode onFail) {
        String raw;
        Call call = okHttpClient.newCall(req);
        MusicRequestBudget.constrainToRemaining(call);
        try (Response resp = call.execute()) {
            ResponseBody rb = resp.body();
            raw = rb == null ? "" : rb.string();
            if (!resp.isSuccessful()) {
                log.warn("Kuwo upstream non-2xx status={} body={}", resp.code(), truncate(raw));
                throw new MusicBusinessException(onFail, "kuwo upstream returned " + resp.code());
            }
        } catch (IOException e) {
            log.warn("Kuwo upstream I/O failed: {}", e.getMessage());
            throw new MusicBusinessException(onFail, "kuwo upstream I/O failed: " + e.getMessage(), e);
        }
        try {
            return decodePayload(raw);
        } catch (IOException | RuntimeException e) {
            log.warn("Kuwo upstream parse failed: {}", truncate(raw));
            throw new MusicBusinessException(onFail, "kuwo upstream parse failed: " + e.getMessage(), e);
        }
    }

    private Map<String, Object> decodePayload(String raw) throws IOException {
        try {
            return objectMapper.readValue(raw, MAP_TYPE);
        } catch (JsonProcessingException ignored) {
            // Some Kuwo responses use single quotes. Retry with the relaxed parser.
            ObjectMapper relaxed = objectMapper.copy();
            relaxed.configure(JsonParser.Feature.ALLOW_SINGLE_QUOTES, true);
            return relaxed.readValue(raw, MAP_TYPE);
        }
    }
}
