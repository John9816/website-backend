package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.module.music.api.dto.AlbumDetailView;
import com.example.website.module.music.api.dto.ArtistDetailView;
import com.example.website.module.music.api.dto.ArtistWorksView;
import com.example.website.module.music.api.dto.MusicSearchType;
import com.example.website.module.music.api.dto.PlaylistDetailView;
import com.example.website.module.music.api.dto.PlaylistListView;
import com.example.website.module.music.api.dto.RecognizeResultView;
import com.example.website.module.music.api.dto.SearchCollectionItem;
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

import java.util.Collections;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
public class NeteaseMusicClient {

    private static final String CLOUD_SEARCH_URL = "https://music.163.com/api/cloudsearch/pc";
    private static final String SEARCH_URL = "https://music.163.com/api/search/get/web";
    private static final String LYRIC_URL  = "https://music.163.com/api/song/lyric/v1";
    private static final String TOPLIST_URL = "https://music.163.com/api/toplist";
    private static final String PLAYLIST_LIST_URL = "https://music.163.com/api/playlist/list";
    private static final String RECOMMENDED_PLAYLIST_URL = "https://music.163.com/api/personalized/playlist";
    private static final String PLAYLIST_DETAIL_URL = "https://music.163.com/api/v3/playlist/detail";

    private final NeteaseHttpTransport transport;
    private final NeteaseResponseParser parser = new NeteaseResponseParser();

    @Autowired
    NeteaseMusicClient(NeteaseHttpTransport transport) {
        this.transport = transport;
    }

    public NeteaseMusicClient(OkHttpClient okHttpClient, ObjectMapper objectMapper) {
        this(new NeteaseHttpTransport(okHttpClient, objectMapper));
    }

    public List<SongSearchItem> search(String keyword, int page, int pageSize) {
        Map<String, Object> json = searchJson(keyword, MusicSearchType.SONG, page, pageSize);
        return parser.parseSearch(json);
    }

    public CollectionSearchResult searchCollections(String keyword, MusicSearchType type, int page, int pageSize) {
        if (type == null || type == MusicSearchType.SONG) {
            return new CollectionSearchResult(0L, Collections.emptyList());
        }
        Map<String, Object> json = searchJson(keyword, type, page, pageSize);
        return parser.parseCollectionSearch(json, type);
    }

    private Map<String, Object> searchJson(String keyword, MusicSearchType type, int page, int pageSize) {
        int offset = Math.max(0, (page - 1) * pageSize);
        String searchType = neteaseSearchType(type);

        try {
            return transport.callJson(transport.searchRequest(CLOUD_SEARCH_URL, keyword, searchType, offset, pageSize),
                    MusicErrorCode.UPSTREAM_SEARCH_FAILED);
        } catch (MusicBusinessException e) {
            log.warn("Netease cloudsearch failed, falling back to legacy search: {}", e.getMessage());
            return transport.callJson(transport.searchRequest(SEARCH_URL, keyword, searchType, offset, pageSize),
                    MusicErrorCode.UPSTREAM_SEARCH_FAILED);
        }
    }

    private static String neteaseSearchType(MusicSearchType type) {
        if (type == null) return "1";
        switch (type) {
            case ALBUM:
                return "10";
            case ARTIST:
                return "100";
            case PLAYLIST:
                return "1000";
            case SONG:
            default:
                return "1";
        }
    }

    /**
     * Returns [lineLyrics, karaokeLyrics]. Either element may be null.
     */
    public String[] fetchLyric(String songId) {
        HttpUrl url = HttpUrl.parse(LYRIC_URL).newBuilder()
                .addQueryParameter("cp", "false")
                .addQueryParameter("id", songId)
                .addQueryParameter("lv", "0")
                .addQueryParameter("tv", "0")
                .addQueryParameter("rv", "0")
                .addQueryParameter("kv", "0")
                .addQueryParameter("yv", "0")
                .addQueryParameter("ytv", "0")
                .addQueryParameter("yrv", "0")
                .build();
        Request req = transport.officialGet(url);
        Map<String, Object> json = transport.callJson(req, MusicErrorCode.UPSTREAM_LYRIC_FAILED);
        return parser.parseLyric(json);
    }

