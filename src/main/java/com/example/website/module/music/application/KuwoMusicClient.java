package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.config.OkHttpConfig;
import com.example.website.module.music.api.dto.AlbumDetailView;
import com.example.website.module.music.api.dto.ArtistDetailView;
import com.example.website.module.music.api.dto.ArtistWorksView;
import com.example.website.module.music.api.dto.LyricInfo;
import com.example.website.module.music.api.dto.MusicSearchType;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlaylistDetailView;
import com.example.website.module.music.api.dto.PlaylistListView;
import com.example.website.module.music.api.dto.SearchCollectionItem;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.example.website.module.music.api.dto.ToplistDetailView;
import com.example.website.module.music.api.dto.ToplistItem;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Metrics;
import lombok.extern.slf4j.Slf4j;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.annotation.PreDestroy;

import static com.example.website.module.music.application.KuwoResponseParser.isEmpty;

/**
 * Kuwo search client. Note: the endpoint is HTTP, not HTTPS — this is by
 * design, the upstream does not offer an HTTPS variant that accepts the
 * {@code client=kt} mobile query. The spec warns that browsers would hit
 * mixed-content blocks if they tried to call it directly; we proxy it here
 * so the frontend never sees the HTTP URL.
 *
 * <p>Lyrics prefer Kuwo LRCX word timing and fall back to its Web LRC endpoint.
 */
@Slf4j
@Component
public class KuwoMusicClient implements AutoCloseable {

    private static final String MUSIC_INFO_URL = "http://www.kuwo.cn/api/www/music/musicInfo";
    private static final String LYRIC_URL = "http://www.kuwo.cn/openapi/v1/www/lyric/getlyric";
    private static final String TOPLIST_TREE_URL = "http://qukudata.kuwo.cn/q.k";
    private static final String TOPLIST_DETAIL_URL = "http://kbangserver.kuwo.cn/ksong.s";
    private static final String PLAYLIST_LIST_URL = "http://wapi.kuwo.cn/api/pc/classify/playlist/getRcmPlayList";
    private static final String PLAYLIST_DETAIL_URL = "http://nplserver.kuwo.cn/pl.svc";

    private final KuwoHttpTransport transport;
    private final KuwoResponseParser parser = new KuwoResponseParser();
    private final KuwoCoverResolver coverResolver;

    public KuwoMusicClient(OkHttpClient okHttpClient, ObjectMapper objectMapper) {
        this(okHttpClient, objectMapper, new MusicMetrics(Metrics.globalRegistry));
    }

    public KuwoMusicClient(@Qualifier(OkHttpConfig.CLIENT_MUSIC) OkHttpClient okHttpClient,
                           ObjectMapper objectMapper, MusicMetrics metrics) {
        this(new KuwoHttpTransport(okHttpClient, objectMapper), metrics);
    }

    @Autowired
    KuwoMusicClient(KuwoHttpTransport transport, MusicMetrics metrics) {
        this.transport = transport;
        this.coverResolver = transport.createCoverResolver(metrics);
    }

    @PreDestroy
    @Override
    public void close() {
        coverResolver.close();
    }

    /** Same-song LRCX includes word timings; ordinary web lyrics remain the fallback. */
    public LyricInfo fetchLyrics(String id) {
        try {
            LyricInfo lyric = transport.enhancedLyric(id);
            if (lyric != null && lyric.getLineLyrics() != null) return lyric;
        } catch (IOException | RuntimeException ex) {
            log.debug("Kuwo enhanced lyric unavailable for {}: {}", id, ex.getClass().getSimpleName());
        }
        return new LyricInfo(fetchLyric(id), null);
    }

    public String fetchLyric(String songId) {
        HttpUrl url = HttpUrl.parse(LYRIC_URL).newBuilder()
                .addQueryParameter("musicId", songId)
                .build();
        Request req = new Request.Builder()
                .url(url)
                .header("Referer", "http://www.kuwo.cn/")
                .header("User-Agent", "Mozilla/5.0")
                .header("Accept", "application/json")
                .get()
                .build();
        Map<String, Object> json = transport.callJson(req, MusicErrorCode.UPSTREAM_LYRIC_FAILED);
        return parser.parseLyric(json);
    }

