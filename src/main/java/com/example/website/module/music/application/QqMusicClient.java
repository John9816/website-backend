package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.config.OkHttpConfig;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.MusicSearchType;
import com.example.website.module.music.api.dto.AlbumDetailView;
import com.example.website.module.music.api.dto.AlbumSummaryItem;
import com.example.website.module.music.api.dto.ArtistDetailView;
import com.example.website.module.music.api.dto.ArtistWorksView;
import com.example.website.module.music.api.dto.LyricInfo;
import com.example.website.module.music.api.dto.MusicQuality;
import com.example.website.module.music.api.dto.SearchCollectionItem;
import com.example.website.module.music.api.dto.PlaylistDetailView;
import com.example.website.module.music.api.dto.PlaylistItem;
import com.example.website.module.music.api.dto.PlaylistListView;
import com.example.website.module.music.api.dto.PlayInfo;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.example.website.module.music.api.dto.ToplistDetailView;
import com.example.website.module.music.api.dto.ToplistItem;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.HttpUrl;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static com.example.website.module.music.application.MusicValueUtils.asInt;
import static com.example.website.module.music.application.MusicValueUtils.asLongObj;
import static com.example.website.module.music.application.MusicValueUtils.asMap;
import static com.example.website.module.music.application.MusicValueUtils.asString;
import static com.example.website.module.music.application.MusicValueUtils.firstNonEmpty;
import static com.example.website.module.music.application.MusicValueUtils.idsFromMaps;
import static com.example.website.module.music.application.MusicValueUtils.truncate;

@Slf4j
@Component
@RequiredArgsConstructor
public class QqMusicClient {

    private static final String SEARCH_URL = "https://u.y.qq.com/cgi-bin/musicu.fcg";
    private static final String SEARCH_CP_URL = "https://c.y.qq.com/soso/fcgi-bin/search_for_qq_cp";
    private static final String LYRIC_URL  = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg";
    private static final String PLAYLIST_LIST_URL = "https://c.y.qq.com/splcloud/fcgi-bin/fcg_get_diss_by_tag.fcg";
    private static final String PLAYLIST_DETAIL_URL = "https://c.y.qq.com/qzone/fcg-bin/fcg_ucc_getcdinfo_byids_cp.fcg";
    private static final String RESOLVER_URL = "https://api.xunhuisi.store/API/QQMusic/Song.php";
    private static final String REFERER    = "https://y.qq.com/";
    private static final MediaType JSON    = MediaType.get("application/json; charset=utf-8");
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<Map<String, Object>>() {};

    @Qualifier(OkHttpConfig.CLIENT_MUSIC)
    private final OkHttpClient okHttpClient;
    private final ObjectMapper objectMapper;

    /** Primary QQ playback resolver. The existing official endpoints only expose metadata. */
    public PlayInfo resolvePlay(String songId, MusicQuality requestedQuality) {
        HttpUrl url = HttpUrl.parse(RESOLVER_URL).newBuilder()
                .addQueryParameter("id", songId)
                .addQueryParameter("quality", resolverQuality(requestedQuality))
                .build();
        Request req = new Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0")
                .header("Accept", "application/json")
                .get()
                .build();

        Map<String, Object> json = callJson(req, MusicErrorCode.UPSTREAM_PLAY_FAILED);
        Integer code = asInt(json.get("code"));
        if (code == null || code != 200) {
            throw new MusicBusinessException(MusicErrorCode.NO_PLAYABLE_URL,
                    "qq resolver rejected song: " + firstNonEmpty(asString(json.get("msg")), "unknown error"));
        }

        String playUrl = asString(json.get("music_url"));
        if (playUrl == null || playUrl.trim().isEmpty()) {
            throw new MusicBusinessException(MusicErrorCode.NO_PLAYABLE_URL,
                    "qq resolver returned no playable url for " + songId);
        }

        PlayInfo info = new PlayInfo();
        info.setId(songId);
        info.setSource(MusicSource.QQ);
        info.setActualSource(MusicSource.QQ);
        info.setName(firstNonEmpty(asString(json.get("title")), asString(json.get("name"))));
        info.setArtist(firstNonEmpty(asString(json.get("singer")), asString(json.get("artist"))));
        info.setCoverUrl(httpsCover(asString(json.get("cover"))));
        info.setPlayUrl(playUrl);
        info.setRequestedQuality(requestedQuality == null ? null : requestedQuality.getValue());
        info.setActualQuality(normalizeResolverQuality(asString(json.get("quality")), requestedQuality));
        String lyric = asString(json.get("lyric"));
        if (lyric != null && !lyric.trim().isEmpty()) {
            info.setLyric(new LyricInfo(lyric, null));
        }
        return info;
    }

    private static String resolverQuality(MusicQuality quality) {
        if (quality == MusicQuality.K128) return "standard";
        return "high";
    }

    private static String normalizeResolverQuality(String raw, MusicQuality requested) {
        String value = raw == null ? "" : raw.toLowerCase(Locale.ROOT);
        if (value.contains("128")) return MusicQuality.K128.getValue();
        if (value.contains("320")) return MusicQuality.K320.getValue();
        if (value.contains("flac") || value.contains("无损") || value.contains("lossless")) {
            return MusicQuality.FLAC.getValue();
        }
        return requested == null ? null : requested.getValue();
    }

