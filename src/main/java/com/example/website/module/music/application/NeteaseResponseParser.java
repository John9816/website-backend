package com.example.website.module.music.application;

import com.example.website.module.music.api.dto.AlbumDetailView;
import com.example.website.module.music.api.dto.AlbumSummaryItem;
import com.example.website.module.music.api.dto.ArtistDetailView;
import com.example.website.module.music.api.dto.ArtistWorksView;
import com.example.website.module.music.api.dto.MusicSearchType;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlaylistDetailView;
import com.example.website.module.music.api.dto.PlaylistItem;
import com.example.website.module.music.api.dto.PlaylistListView;
import com.example.website.module.music.api.dto.RecognizeResultView;
import com.example.website.module.music.api.dto.SearchCollectionItem;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.example.website.module.music.api.dto.ToplistDetailView;
import com.example.website.module.music.api.dto.ToplistItem;
import com.example.website.module.music.application.NeteaseMusicClient.CollectionSearchResult;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static com.example.website.module.music.application.MusicValueUtils.asInt;
import static com.example.website.module.music.application.MusicValueUtils.asLongObj;
import static com.example.website.module.music.application.MusicValueUtils.asMap;
import static com.example.website.module.music.application.MusicValueUtils.asString;
import static com.example.website.module.music.application.MusicValueUtils.firstNonEmpty;
import static com.example.website.module.music.application.MusicValueUtils.idsFromMaps;

final class NeteaseResponseParser {
    String[] parseLyric(Map<String, Object> json) {
        String line = readLyric(json, "lrc");
        String karaoke = readLyric(json, "yrc");
        if (karaoke == null) karaoke = readLyric(json, "klyric");
        return new String[]{line, karaoke};
    }

    @SuppressWarnings("unchecked")
    private String readLyric(Map<String, Object> json, String key) {
        Object obj = json.get(key);
        if (!(obj instanceof Map)) return null;
        Object v = ((Map<String, Object>) obj).get("lyric");
        if (!(v instanceof String)) return null;
        String s = (String) v;
        return s.isEmpty() ? null : s;
    }

    @SuppressWarnings("unchecked")
    SongSearchItem parseSongInfo(Map<String, Object> json) {
        Object songs = json.get("songs");
        if (!(songs instanceof List) || ((List<?>) songs).isEmpty()) return null;
        Object first = ((List<?>) songs).get(0);
        if (!(first instanceof Map)) return null;
        Map<String, Object> s = (Map<String, Object>) first;

        SongSearchItem v = new SongSearchItem();
        v.setSource(MusicSource.NETEASE);
        v.setId(asString(s.get("id")));
        v.setName(asString(s.get("name")));
        // Old /api/song/detail returns "artists": [{name: ...}]. v3 uses "ar".
        Object arr = s.get("artists");
        if (!(arr instanceof List)) arr = s.get("ar");
        v.setArtist(joinArtists(arr));
        setArtistIds(v, arr);
        Map<String, Object> al = asMap(s.get("album"));
        if (al == null) al = asMap(s.get("al"));
        if (al != null) {
            v.setAlbum(asString(al.get("name")));
            v.setCoverUrl(asString(al.get("picUrl")));
        }
        Object duration = s.get("duration");
        if (duration instanceof Number) {
            v.setDurationSec((int) (((Number) duration).longValue() / 1000));
        }
        return (v.getName() == null || v.getName().isEmpty()) ? null : v;
    }

    @SuppressWarnings("unchecked")
    List<SongSearchItem> parseSimilarSongs(Map<String, Object> json, String seedId, int limit) {
        Object songs = json == null ? null : json.get("songs");
        if (!(songs instanceof List)) return Collections.emptyList();
        List<SongSearchItem> out = new ArrayList<>();
        for (Object item : (List<?>) songs) {
            if (!(item instanceof Map)) continue;
            SongSearchItem song = toSongItem((Map<String, Object>) item);
            if (song.getId() == null || song.getId().isEmpty() || song.getId().equals(seedId)) continue;
            out.add(song);
            if (out.size() >= limit) break;
        }
        return out;
    }