    public List<SongSearchItem> search(String keyword, int page, int pageSize) {
        Request req = transport.searchRequest(keyword, "music", page, pageSize);
        return parser.parseSearch(transport.callJson(req, MusicErrorCode.UPSTREAM_SEARCH_FAILED));
    }

    public NeteaseMusicClient.CollectionSearchResult searchCollections(String keyword, MusicSearchType type, int page, int pageSize) {
        if (type == null || type == MusicSearchType.SONG) return new NeteaseMusicClient.CollectionSearchResult(0L, Collections.emptyList());
        String filter = type == MusicSearchType.PLAYLIST ? "playlist" : type.getValue();
        Request req = transport.searchRequest(keyword, filter, page, pageSize);
        return parser.parseCollectionSearch(transport.collectionSearch(req), type);
    }

    /**
     * Best-effort song metadata lookup by id. Kuwo's public musicInfo
     * endpoint often requires a csrf cookie / secret header that we don't
     * have, so this may return null. Callers must treat null as "unable to
     * reverse-lookup; no fallback possible from kuwo as primary".
     */
    public SongSearchItem fetchSongInfo(String id) {
        HttpUrl url = HttpUrl.parse(MUSIC_INFO_URL).newBuilder()
                .addQueryParameter("mid", id)
                .build();
        Request req = new Request.Builder()
                .url(url)
                .header("Referer", "http://www.kuwo.cn/")
                .header("User-Agent", "Mozilla/5.0")
                .header("Accept", "application/json")
                .header("Cookie", "kw_token=BACKEND")
                .header("csrf", "BACKEND")
                .get()
                .build();
        return parser.parseSongInfo(transport.songInfo(req, id), id);
    }

    /**
     * Kuwo toplist list. The upstream is a tree endpoint — each node has a
     * {@code child} array; leaf entries (actual charts) carry a
     * {@code sourceid} field that the detail endpoint consumes as {@code id}.
     * We recurse and flatten all sourceid-bearing nodes.
     */
    public List<ToplistItem> fetchToplists() {
        HttpUrl url = HttpUrl.parse(TOPLIST_TREE_URL).newBuilder()
                .addQueryParameter("op", "query")
                .addQueryParameter("cont", "tree")
                .addQueryParameter("node", "2")
                .addQueryParameter("pn", "0")
                .addQueryParameter("rn", "1000")
                .addQueryParameter("fmt", "json")
                .addQueryParameter("level", "2")
                .build();
        Request req = transport.jsonRequest(url);
        Map<String, Object> json = transport.callJson(req, MusicErrorCode.UPSTREAM_TOPLIST_FAILED);
        return parser.parseToplists(json);
    }

    /**
     * Kuwo toplist detail. {@code kbangserver} supports native {@code pn/rn}
     * pagination (pn is 0-based). For "酷我新歌榜" pass {@code id="17"}.
     */
    public ToplistDetailView fetchToplistDetail(String id, int page, int pageSize) {
        int pn = Math.max(0, page - 1);
        HttpUrl url = HttpUrl.parse(TOPLIST_DETAIL_URL).newBuilder()
                .addQueryParameter("from", "pc")
                .addQueryParameter("fmt", "json")
                .addQueryParameter("pn", String.valueOf(pn))
                .addQueryParameter("rn", String.valueOf(pageSize))
                .addQueryParameter("type", "bang")
                .addQueryParameter("data", "content")
                .addQueryParameter("id", id)
                .build();
        Request req = transport.jsonRequest(url);
        Map<String, Object> json = transport.callJson(req, MusicErrorCode.UPSTREAM_TOPLIST_FAILED);
        ToplistDetailView view = parser.parseToplistDetail(json, id, page, pageSize);
        enrichMissingArtistIds(view.getList());
        enrichMissingCoverUrls(view.getList());
        fillToplistMetaFromList(view);
        return view;
    }

    public PlaylistListView fetchPlaylists(int page, int pageSize) {
        // Kuwo's pn is 0-based; convert the 1-based page like every other method in this client.
        int pn = Math.max(0, page - 1);
        HttpUrl url = HttpUrl.parse(PLAYLIST_LIST_URL).newBuilder()
                .addQueryParameter("loginUid", "0")
                .addQueryParameter("loginSid", "0")
                .addQueryParameter("appUid", "76039576")
                .addQueryParameter("pn", String.valueOf(pn))
                .addQueryParameter("rn", String.valueOf(pageSize))
                .build();
        Request req = transport.jsonRequest(url);
        Map<String, Object> json = transport.callJson(req, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);
        return parser.parsePlaylistList(json, page, pageSize);
    }

