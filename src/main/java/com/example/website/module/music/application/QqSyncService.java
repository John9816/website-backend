package com.example.website.module.music.application;

import com.example.website.common.BusinessException;
import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.config.OkHttpConfig;
import com.example.website.module.music.domain.MusicFavorite;
import com.example.website.module.music.domain.UserPlaylist;
import com.example.website.module.music.domain.UserPlaylistItem;
import com.example.website.module.music.infrastructure.persistence.MusicFavoriteRepository;
import com.example.website.module.music.infrastructure.persistence.UserPlaylistItemRepository;
import com.example.website.module.music.infrastructure.persistence.UserPlaylistRepository;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Incremental reverse-sync from the site library back to the bound QQ Music account.
 *
 * <p>Strictly additive: it never deletes or overwrites anything on QQ Music. It resolves each
 * site song to a QQ numeric song id (exact for source=qq via mid lookup, best-effort for other
 * sources via search), de-duplicates against what QQ already has, writes in small batches with
 * a short pause between them to reduce risk-control hits, and reports per-item outcomes.</p>
 */
@Service
public class QqSyncService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(QqSyncService.class);
    private static final String MUSICU = "https://u.y.qq.com/cgi-bin/musicu.fcg";
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final int WRITE_BATCH = 20;
    private static final int BATCH_PAUSE_MS = 400;
    private static final int MAX_LIKED = 300;
    private static final int MAX_PER_PLAYLIST = 300;
    private static final int MAX_PLAYLISTS = 30;
    private static final long LIKED_DIR_ID = 201;

    private final QqCredentialStore store;
    private final MusicFavoriteRepository favorites;
    private final UserPlaylistRepository playlists;
    private final UserPlaylistItemRepository playlistItems;
    private final ObjectMapper mapper;
    private final QqSignedClient signed;
    private final OkHttpClient http;

    public QqSyncService(QqCredentialStore store,
                         MusicFavoriteRepository favorites,
                         UserPlaylistRepository playlists,
                         UserPlaylistItemRepository playlistItems,
                         ObjectMapper mapper,
                         QqSignedClient signed,
                         @Qualifier(OkHttpConfig.CLIENT_MUSIC) OkHttpClient musicHttpClient) {
        this.store = store;
        this.favorites = favorites;
        this.playlists = playlists;
        this.playlistItems = playlistItems;
        this.mapper = mapper;
        this.signed = signed;
        this.http = musicHttpClient.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .build();
    }

    /** Result DTO returned to the client. */
    public static final class Result {
        public String scope;
        public String mode = "increment";
        public int total;
        public int added;
        public int skipped;
        public int failed;
        public List<Map<String, Object>> details = new ArrayList<>();

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("source", "qq");
            m.put("scope", scope);
            m.put("mode", mode);
            m.put("total", total);
            m.put("added", added);
            m.put("skipped", skipped);
            m.put("failed", failed);
            m.put("details", details);
            return m;
        }
    }

    private static final class SongRef {
        final long id;
        final int type;
        SongRef(long id, int type) { this.id = id; this.type = type; }
    }

    /** Sync the site's "我喜欢的音乐" into QQ's liked set (dirid 201), additive only. */
    public Result syncLiked(Long userId) {
        QqCredential c = require(userId);
        Result result = new Result();
        result.scope = "liked";

        List<MusicFavorite> local = favorites.findByUserIdOrderByCreatedAtAscIdAsc(userId);
        if (local.size() > MAX_LIKED) local = local.subList(0, MAX_LIKED);
        result.total = local.size();

        Set<Long> existing = existingLikedIds(c);
        log.info("QQ sync liked: userId={} local={} alreadyOnQQ={}", userId, local.size(), existing.size());

        List<SongRef> pending = new ArrayList<>();
        List<String> pendingLabels = new ArrayList<>();
        for (MusicFavorite f : local) {
            SongRef ref = resolve(c, f.getSource(), f.getSongId(), f.getName(), f.getArtist());
            if (ref == null || existing.contains(ref.id)) {
                result.skipped++;
                result.details.add(detail(f.getName(), "skipped",
                        ref == null ? "无法映射到 QQ 歌曲" : "QQ「我喜欢」中已存在"));
                continue;
            }
            existing.add(ref.id);
            pending.add(ref);
            pendingLabels.add(f.getName());
        }
        writeBatched(c, LIKED_DIR_ID, 0, pending, pendingLabels, result);
        return result;
    }

    /** Sync the site's playlists into QQ as new/existing playlists, additive only. */
    public Result syncPlaylists(Long userId) {
        QqCredential c = require(userId);
        Result result = new Result();
        result.scope = "playlists";

        List<UserPlaylist> local = playlists.findByUserIdOrderByCreatedAtAscIdAsc(userId);
        if (local.size() > MAX_PLAYLISTS) local = local.subList(0, MAX_PLAYLISTS);
        result.total = local.size();

        Map<String, Long> qqByName = existingPlaylists(c);
        log.info("QQ sync playlists: userId={} local={} qqPlaylists={}", userId, local.size(), qqByName.size());

        for (UserPlaylist pl : local) {
            String name = pl.getName() == null || pl.getName().isBlank() ? "未命名歌单" : pl.getName();
            long dirId;
            Long found = qqByName.get(name);
            if (found != null) {
                dirId = found;
                result.details.add(detail(name, "skipped", "QQ 已存在同名歌单，改为向其中增量加歌"));
            } else {
                dirId = createPlaylist(c, name);
                if (dirId <= 0) {
                    result.failed++;
                    result.details.add(detail(name, "failed", "在 QQ 创建歌单失败"));
                    continue;
                }
                qqByName.put(name, dirId);
                result.details.add(detail(name, "added", "在 QQ 新建歌单"));
            }

            Set<Long> inPlaylist = existingPlaylistSongIds(c, dirId);
            List<UserPlaylistItem> items = playlistItems.findByPlaylistIdOrderBySortOrderAscIdAsc(pl.getId());
            if (items.size() > MAX_PER_PLAYLIST) items = items.subList(0, MAX_PER_PLAYLIST);

            List<SongRef> pending = new ArrayList<>();
            List<String> labels = new ArrayList<>();
            for (UserPlaylistItem item : items) {
                SongRef ref = resolve(c, item.getSource(), item.getSongId(), item.getName(), item.getArtist());
                if (ref == null || inPlaylist.contains(ref.id)) {
                    result.skipped++;
                    result.details.add(detail(name + " / " + item.getName(), "skipped",
                            ref == null ? "无法映射到 QQ 歌曲" : "该歌单中已存在"));
                    continue;
                }
                inPlaylist.add(ref.id);
                pending.add(ref);
                labels.add(name + " / " + item.getName());
            }
            writeBatched(c, dirId, 0, pending, labels, result);
        }
        return result;
    }

    /**
     * Batch write with a pause between batches; counts successes individually.
     *
     * <p>Writes to the special "我喜欢" folder (dirId 201) MUST use the zzc-sign + ag-1 encrypted
     * musics channel; the plaintext musicu channel always returns business code 80105 there.
     * Ordinary playlists keep the already-verified plaintext channel.</p>
     */
    private void writeBatched(QqCredential c, long dirId, long tid,
                              List<SongRef> pending, List<String> labels, Result result) {
        boolean liked = dirId == LIKED_DIR_ID;
        for (int from = 0; from < pending.size(); from += WRITE_BATCH) {
            int to = Math.min(from + WRITE_BATCH, pending.size());
            List<SongRef> chunk = pending.subList(from, to);
            Map<String, Object> param = new LinkedHashMap<>();
            param.put("dirId", dirId);
            if (!liked) {
                param.put("tid", tid);
                param.put("bFmtUtf8", true);
            }
            List<Map<String, Object>> infos = new ArrayList<>();
            for (SongRef s : chunk) {
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("songId", s.id);
                info.put("songType", s.type);
                infos.add(info);
            }
            param.put("v_songInfo", infos);
            try {
                int ret;
                if (liked) {
                    ret = writeLikedSigned(c, param);
                } else {
                    JsonNode data = cgi(c, "music.musicasset.PlaylistDetailWrite", "AddSonglist", param, true);
                    ret = data.path("retCode").asInt(-1);
                }
                if (ret == 0) {
                    result.added += chunk.size();
                    for (int i = from; i < to; i++)
                        result.details.add(detail(labels.get(i), "added", "已加入 QQ"));
                } else {
                    result.failed += chunk.size();
                    for (int i = from; i < to; i++)
                        result.details.add(detail(labels.get(i), "failed", "QQ 返回 retCode=" + ret));
                }
            } catch (MusicBusinessException e) {
                String msg = safeMsg(e);
                boolean likedBlocked = msg.contains("80105");
                String reason = likedBlocked
                        ? "该 QQ 账号限制了「我喜欢」红心写入（QQ 返回 80105）：通常是因为当前使用微信扫码登录，"
                          + "QQ 音乐对微信登录态限制红心写入。可改用 QQ 号登录重新授权，或先用「歌单同步」代替"
                        : msg;
                // 80105 is a platform-side account restriction, not a data error: report as
                // skipped with an actionable reason instead of counting it as a hard failure.
                if (likedBlocked) result.skipped += chunk.size(); else result.failed += chunk.size();
                for (int i = from; i < to; i++)
                    result.details.add(detail(labels.get(i), likedBlocked ? "skipped" : "failed", reason));
                log.warn("QQ sync add-songs failed dirId={}: {}", dirId, msg);
                break; // stop this playlist on upstream failure to avoid risk-control escalation
            }
            if (to < pending.size()) pause();
        }
    }

    /**
     * Write to dirId 201 via the signed/encrypted channel. Checks outer code, block code and
     * retCode — all must be 0. Returns retCode (0 on success) or throws a MusicBusinessException
     * carrying the first nonzero code (so 80105 surfaces precisely).
     */
    private int writeLikedSigned(QqCredential c, Map<String, Object> param) {
        String uin = numericUin(c);
        String mk = nullToEmpty(c.getMusickey());
        String cookie = "uin=" + uin + "; qqmusic_uin=" + uin + "; wxuin=" + uin
                + "; login_type=2; qm_keyst=" + mk + "; qqmusic_key=" + mk;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("comm", QqSignedClient.comm(uin, mk));
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("module", "music.musicasset.PlaylistDetailWrite");
        envelope.put("method", "AddSonglist");
        envelope.put("param", param);
        payload.put("playlist", envelope);

        JsonNode root;
        try {
            root = signed.post(cookie, payload);
        } catch (IllegalStateException e) {
            throw upstream("signed channel: " + e.getMessage());
        }
        int outer = root.path("code").asInt(-1);
        if (outer != 0) {
            if (outer == 1000 || outer == 104400 || outer == 104401) throw missing("QQ 音乐授权已失效，请重新绑定");
            throw upstream("signed outer code=" + outer);
        }
        JsonNode block = root.path("playlist");
        int code = block.path("code").asInt(-1);
        if (code != 0) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAYLIST_FAILED,
                    "QQ 音乐拒绝写入（code=" + code + "）");
        }
        int ret = block.path("data").path("retCode").asInt(-1);
        return ret;
    }

    /** Resolve a site song to a QQ numeric song id + type. */
    private SongRef resolve(QqCredential c, String source, String songId, String name, String artist) {
        String src = source == null ? "" : source.toLowerCase();
        try {
            if ("qq".equals(src) && songId != null && !songId.isBlank()) {
                Map<String, Object> param = new LinkedHashMap<>();
                param.put("song_mid", songId);
                JsonNode data = cgi(c, "music.pf_song_detail_svr", "get_song_detail_yqq", param, false);
                JsonNode info = data.path("track_info");
                long id = info.path("id").asLong(0);
                int type = info.path("type").asInt(0);
                if (id > 0) return new SongRef(id, type);
            }
        } catch (Exception ignored) {
            // fall through to search
        }
        // Cross-source: search by name + first artist.
        String query = name == null ? "" : name.trim();
        if (artist != null && !artist.isBlank()) {
            String firstArtist = artist.split("[,/]")[0].trim();
            if (!firstArtist.isEmpty()) query = query + " " + firstArtist;
        }
        if (query.isBlank()) return null;
        try {
            Map<String, Object> param = new LinkedHashMap<>();
            param.put("query", query);
            param.put("page_num", 1);
            param.put("num_per_page", 6);
            param.put("search_type", 0);
            JsonNode data = cgiGuest("music.search.SearchCgiService", "DoSearchForQQMusicDesktop", param);
            JsonNode list = data.path("body").path("song").path("list");
            if (list.isArray() && list.size() > 0) {
                // Prefer a result whose normalized title matches the local title; otherwise fall
                // back to the top hit. This avoids adding a same-name but different track.
                String normLocal = normalizeTitle(name);
                JsonNode best = null;
                for (JsonNode it : list) {
                    if (!normLocal.isEmpty() && normLocal.equals(normalizeTitle(it.path("name").asText("")))) {
                        best = it;
                        break;
                    }
                }
                if (best == null) best = list.get(0);
                long id = best.path("id").asLong(0);
                int type = best.path("type").asInt(0);
                if (id > 0) return new SongRef(id, type);
            }
        } catch (Exception ignored) {
            log.debug("QQ song search failed, skipping track: {}", ignored.getClass().getSimpleName());
        }
        return null;
    }

    private static String normalizeTitle(String s) {
        if (s == null) return "";
        return s.toLowerCase()
                .replaceAll("[\\s　]+", "")
                .replaceAll("[（(].*?[)）]", "")
                .replaceAll("[^\\p{L}\\p{N}]", "");
    }

    /** Numeric song ids already in QQ's "我喜欢" (dirid 201). */
    private Set<Long> existingLikedIds(QqCredential c) {
        Set<Long> ids = new HashSet<>();
        int begin = 0;
        for (int page = 0; page < 10; page++) {
            Map<String, Object> param = new LinkedHashMap<>();
            param.put("disstid", 0);
            param.put("dirid", 201);
            param.put("tag", true);
            param.put("song_begin", begin);
            param.put("song_num", 100);
            param.put("userinfo", true);
            param.put("orderlist", true);
            param.put("enc_host_uin", encryptedUin(c));
            JsonNode data = cgi(c, "music.srfDissInfo.DissInfo", "CgiGetDiss", param, false);
            JsonNode songs = data.path("songlist");
            int added = 0;
            if (songs.isArray()) {
                for (JsonNode row : songs) {
                    JsonNode t = row.hasNonNull("track") ? row.get("track") : row;
                    long id = t.path("id").asLong(0);
                    if (id > 0) { ids.add(id); added++; }
                }
            }
            begin += added;
            if (added == 0 || data.path("hasmore").asInt(0) == 0) break;
        }
        return ids;
    }

    /** QQ playlist name -> numeric dirId (created playlists only, system folders excluded). */
    private Map<String, Long> existingPlaylists(QqCredential c) {
        Map<String, Long> out = new LinkedHashMap<>();
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("uin", numericUin(c));
        JsonNode data = cgi(c, "music.musicasset.PlaylistBaseRead", "GetPlaylistByUin", param, false);
        JsonNode list = data.path("v_playlist");
        if (list.isArray()) {
            for (JsonNode p : list) {
                int dirId = p.path("dirid").asInt(p.path("dirId").asInt(0));
                if (dirId >= 201 && dirId <= 206) continue;
                String name = firstText(p, "dissname", "name", "title", "dirName");
                if (name != null && dirId > 0) out.put(name, (long) dirId);
            }
        }
        return out;
    }

    /** Numeric song ids already in a specific QQ playlist. */
    private Set<Long> existingPlaylistSongIds(QqCredential c, long dirId) {
        Set<Long> ids = new HashSet<>();
        int begin = 0;
        for (int page = 0; page < 10; page++) {
            Map<String, Object> param = new LinkedHashMap<>();
            param.put("disstid", dirId);
            param.put("dirid", 0);
            param.put("tag", true);
            param.put("song_begin", begin);
            param.put("song_num", 100);
            param.put("userinfo", true);
            param.put("orderlist", true);
            param.put("onlysonglist", false);
            JsonNode data = cgi(c, "music.srfDissInfo.DissInfo", "CgiGetDiss", param, false);
            JsonNode songs = data.path("songlist");
            int added = 0;
            if (songs.isArray()) {
                for (JsonNode row : songs) {
                    JsonNode t = row.hasNonNull("track") ? row.get("track") : row;
                    long id = t.path("id").asLong(0);
                    if (id > 0) { ids.add(id); added++; }
                }
            }
            begin += added;
            if (added == 0 || data.path("hasmore").asInt(0) == 0) break;
        }
        return ids;
    }

    private long createPlaylist(QqCredential c, String name) {
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("dirName", name);
        JsonNode data = cgi(c, "music.musicasset.PlaylistBaseWrite", "AddPlaylist", param, true);
        JsonNode result = data.path("result");
        long dirId = result.path("dirId").asLong(result.path("dirid").asLong(0));
        return dirId;
    }

    private Map<String, Object> detail(String title, String action, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", title);
        m.put("action", action);
        m.put("reason", reason);
        return m;
    }

    private void pause() {
        try {
            Thread.sleep(BATCH_PAUSE_MS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private QqCredential require(Long userId) {
        QqCredential c = store.load(userId)
                .map(QqCredentialStore.StoredCredential::getCredential)
                .orElseThrow(() -> missing("QQ 音乐账号尚未绑定，请先扫码绑定"));
        if (c.getMusickey() == null || c.getMusickey().isEmpty())
            throw missing("QQ 音乐授权已失效，请重新绑定");
        return c;
    }

    // ---- CGI plumbing (mirrors QqLibraryService; kept local to avoid coupling) ----

    private JsonNode cgi(QqCredential c, String module, String method,
                         Map<String, Object> param, boolean write) {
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
            if (code != 0) {
                if (code == 1000 || code == 104400 || code == 104401) throw missing("QQ 音乐授权已失效，请重新绑定");
                throw upstream(module + "/" + method + " code=" + code);
            }
            return req0.path("data");
        } catch (IOException e) {
            throw upstream(e.getMessage());
        }
    }

    /**
     * Guest-context CGI for cross-source search. QQ Music's search endpoint requires the module
     * name as the envelope key and no comm block, and intermittently returns 2001 (rate limit),
     * so retry a few times with a short pause.
     */
    private JsonNode cgiGuest(String module, String method, Map<String, Object> param) {
        String body;
        try {
            body = "{" + mapper.writeValueAsString(module) + ":{\"module\":" + mapper.writeValueAsString(module)
                    + ",\"method\":" + mapper.writeValueAsString(method)
                    + ",\"param\":" + mapper.writeValueAsString(param) + "}}";
        } catch (IOException e) {
            throw upstream("serialize request");
        }
        Request req = new Request.Builder().url(MUSICU)
                .header("User-Agent", UA)
                .header("Referer", "https://y.qq.com/")
                .post(RequestBody.create(body, JSON)).build();
        for (int attempt = 0; attempt < 5; attempt++) {
            try (Response resp = http.newCall(req).execute()) {
                if (resp.body() == null) throw upstream("empty response");
                JsonNode root = mapper.readTree(resp.body().string());
                JsonNode block = root.path(module);
                int code = block.path("code").asInt(0);
                if (code == 2001 && attempt < 4) {
                    pause();
                    continue;
                }
                if (code != 0) throw upstream(module + "/" + method + " code=" + code);
                return block.path("data");
            } catch (IOException e) {
                if (attempt < 4) { pause(); continue; }
                throw upstream(e.getMessage());
            }
        }
        throw upstream(module + "/" + method + " rate limited");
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

    private static String numericUin(QqCredential c) {
        if (c.getNumericUin() != null && !c.getNumericUin().isEmpty()) return c.getNumericUin();
        if (c.getMusicid() != null && c.getMusicid().matches("\\d+")) return c.getMusicid();
        return c.getMusicid() == null ? "0" : c.getMusicid();
    }

    private static String encryptedUin(QqCredential c) {
        if (c.getStrMusicid() != null && !c.getStrMusicid().isEmpty()) return c.getStrMusicid();
        return c.getMusicid() == null ? "0" : c.getMusicid();
    }

    private static String firstText(JsonNode n, String... keys) {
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

    private static String nullToEmpty(String s) { return s == null ? "" : s; }

    private static String safeMsg(MusicBusinessException e) {
        String m = e.getMessage();
        return m == null ? "上游失败" : m;
    }

    private MusicBusinessException missing(String message) {
        return new MusicBusinessException(MusicErrorCode.MISSING_UPSTREAM_TOKEN, message);
    }

    private MusicBusinessException upstream(String reason) {
        log.warn("QQ sync upstream failed: {}", reason);
        return new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAYLIST_FAILED,
                "QQ 音乐同步服务暂时不可用: " + (reason == null ? "unknown" : reason));
    }
}