    public List<SongSearchItem> search(String keyword, int page, int pageSize) {
        HttpUrl url = HttpUrl.parse(SEARCH_CP_URL).newBuilder()
                .addQueryParameter("g_tk", "5381")
                .addQueryParameter("uin", "0")
                .addQueryParameter("format", "json")
                .addQueryParameter("inCharset", "utf-8")
                .addQueryParameter("outCharset", "utf-8")
                .addQueryParameter("notice", "0")
                .addQueryParameter("platform", "h5")
                .addQueryParameter("needNewCode", "1")
                .addQueryParameter("w", keyword)
                .addQueryParameter("zhidaqu", "1")
                .addQueryParameter("catZhida", "1")
                .addQueryParameter("t", "0")
                .addQueryParameter("flag", "1")
                .addQueryParameter("ie", "utf-8")
                .addQueryParameter("sem", "1")
                .addQueryParameter("aggr", "0")
                .addQueryParameter("perpage", String.valueOf(pageSize))
                .addQueryParameter("n", String.valueOf(pageSize))
                .addQueryParameter("p", String.valueOf(page))
                .addQueryParameter("remoteplace", "txt.mqq.all")
                .build();

        Request req = new Request.Builder()
                .url(url)
                .header("Referer", REFERER)
                .header("User-Agent", "Mozilla/5.0")
                .header("Accept", "application/json")
                .get()
                .build();

        Map<String, Object> json = callJson(req, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
        ensureQqJsonSuccess(json, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
        return parseCpSearch(json);
    }

    /** QQ's public CP endpoint exposes artist/album search; it does not expose keyword playlist search. */
    public NeteaseMusicClient.CollectionSearchResult searchCollections(String keyword, MusicSearchType type, int page, int pageSize) {
        if (type == null || type == MusicSearchType.SONG || type == MusicSearchType.PLAYLIST) {
            return new NeteaseMusicClient.CollectionSearchResult(0L, Collections.emptyList());
        }
        Map<String, Object> json;
        if (type == MusicSearchType.ARTIST) {
            HttpUrl url = HttpUrl.parse("https://c.y.qq.com/splcloud/fcgi-bin/smartbox_new.fcg").newBuilder()
                    .addQueryParameter("format", "json").addQueryParameter("inCharset", "utf8")
                    .addQueryParameter("outCharset", "utf-8").addQueryParameter("key", keyword).build();
            Request req = new Request.Builder().url(url).header("Referer", REFERER).header("User-Agent", "Mozilla/5.0").get().build();
            json = callJson(req, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
            return parseQqArtists(json, type, page, pageSize);
        }
        json = searchCpJson(keyword, page, pageSize, "8");
        ensureQqJsonSuccess(json, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
        return parseQqAlbums(json, type);
    }

    private Map<String, Object> searchCpJson(String keyword, int page, int pageSize, String t) {
        HttpUrl url = HttpUrl.parse(SEARCH_CP_URL).newBuilder()
                .addQueryParameter("g_tk", "5381").addQueryParameter("uin", "0").addQueryParameter("format", "json")
                .addQueryParameter("inCharset", "utf-8").addQueryParameter("outCharset", "utf-8").addQueryParameter("notice", "0")
                .addQueryParameter("platform", "h5").addQueryParameter("needNewCode", "1").addQueryParameter("w", keyword)
                .addQueryParameter("zhidaqu", "1").addQueryParameter("catZhida", "1").addQueryParameter("t", t)
                .addQueryParameter("flag", "1").addQueryParameter("ie", "utf-8").addQueryParameter("sem", "1")
                .addQueryParameter("aggr", "0").addQueryParameter("perpage", String.valueOf(pageSize)).addQueryParameter("n", String.valueOf(pageSize))
                .addQueryParameter("p", String.valueOf(page)).addQueryParameter("remoteplace", "txt.mqq.all").build();
        Request req = new Request.Builder().url(url).header("Referer", REFERER).header("User-Agent", "Mozilla/5.0").header("Accept", "application/json").get().build();
        return callJson(req, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
    }

    @SuppressWarnings("unchecked")
    private NeteaseMusicClient.CollectionSearchResult parseQqArtists(Map<String, Object> json, MusicSearchType type, int page, int pageSize) {
        Map<String, Object> data = asMap(json.get("data"));
        Map<String, Object> singer = data == null ? null : asMap(data.get("singer"));
        Object rows = singer == null ? null : singer.get("itemlist");
        List<SearchCollectionItem> out = new ArrayList<>();
        if (rows instanceof List) for (Object row : (List<?>) rows) if (row instanceof Map) {
            Map<String, Object> s = (Map<String, Object>) row;
            SearchCollectionItem item = new SearchCollectionItem(firstNonEmpty(asString(s.get("mid")), asString(s.get("id")), asString(s.get("docid"))), MusicSource.QQ, type, firstNonEmpty(asString(s.get("name")), asString(s.get("singer"))), null, null, null, null, asString(s.get("pic")), null, null);
            if (item.getId() != null && item.getName() != null) out.add(item);
        }
        int from = Math.max(0, (page - 1) * pageSize);
        return new NeteaseMusicClient.CollectionSearchResult((long) out.size(), out.subList(Math.min(from, out.size()), Math.min(out.size(), from + pageSize)));
    }

    @SuppressWarnings("unchecked")
    private NeteaseMusicClient.CollectionSearchResult parseQqAlbums(Map<String, Object> json, MusicSearchType type) {
        Map<String, Object> data = asMap(json.get("data"));
        Map<String, Object> album = data == null ? null : asMap(data.get("album"));
        Object rows = album == null ? null : album.get("list");
        List<SearchCollectionItem> out = new ArrayList<>();
        if (rows instanceof List) for (Object row : (List<?>) rows) if (row instanceof Map) {
            Map<String, Object> s = (Map<String, Object>) row;
            String mid = firstNonEmpty(asString(s.get("albumMID")), asString(s.get("albumMid")), asString(s.get("mid")), asString(s.get("albumID")), asString(s.get("id")));
            String cover = asString(s.get("pic"));
            if ((cover == null || cover.isEmpty()) && mid != null) cover = "https://y.gtimg.cn/music/photo_new/T002R500x500M000" + mid + ".jpg";
            SearchCollectionItem item = new SearchCollectionItem(mid, MusicSource.QQ, type, firstNonEmpty(asString(s.get("albumName")), asString(s.get("name"))), firstNonEmpty(asString(s.get("singerName")), asString(s.get("singer"))), null, null, null, cover, null, null);
            String artistId = firstNonEmpty(asString(s.get("singerMid")), asString(s.get("singerMID")), asString(s.get("singerId")), asString(s.get("singerID")));
            if (artistId != null) {
                item.setArtistId(artistId);
                item.setArtistIds(Collections.singletonList(artistId));
            }
            if (item.getId() != null && item.getName() != null) out.add(item);
        }
        Long total = album == null ? 0L : asLongObj(album.get("totalnum"));
        return new NeteaseMusicClient.CollectionSearchResult(total == null ? (long) out.size() : total, out);
    }

    /** Prefer same-recording word timings; any enhanced failure retains the web LRC path. */
    public LyricInfo fetchLyrics(String id) {
        try {
            Map<String, Object> param = new LinkedHashMap<>();
            param.put("songMid", id);
            param.put("crypt", 1);
            param.put("ct", 19);
            param.put("cv", 2111);
            param.put("qrc", 1);
            param.put("qrc_t", 0);
            param.put("lrc_t", 0);
            param.put("roma", 0);
            param.put("roma_t", 0);
            param.put("trans", 0);
            param.put("trans_t", 0);
            param.put("type", 0);
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("module", "music.musichallSong.PlayLyricInfo");
            request.put("method", "GetPlayLyricInfo");
            request.put("param", param);
            Map<String, Object> comm = new LinkedHashMap<>();
            comm.put("ct", 24);
            comm.put("cv", 0);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("comm", comm);
            body.put("req_1", request);
            Map<String, Object> json = musicUPost(body, MusicErrorCode.UPSTREAM_LYRIC_FAILED);
            Map<String, Object> result = asMap(json.get("req_1"));
            Map<String, Object> data = result == null ? null : asMap(result.get("data"));
            if (result != null && Integer.valueOf(0).equals(asInt(result.get("code"))) && data != null) {
                LyricInfo lyric = WordLyricCodec.decodeQq(asString(data.get("lyric")));
                if (lyric.getLineLyrics() != null) return lyric;
            }
        } catch (Exception ex) {
            log.debug("QQ enhanced lyric unavailable for {}: {}", id, ex.getClass().getSimpleName());
        }
        return new LyricInfo(fetchLyric(id), null);
    }

    public String fetchLyric(String songMid) {
        HttpUrl url = HttpUrl.parse(LYRIC_URL).newBuilder()
                .addQueryParameter("songmid", songMid)
                .addQueryParameter("format", "json")
                .addQueryParameter("nobase64", "1")
                .build();
        Request req = new Request.Builder()
                .url(url)
                .header("Referer", REFERER)
                .header("User-Agent", "Mozilla/5.0")
                .header("Accept", "application/json")
                .get()
                .build();
        Map<String, Object> json = callJson(req, MusicErrorCode.UPSTREAM_LYRIC_FAILED);
        Object lyric = json.get("lyric");
        return lyric instanceof String ? (String) lyric : null;
    }

    /**
     * Fetch song metadata (name/artist/album) by songmid. Used by the play
     * fallback path in {@link MusicService} when the primary source's
     * tf-pay call fails and we need a keyword to search other sources.
     * Returns null if upstream errors.
     */
    @SuppressWarnings("unchecked")
    public SongSearchItem fetchSongInfo(String songMid) {
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("song_mid", songMid);
        Map<String, Object> req1 = new LinkedHashMap<>();
        req1.put("module", "music.pf_song_detail_svr");
        req1.put("method", "get_song_detail_yqq");
        req1.put("param", param);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("req_1", req1);

        String bodyJson;
        try {
            bodyJson = objectMapper.writer()
                    .with(JsonGenerator.Feature.ESCAPE_NON_ASCII)
                    .writeValueAsString(body);
        } catch (Exception e) {
            log.debug("QQ songInfo body build failed: {}", e.getMessage());
            return null;
        }

        HttpUrl url = HttpUrl.parse(SEARCH_URL).newBuilder()
                .addQueryParameter("loginUin", "0")
                .addQueryParameter("hostUin", "0")
                .addQueryParameter("format", "json")
                .addQueryParameter("inCharset", "utf-8")
                .addQueryParameter("outCharset", "utf-8")
                .addQueryParameter("notice", "0")
                .addQueryParameter("platform", "wk_v15.json")
                .addQueryParameter("needNewCode", "0")
                .build();

        Request req = new Request.Builder()
                .url(url)
                .header("Referer", REFERER)
                .header("User-Agent", "Mozilla/5.0")
                .header("Accept", "application/json")
                .post(RequestBody.create(bodyJson, JSON))
                .build();

        Map<String, Object> json;
        try {
            json = callJson(req, MusicErrorCode.UPSTREAM_PLAY_FAILED);
        } catch (Exception e) {
            log.debug("QQ songInfo lookup failed for mid={}: {}", songMid, e.getMessage());
            return null;
        }

        Object req1Obj = json.get("req_1");
        if (!(req1Obj instanceof Map)) return null;
        Object data = ((Map<?, ?>) req1Obj).get("data");
        if (!(data instanceof Map)) return null;
        Object track = ((Map<?, ?>) data).get("track_info");
        if (!(track instanceof Map)) return null;
        Map<String, Object> t = (Map<String, Object>) track;

        SongSearchItem v = new SongSearchItem();
        v.setSource(MusicSource.QQ);
        v.setId(firstNonEmpty(asString(t.get("mid")), songMid));
        v.setName(firstNonEmpty(asString(t.get("title")), asString(t.get("name"))));
        Object singers = singerValue(t);
        v.setArtist(joinSingers(singers));
        setArtistIds(v, singers, t);
        Map<String, Object> album = asMap(t.get("album"));
        if (album != null) {
            v.setAlbum(asString(album.get("name")));
            v.setAlbumId(asString(album.get("mid")));
            String albumMid = asString(album.get("mid"));
            if (albumMid != null && !albumMid.isEmpty()) {
                v.setCoverUrl("https://y.gtimg.cn/music/photo_new/T002R500x500M000" + albumMid + ".jpg");
            }
        }
        Integer interval = asInt(t.get("interval"));
        if (interval != null && interval > 0) {
            v.setDurationSec(interval);
            v.setDurationMs((long) interval * 1000L);
        }
        return (v.getName() == null || v.getName().isEmpty()) ? null : v;
    }

    /**
     * Similar songs via {@code music.recommend.TrackRelationServer/GetSimilarSongs}.
     * That module keys on the numeric songid, while the rest of this site uses
     * songmid, so a non-numeric id is first resolved through the song-detail
     * module. Returns an empty list (never throws) when upstream has no
     * similar songs or the lookup fails — similar songs are an enhancement,
     * not a hard dependency of the player.
     */
    public List<SongSearchItem> fetchSimilarSongs(String id, int limit) {
        try {
            Long songId = numericSongId(id);
            if (songId == null) return Collections.emptyList();

            Map<String, Object> param = new LinkedHashMap<>();
            param.put("songid", songId);
            Map<String, Object> req1 = new LinkedHashMap<>();
            req1.put("module", "music.recommend.TrackRelationServer");
            req1.put("method", "GetSimilarSongs");
            req1.put("param", param);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("req_1", req1);

            Map<String, Object> json = musicUPost(body, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
            return parseSimilarSongs(json, id, Math.max(1, limit));
        } catch (Exception e) {
            log.warn("QQ similar songs failed for {}: {}", id, e.getMessage());
            return Collections.emptyList();
        }
    }

    /** Numeric songid for a songmid (or the id itself when already numeric); null when unknown. */
    private Long numericSongId(String id) {
        if (id == null || id.trim().isEmpty()) return null;
        String trimmed = id.trim();
        try {
            return Long.parseLong(trimmed);
        } catch (NumberFormatException ignored) {
            // songmid — resolve below
        }
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("song_mid", trimmed);
        Map<String, Object> req1 = new LinkedHashMap<>();
        req1.put("module", "music.pf_song_detail_svr");
        req1.put("method", "get_song_detail_yqq");
        req1.put("param", param);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("req_1", req1);
        Map<String, Object> json = musicUPost(body, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
        Map<String, Object> data = unwrapMusicUData(json);
        Map<String, Object> track = data == null ? null : asMap(data.get("track_info"));
        return track == null ? null : asLongObj(track.get("id"));
    }

    /**
     * GetSimilarSongs groups results into recommendation cards
     * ({@code data.song[].song[]}); older/related modules return a flat
     * {@code songInfoList}. Flatten both, de-duplicate by mid and drop the
     * seed song itself.
     */
    @SuppressWarnings("unchecked")
    private List<SongSearchItem> parseSimilarSongs(Map<String, Object> json, String seedId, int limit) {
        Map<String, Object> data = unwrapMusicUData(json);
        if (data == null) return Collections.emptyList();

        List<Map<String, Object>> rows = new ArrayList<>();
        Object groups = data.get("song");
        if (groups instanceof List) {
            for (Object group : (List<?>) groups) {
                if (!(group instanceof Map)) continue;
                Object songs = ((Map<String, Object>) group).get("song");
                if (songs instanceof List) {
                    for (Object song : (List<?>) songs) {
                        if (song instanceof Map) rows.add((Map<String, Object>) song);
                    }
                } else if (((Map<String, Object>) group).get("mid") != null) {
                    rows.add((Map<String, Object>) group);
                }
            }
        }
        if (rows.isEmpty()) {
            Object flat = firstNonEmptyList(data.get("songInfoList"), data.get("list"));
            if (flat instanceof List) {
                for (Object song : (List<?>) flat) {
                    if (song instanceof Map) rows.add((Map<String, Object>) song);
                }
            }
        }

        List<SongSearchItem> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> row : rows) {
            SongSearchItem item = toSongItem(row);
            String mid = item.getId();
            if (mid == null || mid.isEmpty() || mid.equals(seedId) || !seen.add(mid)) continue;
            out.add(item);
            if (out.size() >= limit) break;
        }
        return out;
    }

    private static Object firstNonEmptyList(Object first, Object second) {
        if (first instanceof List && !((List<?>) first).isEmpty()) return first;
        return second;
    }

    /**
     * QQ toplist list. Posts to {@code musicu.fcg} with
     * {@code musicToplist.ToplistInfoServer/GetAll} and flattens the
     * {@code group[].toplist[]} structure into a single list.
     */
    public List<ToplistItem> fetchToplists() {
        Map<String, Object> req1 = new LinkedHashMap<>();
        req1.put("module", "musicToplist.ToplistInfoServer");
        req1.put("method", "GetAll");
        req1.put("param", new LinkedHashMap<String, Object>());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("req_1", req1);

        Map<String, Object> json = musicUPost(body, MusicErrorCode.UPSTREAM_TOPLIST_FAILED);
        return parseToplists(json);
    }

    /**
     * QQ toplist detail ({@code ToplistInfoServer/GetDetail}). Supports native
     * offset/num pagination — we convert {@code page} (1-based) to offset.
     * For "新歌榜" pass {@code topId="27"}.
     */
    public ToplistDetailView fetchToplistDetail(String topId, int page, int pageSize) {
        int offset = Math.max(0, (page - 1) * pageSize);
        int topIdInt;
        try {
            topIdInt = Integer.parseInt(topId);
        } catch (NumberFormatException e) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_TOPLIST_FAILED,
                    "qq topId must be integer: " + topId);
        }

        Map<String, Object> param = new LinkedHashMap<>();
        param.put("topId", topIdInt);
        param.put("offset", offset);
        param.put("num", pageSize);
        param.put("period", "");

        Map<String, Object> req1 = new LinkedHashMap<>();
        req1.put("module", "musicToplist.ToplistInfoServer");
        req1.put("method", "GetDetail");
        req1.put("param", param);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("req_1", req1);

        Map<String, Object> json = musicUPost(body, MusicErrorCode.UPSTREAM_TOPLIST_FAILED);
        return parseToplistDetail(json, topId, page, pageSize);
    }

    public PlaylistListView fetchPlaylists(String category, String order, int page, int pageSize) {
        int rawOffset = Math.max(0, (page - 1) * pageSize);
        int batchSize = Math.min(60, Math.max(pageSize * 3, pageSize));

        PlaylistListView out = new PlaylistListView();
        out.setSource(MusicSource.QQ);
        out.setCategory(category);
        out.setOrder(order);
        out.setPage(page);
        out.setPageSize(pageSize);
        out.setList(Collections.emptyList());

        List<PlaylistItem> accessible = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int attempt = 0; attempt < 3 && accessible.size() < pageSize; attempt++) {
            Map<String, Object> json = fetchPlaylistListPageJson(category, order, rawOffset, batchSize);
            PlaylistListView batch = parsePlaylistList(json, category, order, page, pageSize);
            if (out.getTotal() == null) out.setTotal(batch.getTotal());

            List<PlaylistItem> candidates = batch.getList();
            if (candidates == null || candidates.isEmpty()) break;

            for (PlaylistItem item : candidates) {
                if (item == null || item.getId() == null || item.getId().isEmpty()) continue;
                if (!seen.add(item.getId())) continue;
                // Trust the list upstream result; skip per-item detail verification.
                // The old isPlaylistAccessible() check issued one serial detail request
                // per playlist (N+1) and pushed first paint past 9s.
                accessible.add(item);
                if (accessible.size() >= pageSize) break;
            }
            rawOffset += batchSize;
        }

        out.setList(accessible);
        return out;
    }

    /** QQ homepage/editorial recommended playlists. */
    public PlaylistListView fetchRecommendedPlaylists(int limit) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("module", "playlist.HotRecommendServer");
        req.put("method", "get_hot_recommend");
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("async", 1);
        param.put("cmd", 2);
        req.put("param", param);

        Map<String, Object> comm = new LinkedHashMap<>();
        comm.put("ct", 24);
        comm.put("cv", 0);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("comm", comm);
        body.put("req_1", req);
        Map<String, Object> json = musicUPost(body, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);

        PlaylistListView v = new PlaylistListView(MusicSource.QQ, "recommend", "recommend", 1, limit, 0L,
                Collections.emptyList());
        Map<String, Object> response = asMap(json.get("req_1"));
        Map<String, Object> reqData = response == null ? null : asMap(response.get("data"));
        Object rows = reqData == null ? null : reqData.get("v_hot");
        if (!(rows instanceof List)) return v;

        List<PlaylistItem> out = new ArrayList<>();
        for (Object item : ((List<?>) rows).subList(0, Math.min(limit, ((List<?>) rows).size()))) {
            if (!(item instanceof Map)) continue;
            Map<String, Object> s = (Map<String, Object>) item;
            PlaylistItem p = new PlaylistItem();
            p.setSource(MusicSource.QQ);
            p.setId(asString(s.get("content_id")));
            p.setName(asString(s.get("title")));
            p.setCoverUrl(httpsCover(asString(s.get("cover"))));
            p.setDescription(firstNonEmpty(asString(s.get("rcmdcontent")), asString(s.get("rcmdtemplate"))));
            p.setCreatorName(asString(s.get("username")));
            p.setPlayCount(asLongObj(s.get("listen_num")));
            if (p.getId() != null && !p.getId().isEmpty()) out.add(p);
        }
        v.setTotal((long) out.size());
        v.setList(out);
        return v;
    }

    public PlaylistDetailView fetchPlaylistDetail(String disstid, int page, int pageSize) {
        try {
            Map<String, Object> json = fetchPlaylistDetailJson(disstid);
            return parsePlaylistDetail(json, disstid, page, pageSize);
        } catch (MusicBusinessException e) {
            // Plaza playlists fail the legacy endpoint's privacy check
            // (subcode 4000 "check privacy error!") without a login session.
            // The DissInfo module serves the same playlists anonymously.
            log.warn("QQ playlist detail legacy endpoint failed for {}, trying DissInfo: {}",
                    disstid, e.getMessage());
            return fetchPlaylistDetailViaDissInfo(disstid, page, pageSize);
        }
    }

    private PlaylistDetailView fetchPlaylistDetailViaDissInfo(String disstid, int page, int pageSize) {
        long dissId;
        try {
            dissId = Long.parseLong(disstid.trim());
        } catch (RuntimeException e) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_PLAYLIST_FAILED,
                    "qq playlist id is not numeric: " + disstid);
        }
        Map<String, Object> comm = new LinkedHashMap<>();
        comm.put("ct", 24);
        comm.put("cv", 4747474);
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("disstid", dissId);
        param.put("enc_host_uin", "");
        param.put("tag", 1);
        param.put("userinfo", 1);
        param.put("song_begin", Math.max(0, (page - 1) * pageSize));
        param.put("song_num", pageSize);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("module", "music.srfDissInfo.DissInfo");
        request.put("method", "CgiGetDiss");
        request.put("param", param);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("comm", comm);
        body.put("req_1", request);
        Map<String, Object> json = musicUPost(body, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);
        return parseDissInfoPlaylistDetail(json, disstid, page, pageSize);
    }