    /**
     * Match responses wrap the song as {@code result.song} (with
     * {@code result.startTime} in ms); tolerate {@code data.song} / bare
     * {@code song} shapes from the other client protocols.
     */
    @SuppressWarnings("unchecked")
    RecognizeResultView parseRecognizeResult(
            Map<String, Object> json) {
        RecognizeResultView view =
                new RecognizeResultView(false, null, null);
        if (json == null) return view;
        Map<String, Object> result = asMap(json.get("result"));
        if (result == null) result = asMap(json.get("data"));
        Map<String, Object> song = result == null ? asMap(json.get("song")) : asMap(result.get("song"));
        if (song == null) return view;
        SongSearchItem item = toSongItem(song);
        if (item.getId() == null || item.getId().isEmpty()) return view;
        view.setMatched(true);
        view.setSong(item);
        if (result != null) view.setStartTimeMs(asLongObj(result.get("startTime")));
        return view;
    }

    @SuppressWarnings("unchecked")
    ArtistDetailView parseArtistDetail(Map<String, Object> json, String id) {
        Object artistObj = json.get("artist");
        if (!(artistObj instanceof Map)) {
            return null;
        }
        Map<String, Object> artist = (Map<String, Object>) artistObj;
        ArtistDetailView v = new ArtistDetailView();
        v.setId(id);
        v.setSource(MusicSource.NETEASE);
        v.setName(asString(artist.get("name")));
        v.setCoverUrl(firstNonEmpty(asString(artist.get("picUrl")), asString(artist.get("img1v1Url"))));
        v.setSongCount(asInt(artist.get("musicSize")));
        v.setAlbumCount(asInt(artist.get("albumSize")));
        v.setDescription(asString(artist.get("briefDesc")));
        return v;
    }

    AlbumDetailView parseAlbumDetail(Map<String, Object> json, String id, int page, int pageSize) {
        Map<String, Object> album = asMap(json.get("album"));
        List<SongSearchItem> all = new ArrayList<>();
        Object songsObj = album == null ? null : album.get("songs");
        if (songsObj instanceof List) {
            for (Object row : (List<?>) songsObj) {
                Map<String, Object> song = asMap(row);
                if (song != null) all.add(toSongItem(song));
            }
        }
        int from = Math.min(all.size(), Math.max(0, (page - 1) * pageSize));
        int to = Math.min(all.size(), from + pageSize);
        List<SongSearchItem> songs = new ArrayList<>(all.subList(from, to));
        Object artists = album == null ? null : album.get("artists");
        if (!(artists instanceof List) && album != null) artists = singletonArtist(album.get("artist"));
        return new AlbumDetailView(id, MusicSource.NETEASE,
                album == null ? null : asString(album.get("name")),
                album == null ? null : asString(album.get("picUrl")),
                album == null ? null : asString(album.get("description")),
                joinArtists(artists),
                album == null ? null : formatDate(album.get("publishTime")),
                page, pageSize,
                album == null ? null : firstNonNull(asInt(album.get("size")), all.size()), songs);
    }

