package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.config.OkHttpConfig;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * Personalized QQ Music daily recommendations (每日30首), read with the user's bound credential.
 * Uses the lightweight Android comm (authst=musickey) verified by qqmusic-api-enhanced.
 */
@Service
public class QqDiscoveryService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(QqDiscoveryService.class);
    private static final String MUSICU = "https://u.y.qq.com/cgi-bin/musicu.fcg";
    private static final String UA = "QQMusic 14090008(android 13)";
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private final QqCredentialStore store;
    private final ObjectMapper mapper;
    private final MusicCache cache;
    private final Executor musicDiscoveryExecutor;
    private final OkHttpClient http;

    public QqDiscoveryService(QqCredentialStore store, ObjectMapper mapper, MusicCache cache,
                              @Qualifier(OkHttpConfig.EXECUTOR_MUSIC_DISCOVERY) Executor musicDiscoveryExecutor,
                              @Qualifier(OkHttpConfig.CLIENT_MUSIC) OkHttpClient musicHttpClient) {
        this.store = store;
        this.cache = cache;
        this.mapper = mapper;
        this.musicDiscoveryExecutor = musicDiscoveryExecutor;
        this.http = musicHttpClient.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .build();
    }

    /** Returns the 30 daily songs for the bound QQ account. Throws 1003 if not bound. */
    public List<SongSearchItem> dailySongs(Long userId) {
        String cacheKey = "music:qq:daily:" + userId;
        @SuppressWarnings("unchecked")
        List<SongSearchItem> cached = cache.get(cacheKey, List.class);
        if (cached != null) return cached;
        QqCredential c = credential(userId);
        String body = "{\"comm\":{" + androidComm(c) + "},\"req_0\":{\"module\":\"music.srfDissInfo.aiDissInfo\","
                + "\"method\":\"uniform_get_Dissinfo\",\"param\":{\"dirid\":202,\"optype\":3,"
                + "\"tag\":1,\"userinfo\":0,\"pic_dpi\":300}}}";
        Request req = new Request.Builder().url(MUSICU)
                .header("User-Agent", UA)
                .header("Referer", "https://y.qq.com/")
                .post(RequestBody.create(body, JSON)).build();
        try (Response resp = http.newCall(req).execute()) {
            if (resp.body() == null) throw upstream("empty response");
            JsonNode root = mapper.readTree(resp.body().string());
            JsonNode req0 = root.path("req_0");
            int code = req0.path("code").asInt(0);
            if (code != 0) {
                // 80120 = upstream considers the session invalid / not logged in.
                throw new MusicBusinessException(MusicErrorCode.MISSING_UPSTREAM_TOKEN,
                        "QQ 音乐授权已失效（上游 code=" + code + "），请重新绑定");
            }
            JsonNode data = req0.path("data");
            JsonNode songs = data.path("songlist");
            List<SongSearchItem> out = new ArrayList<>();
            if (songs.isArray()) {
                for (JsonNode row : songs) {
                    JsonNode t = row.hasNonNull("track") ? row.get("track") : row;
                    SongSearchItem item = mapTrack(t);
                    if (item != null && item.getId() != null && !item.getId().isEmpty()) out.add(item);
                }
            }
            if (out.isEmpty()) log.warn("QQ daily songs returned empty list for userId={}", userId);
            else cache.put(cacheKey, out, 10L * 60L);
            return out;
        } catch (IOException e) {
            throw upstream(e.getMessage());
        }
    }

    /**
     * "猜你喜欢" personalized radio tracks (music.radioProxy.MbTrackRadioSvr/get_radio_track).
     * Each upstream call returns about five songs. This method only controls the size of one
     * batch; the caller can keep requesting batches and dedupe across them for endless playback.
     */
    public List<SongSearchItem> guessYouLike(Long userId) {
        return guessYouLike(userId, 4);
    }

    public List<SongSearchItem> guessYouLike(Long userId, int rounds) {
        int batchRounds = Math.max(1, Math.min(4, rounds));
        int batchLimit = batchRounds * 5;
        QqCredential c = credential(userId);
        Set<String> seen = new HashSet<>();
        List<SongSearchItem> out = new ArrayList<>();
        // QQ 猜你喜欢电台 id=99；无设备身份时上游回 code=1000，此时用 QQ 雷达推荐顶上（同为官方个性化推荐）。
        List<CompletableFuture<JsonNode>> radioFutures = new ArrayList<>();
        for (int round = 0; round < batchRounds; round++) {
            radioFutures.add(CompletableFuture.supplyAsync(() -> radioTracks(c), musicDiscoveryExecutor));
        }
        for (CompletableFuture<JsonNode> future : radioFutures) {
            if (out.size() >= batchLimit) break;
            JsonNode tracks = future.join();
            if (tracks == null || !tracks.isArray() || tracks.isEmpty()) break;
            int added = 0;
            for (JsonNode t : tracks) {
                SongSearchItem item = mapTrack(t);
                String id = item == null ? null : item.getId();
                if (id == null || id.isEmpty() || !seen.add(id)) continue;
                out.add(item);
                added++;
                if (out.size() >= batchLimit) break;
            }
            if (added == 0) break;
        }
        List<CompletableFuture<JsonNode>> radarFutures = new ArrayList<>();
        if (out.size() < batchLimit) {
            for (int page = 1; page <= batchRounds; page++) {
                int p = page;
                radarFutures.add(CompletableFuture.supplyAsync(() -> radarSongs(c, p), musicDiscoveryExecutor));
            }
        }
        for (CompletableFuture<JsonNode> future : radarFutures) {
            if (out.size() >= batchLimit) break;
            JsonNode songs = future.join();
            if (songs == null || !songs.isArray() || songs.isEmpty()) break;
            for (JsonNode t : songs) {
                JsonNode track = t.hasNonNull("Track") ? t.get("Track") : (t.hasNonNull("track") ? t.get("track") : t);
                SongSearchItem item = mapTrack(track);
                String id = item == null ? null : item.getId();
                if (id == null || id.isEmpty() || !seen.add(id)) continue;
                out.add(item);
                if (out.size() >= batchLimit) break;
            }
        }
        if (out.isEmpty()) log.warn("QQ guess-you-like returned empty list for userId={}", userId);
        return out;
    }

    private JsonNode radioTracks(QqCredential c) {
        String body = "{\"comm\":{" + androidComm(c) + "},\"radio\":{\"module\":\"music.radioProxy.MbTrackRadioSvr\","
                + "\"method\":\"get_radio_track\",\"param\":{\"id\":99,\"firstplay\":1,\"num\":15}}}";
        JsonNode radio = postMusicu(body).path("radio");
        if (radio.path("code").asInt(0) != 0) return null;
        return radio.path("data").path("tracks");
    }

    private JsonNode radarSongs(QqCredential c, int page) {
        String body = "{\"comm\":{" + androidComm(c) + "},\"radar\":{\"module\":\"music.recommend.TrackRelationServer\","
                + "\"method\":\"GetRadarSong\",\"param\":{\"Page\":" + page + ",\"ReqType\":0,\"FavSongs\":[],\"EntranceSongs\":[]}}}";
        JsonNode radar = postMusicu(body).path("radar");
        if (radar.path("code").asInt(0) != 0) return null;
        JsonNode data = radar.path("data");
        JsonNode songs = data.path("VecSongs");
        if (!songs.isArray()) songs = data.path("songs");
        if (!songs.isArray()) songs = data.path("songlist");
        if (!songs.isArray()) songs = data.path("tracks");
        return songs;
    }

    private JsonNode postMusicu(String body) {
        Request req = new Request.Builder().url(MUSICU)
                .header("User-Agent", UA)
                .header("Referer", "https://y.qq.com/")
                .post(RequestBody.create(body, JSON)).build();
        try (Response resp = http.newCall(req).execute()) {
            if (resp.body() == null) throw upstream("empty response");
            return mapper.readTree(resp.body().string());
        } catch (IOException e) {
            throw upstream(e.getMessage());
        }
    }

    private QqCredential credential(Long userId) {
        QqCredential c = store.load(userId)
                .map(QqCredentialStore.StoredCredential::getCredential)
                .orElseThrow(() -> new MusicBusinessException(MusicErrorCode.MISSING_UPSTREAM_TOKEN,
                        "QQ 音乐账号尚未绑定，请先扫码绑定"));
        if (c.getMusicid() == null || c.getMusickey() == null)
            throw new MusicBusinessException(MusicErrorCode.MISSING_UPSTREAM_TOKEN,
                    "QQ 音乐授权已失效，请重新绑定");
        return c;
    }

    /** Lightweight Android comm (authst=musickey) verified by qqmusic-api-enhanced. */
    private String androidComm(QqCredential c) {
        String mid = c.getMusicid();
        String key = c.getMusickey();
        String guid = c.getGuid() == null || c.getGuid().isEmpty() ? randomGuid() : c.getGuid();
        // Numeric ids must be emitted unquoted; WeChat ids can be 19 digits.
        return "\"ct\":11,\"cv\":20090008,\"v\":20090008,\"chid\":\"10003505\","
                + "\"qq\":" + mid + ",\"authst\":\"" + esc(key) + "\","
                + "\"tmeAppID\":\"qqmusic\",\"guid\":\"" + esc(guid) + "\"";
    }

    /** Shared mapper so other QQ account-scoped reads can reuse the same track shape. */
    public static SongSearchItem mapTrack(JsonNode t) {
        SongSearchItem v = new SongSearchItem();
        v.setSource(MusicSource.QQ);
        String mid = text(t, "mid");
        if (mid == null || mid.isEmpty()) mid = text(t, "songmid");
        v.setId(mid);
        String name = first(t, "title", "name", "songname");
        if (name == null || name.isEmpty()) return null;
        v.setName(name);

        JsonNode singer = t.get("singer");
        List<String> ids = new ArrayList<>();
        List<String> names = new ArrayList<>();
        if (singer != null && singer.isArray()) {
            for (JsonNode s : singer) {
                String n = first(s, "name", "nick");
                if (n != null && !n.isEmpty()) names.add(n);
                String id = first(s, "mid", "id");
                if (id != null && !id.isEmpty()) ids.add(id);
            }
        }
        v.setArtist(String.join(" / ", names));
        v.setArtistIds(ids);

        JsonNode album = t.get("album");
        if (album != null && album.isObject()) {
            v.setAlbum(first(album, "title", "name"));
            String albumMid = text(album, "mid");
            v.setAlbumId(albumMid);
            if (albumMid != null && !albumMid.isEmpty())
                v.setCoverUrl("https://y.gtimg.cn/music/photo_new/T002R500x500M000" + albumMid + ".jpg");
        }
        int interval = t.path("interval").asInt(0);
        if (interval > 0) {
            v.setDurationSec(interval);
            v.setDurationMs((long) interval * 1000L);
        }
        v.setAvailableQualities(Collections.singletonList("128k"));
        return v;
    }

    private static String text(JsonNode n, String key) {
        JsonNode v = n == null ? null : n.get(key);
        return v == null || v.isNull() ? null : v.asText("");
    }

    private static String first(JsonNode n, String... keys) {
        for (String k : keys) {
            String s = text(n, k);
            if (s != null && !s.isEmpty()) return s;
        }
        return null;
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String randomGuid() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private MusicBusinessException upstream(String reason) {
        log.warn("QQ daily recommendation upstream failed: {}", reason);
        return new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAYLIST_FAILED,
                "QQ 音乐推荐服务暂时不可用: " + (reason == null ? "unknown" : reason));
    }
}