    @SuppressWarnings("unchecked")
    private PlaylistDetailView parseDissInfoPlaylistDetail(Map<String, Object> json, String reqId,
                                                           int page, int pageSize) {
        PlaylistDetailView v = new PlaylistDetailView();
        v.setId(reqId);
        v.setSource(MusicSource.QQ);
        v.setPage(page);
        v.setPageSize(pageSize);
        v.setList(Collections.emptyList());

        Map<String, Object> req = asMap(json.get("req_1"));
        Map<String, Object> data = req == null ? null : asMap(req.get("data"));
        if (data == null) return v;
        ensureQqJsonSuccess(data, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);

        Map<String, Object> dirinfo = asMap(data.get("dirinfo"));
        if (dirinfo != null) {
            String id = asString(dirinfo.get("id"));
            if (id != null && !id.isEmpty()) v.setId(id);
            v.setName(firstNonEmpty(asString(dirinfo.get("title")), asString(dirinfo.get("dissname"))));
            v.setCoverUrl(httpsCover(firstNonEmpty(asString(dirinfo.get("picurl")),
                    asString(dirinfo.get("logo")))));
            v.setDescription(unescapeHtml(asString(dirinfo.get("desc"))));
            v.setCreatorName(firstNonEmpty(asString(dirinfo.get("host_nick")),
                    asString(dirinfo.get("nickname"))));
            Long playCount = asLongObj(dirinfo.get("listennum"));
            if (playCount != null) v.setPlayCount(playCount);
            Object updateTime = dirinfo.get("mtime");
            if (updateTime == null || "0".equals(asString(updateTime))) updateTime = dirinfo.get("ctime");
            if (updateTime != null) v.setUpdateTime(asString(updateTime));
            Integer total = asInt(dirinfo.get("songnum"));
            if (total == null) total = asInt(data.get("total_song_num"));
            v.setTotal(total);
        }

        Object songListObj = data.get("songlist");
        if (!(songListObj instanceof List)) return v;
        List<SongSearchItem> out = new ArrayList<>();
        for (Object item : (List<?>) songListObj) {
            if (!(item instanceof Map)) continue;
            try {
                SongSearchItem si = toSongItem((Map<String, Object>) item);
                if (si.getId() != null && !si.getId().isEmpty()) out.add(si);
            } catch (RuntimeException e) {
                log.warn("QQ playlist song parse skipped: {}", e.getMessage());
            }
        }
        v.setList(out);
        return v;
    }