    ArtistWorksView parseArtistAlbums(Map<String, Object> json, String artistId, int page, int pageSize, int offset) {
        List<AlbumSummaryItem> albums = new ArrayList<>();
        Object rows = json.get("hotAlbums");
        if (rows instanceof List) {
            for (Object row : (List<?>) rows) {
                Map<String, Object> album = asMap(row);
                if (album == null) continue;
                Object artists = album.get("artists");
                if (!(artists instanceof List)) artists = singletonArtist(album.get("artist"));
                List<String> artistIds = idsFromMaps(artists, "id", "artistId");
                albums.add(new AlbumSummaryItem(asString(album.get("id")), MusicSource.NETEASE,
                        asString(album.get("name")), joinArtists(artists),
                        artistIds.isEmpty() ? null : artistIds.get(0), artistIds,
                        asString(album.get("picUrl")), formatDate(album.get("publishTime")),
                        asInt(album.get("size")), asString(album.get("description"))));
            }
        }
        Map<String, Object> artist = asMap(json.get("artist"));
        Integer total = firstNonNull(asInt(json.get("total")), artist == null ? null : asInt(artist.get("albumSize")));
        if (total == null && !Boolean.TRUE.equals(json.get("more"))) total = offset + albums.size();
        return new ArtistWorksView(artistId, MusicSource.NETEASE, "album", page, pageSize,
                total, Collections.emptyList(), albums);
    }

    ArtistWorksView parseArtistSongs(Map<String, Object> json, String artistId, int page, int pageSize) {
        List<SongSearchItem> songs = new ArrayList<>();
        Object rows = json.get("songs");
        if (rows instanceof List) {
            for (Object row : (List<?>) rows) {
                Map<String, Object> song = asMap(row);
                if (song != null) songs.add(toSongItem(song));
            }
        }
        return new ArtistWorksView(artistId, MusicSource.NETEASE, "song", page, pageSize,
                asInt(json.get("total")), songs, Collections.emptyList());
    }

