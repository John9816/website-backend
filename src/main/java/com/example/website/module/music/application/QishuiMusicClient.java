package com.example.website.module.music.application;

import com.example.website.common.BusinessException;
import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.module.music.api.dto.AlbumDetailView;
import com.example.website.module.music.api.dto.AlbumSummaryItem;
import com.example.website.module.music.api.dto.ArtistDetailView;
import com.example.website.module.music.api.dto.ArtistWorksView;
import com.example.website.module.music.api.dto.LyricInfo;
import com.example.website.module.music.api.dto.MusicSearchType;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlaylistDetailView;
import com.example.website.module.music.api.dto.PlaylistItem;
import com.example.website.module.music.api.dto.ToplistDetailView;
import com.example.website.module.music.api.dto.ToplistItem;
import com.example.website.module.music.api.dto.SearchCollectionItem;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.example.website.module.music.api.dto.PlayInfo;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.Ticker;
import com.example.website.shared.concurrent.PerformanceSingleFlight;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

@Component
public class QishuiMusicClient {
    private final QishuiHttpClient http;
    private final ObjectMapper mapper;
    @Autowired private QishuiShareClient shares;
    private final Cache<String, List<String>> suggestions = Caffeine.newBuilder()
            .maximumSize(1000).expireAfterWrite(60, TimeUnit.SECONDS).build();
    private final String deviceId = UUID.randomUUID().toString().replace("-", "");
    private final ReentrantLock tokenLock = new ReentrantLock();
    private final AtomicReference<CatalogToken> clientToken = new AtomicReference<>();
    private final Cache<String, JsonNode> mediaCache;
    private final PerformanceSingleFlight mediaFlights = new PerformanceSingleFlight();

    private static final class CatalogToken {
        final String value;
        final long expiresAt;
        CatalogToken(String value, long expiresAt) { this.value = value; this.expiresAt = expiresAt; }
        boolean valid() { return System.currentTimeMillis() < expiresAt; }
    }

    @Autowired
    public QishuiMusicClient(QishuiHttpClient http, ObjectMapper mapper) {
        this(http, mapper, Ticker.systemTicker());
    }

    QishuiMusicClient(QishuiHttpClient http, ObjectMapper mapper, Ticker ticker) {
        this.http = http;
        this.mapper = mapper;
        // /media/mget contains both song metadata and lyrics. Bound serialized payload weight
        // as well as TTL; entries are public catalog data and are never returned as mutable JSON.
        this.mediaCache = Caffeine.newBuilder().maximumWeight(16 * 1024 * 1024)
                .weigher((String key, JsonNode value) -> value.toString().getBytes(StandardCharsets.UTF_8).length)
                .expireAfter(new Expiry<String, JsonNode>() {
                    public long expireAfterCreate(String key, JsonNode value, long now) {
                        // Public lyrics are stable. Missing lyrics remain briefly cached so
                        // temporary upstream omissions can recover without a six-hour wait.
                        return value.path("display_info").path("lyric_info").path("lyric_entity")
                                .path("content").asText("").trim().isEmpty()
                                ? TimeUnit.MINUTES.toNanos(5) : TimeUnit.HOURS.toNanos(6);
                    }
                    public long expireAfterUpdate(String key, JsonNode value, long now, long remaining) {
                        return expireAfterCreate(key, value, now);
                    }
                    public long expireAfterRead(String key, JsonNode value, long now, long remaining) {
                        return remaining;
                    }
                }).ticker(ticker).build();
    }