    public AlbumDetailView fetchAlbumDetail(String albumMid, int page, int pageSize) {
        int begin = Math.max(0, (page - 1) * pageSize);
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("albumMid", albumMid);
        param.put("begin", begin);
        param.put("num", pageSize);
        param.put("order", 2);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("module", "music.musichallAlbum.AlbumSongList");
        request.put("method", "GetAlbumSongList");
        request.put("param", param);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("req_1", request);
        Map<String, Object> json = musicUPost(body, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);

        Map<String, Object> req = asMap(json.get("req_1"));
        Map<String, Object> data = req == null ? null : asMap(req.get("data"));
        List<SongSearchItem> songs = new ArrayList<>();
        if (data != null && data.get("songList") instanceof List) {
            for (Object row : (List<?>) data.get("songList")) {
                Map<String, Object> wrapper = asMap(row);
                Map<String, Object> song = wrapper == null ? null : asMap(wrapper.get("songInfo"));
                if (song == null) song = wrapper;
                if (song != null) songs.add(toSongItem(song));
            }
        }

        SongSearchItem first = songs.isEmpty() ? null : songs.get(0);
        String publishTime = null;
        if (data != null && data.get("songList") instanceof List && !((List<?>) data.get("songList")).isEmpty()) {
            Map<String, Object> wrapper = asMap(((List<?>) data.get("songList")).get(0));
            Map<String, Object> song = wrapper == null ? null : asMap(wrapper.get("songInfo"));
            Map<String, Object> album = song == null ? null : asMap(song.get("album"));
            publishTime = album == null ? null : asString(album.get("time_public"));
        }
        Integer total = data == null ? null : asInt(data.get("totalNum"));
        return new AlbumDetailView(albumMid, MusicSource.QQ,
                first == null ? null : first.getAlbum(),
                "https://y.gtimg.cn/music/photo_new/T002R500x500M000" + albumMid + ".jpg",
                null,
                first == null ? null : first.getArtist(),
                publishTime,
                page, pageSize, total, songs);
    }