    @SuppressWarnings("unchecked")
    List<ToplistItem> parseToplists(Map<String, Object> json) {
        Object listObj = json.get("list");
        if (!(listObj instanceof List)) return Collections.emptyList();
        List<ToplistItem> out = new ArrayList<>();
        for (Object item : (List<?>) listObj) {
            if (!(item instanceof Map)) continue;
            Map<String, Object> s = (Map<String, Object>) item;
            ToplistItem t = new ToplistItem();
            t.setSource(MusicSource.NETEASE);
            t.setId(asString(s.get("id")));
            t.setName(asString(s.get("name")));
            t.setCoverUrl(asString(s.get("coverImgUrl")));
            t.setDescription(asString(s.get("description")));
            t.setUpdateTime(asString(s.get("updateFrequency")));
            if (t.getId() != null && !t.getId().isEmpty()) out.add(t);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    PlaylistListView parsePlaylistList(Map<String, Object> json,
                                               String category,
                                               String order,
                                               int page,
                                               int pageSize) {
        PlaylistListView v = new PlaylistListView();
        v.setSource(MusicSource.NETEASE);
        v.setCategory(category);
        v.setOrder(order);
        v.setPage(page);
        v.setPageSize(pageSize);
        v.setList(Collections.emptyList());

        Long total = asLongObj(json.get("total"));
        if (total != null) v.setTotal(total);

        Object listObj = json.get("playlists");
        if (!(listObj instanceof List)) return v;

        List<PlaylistItem> out = new ArrayList<>();
        for (Object item : (List<?>) listObj) {
            if (!(item instanceof Map)) continue;
            Map<String, Object> s = (Map<String, Object>) item;
            PlaylistItem p = new PlaylistItem();
            p.setSource(MusicSource.NETEASE);
            p.setId(asString(s.get("id")));
            p.setName(asString(s.get("name")));
            p.setCoverUrl(asString(s.get("coverImgUrl")));
            p.setDescription(asString(s.get("description")));
            p.setTrackCount(asInt(s.get("trackCount")));
            p.setPlayCount(asLongObj(s.get("playCount")));
            Map<String, Object> creator = asMap(s.get("creator"));
            if (creator != null) {
                p.setCreatorName(asString(creator.get("nickname")));
            }
            if (p.getId() != null && !p.getId().isEmpty()) out.add(p);
        }
        v.setList(out);
        return v;
    }

    @SuppressWarnings("unchecked")
    PlaylistListView parseRecommendedPlaylists(Map<String, Object> json, int limit) {
        PlaylistListView v = new PlaylistListView(MusicSource.NETEASE, "recommend", "recommend", 1, limit, 0L,
                Collections.emptyList());
        Object resultObj = json.get("result");
        if (!(resultObj instanceof List)) return v;

        List<PlaylistItem> out = new ArrayList<>();
        for (Object item : (List<?>) resultObj) {
            if (!(item instanceof Map)) continue;
            Map<String, Object> s = (Map<String, Object>) item;
            PlaylistItem p = new PlaylistItem();
            p.setSource(MusicSource.NETEASE);
            p.setId(asString(s.get("id")));
            p.setName(asString(s.get("name")));
            p.setCoverUrl(firstNonEmpty(asString(s.get("picUrl")), asString(s.get("coverImgUrl"))));
            p.setDescription(firstNonEmpty(asString(s.get("copywriter")), asString(s.get("description"))));
            p.setTrackCount(asInt(s.get("trackCount")));
            p.setPlayCount(asLongObj(s.get("playCount")));
            if (p.getId() != null && !p.getId().isEmpty()) out.add(p);
        }
        v.setTotal((long) out.size());
        v.setList(out);
        return v;
    }

    @SuppressWarnings("unchecked")
    ToplistDetailView parseToplistDetail(Map<String, Object> json, String reqId, int page, int pageSize) {
        ToplistDetailView v = new ToplistDetailView();
        v.setId(reqId);
        v.setSource(MusicSource.NETEASE);
        v.setPage(page);
        v.setPageSize(pageSize);
        v.setList(Collections.emptyList());

        Object pl = json.get("playlist");
        if (!(pl instanceof Map)) return v;
        Map<String, Object> playlist = (Map<String, Object>) pl;

        String plId = asString(playlist.get("id"));
        if (plId != null && !plId.isEmpty()) v.setId(plId);
        v.setName(asString(playlist.get("name")));
        v.setCoverUrl(asString(playlist.get("coverImgUrl")));
        v.setDescription(asString(playlist.get("description")));
        Object ut = playlist.get("updateTime");
        if (ut != null) v.setUpdateTime(asString(ut));

        Integer trackCount = asInt(playlist.get("trackCount"));
        Object tracksObj = playlist.get("tracks");
        if (!(tracksObj instanceof List)) {
            v.setTotal(trackCount);
            return v;
        }
        List<?> tracks = (List<?>) tracksObj;
        v.setTotal(trackCount != null ? trackCount : tracks.size());

        v.setList(trackPage(tracks, page, pageSize));
        return v;
    }

    @SuppressWarnings("unchecked")
    PlaylistDetailView parsePlaylistDetail(Map<String, Object> json, String reqId, int page, int pageSize) {
        PlaylistDetailView v = new PlaylistDetailView();
        v.setId(reqId);
        v.setSource(MusicSource.NETEASE);
        v.setPage(page);
        v.setPageSize(pageSize);
        v.setList(Collections.emptyList());

        Object pl = json.get("playlist");
        if (!(pl instanceof Map)) return v;
        Map<String, Object> playlist = (Map<String, Object>) pl;

        String plId = asString(playlist.get("id"));
        if (plId != null && !plId.isEmpty()) v.setId(plId);
        v.setName(asString(playlist.get("name")));
        v.setCoverUrl(asString(playlist.get("coverImgUrl")));
        v.setDescription(asString(playlist.get("description")));
        v.setPlayCount(asLongObj(playlist.get("playCount")));
        Object ut = playlist.get("updateTime");
        if (ut != null) v.setUpdateTime(asString(ut));

        Map<String, Object> creator = asMap(playlist.get("creator"));
        if (creator != null) {
            v.setCreatorName(asString(creator.get("nickname")));
        }

        Integer trackCount = asInt(playlist.get("trackCount"));
        Object tracksObj = playlist.get("tracks");
        if (!(tracksObj instanceof List)) {
            v.setTotal(trackCount);
            return v;
        }
        List<?> tracks = (List<?>) tracksObj;
        v.setTotal(trackCount != null ? trackCount : tracks.size());

        v.setList(trackPage(tracks, page, pageSize));
        return v;
    }

    // The upstream returns the whole list. Invalid rows still occupy their page positions.
    @SuppressWarnings("unchecked")
    private List<SongSearchItem> trackPage(List<?> tracks, int page, int pageSize) {
        int from = Math.max(0, (page - 1) * pageSize);
        if (from >= tracks.size()) return Collections.emptyList();
        int to = Math.min(tracks.size(), from + pageSize);

        List<SongSearchItem> out = new ArrayList<>();
        for (Object track : tracks.subList(from, to)) {
            if (!(track instanceof Map)) continue;
            SongSearchItem si = toSongItem((Map<String, Object>) track);
            if (si.getId() != null && !si.getId().isEmpty()) out.add(si);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    List<SongSearchItem> parseSearch(Map<String, Object> json) {
        Object result = json.get("result");
        if (!(result instanceof Map)) return Collections.emptyList();
        Object songsObj = ((Map<?, ?>) result).get("songs");
        if (!(songsObj instanceof List)) return Collections.emptyList();

        List<SongSearchItem> out = new ArrayList<>();
        for (Object item : (List<?>) songsObj) {
            if (!(item instanceof Map)) continue;
            SongSearchItem v = toSongItem((Map<String, Object>) item);
            if (v.getId() != null && !v.getId().isEmpty()) {
                out.add(v);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    CollectionSearchResult parseCollectionSearch(Map<String, Object> json, MusicSearchType type) {
        Object resultObj = json.get("result");
        if (!(resultObj instanceof Map)) {
            return new CollectionSearchResult(0L, Collections.emptyList());
        }
        Map<String, Object> result = (Map<String, Object>) resultObj;
        Object listObj;
        Long total;
        switch (type) {
            case ARTIST:
                listObj = result.get("artists");
                total = asLongObj(result.get("artistCount"));
                break;
            case ALBUM:
                listObj = result.get("albums");
                total = asLongObj(result.get("albumCount"));
                break;
            case PLAYLIST:
                listObj = result.get("playlists");
                total = asLongObj(result.get("playlistCount"));
                break;
            default:
                listObj = Collections.emptyList();
                total = 0L;
                break;
        }
        if (!(listObj instanceof List)) {
            return new CollectionSearchResult(total == null ? 0L : total, Collections.emptyList());
        }

        List<SearchCollectionItem> out = new ArrayList<>();
        for (Object item : (List<?>) listObj) {
            if (!(item instanceof Map)) continue;
            SearchCollectionItem mapped = toCollectionItem((Map<String, Object>) item, type);
            if (mapped.getId() != null && !mapped.getId().isEmpty()) {
                out.add(mapped);
            }
        }
        return new CollectionSearchResult(total == null ? (long) out.size() : total, out);
    }

    private SearchCollectionItem toCollectionItem(Map<String, Object> s, MusicSearchType type) {
        SearchCollectionItem item = new SearchCollectionItem();
        item.setSource(MusicSource.NETEASE);
        item.setType(type);
        item.setId(asString(s.get("id")));
        item.setName(asString(s.get("name")));
        switch (type) {
            case ARTIST:
                item.setCoverUrl(firstNonEmpty(asString(s.get("picUrl")), asString(s.get("img1v1Url"))));
                item.setTrackCount(asInt(s.get("musicSize")));
                break;
            case ALBUM:
                item.setCoverUrl(asString(s.get("picUrl")));
                item.setTrackCount(asInt(s.get("size")));
                Object albumArtists = firstValue(s.get("artists"), singletonArtist(s.get("artist")));
                item.setArtist(joinArtists(albumArtists));
                List<String> albumArtistIds = idsFromMaps(albumArtists, "id", "artistId");
                item.setArtistIds(albumArtistIds);
                item.setArtistId(albumArtistIds.isEmpty() ? null : albumArtistIds.get(0));
                break;
            case PLAYLIST:
                item.setCoverUrl(asString(s.get("coverImgUrl")));
                item.setTrackCount(asInt(s.get("trackCount")));
                item.setPlayCount(asLongObj(s.get("playCount")));
                Map<String, Object> creator = asMap(s.get("creator"));
                if (creator != null) {
                    item.setCreatorName(asString(creator.get("nickname")));
                }
                break;
            default:
                break;
        }
        return item;
    }

    private SongSearchItem toSongItem(Map<String, Object> s) {
        SongSearchItem v = new SongSearchItem();
        v.setSource(MusicSource.NETEASE);
        v.setId(asString(s.get("id")));
        v.setName(asString(s.get("name")));
        Object artists = s.get("ar");
        if (!(artists instanceof List)) artists = s.get("artists");
        v.setArtist(joinArtists(artists));
        setArtistIds(v, artists);
        Map<String, Object> al = asMap(s.get("al"));
        if (al == null) al = asMap(s.get("album"));
        if (al != null) {
            v.setAlbum(asString(al.get("name")));
            v.setAlbumId(asString(al.get("id")));
            v.setCoverUrl(firstNonEmpty(asString(al.get("picUrl")), neteaseImageUrl(al.get("picId"))));
        }
        Long dt = asLongObj(s.get("dt"));
        if (dt == null) dt = asLongObj(s.get("duration"));
        if (dt != null) {
            v.setDurationMs(dt);
            v.setDurationSec((int) (dt / 1000L));
        }
        v.setAvailableQualities(qualitiesFromSong(s));
        return v;
    }

    private List<String> qualitiesFromSong(Map<String, Object> s) {
        List<String> q = new ArrayList<>();
        if (firstValue(s.get("l"), s.get("lMusic")) != null) q.add("128k");
        if (firstValue(s.get("h"), s.get("hMusic")) != null) q.add("320k");
        if (firstValue(s.get("sq"), s.get("sqMusic")) != null) q.add("flac");
        if (firstValue(s.get("hr"), s.get("hrMusic")) != null) q.add("flac24bit");
        return q;
    }

    private static Integer firstNonNull(Integer first, Integer second) {
        return first != null ? first : second;
    }

    private static String formatDate(Object epochMillis) {
        Long value = asLongObj(epochMillis);
        if (value == null) return asString(epochMillis);
        return Instant.ofEpochMilli(value).atZone(ZoneOffset.ofHours(8)).toLocalDate().toString();
    }

    @SuppressWarnings("unchecked")
    private String joinArtists(Object arObj) {
        if (!(arObj instanceof List)) return null;
        StringBuilder sb = new StringBuilder();
        for (Object a : (List<?>) arObj) {
            if (!(a instanceof Map)) continue;
            String n = asString(((Map<String, Object>) a).get("name"));
            if (n == null || n.isEmpty()) continue;
            if (sb.length() > 0) sb.append(" / ");
            sb.append(n);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private void setArtistIds(SongSearchItem item, Object artists) {
        List<String> ids = idsFromMaps(artists, "id", "artistId");
        item.setArtistIds(ids);
        item.setArtistId(ids.isEmpty() ? null : ids.get(0));
    }

    @SuppressWarnings("unchecked")
    private static Object singletonArtist(Object artist) {
        if (artist instanceof Map) {
            List<Map<String, Object>> list = new ArrayList<>();
            list.add((Map<String, Object>) artist);
            return list;
        }
        return null;
    }

    private static Object firstValue(Object... values) {
        for (Object value : values) {
            if (value != null) return value;
        }
        return null;
    }

    static String neteaseImageUrl(Object picId) {
        String id = asString(picId);
        if (id == null || id.isEmpty() || "0".equals(id)) return null;
        return "https://music.163.com/api/img/blur/" + id + "?param=130y130";
    }
}
