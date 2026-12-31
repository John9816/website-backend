package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.config.OkHttpConfig;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.example.website.module.music.application.MusicValueUtils.asInt;
import static com.example.website.module.music.application.MusicValueUtils.asMap;
import static com.example.website.module.music.application.MusicValueUtils.asString;
import static com.example.website.module.music.application.MusicValueUtils.firstNonEmpty;
import static com.example.website.module.music.application.MusicValueUtils.truncate;

@Slf4j
@Component
public class QqHttpTransport {
    private static final String MUSIC_U_URL = "https://u.y.qq.com/cgi-bin/musicu.fcg";
    static final String REFERER = "https://y.qq.com/";
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<Map<String, Object>>() {};

    private final OkHttpClient okHttpClient;
    private final ObjectMapper objectMapper;

    public QqHttpTransport(@Qualifier(OkHttpConfig.CLIENT_MUSIC) OkHttpClient okHttpClient, ObjectMapper objectMapper) {
        this.okHttpClient = okHttpClient;
        this.objectMapper = objectMapper;
    }

    Map<String, Object> musicUPost(Map<String, Object> body, MusicErrorCode onFail) {
        String bodyJson;
        try {
            bodyJson = encodeMusicUBody(body);
        } catch (IOException | RuntimeException e) {
            // Keep the upstream error mapping for writer setup and serialization failures.
            throw new MusicBusinessException(onFail,
                    "failed to build qq musicu body: " + e.getMessage(), e);
        }
        Map<String, Object> json = callJson(musicURequest(bodyJson), onFail);
        ensureMusicUSuccess(json, onFail);
        return json;
    }

    // Song detail is best-effort and reads track_info even when QQ reports a business error.
    Request songInfoRequest(Map<String, Object> body) {
        String bodyJson;
        try {
            bodyJson = encodeMusicUBody(body);
        } catch (IOException | RuntimeException e) {
            log.debug("QQ songInfo body build failed: {}", e.getMessage());
            return null;
        }
        return musicURequest(bodyJson);
    }

    private String encodeMusicUBody(Map<String, Object> body) throws IOException {
        return objectMapper.writer().with(JsonGenerator.Feature.ESCAPE_NON_ASCII).writeValueAsString(body);
    }

    private Request musicURequest(String bodyJson) {
        HttpUrl url = HttpUrl.parse(MUSIC_U_URL).newBuilder()
                .addQueryParameter("loginUin", "0")
                .addQueryParameter("hostUin", "0")
                .addQueryParameter("format", "json")
                .addQueryParameter("inCharset", "utf-8")
                .addQueryParameter("outCharset", "utf-8")
                .addQueryParameter("notice", "0")
                .addQueryParameter("platform", "wk_v15.json")
                .addQueryParameter("needNewCode", "0")
                .build();
        return new Request.Builder()
                .url(url)
                .header("Referer", REFERER)
                .header("User-Agent", "Mozilla/5.0")
                .header("Accept", "application/json")
                .post(RequestBody.create(bodyJson, JSON))
                .build();
    }

    Map<String, Object> callJson(Request req, MusicErrorCode onFail) {
        Call call = okHttpClient.newCall(req);
        MusicRequestBudget.constrain(call, 5, TimeUnit.SECONDS);
        return execute(call, onFail, false);
    }

    Map<String, Object> callJsonp(Request req, MusicErrorCode onFail) {
        Call call = okHttpClient.newCall(req);
        MusicRequestBudget.constrainToRemaining(call);
        return execute(call, onFail, true);
    }

    private Map<String, Object> execute(Call call, MusicErrorCode onFail, boolean jsonp) {
        try (Response resp = call.execute()) {
            ResponseBody rb = resp.body();
            String raw = rb == null ? "" : rb.string();
            if (!resp.isSuccessful()) {
                log.warn("QQ upstream non-2xx status={} body={}", resp.code(), truncate(raw));
                throw new MusicBusinessException(onFail,
                        "qq upstream returned " + resp.code());
            }
            return objectMapper.readValue(jsonp ? stripJsonp(raw) : raw, MAP_TYPE);
        } catch (IOException e) {
            log.warn("QQ upstream I/O failed: {}", e.getMessage());
            throw new MusicBusinessException(onFail, "qq upstream I/O failed: " + e.getMessage(), e);
        } catch (MusicBusinessException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("QQ upstream parse failed: {}", e.getMessage());
            throw new MusicBusinessException(onFail, "qq upstream parse failed: " + e.getMessage(), e);
        }
    }

    private static String stripJsonp(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int start = s.indexOf('(');
        int end = s.lastIndexOf(')');
        if (start >= 0 && end > start) {
            return s.substring(start + 1, end);
        }
        return s;
    }

    /**
     * musicu.fcg responses wrap payloads under {@code req_1.data}, but some
     * modules add a further {@code data} nesting. Strip both layers so callers
     * get a merged view of the outer and inner maps. Some QQ modules place
     * metadata in {@code req_1.data.data} but keep sibling arrays such as
     * {@code songInfoList} directly under {@code req_1.data}; those siblings
     * must not be discarded.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> unwrapMusicUData(Map<String, Object> json) {
        Object req1 = json.get("req_1");
        if (!(req1 instanceof Map)) return null;
        Object data = ((Map<?, ?>) req1).get("data");
        if (!(data instanceof Map)) return null;
        Object inner = ((Map<?, ?>) data).get("data");
        if (!(inner instanceof Map)) return (Map<String, Object>) data;

        Map<String, Object> merged = new LinkedHashMap<>((Map<String, Object>) data);
        merged.putAll((Map<String, Object>) inner);
        return merged;
    }

    private void ensureMusicUSuccess(Map<String, Object> json, MusicErrorCode onFail) {
        Integer code = asInt(json.get("code"));
        if (code != null && code != 0) {
            throw new MusicBusinessException(onFail, "qq musicu business error code=" + code);
        }

        Map<String, Object> req1 = asMap(json.get("req_1"));
        if (req1 == null) return;

        Integer req1Code = asInt(req1.get("code"));
        if (req1Code == null || req1Code == 0) return;

        String message = firstNonEmpty(
                asString(req1.get("message")),
                asString(req1.get("msg")),
                asString(json.get("message")));
        if (message == null || message.isEmpty()) {
            throw new MusicBusinessException(onFail, "qq musicu business error req_1.code=" + req1Code);
        }
        throw new MusicBusinessException(onFail,
                "qq musicu business error req_1.code=" + req1Code + ", message=" + message);
    }

    static void ensureQqJsonSuccess(Map<String, Object> json, MusicErrorCode onFail) {
        Integer code = asInt(json.get("code"));
        Integer subcode = asInt(json.get("subcode"));
        if ((code == null || code == 0) && (subcode == null || subcode == 0)) return;

        String message = firstNonEmpty(
                asString(json.get("msg")),
                asString(json.get("message")));
        if (message == null || message.isEmpty()) {
            throw new MusicBusinessException(onFail,
                    "qq upstream business error code=" + code + ", subcode=" + subcode);
        }
        throw new MusicBusinessException(onFail,
                "qq upstream business error code=" + code + ", subcode=" + subcode + ", message=" + message);
    }
}
