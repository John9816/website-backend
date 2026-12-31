package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.module.music.api.dto.AlbumDetailView;
import com.example.website.module.music.api.dto.ArtistDetailView;
import com.example.website.module.music.api.dto.ArtistWorksView;
import com.example.website.module.music.api.dto.LyricInfo;
import com.example.website.module.music.api.dto.MusicQuality;
import com.example.website.module.music.api.dto.MusicSearchType;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlayInfo;
import com.example.website.module.music.api.dto.PlaylistDetailView;
import com.example.website.module.music.api.dto.PlaylistItem;
import com.example.website.module.music.api.dto.PlaylistListView;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.example.website.module.music.api.dto.ToplistDetailView;
import com.example.website.module.music.api.dto.ToplistItem;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.example.website.module.music.application.MusicValueUtils.asInt;
import static com.example.website.module.music.application.MusicValueUtils.asLongObj;
import static com.example.website.module.music.application.MusicValueUtils.asMap;
import static com.example.website.module.music.application.MusicValueUtils.asString;

@Slf4j
@Component
public class QqMusicClient {
    private static final String SEARCH_CP_URL = "https://c.y.qq.com/soso/fcgi-bin/search_for_qq_cp";
    private static final String LYRIC_URL  = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg";
    private static final String PLAYLIST_LIST_URL = "https://c.y.qq.com/splcloud/fcgi-bin/fcg_get_diss_by_tag.fcg";
    private static final String PLAYLIST_DETAIL_URL = "https://c.y.qq.com/qzone/fcg-bin/fcg_ucc_getcdinfo_byids_cp.fcg";
    private static final String RESOLVER_URL = "https://api.xunhuisi.store/API/QQMusic/Song.php";

    private final QqHttpTransport transport;
    private final QqResponseParser parser = new QqResponseParser();

    @Autowired
    public QqMusicClient(QqHttpTransport transport) {
        this.transport = transport;
    }

    public QqMusicClient(OkHttpClient okHttpClient, ObjectMapper objectMapper) {
        this(new QqHttpTransport(okHttpClient, objectMapper));
    }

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