    /**
     * Fetch song metadata (name/artist/album) by id. Used by the play
     * fallback path in {@link MusicService} when the primary source's
     * tf-pay call fails and we need a keyword to search other sources.
     * Returns null if upstream errors or the song is unknown.
     */
    public SongSearchItem fetchSongInfo(String id) {
        HttpUrl url = HttpUrl.parse("https://music.163.com/api/song/detail").newBuilder()
                .addQueryParameter("ids", "[" + id + "]")
                .build();
        Request req = transport.officialGet(url);
        Map<String, Object> json;
        try {
            json = transport.callJson(req, MusicErrorCode.UPSTREAM_PLAY_FAILED);
        } catch (RuntimeException e) {
            log.debug("Netease songInfo lookup failed for id={}: {}", id, e.getMessage());
            return null;
        }
        return parser.parseSongInfo(json);
    }

    /**
     * Similar songs ({@code /v1/discovery/simiSong}). There is no plain
     * {@code /api/*} GET for this in the web client — it is a weapi POST with
     * {@code {songid, offset, limit}} — so the same payload is sent through
     * the encrypted client protocols (see {@link NeteaseCrypto}), with a plain
     * API GET as last resort. Returns an empty list (never throws) on any
     * upstream failure.
     */
    public List<SongSearchItem> fetchSimilarSongs(String id, int limit) {
        int safeLimit = Math.max(1, Math.min(50, limit));
        try {
            Map<String, Object> payload = new java.util.LinkedHashMap<>();
            payload.put("songid", id);
            payload.put("offset", 0);
            payload.put("limit", safeLimit);
            Map<String, Object> json = transport.encryptedPost("/v1/discovery/simiSong", payload);
            List<SongSearchItem> songs = parser.parseSimilarSongs(json, id, safeLimit);
            if (!songs.isEmpty()) return songs;
        } catch (RuntimeException e) {
            log.warn("Netease similar songs failed for {}: {}", id, e.getMessage());
        }
        try {
            HttpUrl url = HttpUrl.parse("https://music.163.com/api/v1/discovery/simiSong").newBuilder()
                    .addQueryParameter("songid", id)
                    .addQueryParameter("offset", "0")
                    .addQueryParameter("limit", String.valueOf(safeLimit))
                    .build();
            Map<String, Object> json = transport.callJson(transport.officialGet(url), MusicErrorCode.UPSTREAM_SEARCH_FAILED);
            return parser.parseSimilarSongs(json, id, safeLimit);
        } catch (RuntimeException e) {
            log.warn("Netease similar songs plain fallback failed for {}: {}", id, e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * Audio-fingerprint match (听歌识曲), proxying to NetEase's
     * {@code /music/audio/match} — the endpoint TuneFreeNext and the official
     * clients call with a locally computed fingerprint. Payload per public
     * implementations (pyncm {@code GetMatchTrackByFP}, NeteaseCloudMusicApi
     * {@code audio_match}): {@code {audioFP: base64 fingerprint,
     * duration: seconds, sessionId: string}}.
     *
     * @return matched song in the unified shape, or {@code matched=false}
     *         when upstream finds nothing (a normal outcome, not an error)
     */
    public RecognizeResultView recognize(
            String audioFP, int durationSec, String sessionId) {
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("audioFP", audioFP);
        payload.put("duration", durationSec);
        payload.put("sessionId", sessionId == null || sessionId.trim().isEmpty()
                ? java.util.UUID.randomUUID().toString() : sessionId.trim());
        Map<String, Object> json = transport.encryptedPost("/music/audio/match", payload);
        return parser.parseRecognizeResult(json);
    }

    public ArtistDetailView fetchArtistDetail(String id) {
        try {
            // Working endpoint: /api/v1/artist/{id} returns briefDesc.
            HttpUrl url = HttpUrl.parse("https://music.163.com/api/v1/artist/" + id).newBuilder().build();
            Request req = transport.officialGet(url);
            Map<String, Object> json = transport.callJson(req, MusicErrorCode.UPSTREAM_PLAY_FAILED);
            return parser.parseArtistDetail(json, id);
        } catch (RuntimeException e) {
            log.warn("Netease artist detail failed for {}: {}", id, e.getMessage());
            return null;
        }
    }

    /**
     * Netease toplist list ({@code api/toplist}). Returns the curated set of
     * charts exposed on music.163.com — each entry's {@code id} can be fed
     * back into {@link #fetchToplistDetail} to pull the songs.
     */
    public List<ToplistItem> fetchToplists() {
        Request req = transport.officialGet(TOPLIST_URL);
        Map<String, Object> json = transport.callJson(req, MusicErrorCode.UPSTREAM_TOPLIST_FAILED);
        return parser.parseToplists(json);
    }

    public PlaylistListView fetchPlaylists(String category, String order, int page, int pageSize) {
        int offset = Math.max(0, (page - 1) * pageSize);
        HttpUrl url = HttpUrl.parse(PLAYLIST_LIST_URL).newBuilder()
                .addQueryParameter("cat", category)
                .addQueryParameter("order", order)
                .addQueryParameter("limit", String.valueOf(pageSize))
                .addQueryParameter("offset", String.valueOf(offset))
                .build();
        Request req = transport.officialGet(url);
        Map<String, Object> json = transport.callJson(req, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);
        return parser.parsePlaylistList(json, category, order, page, pageSize);
    }

    /** Anonymous/homepage recommended playlists. This is separate from the category playlist feed. */
    public PlaylistListView fetchRecommendedPlaylists(int limit) {
        HttpUrl url = HttpUrl.parse(RECOMMENDED_PLAYLIST_URL).newBuilder()
                .addQueryParameter("limit", String.valueOf(limit))
                .build();
        Map<String, Object> json = transport.callJson(transport.officialGet(url), MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);
        return parser.parseRecommendedPlaylists(json, limit);
    }

    public PlaylistDetailView fetchPlaylistDetail(String id, int page, int pageSize) {
        Request req = playlistDetailRequest(id);
        Map<String, Object> json = transport.callJson(req, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);
        return parser.parsePlaylistDetail(json, id, page, pageSize);
    }

    public AlbumDetailView fetchAlbumDetail(String id, int page, int pageSize) {
        Request req = transport.officialGet("https://music.163.com/api/album/" + id);
        Map<String, Object> json = transport.callJson(req, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);
        return parser.parseAlbumDetail(json, id, page, pageSize);
    }

    public ArtistWorksView fetchArtistWorks(String artistId, String type, int page, int pageSize) {
        int offset = Math.max(0, (page - 1) * pageSize);
        if ("album".equals(type)) {
            HttpUrl url = HttpUrl.parse("https://music.163.com/api/artist/albums/" + artistId).newBuilder()
                    .addQueryParameter("offset", String.valueOf(offset))
                    .addQueryParameter("limit", String.valueOf(pageSize))
                    .build();
            Map<String, Object> json = transport.callJson(transport.officialGet(url), MusicErrorCode.UPSTREAM_SEARCH_FAILED);
            return parser.parseArtistAlbums(json, artistId, page, pageSize, offset);
        }

        HttpUrl url = HttpUrl.parse("https://music.163.com/api/v1/artist/songs").newBuilder()
                .addQueryParameter("id", artistId)
                .addQueryParameter("offset", String.valueOf(offset))
                .addQueryParameter("limit", String.valueOf(pageSize))
                .addQueryParameter("order", "hot")
                .build();
        Map<String, Object> json = transport.callJson(transport.officialGet(url), MusicErrorCode.UPSTREAM_SEARCH_FAILED);
        return parser.parseArtistSongs(json, artistId, page, pageSize);
    }

    /**
     * Netease playlist/toplist detail ({@code api/v3/playlist/detail}). Same
     * endpoint serves both regular playlists and official charts. Upstream
     * returns all tracks in one shot (no native offset/limit), so we ask for
     * up to 1000 and slice in memory.
     */
    public ToplistDetailView fetchToplistDetail(String id, int page, int pageSize) {
        Request req = playlistDetailRequest(id);
        Map<String, Object> json = transport.callJson(req, MusicErrorCode.UPSTREAM_TOPLIST_FAILED);
        return parser.parseToplistDetail(json, id, page, pageSize);
    }

    private Request playlistDetailRequest(String id) {
        HttpUrl url = HttpUrl.parse(PLAYLIST_DETAIL_URL).newBuilder()
                .addQueryParameter("id", id)
                .addQueryParameter("n", "1000")
                .addQueryParameter("s", "0")
                .build();
        return transport.officialGet(url);
    }

    static String neteaseImageUrl(Object picId) {
        return NeteaseResponseParser.neteaseImageUrl(picId);
    }

    public static class CollectionSearchResult {
        private final Long total;
        private final List<SearchCollectionItem> list;

        public CollectionSearchResult(Long total, List<SearchCollectionItem> list) {
            this.total = total;
            this.list = list;
        }

        public Long getTotal() {
            return total;
        }

        public List<SearchCollectionItem> getList() {
            return list;
        }
    }
}