    /** Kuwo homepage recommended playlists. */
    public PlaylistListView fetchRecommendedPlaylists(int limit) {
        PlaylistListView view = fetchPlaylists(1, limit);
        view.setCategory("recommend");
        view.setOrder("recommend");
        return view;
    }

    public PlaylistDetailView fetchPlaylistDetail(String id, int page, int pageSize) {
        int pn = Math.max(0, page - 1);
        HttpUrl url = HttpUrl.parse(PLAYLIST_DETAIL_URL).newBuilder()
                .addQueryParameter("op", "getlistinfo")
                .addQueryParameter("pid", id)
                .addQueryParameter("pn", String.valueOf(pn))
                .addQueryParameter("rn", String.valueOf(pageSize))
                .addQueryParameter("encode", "utf8")
                .addQueryParameter("keyset", "pl2012")
                .addQueryParameter("vipver", "MUSIC_9.1.1.2_BCS2")
                .addQueryParameter("newver", "1")
                .build();
        Request req = transport.jsonRequest(url);
        Map<String, Object> json = transport.callJson(req, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);
        PlaylistDetailView view = parser.parsePlaylistDetail(json, id, page, pageSize);
        enrichMissingArtistIds(view.getList());
        return view;
    }

    public AlbumDetailView fetchAlbumDetail(String id, int page, int pageSize) {
        Map<String, Object> json = transport.callJson(transport.catalogRequest("albuminfo", id, null, page, pageSize),
                MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);
        List<SongSearchItem> songs = parser.songsFromRows(json.get("musiclist"));
        // Exact-name lookups precede the album-wide artist ID fallback.
        enrichMissingArtistIds(songs);
        return parser.parseAlbumDetail(json, id, page, pageSize, songs);
    }

    public ArtistWorksView fetchArtistWorks(String artistId, String type, int page, int pageSize) {
        Map<String, Object> json = transport.callJson(transport.catalogRequest(
                "album".equals(type) ? "albumlist" : "artist2music", null, artistId, page, pageSize),
                MusicErrorCode.UPSTREAM_SEARCH_FAILED);
        ArtistWorksView view = parser.parseArtistWorks(json, artistId, type, page, pageSize);
        enrichMissingArtistIds(view.getSongs());
        return view;
    }

    private void fillToplistMetaFromList(ToplistDetailView view) {
        if (view == null) return;
        if (!isEmpty(view.getCoverUrl())
                && !isEmpty(view.getName())
                && !isEmpty(view.getDescription())
                && !isEmpty(view.getUpdateTime())) {
            return;
        }

        try {
            for (ToplistItem item : fetchToplists()) {
                if (!view.getId().equals(item.getId())) continue;
                if (isEmpty(view.getName())) view.setName(item.getName());
                if (isEmpty(view.getCoverUrl())) view.setCoverUrl(item.getCoverUrl());
                if (isEmpty(view.getDescription())) view.setDescription(item.getDescription());
                if (isEmpty(view.getUpdateTime())) view.setUpdateTime(item.getUpdateTime());
                return;
            }
        } catch (MusicBusinessException ex) {
            log.debug("Kuwo toplist meta fallback failed for id={}: {}", view.getId(), ex.getMessage());
        }
    }

    /** Some Kuwo detail responses omit artistid; recover it by exact artist-name lookup. */
    private void enrichMissingArtistIds(List<SongSearchItem> songs) {
        if (songs == null || songs.isEmpty()) return;
        Map<String, List<String>> resolved = new LinkedHashMap<>();
        for (SongSearchItem song : songs) {
            if (song == null || song.getArtistIds() != null && !song.getArtistIds().isEmpty()) continue;
            String artist = song.getArtist();
            if (artist == null || artist.trim().isEmpty()) continue;
            String cacheKey = artist.trim().toLowerCase();
            List<String> ids = resolved.computeIfAbsent(cacheKey, key -> lookupArtistIds(artist));
            if (!ids.isEmpty()) {
                song.setArtistIds(ids);
                song.setArtistId(ids.get(0));
            }
        }
    }