    private CatalogToken token() {
        CatalogToken cached = clientToken.get();
        if (cached != null && cached.valid()) return cached;
        MusicRequestBudget.ensureRemaining();
        try {
            if (!tokenLock.tryLock(
                    Math.min(MusicRequestBudget.remainingNanos(), TimeUnit.SECONDS.toNanos(5)),
                    TimeUnit.NANOSECONDS))
                throw new MusicBusinessException(MusicErrorCode.SERVICE_BUSY);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_TIMEOUT);
        }
        try {
            cached = clientToken.get();
            if (cached != null && cached.valid()) return cached;
            Map<String, String> q = QishuiHttpClient.common(deviceId);
            q.put("trigger_type", "cold_start");
            JsonNode r =
                    QishuiHttpClient.checked(
                            http.get(QishuiHttpClient.OPEN + "/client/token/get/", q, null).json);
            String token = r.path("client_token").asText("");
            if (token.isEmpty()) throw QishuiHttpClient.failure();
            long now = System.currentTimeMillis();
            long expiry = r.path("expires_time").asLong(0);
            if (expiry <= now / 1000 + 30) throw QishuiHttpClient.failure();
            CatalogToken fresh = new CatalogToken(token, now + Math.min(3600, expiry - now / 1000 - 30) * 1000);
            clientToken.set(fresh);
            return fresh;
        } finally {
            tokenLock.unlock();
        }
    }

    JsonNode post(String path, ObjectNode body) {
        try (MusicRequestBudget.Scope ignored = MusicRequestBudget.start(8, TimeUnit.SECONDS)) {
            return postWithinBudget(path, body);
        }
    }

    private JsonNode postWithinBudget(String path, ObjectNode body) {
        return postWithinBudget(path, body, deviceId, null);
    }

    JsonNode postFeed(String path, ObjectNode body, QishuiCredential credential) {
        if (!"/feed/song-tab/".equals(path) && !"/feed/mode/".equals(path))
            throw new IllegalArgumentException("Unsupported feed path");
        try (MusicRequestBudget.Scope ignored = MusicRequestBudget.start(8, TimeUnit.SECONDS)) {
            return postWithinBudget(path, body,
                    credential == null ? deviceId : credential.getDeviceId(),
                    credential == null ? null : credential.getUserId());
        }
    }

    private JsonNode postWithinBudget(String path, ObjectNode original, String requestDevice, String userId) {
        ObjectNode body = original.deepCopy();
        ObjectNode common = body.putObject("common_params");
        if (userId != null) common.put("user_id", userId);
        CatalogToken used = token();
        JsonNode r =
                http.post(
                                QishuiHttpClient.PLATFORM + path,
                                QishuiHttpClient.common(requestDevice),
                                body,
                                Collections.singletonMap("access-token", used.value))
                        .json;
        long code = r.path("err_no").asLong(0);
        // A late failure may invalidate only the exact generation used by that request.
        if (code == 28001003 || code == 28001008) clientToken.compareAndSet(used, null);
        return QishuiHttpClient.checked(r);
    }

    public List<String> searchSuggestions(String keyword) {
        if (keyword == null || keyword.length() > 120) throw new BusinessException(400, "Search keyword is too long");
        String q = keyword.trim();
        if (q.isEmpty()) return Collections.emptyList();
        return suggestions.get(q, key -> {
            JsonNode result = post("/search/sug/", mapper.createObjectNode().put("q", key));
            if (!result.path("sugs").isArray()) throw QishuiHttpClient.failure();
            Set<String> unique = new LinkedHashSet<>();
            for (JsonNode item : result.path("sugs")) {
                String text = item.path("suggestion").asText("").trim();
                if (!text.isEmpty() && text.length() <= 120) unique.add(text);
                if (unique.size() == 10) break;
            }
            return Collections.unmodifiableList(new ArrayList<>(unique));
        });
    }

    public String resolveShareUrl(String text) { return shares.resolve(text); }

    public List<SongSearchItem> search(String keyword, int page, int pageSize) {
        return searchEntities(keyword, "track", page, pageSize).stream()
                .map(e -> catalogTrack(e.path("track")))
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    public NeteaseMusicClient.CollectionSearchResult searchCollections(
            String keyword, MusicSearchType type, int page, int pageSize) {
        List<SearchCollectionItem> list;
        switch (type) {
            case PLAYLIST:
                list = searchEntities(keyword, "playlist", page, pageSize).stream()
                        .map(e -> playlist(e.path("playlist")))
                        .collect(Collectors.toList());
                break;
            case ARTIST:
                list = searchEntities(keyword, "artist", page, pageSize).stream()
                        .map(e -> artist(e.path("artist")))
                        .filter(Objects::nonNull)
                        .collect(Collectors.toList());
                break;
            case ALBUM:
                list = searchAlbums(keyword, page, pageSize);
                break;
            default:
                throw unsupported("unsupported collection search type");
        }
        return new NeteaseMusicClient.CollectionSearchResult(null, list);
    }

    private List<JsonNode> searchEntities(String keyword, String type, int page, int size) {
        if (page < 1 || page > 1000 || size < 1 || size > 100)
            throw new BusinessException(400, "Invalid Qishui pagination");
        try (MusicRequestBudget.Scope ignored = MusicRequestBudget.start(8, TimeUnit.SECONDS)) {
            String cursor = Long.toString((long) (page - 1) * size),
                    searchId = UUID.randomUUID().toString();
            List<JsonNode> result = new ArrayList<>();
            Set<String> cursors = new HashSet<>();
            for (int attempt = 0; attempt < 5 && result.size() < size; attempt++) {
                if (!cursors.add(cursor)) throw QishuiHttpClient.failure();
                ObjectNode b =
                        mapper.createObjectNode()
                                .put("q", keyword)
                                .put("cursor", cursor)
                                .put("search_id", searchId)
                                .put("from_search_id", searchId)
                                .put("search_method", "input")
                                .put("search_type", type)
                                .put("search_scene", "normal")
                                .put("scene_name", "search")
                                .put("ab_param", "");
                b.set("last_viewed_media", mapper.createObjectNode());
                JsonNode groups = post("/search/", b).path("result_groups");
                if (!groups.isArray()) throw QishuiHttpClient.failure();
                JsonNode group = null;
                for (JsonNode g : groups) if ((type + "s").equals(g.path("id").asText())) group = g;
                if (group == null) break;
                if (!group.path("data").isArray()) throw QishuiHttpClient.failure();
                for (JsonNode e : group.path("data")) {
                    if (result.size() == size) break;
                    result.add(e.path("entity"));
                }
                if (!group.path("has_more").asBoolean()) break;
                cursor = group.path("next_cursor").asText("");
                if (cursor.isEmpty()) throw QishuiHttpClient.failure();
            }
            return result;
        }
    }

    private JsonNode media(String id) {
        try (MusicRequestBudget.Scope ignored = MusicRequestBudget.start(8, TimeUnit.SECONDS)) {
            MusicRequestBudget.ensureRemaining();
            JsonNode cached = mediaCache.getIfPresent(id);
            if (cached != null) return cached;
            return mediaFlights.execute(id, () -> {
                JsonNode ready = mediaCache.getIfPresent(id);
                if (ready != null) return ready;
                JsonNode loaded = loadMedia(id);
                MusicRequestBudget.ensureRemaining();
                // A catalog response may have supplied a complete snapshot while this
                // request was in flight. Keep it both in the cache and for waiting readers.
                JsonNode concurrent = mediaCache.asMap().putIfAbsent(id, loaded);
                return concurrent == null ? loaded : concurrent;
            }, MusicRequestBudget.remainingNanos(), TimeUnit.NANOSECONDS);
        } catch (PerformanceSingleFlight.WaitTimeoutException ex) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_TIMEOUT);
        }
    }

    private JsonNode loadMedia(String id) {
        ObjectNode b = mapper.createObjectNode();
        b.putArray("media_list").addObject().put("id", id).put("type", "track");
        b.set("card_context", mapper.createObjectNode());
        JsonNode list = post("/media/mget/", b).path("media_list");
        if (!list.isArray()) throw QishuiHttpClient.failure();
        for (JsonNode item : list) {
            JsonNode t = item.path("track_entity");
            if (id.equals(t.path("base_info").path("id").asText())) return t;
        }
        throw new MusicBusinessException(MusicErrorCode.SONG_NOT_FOUND);
    }

    public SongSearchItem fetchSongInfo(String id) {
        return track(media(id));
    }

    public LyricInfo fetchLyrics(String id) {
        JsonNode snapshot = media(id);
        try {
            return QishuiLyricsParser.parse(snapshot);
        } catch (MusicBusinessException ex) {
            // A malformed lyric must not poison subsequent retries, nor remove a newer load.
            mediaCache.asMap().remove(id, snapshot);
            throw ex;
        }
    }

    /** Catalog responses already contain full lyrics; retain only public display fields. */
    SongSearchItem catalogTrack(JsonNode node) {
        SongSearchItem song = track(node);
        if (song == null || node.path("base_info").path("name").asText("").trim().isEmpty()
                || song.getArtistId() == null || song.getArtist().trim().isEmpty()
                || song.getCoverUrl() == null || song.getDurationSec() == null || song.getDurationSec() <= 0
                || node.path("display_info").path("lyric_info").path("lyric_entity")
                        .path("content").asText("").trim().isEmpty()) return song;
        ObjectNode snapshot = mapper.createObjectNode();
        ObjectNode base = snapshot.putObject("base_info");
        for (String field : Arrays.asList("id", "name", "duration_ms"))
            if (node.path("base_info").has(field)) base.set(field, node.path("base_info").get(field).deepCopy());
        ObjectNode related = snapshot.putObject("related_info");
        for (String field : Arrays.asList("artist_links", "album_link"))
            if (node.path("related_info").has(field)) related.set(field, node.path("related_info").get(field).deepCopy());
        ObjectNode display = snapshot.putObject("display_info");
        for (String field : Arrays.asList("cover_url", "lyric_info"))
            if (node.path("display_info").has(field)) display.set(field, node.path("display_info").get(field).deepCopy());
        // Partial cards must never replace a full snapshot. Repeated reads do not extend TTL.
        JsonNode existing = mediaCache.asMap().putIfAbsent(song.getId(), snapshot);
        if (existing != null && existing.path("display_info").path("lyric_info").path("lyric_entity")
                .path("content").asText("").trim().isEmpty())
            mediaCache.asMap().replace(song.getId(), existing, snapshot);
        return song;
    }

    /** Cache-only enrichment: issuing a playback ticket must never wait for catalog I/O. */
    void enrichCachedPlayback(PlayInfo info) {
        JsonNode snapshot = mediaCache.getIfPresent(info.getId());
        if (snapshot == null) return;
        SongSearchItem song = track(snapshot);
        if (song == null) return;
        info.setName(song.getName());
        info.setArtist(song.getArtist());
        info.setAlbum(song.getAlbum());
        info.setCoverUrl(song.getCoverUrl());
        info.setDurationSec(song.getDurationSec());
        try {
            info.setLyric(QishuiLyricsParser.parse(snapshot));
        } catch (MusicBusinessException ex) {
            mediaCache.asMap().remove(info.getId(), snapshot);
        }
    }

    static LyricInfo krc(String content) {
        return QishuiLyricsParser.krc(content);
    }

    static SongSearchItem track(JsonNode node) {
        return QishuiCatalogMapper.track(node);
    }

    static SearchCollectionItem playlist(JsonNode node) {
        return QishuiCatalogMapper.playlist(node);
    }

    static SearchCollectionItem artist(JsonNode node) {
        return QishuiCatalogMapper.artist(node);
    }

    static String imageUrl(JsonNode node) {
        return QishuiCatalogMapper.imageUrl(node);
    }

    public PlaylistDetailView fetchPlaylistDetail(String id, int page, int size) {
        if (id != null && id.startsWith("share:")) return shares.fetch(id, page, size);
        String[] parts = id.split(":", -1);
        if (parts.length != 3
                || parts[0].trim().isEmpty()
                || parts[1].trim().isEmpty()
                || !parts[2].matches("\\d{1,10}"))
            throw new BusinessException(400, "Use the full Qishui playlist ID returned by search");
        int type;
        try {
            type = Integer.parseInt(parts[2]);
        } catch (NumberFormatException ex) {
            throw new BusinessException(400, "Invalid Qishui playlist type");
        }
        if (page < 1 || page > 1000 || size < 1 || size > 100)
            throw new BusinessException(400, "Invalid Qishui pagination");
        ObjectNode b =
                mapper.createObjectNode()
                        .put("playlist_id", parts[0])
                        .put("owner_id", parts[1])
                        .put("type", type)
                        .put("count", size)
                        .put("cursor", Long.toString((long) (page - 1) * size));
        JsonNode data = post("/playlist/detail/", b), pl = data.path("playlist");
        if (pl.path("base_info").path("id").asText("").isEmpty()
                || !data.path("media_entities").isArray()) throw QishuiHttpClient.failure();
        SearchCollectionItem summary = playlist(pl);
        List<SongSearchItem> tracks = new ArrayList<>();
        for (JsonNode e : data.path("media_entities")) {
            SongSearchItem s = catalogTrack(e.path("track"));
            if (s == null) s = catalogTrack(e.path("track_entity"));
            if (s != null) tracks.add(s);
        }
        return new PlaylistDetailView(
                id,
                MusicSource.QISHUI,
                summary.getName(),
                summary.getCoverUrl(),
                pl.path("base_info").path("desc").asText(null),
                summary.getCreatorName(),
                summary.getPlayCount(),
                null,
                page,
                size,
                summary.getTrackCount(),
                tracks);
    }

    private JsonNode artistTracks(String id, int page, int size) {
        if (page < 1 || page > 1000 || size < 1 || size > 100)
            throw new BusinessException(400, "Invalid Qishui pagination");
        JsonNode data =
                post(
                        "/artist/tracks/",
                        mapper.createObjectNode()
                                .put("artist_id", id)
                                .put("count", size)
                                .put("cursor", Long.toString((long) (page - 1) * size)));
        if (!data.path("tracks").isArray()) throw QishuiHttpClient.failure();
        return data;
    }

    public ArtistWorksView fetchArtistWorks(String id, String type, int page, int size) {
        if ("album".equals(type))
            return new ArtistWorksView(id, MusicSource.QISHUI, "album", page, size, null,
                    Collections.emptyList(), fetchArtistAlbums(id, page, size));
        if (!"song".equals(type)) throw unsupported("unsupported artist works type");
        List<SongSearchItem> tracks = new ArrayList<>();
        for (JsonNode t : artistTracks(id, page, size).path("tracks")) {
            SongSearchItem song = catalogTrack(t);
            if (song != null) tracks.add(song);
        }
        return new ArtistWorksView(
                id, MusicSource.QISHUI, "song", page, size, null, tracks, Collections.emptyList());
    }

    public ArtistDetailView fetchArtistDetail(String id) {
        for (JsonNode t : artistTracks(id, 1, 1).path("tracks"))
            for (JsonNode artist : t.path("related_info").path("artist_links")) {
                if (!id.equals(artist.path("id").asText())) continue;
                ArtistDetailView view = new ArtistDetailView();
                view.setId(id);
                view.setSource(MusicSource.QISHUI);
                view.setName(artist.path("name").asText());
                view.setCoverUrl(imageUrl(artist.path("url_avatar")));
                return view;
            }
        return null;
    }

    /** Upstream /search/ has no "albums" group; aggregate distinct albums from real track hits. */
    private List<SearchCollectionItem> searchAlbums(String keyword, int page, int size) {
        int fetch = Math.min(100, Math.max(size * (page + 1), 40));
        Map<String, SearchCollectionItem> unique = new LinkedHashMap<>();
        for (JsonNode e : searchEntities(keyword, "track", 1, fetch)) {
            JsonNode t = e.path("track");
            JsonNode link = t.path("related_info").path("album_link");
            String id = link.path("id").asText("");
            if (id.isEmpty() || unique.containsKey(id)) continue;
            unique.put(id, QishuiCatalogMapper.searchAlbum(t, link, id));
        }
        List<SearchCollectionItem> all = new ArrayList<>(unique.values());
        int from = Math.min(all.size(), (page - 1) * size);
        int to = Math.min(all.size(), from + size);
        return new ArrayList<>(all.subList(from, to));
    }

    public AlbumDetailView fetchAlbumDetail(String id, int page, int size) {
        if (page < 1 || page > 1000 || size < 1 || size > 100)
            throw new BusinessException(400, "Invalid Qishui pagination");
        JsonNode data = post("/album/detail/", mapper.createObjectNode()
                .put("album_id", id)
                .put("count", size)
                .put("cursor", Long.toString((long) (page - 1) * size)));
        JsonNode info = data.path("album_info");
        if (info.path("base_info").path("id").asText("").isEmpty()
                || !data.path("tracks").isArray()) throw QishuiHttpClient.failure();
        List<SongSearchItem> songs = new ArrayList<>();
        for (JsonNode t : data.path("tracks")) {
            SongSearchItem s = catalogTrack(t);
            if (s != null) songs.add(s);
        }
        return QishuiCatalogMapper.albumDetail(id, page, size, info, songs);
    }

    private List<AlbumSummaryItem> fetchArtistAlbums(String id, int page, int size) {
        if (page < 1 || page > 1000 || size < 1 || size > 100)
            throw new BusinessException(400, "Invalid Qishui pagination");
        JsonNode data = post("/artist/albums/", mapper.createObjectNode()
                .put("artist_id", id)
                .put("count", size)
                .put("cursor", Long.toString((long) (page - 1) * size)));
        if (!data.path("albums").isArray()) throw QishuiHttpClient.failure();
        List<AlbumSummaryItem> albums = new ArrayList<>();
        for (JsonNode a : data.path("albums")) {
            AlbumSummaryItem item = QishuiCatalogMapper.albumSummary(a);
            if (item != null) albums.add(item);
        }
        return albums;
    }

    /**
     * No official chart protocol has been established for this adapter. These compatibility
     * views use search results. The independent /feed/song-tab/ endpoint supplies recommendations.
     */
    static final List<String> DISCOVERY_KEYWORDS =
            Collections.unmodifiableList(Arrays.asList("热门", "华语流行", "新歌"));
    private static final Set<String> DISCOVERY_IDS = new HashSet<>(DISCOVERY_KEYWORDS);
    private static final String DISCOVERY_NOTE = "基于汽水音乐真实搜索，非官方榜单";

    public List<ToplistItem> discoveryToplists() {
        List<ToplistItem> list = new ArrayList<>();
        for (String kw : DISCOVERY_KEYWORDS)
            list.add(new ToplistItem(kw, MusicSource.QISHUI, "搜索发现 · " + kw,
                    null, DISCOVERY_NOTE, null));
        return list;
    }

    public ToplistDetailView discoveryToplistDetail(String keyword, int page, int size) {
        if (!DISCOVERY_IDS.contains(keyword))
            throw new BusinessException(400, "Unknown Qishui discovery id");
        int s = Math.min(30, Math.max(1, size));
        List<SongSearchItem> songs = search(keyword, page, s);
        return new ToplistDetailView(keyword, MusicSource.QISHUI, "搜索发现 · " + keyword,
                null, DISCOVERY_NOTE, null, page, s, null, songs);
    }

    public List<PlaylistItem> discoverPlaylists(String keyword, int limit) {
        return discoverPlaylists(keyword, 1, limit);
    }

    public List<PlaylistItem> discoverPlaylists(String keyword, int page, int limit) {
        int size = Math.min(50, Math.max(1, limit));
        return searchEntities(keyword, "playlist", page, size).stream()
                .map(e -> playlistItem(playlist(e.path("playlist"))))
                .collect(Collectors.toList());
    }

    public List<PlaylistItem> discoveryPlaylists(int limit) {
        int size = Math.min(50, Math.max(1, limit));
        Map<String, PlaylistItem> unique = new LinkedHashMap<>();
        for (String kw : DISCOVERY_KEYWORDS) {
            if (unique.size() >= size) break;
            for (PlaylistItem p : discoverPlaylists(kw, Math.min(20, size))) {
                if (unique.size() >= size) break;
                unique.putIfAbsent(p.getId(), p);
            }
        }
        return new ArrayList<>(unique.values());
    }

    private static PlaylistItem playlistItem(SearchCollectionItem s) {
        return new PlaylistItem(s.getId(), MusicSource.QISHUI, s.getName(), s.getCoverUrl(),
                null, s.getCreatorName(), s.getTrackCount(), s.getPlayCount());
    }

    static MusicBusinessException unsupported(String detail) {
        return new MusicBusinessException(
                MusicErrorCode.UNSUPPORTED_OPERATION, "Qishui: " + detail);
    }
}
