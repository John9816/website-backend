package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.IOException;
import java.io.InterruptedIOException;

/** TuneFree v1 parsing, redirects and audio requests on the same configured client. */
final class QishuiPlaybackClient {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(QishuiStreamService.class);
    private static final String PARSE_URL = "https://tunefree.sayqz.com/v1/parse";
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    static final long MAX_AUDIO_BYTES = 48L * 1024 * 1024;   // guard against runaway responses

    private final TuneFreeV1AuthService auth;
    private final OkHttpClient http;
    private final ObjectMapper mapper;

    QishuiPlaybackClient(TuneFreeV1AuthService auth, OkHttpClient http, ObjectMapper mapper) {
        this.auth = auth;
        this.http = http;
        this.mapper = mapper;
    }

    ParseResult parseWithRetry(String trackId, String quality) {
        try {
            return parse(trackId, quality, auth.getToken());
        } catch (MusicBusinessException first) {
            // Only a rejected/expired token (HTTP 401/403 -> MISSING_UPSTREAM_TOKEN) is worth a
            // re-login + retry. Errors like HTTP 422 (upstream rejected the request) or a timeout
            // will NOT be fixed by logging in again — retrying only adds a full extra round trip
            // and hammers the upstream. Fail fast so the hedge layer can promote the next resolver
            // immediately, keeping source fallback imperceptible to the listener.
            if (first.getErrorCode() == MusicErrorCode.MISSING_UPSTREAM_TOKEN) {
                log.info("Qishui parse token rejected, retrying once with a fresh v1 token: {}", first.getMessage());
                auth.invalidate();
                return parse(trackId, quality, auth.getToken());
            }
            log.warn("Qishui parse failed fast (no re-login retry): {}", first.getMessage());
            throw first;
        }
    }

    private ParseResult parse(String trackId, String quality, String token) {
        JsonNode body = mapper.createObjectNode()
                .put("source", "qs")
                .put("trackId", trackId)
                .put("quality", quality);
        Request req = new Request.Builder()
                .url(PARSE_URL)
                .header("User-Agent", "tunefree-next-bff/1.0")
                .header("Authorization", "Bearer " + token)
                .post(RequestBody.create(JSON, body.toString()))
                .build();
        JsonNode root;
        try (Response resp = http.newCall(req).execute()) {
            ResponseBody rb = resp.body();
            String raw = rb == null ? "" : rb.string();
            if (resp.code() == 401 || resp.code() == 403) {
                auth.invalidate();
                throw new MusicBusinessException(MusicErrorCode.MISSING_UPSTREAM_TOKEN,
                        "TuneFree v1 rejected the access token (HTTP " + resp.code() + ")");
            }
            if (resp.code() < 200 || resp.code() >= 300) {
                throw new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAY_FAILED,
                        "TuneFree v1 parse returned HTTP " + resp.code());
            }
            root = mapper.readTree(raw);
        } catch (InterruptedIOException e) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_TIMEOUT,
                    "TuneFree v1 parse timed out", e);
        } catch (IOException e) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAY_FAILED,
                    "TuneFree v1 parse I/O failed: " + e.getMessage(), e);
        }
        if (root == null || !root.path("success").asBoolean(false)) {
            String code = root == null ? "?" : root.path("error").path("code").asText("?");
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAY_FAILED,
                    "TuneFree v1 parse rejected: " + code);
        }
        JsonNode data = root.path("data");
        String playUrl = data.path("playUrl").asText("");
        JsonNode encryption = data.path("encryption");
        String playAuth = null;
        if (encryption.isObject()) {
            for (String field : new String[] {"spadeA", "spade_a", "SpadeA", "playAuth", "play_auth"}) {
                if (encryption.path(field).isTextual() && !encryption.path(field).asText("").isEmpty()) {
                    playAuth = encryption.path(field).asText();
                    break;
                }
            }
        }
        if (playUrl.isEmpty() || playAuth == null) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAY_FAILED,
                    "TuneFree v1 parse response missing playUrl or play auth");
        }
        if (!playUrl.startsWith("https://") && !playUrl.startsWith("http://")) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAY_FAILED,
                    "TuneFree v1 returned an invalid play URL");
        }
        return new ParseResult(playUrl, playAuth);
    }

    /** Reads the 302 Location without downloading the body. */
    String resolveRedirect(String playUrl) throws IOException {
        Request req = new Request.Builder().url(playUrl)
                .header("User-Agent", "tunefree-next-bff/1.0").get().build();
        OkHttpClient noFollow = http.newBuilder()
                .followRedirects(false).followSslRedirects(false).build();
        try (Response r = noFollow.newCall(req).execute()) {
            if ((r.code() == 301 || r.code() == 302) && r.header("Location") != null) {
                return r.header("Location");
            }
            return r.request().url().toString();
        }
    }

    Response openAudio(String url) throws IOException {
        Request req = new Request.Builder().url(url)
                .header("User-Agent", "tunefree-next-bff/1.0")
                .get().build();
        return http.newCall(req).execute();
    }

    byte[] download(String url) {
        try (Response resp = openAudio(url)) {
            ResponseBody rb = resp.body();
            if (resp.code() < 200 || resp.code() >= 300 || rb == null) {
                throw new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAY_FAILED,
                        "Qishui audio download returned HTTP " + resp.code());
            }
            long declared = rb.contentLength();
            if (declared > MAX_AUDIO_BYTES) {
                throw new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAY_FAILED,
                        "Qishui audio exceeds size limit");
            }
            byte[] data = rb.bytes();
            if (data.length > MAX_AUDIO_BYTES) {
                throw new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAY_FAILED,
                        "Qishui audio exceeds size limit");
            }
            return data;
        } catch (InterruptedIOException e) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_TIMEOUT,
                    "Qishui audio download timed out", e);
        } catch (IOException e) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAY_FAILED,
                    "Qishui audio download failed: " + e.getMessage(), e);
        }
    }

    static final class ParseResult {
        final String playUrl;
        final String playAuth;

        ParseResult(String playUrl, String playAuth) {
            this.playUrl = playUrl;
            this.playAuth = playAuth;
        }
    }
}