    private List<String> lookupArtistIds(String artist) {
        List<String> ids = new ArrayList<>();
        String[] names = artist.split("\\s*/\\s*|\\s*[,&;|]\\s*");
        for (String name : names) {
            String query = name.trim();
            if (query.isEmpty()) continue;
            try {
                NeteaseMusicClient.CollectionSearchResult result =
                        searchCollections(query, MusicSearchType.ARTIST, 1, 5);
                if (result == null || result.getList() == null) continue;
                for (SearchCollectionItem item : result.getList()) {
                    if (item == null || item.getId() == null || item.getId().isEmpty()) continue;
                    if (query.equalsIgnoreCase(item.getName())) {
                        if (!ids.contains(item.getId())) ids.add(item.getId());
                        break;
                    }
                }
            } catch (RuntimeException ex) {
                log.debug("Kuwo artist id lookup failed for {}: {}", query, ex.getMessage());
            }
        }
        return ids;
    }

    /** Resolve missing chart artwork concurrently; Kuwo's chart payload omits per-song pictures. */
    private void enrichMissingCoverUrls(List<SongSearchItem> songs) {
        if (songs == null || songs.isEmpty()) return;
        long deadline = System.nanoTime() + Math.min(TimeUnit.SECONDS.toNanos(2), MusicRequestBudget.remainingNanos());
        Map<String, CompletableFuture<String>> pending = new LinkedHashMap<>();
        for (SongSearchItem song : songs) {
            if (song == null || !isEmpty(song.getCoverUrl()) || isEmpty(song.getId())) continue;
            pending.computeIfAbsent(song.getId(), coverResolver::resolve);
        }
        if (!pending.isEmpty()) {
            try {
                CompletableFuture.allOf(pending.values().toArray(new CompletableFuture[0]))
                        .get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (TimeoutException | ExecutionException ex) {
                log.debug("Kuwo cover lookup exceeded this page's wait budget");
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        for (SongSearchItem song : songs) {
            if (song == null || !isEmpty(song.getCoverUrl())) continue;
            CompletableFuture<String> lookup = pending.get(song.getId());
            String cover = lookup == null ? null : lookup.getNow(null);
            if (cover != null) song.setCoverUrl(cover);
        }
    }

    public ArtistDetailView fetchArtistDetail(String id) {
        try {
            ArtistDetailView v = new ArtistDetailView();
            v.setId(id);
            v.setSource(MusicSource.KUWO);

            try {
                fillArtistInfoByExactId(v, id);
            } catch (RuntimeException ex) {
                log.debug("Kuwo artistInfo unavailable for {}: {}", id, ex.getMessage());
            }

            // Kuwo currently returns artist 336 for some unrelated artist IDs.
            // Resolve the requested artist from its ID-scoped works response instead of
            // accepting an unmatched artistInfo row.
            if (isEmpty(v.getName())) {
                fillArtistInfoFromWorks(v, id);
            }

            if (isEmpty(v.getName())) {
                return null;
            }
            try {
                parser.fillArtistInfoFromSearch(v, id, transport.artistSearch(v.getName()));
            } catch (RuntimeException | IOException ex) {
                log.debug("Kuwo artist search enrichment unavailable for {}: {}", id, ex.getMessage());
            }
            return v;
        } catch (RuntimeException e) {
            log.warn("Kuwo artist detail failed for {}: {}", id, e.getMessage());
            return null;
        }
    }

    private void fillArtistInfoByExactId(ArtistDetailView view, String id) {
        HttpUrl url = HttpUrl.parse("http://wapi.kuwo.cn/api/www/artist/artistInfo").newBuilder()
                .addQueryParameter("artistid", id)
                .build();
        Request request = new Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0")
                .header("Referer", "http://www.kuwo.cn/")
                .get()
                .build();
        Map<String, Object> json = transport.callJson(request, MusicErrorCode.UPSTREAM_SEARCH_FAILED);
        parser.fillArtistInfoByExactId(view, id, json);
    }

    private void fillArtistInfoFromWorks(ArtistDetailView view, String id) {
        Map<String, Object> json = transport.callJson(
                transport.catalogRequest("artist2music", null, id, 1, 1),
                MusicErrorCode.UPSTREAM_SEARCH_FAILED);
        parser.fillArtistInfoFromWorks(view, json);
    }
}
