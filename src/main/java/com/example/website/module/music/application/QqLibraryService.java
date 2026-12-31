package com.example.website.module.music.application;

import com.example.website.common.BusinessException;
import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.config.OkHttpConfig;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Read-only QQ Music library access for the bound account: liked songs, created/collected
 * playlists and playlist tracks. All upstream calls use the QQ Music WEB CGI envelope and
 * the encrypted credential already stored for the user.
 */
@Service
public class QqLibraryService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(QqLibraryService.class);
    private static final String MUSICU = "https://u.y.qq.com/cgi-bin/musicu.fcg";
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 10;
    private static final int MAX_SONGS = 1000;
    private static final String LIKED_ID = "qq-liked:201";

    private final QqCredentialStore store;
    private final ObjectMapper mapper;
    private final OkHttpClient http;

    public QqLibraryService(QqCredentialStore store, ObjectMapper mapper,
                            @Qualifier(OkHttpConfig.CLIENT_MUSIC) OkHttpClient musicHttpClient) {
        this.store = store;
        this.mapper = mapper;
        this.http = musicHttpClient.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .build();
    }

    /** All songs in the account's "我喜欢" (dirid 201), in upstream order. */
    public List<SongSearchItem> likedSongs(Long userId) {
        QqCredential c = require(userId);
        List<SongSearchItem> out = new ArrayList<>();
        int begin = 0;
        for (int page = 0; page < MAX_PAGES && out.size() < MAX_SONGS; page++) {
            Map<String, Object> param = new LinkedHashMap<>();
            param.put("disstid", 0);
            param.put("dirid", 201);
            param.put("tag", true);
            param.put("song_begin", begin);
            param.put("song_num", PAGE_SIZE);
            param.put("userinfo", true);
            param.put("orderlist", true);
            param.put("enc_host_uin", encryptedUin(c));
            JsonNode data = cgi(c, "music.srfDissInfo.DissInfo", "CgiGetDiss", param);
            int added = appendSongs(data.path("songlist"), out, MAX_SONGS - out.size());
            begin += added;
            if (added == 0 || data.path("hasmore").asInt(0) == 0) break;
        }
        if (out.isEmpty()) log.info("QQ liked songs empty for userId={}", userId);
        return out;
    }

    /** Liked entry plus created and collected playlists. */
    public List<Map<String, Object>> playlists(Long userId) {
        QqCredential c = require(userId);
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(likedPlaylistMeta(c));

        Map<String, Object> createdParam = new LinkedHashMap<>();
        createdParam.put("uin", numericUin(c));
        JsonNode createdData = cgi(c, "music.musicasset.PlaylistBaseRead", "GetPlaylistByUin", createdParam);
        JsonNode created = createdData.path("v_playlist");
        String encryptedFromProfile = null;
        if (created.isArray()) {
            for (JsonNode p : created) {
                if (encryptedFromProfile == null) encryptedFromProfile = first(p, "uin", "encryptUin");
                int dirId = p.path("dirid").asInt(p.path("dirId").asInt(0));
                if (dirId >= 201 && dirId <= 206) continue; // system folders, handled separately
                Map<String, Object> item = mapPlaylist(p, "created", dirId);
                if (item != null) out.add(item);
            }
        }
        String favUin = encryptedFromProfile == null || encryptedFromProfile.isEmpty()
                ? encryptedUin(c) : encryptedFromProfile;

        int offset = 0;
        for (int page = 0; page < MAX_PAGES; page++) {
            Map<String, Object> favParam = new LinkedHashMap<>();
            favParam.put("uin", favUin);
            favParam.put("offset", offset);
            favParam.put("size", PAGE_SIZE);
            // QQ returns code=80050 with a fully valid (often empty) data envelope when the
            // account has no collected playlists. Treat it as a normal empty result rather
            // than an upstream failure, otherwise the whole playlist endpoint breaks.
            JsonNode favData = cgi(c, "music.musicasset.PlaylistFavRead", "CgiGetPlaylistFavInfo",
                    favParam, 80050);
            JsonNode list = favData.path("v_list");
            int added = 0;
            if (list.isArray()) {
                for (JsonNode p : list) {
                    Map<String, Object> item = mapPlaylist(p, "collected", p.path("dirid").asInt(0));
                    if (item != null) {
                        out.add(item);
                        added++;
                    }
                }
            }
            offset += added;
            if (added == 0 || favData.path("hasmore").asInt(0) == 0) break;
        }
        return out;
    }

    /** Tracks of a QQ playlist id. Accepts qq-liked:201 or a numeric disstid. */
    public List<SongSearchItem> playlistTracks(Long userId, String playlistId) {
        if (playlistId == null || playlistId.trim().isEmpty())
            throw new BusinessException(400, "歌单 ID 不能为空");
        if (LIKED_ID.equals(playlistId.trim())) return likedSongs(userId);
        long disstid;
        try {
            disstid = Long.parseLong(playlistId.trim());
        } catch (NumberFormatException e) {
            throw new BusinessException(400, "QQ 歌单 ID 必须是数字");
        }
        if (disstid <= 0) throw new BusinessException(400, "QQ 歌单 ID 必须是正数");

        QqCredential c = require(userId);
        List<SongSearchItem> out = new ArrayList<>();
        int begin = 0;
        for (int page = 0; page < MAX_PAGES && out.size() < MAX_SONGS; page++) {
            Map<String, Object> param = new LinkedHashMap<>();
            param.put("disstid", disstid);
            param.put("dirid", 0);
            param.put("tag", true);
            param.put("song_begin", begin);
            param.put("song_num", PAGE_SIZE);
            param.put("userinfo", true);
            param.put("orderlist", true);
            param.put("onlysonglist", false);
            JsonNode data = cgi(c, "music.srfDissInfo.DissInfo", "CgiGetDiss", param);
            int added = appendSongs(data.path("songlist"), out, MAX_SONGS - out.size());
            begin += added;
            if (added == 0 || data.path("hasmore").asInt(0) == 0) break;
        }
        return out;
    }

    private Map<String, Object> likedPlaylistMeta(QqCredential c) {
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("disstid", 0);
        param.put("dirid", 201);
        param.put("tag", true);
        param.put("song_begin", 0);
        param.put("song_num", 1);
        param.put("userinfo", true);
        param.put("orderlist", true);
        param.put("enc_host_uin", encryptedUin(c));
        JsonNode data = cgi(c, "music.srfDissInfo.DissInfo", "CgiGetDiss", param);
        Map<String, Object> item = basePlaylist(LIKED_ID, "我喜欢", "liked", 201);
        item.put("trackCount", data.path("total_song_num").asInt(0));
        JsonNode songs = data.path("songlist");
        if (songs.isArray() && songs.size() > 0) {
            JsonNode first = songs.get(0);
            SongSearchItem song = QqDiscoveryService.mapTrack(first.hasNonNull("track") ? first.get("track") : first);
            if (song != null) item.put("coverUrl", song.getCoverUrl());
        }
        return item;
    }

    private int appendSongs(JsonNode songs, List<SongSearchItem> out, int limit) {
        if (!songs.isArray()) return 0;
        int added = 0;
        for (JsonNode row : songs) {
            if (added >= limit) break;
            JsonNode track = row.hasNonNull("track") ? row.get("track") : row;
            SongSearchItem item = QqDiscoveryService.mapTrack(track);
            if (item == null || item.getId() == null || item.getId().isEmpty()) continue;
            out.add(item);
            added++;
        }
        return added;
    }

    private Map<String, Object> mapPlaylist(JsonNode p, String kind, int dirId) {
        String id = first(p, "tid", "id", "dissid");
        String title = first(p, "dissname", "title", "dirName", "name");
        if ((id == null || id.isEmpty()) && (title == null || title.isEmpty())) return null;
        if (id == null || id.isEmpty()) id = title;
        Map<String, Object> item = basePlaylist(id, title == null || title.isEmpty() ? "未命名歌单" : title, kind, dirId);
        item.put("coverUrl", first(p, "picurl", "cover", "logo", "picUrl"));
        item.put("trackCount", p.path("songnum").asInt(p.path("songNum").asInt(p.path("song_cnt").asInt(0))));
        item.put("playCount", p.path("listennum").asLong(p.path("play_cnt").asLong(0)));
        item.put("description", first(p, "desc", "description"));
        return item;
    }

    private Map<String, Object> basePlaylist(String id, String title, String kind, int dirId) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("title", title);
        item.put("source", "qq");
        item.put("kind", kind);
        item.put("dirId", dirId);
        item.put("coverUrl", "");
        item.put("trackCount", 0);
        item.put("playCount", 0);
        return item;
    }

    private JsonNode cgi(QqCredential c, String module, String method, Map<String, Object> param) {
        return cgi(c, module, method, param, new int[0]);
    }

    /** CGI call that also accepts a set of non-zero codes whose data envelope is still valid. */
    private JsonNode cgi(QqCredential c, String module, String method, Map<String, Object> param,
                         int... acceptedCodes) {
        String body;
        try {
            body = "{\"comm\":{" + webComm(c) + "},\"req_0\":{\"module\":" + mapper.writeValueAsString(module)
                    + ",\"method\":" + mapper.writeValueAsString(method)
                    + ",\"param\":" + mapper.writeValueAsString(param) + "}}";
        } catch (IOException e) {
            throw upstream("serialize request");
        }
        Request req = new Request.Builder().url(MUSICU)
                .header("User-Agent", UA)
                .header("Referer", "https://y.qq.com/")
                .header("Cookie", cookieHeader(c))
                .post(RequestBody.create(body, JSON)).build();
        try (Response resp = http.newCall(req).execute()) {
            if (resp.body() == null) throw upstream("empty response");
            JsonNode root = mapper.readTree(resp.body().string());
            int global = root.path("code").asInt(0);
            if (global != 0) throw upstream("global code=" + global);
            JsonNode req0 = root.path("req_0");
            int code = req0.path("code").asInt(0);
            if (code != 0 && !isAccepted(code, acceptedCodes)) {
                if (code == 1000 || code == 104400 || code == 104401) throw missing("QQ 音乐授权已失效，请重新绑定");
                throw upstream(module + "/" + method + " code=" + code);
            }
            return req0.path("data");
        } catch (IOException e) {
            throw upstream(e.getMessage());
        }
    }

    private static boolean isAccepted(int code, int[] acceptedCodes) {
        for (int accepted : acceptedCodes) if (accepted == code) return true;
        return false;
    }

    private String webComm(QqCredential c) {
        int gtk = hash33(c.getMusickey() == null ? "" : c.getMusickey(), 5381);
        return "\"ct\":24,\"cv\":4747474,\"platform\":\"yqq.json\",\"chid\":\"0\","
                + "\"uin\":\"" + esc(numericUin(c)) + "\","
                + "\"g_tk\":" + gtk + ",\"g_tk_new_20200303\":" + gtk + ","
                + "\"format\":\"json\",\"inCharset\":\"utf-8\",\"outCharset\":\"utf-8\","
                + "\"notice\":0,\"need_new_code\":1";
    }

    private String cookieHeader(QqCredential c) {
        String uin = encryptedUin(c);
        return "uin=" + uin + "; qqmusic_uin=" + uin
                + "; qm_keyst=" + nullToEmpty(c.getMusickey())
                + "; qqmusic_key=" + nullToEmpty(c.getMusickey());
    }

    private QqCredential require(Long userId) {
        QqCredential c = store.load(userId)
                .map(QqCredentialStore.StoredCredential::getCredential)
                .orElseThrow(() -> missing("QQ 音乐账号尚未绑定，请先扫码绑定"));
        if (c.getMusickey() == null || c.getMusickey().isEmpty()) throw missing("QQ 音乐授权已失效，请重新绑定");
        return c;
    }

    private static String numericUin(QqCredential c) {
        if (c.getNumericUin() != null && !c.getNumericUin().isEmpty()) return c.getNumericUin();
        if (c.getMusicid() != null && c.getMusicid().matches("\\d+")) return c.getMusicid();
        return c.getMusicid() == null ? "0" : c.getMusicid();
    }

    private static String encryptedUin(QqCredential c) {
        if (c.getStrMusicid() != null && !c.getStrMusicid().isEmpty()) return c.getStrMusicid();
        return c.getMusicid() == null ? "0" : c.getMusicid();
    }

    private static String first(JsonNode n, String... keys) {
        for (String k : keys) {
            JsonNode v = n == null ? null : n.get(k);
            if (v != null && !v.isNull()) {
                String s = v.asText("");
                if (!s.isEmpty()) return s;
            }
        }
        return null;
    }

    private static int hash33(String value, int seed) {
        int hash = seed;
        for (int i = 0; i < value.length(); i++) hash += (hash << 5) + value.charAt(i);
        return hash & 0x7fffffff;
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private MusicBusinessException missing(String message) {
        return new MusicBusinessException(MusicErrorCode.MISSING_UPSTREAM_TOKEN, message);
    }

    private MusicBusinessException upstream(String reason) {
        log.warn("QQ library upstream failed: {}", reason);
        return new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAYLIST_FAILED,
                "QQ 音乐曲库服务暂时不可用: " + (reason == null ? "unknown" : reason));
    }
}