    public ArtistWorksView fetchArtistWorks(String artistMid, String type, int page, int pageSize) {
        if ("album".equals(type)) return fetchArtistAlbums(artistMid, page, pageSize);
        int begin = Math.max(0, (page - 1) * pageSize);
        Map<String, Object> comm = new LinkedHashMap<>();
        comm.put("ct", 24);
        comm.put("cv", 4747474);
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("singermid", artistMid);
        param.put("order", 5);
        param.put("begin", begin);
        param.put("num", pageSize);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("module", "music.web_singer_info_svr");
        request.put("method", "get_singer_detail_info");
        request.put("param", param);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("comm", comm);
        body.put("singer", request);
        Map<String, Object> json = musicUPost(body, MusicErrorCode.UPSTREAM_SEARCH_FAILED);

        Map<String, Object> singer = asMap(json.get("singer"));
        Integer code = singer == null ? null : asInt(singer.get("code"));
        if (code != null && code != 0) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_SEARCH_FAILED,
                    "qq singer works business error code=" + code);
        }
        Map<String, Object> data = singer == null ? null : asMap(singer.get("data"));
        List<SongSearchItem> songs = new ArrayList<>();
        if (data != null && data.get("songlist") instanceof List) {
            for (Object row : (List<?>) data.get("songlist")) {
                Map<String, Object> song = asMap(row);
                if (song != null) songs.add(toSongItem(song));
            }
        }
        return new ArtistWorksView(artistMid, MusicSource.QQ, "song", page, pageSize,
                data == null ? null : asInt(data.get("total_song")), songs, Collections.emptyList());
    }

    private ArtistWorksView fetchArtistAlbums(String artistMid, int page, int pageSize) {
        int begin = Math.max(0, (page - 1) * pageSize);
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("singerMid", artistMid);
        param.put("begin", begin);
        param.put("num", pageSize);
        param.put("order", 0);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("module", "music.musichallAlbum.AlbumListServer");
        request.put("method", "GetAlbumList");
        request.put("param", param);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("req_1", request);
        Map<String, Object> json = musicUPost(body, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
        Map<String, Object> req = asMap(json.get("req_1"));
        Map<String, Object> data = req == null ? null : asMap(req.get("data"));
        List<AlbumSummaryItem> albums = new ArrayList<>();
        if (data != null && data.get("albumList") instanceof List) {
            for (Object row : (List<?>) data.get("albumList")) {
                Map<String, Object> album = asMap(row);
                if (album == null) continue;
                String mid = asString(album.get("albumMid"));
                if (mid == null || mid.isEmpty()) continue;
                albums.add(new AlbumSummaryItem(mid, MusicSource.QQ,
                        asString(album.get("albumName")), asString(album.get("singerName")),
                        artistMid, Collections.singletonList(artistMid),
                        "https://y.gtimg.cn/music/photo_new/T002R500x500M000" + mid + ".jpg",
                        asString(album.get("publishDate")), asInt(album.get("totalNum")), null));
            }
        }
        return new ArtistWorksView(artistMid, MusicSource.QQ, "album", page, pageSize,
                data == null ? null : asInt(data.get("total")), Collections.emptyList(), albums);
    }

    /** Shared {@code musicu.fcg} POST path. Handles body serialization (forces
     *  non-ASCII escape, same rationale as search — QQ rejects raw UTF-8),
     *  adds the standard query params, and unwraps via {@link #callJson}. */
    private Map<String, Object> musicUPost(Map<String, Object> body, MusicErrorCode onFail) {
        String bodyJson;
        try {
            bodyJson = objectMapper.writer()
                    .with(JsonGenerator.Feature.ESCAPE_NON_ASCII)
                    .writeValueAsString(body);
        } catch (Exception e) {
            throw new MusicBusinessException(onFail,
                    "failed to build qq musicu body: " + e.getMessage(), e);
        }
        HttpUrl url = HttpUrl.parse(SEARCH_URL).newBuilder()
                .addQueryParameter("loginUin", "0")
                .addQueryParameter("hostUin", "0")
                .addQueryParameter("format", "json")
                .addQueryParameter("inCharset", "utf-8")
                .addQueryParameter("outCharset", "utf-8")
                .addQueryParameter("notice", "0")
                .addQueryParameter("platform", "wk_v15.json")
                .addQueryParameter("needNewCode", "0")
                .build();
        Request req = new Request.Builder()
                .url(url)
                .header("Referer", REFERER)
                .header("User-Agent", "Mozilla/5.0")
                .header("Accept", "application/json")
                .post(RequestBody.create(bodyJson, JSON))
                .build();
        Map<String, Object> json = callJson(req, onFail);
        ensureMusicUSuccess(json, onFail);
        return json;
    }

    @SuppressWarnings("unchecked")
    private List<ToplistItem> parseToplists(Map<String, Object> json) {
        Map<String, Object> root = unwrapMusicUData(json);
        if (root == null) return Collections.emptyList();
        Object groupObj = root.get("group");
        if (!(groupObj instanceof List)) return Collections.emptyList();

        List<ToplistItem> out = new ArrayList<>();
        for (Object g : (List<?>) groupObj) {
            if (!(g instanceof Map)) continue;
            Object tops = ((Map<?, ?>) g).get("toplist");
            if (!(tops instanceof List)) continue;
            for (Object t : (List<?>) tops) {
                if (!(t instanceof Map)) continue;
                Map<String, Object> s = (Map<String, Object>) t;
                ToplistItem item = new ToplistItem();
                item.setSource(MusicSource.QQ);
                item.setId(asString(s.get("topId")));
                item.setName(firstNonEmpty(asString(s.get("title")), asString(s.get("titleDetail"))));
                item.setCoverUrl(firstNonEmpty(
                        asString(s.get("headPicUrl")),
                        asString(s.get("picUrl")),
                        asString(s.get("frontPicUrl"))));
                item.setDescription(asString(s.get("titleDetail")));
                item.setUpdateTime(asString(s.get("updateTime")));
                if (item.getId() != null && !item.getId().isEmpty()) out.add(item);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private ToplistDetailView parseToplistDetail(Map<String, Object> json, String reqId, int page, int pageSize) {
        ToplistDetailView v = new ToplistDetailView();
        v.setId(reqId);
        v.setSource(MusicSource.QQ);
        v.setPage(page);
        v.setPageSize(pageSize);
        v.setList(Collections.emptyList());

        Map<String, Object> root = unwrapMusicUData(json);
        if (root == null) return v;

        String topId = asString(root.get("topId"));
        if (topId != null && !topId.isEmpty()) v.setId(topId);
        v.setName(firstNonEmpty(asString(root.get("title")), asString(root.get("name"))));
        v.setCoverUrl(firstNonEmpty(
                asString(root.get("frontPicUrl")),
                asString(root.get("headPicUrl")),
                asString(root.get("picUrl"))));
        v.setDescription(asString(root.get("titleDetail")));
        v.setUpdateTime(asString(root.get("updateTime")));

        Integer total = asInt(root.get("songTotalNum"));
        if (total == null) total = asInt(root.get("total_song_num"));
        if (total == null) total = asInt(root.get("totalNum"));
        v.setTotal(total);

        Object songList = root.get("songInfoList");
        if (!(songList instanceof List)) {
            Map<String, Object> nested = asMap(root.get("data"));
            if (nested != null) songList = nested.get("songInfoList");
        }
        if (!(songList instanceof List)) songList = root.get("song");
        if (!(songList instanceof List)) {
            Map<String, Object> nested = asMap(root.get("data"));
            if (nested != null) songList = nested.get("song");
        }
        if (!(songList instanceof List)) return v;

        List<SongSearchItem> out = new ArrayList<>();
        for (Object item : (List<?>) songList) {
            if (!(item instanceof Map)) continue;
            SongSearchItem si = toSongItem((Map<String, Object>) item);
            if (si.getId() != null && !si.getId().isEmpty()) out.add(si);
        }
        v.setList(out);
        return v;
    }

    @SuppressWarnings("unchecked")
    private PlaylistListView parsePlaylistList(Map<String, Object> json,
                                               String category,
                                               String order,
                                               int page,
                                               int pageSize) {
        PlaylistListView v = new PlaylistListView();
        v.setSource(MusicSource.QQ);
        v.setCategory(category);
        v.setOrder(order);
        v.setPage(page);
        v.setPageSize(pageSize);
        v.setList(Collections.emptyList());

        Object dataObj = json.get("data");
        if (!(dataObj instanceof Map)) return v;
        Map<String, Object> data = (Map<String, Object>) dataObj;

        Long total = asLongObj(data.get("sum"));
        if (total != null) v.setTotal(total);

        Object listObj = data.get("list");
        if (!(listObj instanceof List)) return v;

        List<PlaylistItem> out = new ArrayList<>();
        for (Object item : (List<?>) listObj) {
            if (!(item instanceof Map)) continue;
            Map<String, Object> s = (Map<String, Object>) item;
            PlaylistItem p = new PlaylistItem();
            p.setSource(MusicSource.QQ);
            p.setId(asString(s.get("dissid")));
            p.setName(asString(s.get("dissname")));
            p.setCoverUrl(asString(s.get("imgurl")));
            p.setDescription(asString(s.get("introduction")));
            p.setPlayCount(asLongObj(s.get("listennum")));
            Map<String, Object> creator = asMap(s.get("creator"));
            if (creator != null) {
                p.setCreatorName(asString(creator.get("name")));
            }
            if (p.getId() != null && !p.getId().isEmpty()) out.add(p);
        }
        v.setList(out);
        return v;
    }

    @SuppressWarnings("unchecked")
    private PlaylistDetailView parsePlaylistDetail(Map<String, Object> json, String reqId, int page, int pageSize) {
        PlaylistDetailView v = new PlaylistDetailView();
        v.setId(reqId);
        v.setSource(MusicSource.QQ);
        v.setPage(page);
        v.setPageSize(pageSize);
        v.setList(Collections.emptyList());

        Object cdlistObj = json.get("cdlist");
        if (!(cdlistObj instanceof List) || ((List<?>) cdlistObj).isEmpty()) return v;
        Object first = ((List<?>) cdlistObj).get(0);
        if (!(first instanceof Map)) return v;
        Map<String, Object> playlist = (Map<String, Object>) first;

        String disstid = asString(playlist.get("disstid"));
        if (disstid != null && !disstid.isEmpty()) v.setId(disstid);
        v.setName(firstNonEmpty(asString(playlist.get("dissname")), asString(playlist.get("title"))));
        v.setCoverUrl(firstNonEmpty(asString(playlist.get("logo")), asString(playlist.get("picurl"))));
        v.setDescription(unescapeHtml(asString(playlist.get("desc"))));
        v.setCreatorName(firstNonEmpty(asString(playlist.get("nickname")), asString(playlist.get("nick"))));
        Long playCount = asLongObj(playlist.get("visitnum"));
        if (playCount != null) v.setPlayCount(playCount);
        Object updateTime = playlist.get("mtime");
        if (updateTime == null || "0".equals(asString(updateTime))) updateTime = playlist.get("ctime");
        if (updateTime != null) v.setUpdateTime(asString(updateTime));

        Object totalObj = playlist.get("songnum");
        if (totalObj == null) totalObj = playlist.get("total_song_num");
        Integer total = asInt(totalObj);
        v.setTotal(total);

        Object songListObj = playlist.get("songlist");
        if (!(songListObj instanceof List)) return v;
        List<?> songs = (List<?>) songListObj;
        int from = Math.max(0, (page - 1) * pageSize);
        if (from >= songs.size()) return v;
        int to = Math.min(songs.size(), from + pageSize);

        List<SongSearchItem> out = new ArrayList<>();
        for (Object item : songs.subList(from, to)) {
            if (!(item instanceof Map)) continue;
            try {
                SongSearchItem si = toSongItem((Map<String, Object>) item);
                if (si.getId() != null && !si.getId().isEmpty()) out.add(si);
            } catch (RuntimeException e) {
                log.warn("QQ playlist song parse skipped: {}", e.getMessage());
            }
        }
        v.setList(out);
        return v;
    }

    private Map<String, Object> fetchPlaylistListPageJson(String category, String order, int sin, int count) {
        int safeSin = Math.max(0, sin);
        int ein = safeSin + Math.max(1, count) - 1;
        HttpUrl url = HttpUrl.parse(PLAYLIST_LIST_URL).newBuilder()
                .addQueryParameter("picmid", "1")
                .addQueryParameter("rnd", "0.123")
                .addQueryParameter("g_tk", "732560869")
                .addQueryParameter("loginUin", "0")
                .addQueryParameter("hostUin", "0")
                .addQueryParameter("format", "json")
                .addQueryParameter("inCharset", "utf8")
                .addQueryParameter("outCharset", "utf-8")
                .addQueryParameter("notice", "0")
                .addQueryParameter("platform", "yqq.json")
                .addQueryParameter("needNewCode", "0")
                .addQueryParameter("categoryId", qqPlaylistCategoryId(category))
                .addQueryParameter("sortId", qqPlaylistSortId(order))
                .addQueryParameter("sin", String.valueOf(safeSin))
                .addQueryParameter("ein", String.valueOf(ein))
                .build();
        Request req = new Request.Builder()
                .url(url)
                .header("Referer", REFERER)
                .header("User-Agent", "Mozilla/5.0")
                .header("Accept", "application/json")
                .get()
                .build();
        return callJson(req, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);
    }

    private Map<String, Object> fetchPlaylistDetailJson(String disstid) {
        HttpUrl url = HttpUrl.parse(PLAYLIST_DETAIL_URL).newBuilder()
                .addQueryParameter("type", "1")
                .addQueryParameter("json", "1")
                .addQueryParameter("utf8", "1")
                .addQueryParameter("onlysong", "0")
                .addQueryParameter("new_format", "1")
                .addQueryParameter("disstid", disstid)
                .build();
        Request req = new Request.Builder()
                .url(url)
                .header("Referer", REFERER)
                .header("User-Agent", "Mozilla/5.0")
                .header("Accept", "application/json")
                .get()
                .build();
        Map<String, Object> json = callJsonp(req, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);
        ensureQqJsonSuccess(json, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);
        return json;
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
    private Map<String, Object> unwrapMusicUData(Map<String, Object> json) {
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

    @SuppressWarnings("unchecked")
    private List<SongSearchItem> parseCpSearch(Map<String, Object> json) {
        Map<String, Object> data = asMap(json.get("data"));
        if (data == null) return Collections.emptyList();
        Map<String, Object> song = asMap(data.get("song"));
        if (song == null) return Collections.emptyList();
        Object listObj = song.get("list");
        if (!(listObj instanceof List)) return Collections.emptyList();

        List<SongSearchItem> out = new ArrayList<>();
        for (Object item : (List<?>) listObj) {
            if (!(item instanceof Map)) continue;
            SongSearchItem v = toCpSongItem((Map<String, Object>) item);
            if (v.getId() != null && !v.getId().isEmpty()) {
                out.add(v);
            }
        }
        return out;
    }

    private SongSearchItem toCpSongItem(Map<String, Object> s) {
        SongSearchItem v = new SongSearchItem();
        v.setSource(MusicSource.QQ);
        v.setId(firstNonEmpty(asString(s.get("songmid")), asString(s.get("songid"))));
        v.setName(firstNonEmpty(asString(s.get("songname")), asString(s.get("songorig")), asString(s.get("name"))));
        Object singers = singerValue(s);
        v.setArtist(joinSingers(singers));
        setArtistIds(v, singers, s);
        v.setAlbum(firstNonEmpty(asString(s.get("albumname")), asString(s.get("albumdesc"))));
        v.setAlbumId(asString(s.get("albummid")));
        String albumMid = asString(s.get("albummid"));
        if (albumMid != null && !albumMid.isEmpty()) {
            v.setCoverUrl("https://y.gtimg.cn/music/photo_new/T002R500x500M000" + albumMid + ".jpg");
        }
        Integer interval = asInt(s.get("interval"));
        if (interval != null) {
            v.setDurationSec(interval);
            v.setDurationMs((long) interval * 1000L);
        }
        v.setAvailableQualities(qualitiesFromFile(asMap(s.get("file"))));
        if (v.getAvailableQualities() == null || v.getAvailableQualities().isEmpty()) {
            List<String> q = new ArrayList<>();
            if (asLong(s.get("size128")) > 0 || asLong(s.get("size128mp3")) > 0) q.add("128k");
            if (asLong(s.get("size320")) > 0 || asLong(s.get("size320mp3")) > 0) q.add("320k");
            if (asLong(s.get("sizeflac")) > 0) q.add("flac");
            v.setAvailableQualities(q);
        }
        return v;
    }

    private SongSearchItem toSongItem(Map<String, Object> s) {
        SongSearchItem v = new SongSearchItem();
        v.setSource(MusicSource.QQ);
        v.setId(asString(s.get("mid")));
        v.setName(firstNonEmpty(asString(s.get("title")), asString(s.get("name"))));
        Object singers = singerValue(s);
        v.setArtist(joinSingers(singers));
        setArtistIds(v, singers, s);
        Map<String, Object> album = asMap(s.get("album"));
        if (album != null) {
            v.setAlbum(firstNonEmpty(asString(album.get("title")), asString(album.get("name"))));
            v.setAlbumId(asString(album.get("mid")));
            String mid = asString(album.get("mid"));
            if (mid != null && !mid.isEmpty()) {
                v.setCoverUrl("https://y.gtimg.cn/music/photo_new/T002R500x500M000" + mid + ".jpg");
            }
        }
        Integer interval = asInt(s.get("interval"));
        if (interval != null) {
            v.setDurationSec(interval);
            v.setDurationMs((long) interval * 1000L);
        }
        v.setAvailableQualities(qualitiesFromFile(asMap(s.get("file"))));
        return v;
    }

    private List<String> qualitiesFromFile(Map<String, Object> file) {
        List<String> q = new ArrayList<>();
        if (file == null) return q;
        if (asLong(file.get("size_128mp3")) > 0) q.add("128k");
        if (asLong(file.get("size_320mp3")) > 0) q.add("320k");
        if (asLong(file.get("size_flac")) > 0) q.add("flac");
        if (asLong(file.get("size_hires")) > 0) q.add("flac24bit");
        return q;
    }

    @SuppressWarnings("unchecked")
    private String joinSingers(Object singerObj) {
        if (singerObj instanceof Map) singerObj = Collections.singletonList(singerObj);
        if (singerObj instanceof String) return (String) singerObj;
        if (!(singerObj instanceof List)) return null;
        StringBuilder sb = new StringBuilder();
        for (Object s : (List<?>) singerObj) {
            String n = s instanceof Map
                    ? firstNonEmpty(asString(((Map<String, Object>) s).get("name")), asString(((Map<String, Object>) s).get("singerName")))
                    : asString(s);
            if (n == null || n.isEmpty()) continue;
            if (sb.length() > 0) sb.append(" / ");
            sb.append(n);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private void setArtistIds(SongSearchItem item, Object singerObj, Map<String, Object> song) {
        List<String> ids = idsFromMaps(singerObj, "mid", "id", "singerMid", "singerid");
        if (ids.isEmpty()) {
            String id = firstNonEmpty(asString(song.get("singerMid")), asString(song.get("singerMID")),
                    asString(song.get("singerId")), asString(song.get("singerid")));
            if (id != null && !id.isEmpty()) ids = Collections.singletonList(id);
        }
        item.setArtistIds(ids);
        item.setArtistId(ids.isEmpty() ? null : ids.get(0));
    }

    /** Normalizes QQ's full singer list and toplist summary fields. */
    private Object singerValue(Map<String, Object> song) {
        Object singers = song.get("singer");
        if (singers instanceof List && !((List<?>) singers).isEmpty()) return singers;
        if (singers instanceof Map || singers instanceof String) return singers;
        String name = firstNonEmpty(asString(song.get("singerName")), asString(song.get("artist")));
        String mid = firstNonEmpty(asString(song.get("singerMid")), asString(song.get("singerMID")),
                asString(song.get("singerId")), asString(song.get("singerid")));
        if (name == null && mid == null) return singers;
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("name", name);
        fallback.put("mid", mid);
        return Collections.singletonList(fallback);
    }

    private Map<String, Object> callJson(Request req, MusicErrorCode onFail) {
        Call call = okHttpClient.newCall(req);
        MusicRequestBudget.constrain(call, 5, TimeUnit.SECONDS);
        try (Response resp = call.execute()) {
            ResponseBody rb = resp.body();
            String raw = rb == null ? "" : rb.string();
            if (!resp.isSuccessful()) {
                log.warn("QQ upstream non-2xx status={} body={}", resp.code(), truncate(raw));
                throw new MusicBusinessException(onFail,
                        "qq upstream returned " + resp.code());
            }
            return objectMapper.readValue(raw, MAP_TYPE);
        } catch (IOException e) {
            log.warn("QQ upstream I/O failed: {}", e.getMessage());
            throw new MusicBusinessException(onFail, "qq upstream I/O failed: " + e.getMessage(), e);
        } catch (MusicBusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("QQ upstream parse failed: {}", e.getMessage());
            throw new MusicBusinessException(onFail, "qq upstream parse failed: " + e.getMessage(), e);
        }
    }

    private Map<String, Object> callJsonp(Request req, MusicErrorCode onFail) {
        Call call = okHttpClient.newCall(req);
        MusicRequestBudget.constrainToRemaining(call);
        try (Response resp = call.execute()) {
            ResponseBody rb = resp.body();
            String raw = rb == null ? "" : rb.string();
            if (!resp.isSuccessful()) {
                log.warn("QQ upstream non-2xx status={} body={}", resp.code(), truncate(raw));
                throw new MusicBusinessException(onFail,
                        "qq upstream returned " + resp.code());
            }
            return objectMapper.readValue(stripJsonp(raw), MAP_TYPE);
        } catch (IOException e) {
            log.warn("QQ upstream I/O failed: {}", e.getMessage());
            throw new MusicBusinessException(onFail, "qq upstream I/O failed: " + e.getMessage(), e);
        } catch (MusicBusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("QQ upstream parse failed: {}", e.getMessage());
            throw new MusicBusinessException(onFail, "qq upstream parse failed: " + e.getMessage(), e);
        }
    }

    private boolean isPlaylistAccessible(String disstid) {
        try {
            fetchPlaylistDetailJson(disstid);
            return true;
        } catch (MusicBusinessException e) {
            return false;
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

    private static long asLong(Object v) {
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            try { return Long.parseLong((String) v); } catch (NumberFormatException e) { return 0L; }
        }
        return 0L;
    }

    private static String unescapeHtml(String s) {
        if (s == null) return null;
        return s.replace("&#160;", " ")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&quot;", "\"");
    }

    private void ensureQqJsonSuccess(Map<String, Object> json, MusicErrorCode onFail) {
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

    private static String qqPlaylistCategoryId(String category) {
        if (category == null || category.trim().isEmpty()) return "10000000";
        String trimmed = category.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            if (!Character.isDigit(trimmed.charAt(i))) return "10000000";
        }
        return trimmed;
    }

    private static String httpsCover(String value) {
        return value == null ? null : value.replaceFirst("^http://", "https://");
    }

    private static String qqPlaylistSortId(String order) {
        if (order == null || order.trim().isEmpty()) return "5";
        String trimmed = order.trim().toLowerCase();
        if ("new".equals(trimmed) || "latest".equals(trimmed) || "time".equals(trimmed)) {
            return "2";
        }
        if ("hot".equals(trimmed) || "popular".equals(trimmed)) {
            return "5";
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (!Character.isDigit(trimmed.charAt(i))) return "5";
        }
        return trimmed;
    }

    @SuppressWarnings("unchecked")
    public ArtistDetailView fetchArtistDetail(String id) {
        try {
            // The old c.y.qq.com singer endpoint now returns code=-1. The
            // musicu detail-info method still returns the singer profile and
            // song list for both current and newly added singer mids.
            Map<String, Object> comm = new LinkedHashMap<>();
            comm.put("ct", 24);
            comm.put("cv", 4747474);
            Map<String, Object> param = new LinkedHashMap<>();
            param.put("singermid", id);
            param.put("order", 5);
            param.put("begin", 0);
            param.put("num", 30);
            Map<String, Object> singerReq = new LinkedHashMap<>();
            singerReq.put("module", "music.web_singer_info_svr");
            singerReq.put("method", "get_singer_detail_info");
            singerReq.put("param", param);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("comm", comm);
            body.put("singer", singerReq);
            Map<String, Object> json = musicUPost(body, MusicErrorCode.UPSTREAM_SEARCH_FAILED);

            Map<String, Object> singer = asMap(json.get("singer"));
            if (singer == null || !Integer.valueOf(0).equals(asInt(singer.get("code")))) return null;
            Map<String, Object> data = asMap(singer.get("data"));
            if (data == null) return null;
            Map<String, Object> info = asMap(data.get("singer_info"));
            ArtistDetailView v = new ArtistDetailView();
            v.setId(id);
            v.setSource(MusicSource.QQ);
            if (info != null) {
                v.setName(asString(info.get("name")));
                String mid = firstNonEmpty(asString(info.get("mid")), id);
                if (mid != null && !mid.isEmpty()) {
                    v.setCoverUrl("https://y.gtimg.cn/music/photo_new/T001R500x500M000" + mid + ".jpg");
                }
            }
            v.setSongCount(asInt(data.get("total_song")));
            v.setAlbumCount(asInt(data.get("total_album")));
            v.setDescription(firstNonEmpty(
                    asString(data.get("singer_brief")),
                    asString(data.get("briefDesc"))
            ));
            if ((v.getName() == null || v.getName().isEmpty()) && (v.getDescription() == null || v.getDescription().isEmpty())) {
                return null;
            }
            return v;
        } catch (Exception e) {
            log.warn("QQ artist detail failed for {}: {}", id, e.getMessage());
            return null;
        }
    }
}