        Map<String, Object> json = transport.callJson(req, MusicErrorCode.UPSTREAM_PLAY_FAILED);
        return parser.parsePlay(json, songId, requestedQuality);
    }

    private static String resolverQuality(MusicQuality quality) {
        if (quality == MusicQuality.K128) return "standard";
        return "high";
    }

    public List<SongSearchItem> search(String keyword, int page, int pageSize) {
        Map<String, Object> json = searchCpJson(keyword, page, pageSize, "0");
        QqHttpTransport.ensureQqJsonSuccess(json, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
        return parser.parseCpSearch(json);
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
            Request req = new Request.Builder().url(url).header("Referer", QqHttpTransport.REFERER).header("User-Agent", "Mozilla/5.0").get().build();
            json = transport.callJson(req, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
            return parser.parseQqArtists(json, type, page, pageSize);
        }
        json = searchCpJson(keyword, page, pageSize, "8");
        QqHttpTransport.ensureQqJsonSuccess(json, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
        return parser.parseQqAlbums(json, type);
    }

    private Map<String, Object> searchCpJson(String keyword, int page, int pageSize, String t) {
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
                .addQueryParameter("t", t)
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
                .header("Referer", QqHttpTransport.REFERER)
                .header("User-Agent", "Mozilla/5.0")
                .header("Accept", "application/json")
                .get()
                .build();

        return transport.callJson(req, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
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
            Map<String, Object> json = transport.musicUPost(body, MusicErrorCode.UPSTREAM_LYRIC_FAILED);
            Map<String, Object> result = asMap(json.get("req_1"));
            Map<String, Object> data = result == null ? null : asMap(result.get("data"));
            if (result != null && Integer.valueOf(0).equals(asInt(result.get("code"))) && data != null) {
                LyricInfo lyric = WordLyricCodec.decodeQq(asString(data.get("lyric")));
                if (lyric.getLineLyrics() != null) return lyric;
            }
        } catch (IOException | RuntimeException ex) {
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
                .header("Referer", QqHttpTransport.REFERER)
                .header("User-Agent", "Mozilla/5.0")
                .header("Accept", "application/json")
                .get()
                .build();
        Map<String, Object> json = transport.callJson(req, MusicErrorCode.UPSTREAM_LYRIC_FAILED);
        Object lyric = json.get("lyric");
        return lyric instanceof String ? (String) lyric : null;
    }

    /**
     * Fetch song metadata (name/artist/album) by songmid. Used by the play
     * fallback path in {@link MusicService} when the primary source's
     * tf-pay call fails and we need a keyword to search other sources.
     * Returns null if upstream errors.
     */
    public SongSearchItem fetchSongInfo(String songMid) {
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("song_mid", songMid);
        Map<String, Object> req1 = new LinkedHashMap<>();
        req1.put("module", "music.pf_song_detail_svr");
        req1.put("method", "get_song_detail_yqq");
        req1.put("param", param);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("req_1", req1);

        Request req = transport.songInfoRequest(body);
        if (req == null) return null;
        Map<String, Object> json;
        try {
            json = transport.callJson(req, MusicErrorCode.UPSTREAM_PLAY_FAILED);
        } catch (RuntimeException e) {
            log.debug("QQ songInfo lookup failed for mid={}: {}", songMid, e.getMessage());
            return null;
        }
        return parser.parseSongInfo(json, songMid);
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

            Map<String, Object> json = transport.musicUPost(body, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
            return parser.parseSimilarSongs(json, id, Math.max(1, limit));
        } catch (RuntimeException e) {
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
        Map<String, Object> json = transport.musicUPost(body, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
        Map<String, Object> data = QqHttpTransport.unwrapMusicUData(json);
        Map<String, Object> track = data == null ? null : asMap(data.get("track_info"));
        return track == null ? null : asLongObj(track.get("id"));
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

        Map<String, Object> json = transport.musicUPost(body, MusicErrorCode.UPSTREAM_TOPLIST_FAILED);
        return parser.parseToplists(json);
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

        Map<String, Object> json = transport.musicUPost(body, MusicErrorCode.UPSTREAM_TOPLIST_FAILED);
        return parser.parseToplistDetail(json, topId, page, pageSize);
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
            PlaylistListView batch = parser.parsePlaylistList(json, category, order, page, pageSize);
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
        Map<String, Object> json = transport.musicUPost(body, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);
        return parser.parseRecommendedPlaylists(json, limit);
    }

    public PlaylistDetailView fetchPlaylistDetail(String disstid, int page, int pageSize) {
        try {
            Map<String, Object> json = fetchPlaylistDetailJson(disstid);
            return parser.parsePlaylistDetail(json, disstid, page, pageSize);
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
            dissId = Long.parseLong(disstid == null ? "" : disstid.trim());
        } catch (NumberFormatException e) {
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
        Map<String, Object> json = transport.musicUPost(body, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);
        return parser.parseDissInfoPlaylistDetail(json, disstid, page, pageSize);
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
        Map<String, Object> json = transport.musicUPost(body, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);
        return parser.parseAlbumDetail(json, albumMid, page, pageSize);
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
        Map<String, Object> json = transport.musicUPost(body, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
        return parser.parseArtistSongs(json, artistMid, page, pageSize);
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
        Map<String, Object> json = transport.musicUPost(body, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
        return parser.parseArtistAlbums(json, artistMid, page, pageSize);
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
                .addQueryParameter("categoryId", QqResponseParser.qqPlaylistCategoryId(category))
                .addQueryParameter("sortId", QqResponseParser.qqPlaylistSortId(order))
                .addQueryParameter("sin", String.valueOf(safeSin))
                .addQueryParameter("ein", String.valueOf(ein))
                .build();
        Request req = new Request.Builder()
                .url(url)
                .header("Referer", QqHttpTransport.REFERER)
                .header("User-Agent", "Mozilla/5.0")
                .header("Accept", "application/json")
                .get()
                .build();
        return transport.callJson(req, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);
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
                .header("Referer", QqHttpTransport.REFERER)
                .header("User-Agent", "Mozilla/5.0")
                .header("Accept", "application/json")
                .get()
                .build();
        Map<String, Object> json = transport.callJsonp(req, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);
        QqHttpTransport.ensureQqJsonSuccess(json, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);
        return json;
    }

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
            Map<String, Object> json = transport.musicUPost(body, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
            return parser.parseArtistDetail(json, id);
        } catch (RuntimeException e) {
            log.warn("QQ artist detail failed for {}: {}", id, e.getMessage());
            return null;
        }
    }
}
