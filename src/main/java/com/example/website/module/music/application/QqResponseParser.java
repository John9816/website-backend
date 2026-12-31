package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.module.music.api.dto.AlbumDetailView;
import com.example.website.module.music.api.dto.AlbumSummaryItem;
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
import com.example.website.module.music.api.dto.SearchCollectionItem;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.example.website.module.music.api.dto.ToplistDetailView;
import com.example.website.module.music.api.dto.ToplistItem;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static com.example.website.module.music.application.MusicValueUtils.asInt;
import static com.example.website.module.music.application.MusicValueUtils.asLongObj;
import static com.example.website.module.music.application.MusicValueUtils.asMap;
import static com.example.website.module.music.application.MusicValueUtils.asString;
import static com.example.website.module.music.application.MusicValueUtils.firstNonEmpty;
import static com.example.website.module.music.application.MusicValueUtils.idsFromMaps;

/** Maps QQ response payloads without making upstream calls. */
@Slf4j
final class QqResponseParser {
    PlayInfo parsePlay(Map<String, Object> json, String songId, MusicQuality requestedQuality) {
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

    private static String normalizeResolverQuality(String raw, MusicQuality requested) {
        String value = raw == null ? "" : raw.toLowerCase(Locale.ROOT);
        if (value.contains("128")) return MusicQuality.K128.getValue();
        if (value.contains("320")) return MusicQuality.K320.getValue();
        if (value.contains("flac") || value.contains("无损") || value.contains("lossless")) {
            return MusicQuality.FLAC.getValue();
        }
        return requested == null ? null : requested.getValue();
    }

    @SuppressWarnings("unchecked")
    NeteaseMusicClient.CollectionSearchResult parseQqArtists(Map<String, Object> json, MusicSearchType type, int page, int pageSize) {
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
    NeteaseMusicClient.CollectionSearchResult parseQqAlbums(Map<String, Object> json, MusicSearchType type) {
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

    @SuppressWarnings("unchecked")
    SongSearchItem parseSongInfo(Map<String, Object> json, String songMid) {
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
     * GetSimilarSongs groups results into recommendation cards
     * ({@code data.song[].song[]}); older/related modules return a flat
     * {@code songInfoList}. Flatten both, de-duplicate by mid and drop the
     * seed song itself.
     */
    @SuppressWarnings("unchecked")
    List<SongSearchItem> parseSimilarSongs(Map<String, Object> json, String seedId, int limit) {
        Map<String, Object> data = QqHttpTransport.unwrapMusicUData(json);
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

    @SuppressWarnings("unchecked")
    List<ToplistItem> parseToplists(Map<String, Object> json) {
        Map<String, Object> root = QqHttpTransport.unwrapMusicUData(json);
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
    ToplistDetailView parseToplistDetail(Map<String, Object> json, String reqId, int page, int pageSize) {
        ToplistDetailView v = new ToplistDetailView();
        v.setId(reqId);
        v.setSource(MusicSource.QQ);
        v.setPage(page);
        v.setPageSize(pageSize);
        v.setList(Collections.emptyList());

        Map<String, Object> root = QqHttpTransport.unwrapMusicUData(json);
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
    PlaylistListView parsePlaylistList(Map<String, Object> json,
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
    PlaylistListView parseRecommendedPlaylists(Map<String, Object> json, int limit) {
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

    @SuppressWarnings("unchecked")
    PlaylistDetailView parsePlaylistDetail(Map<String, Object> json, String reqId, int page, int pageSize) {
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

        v.setList(parsePlaylistSongs(songs.subList(from, to)));
        return v;
    }

    PlaylistDetailView parseDissInfoPlaylistDetail(Map<String, Object> json, String reqId,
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
        QqHttpTransport.ensureQqJsonSuccess(data, MusicErrorCode.UPSTREAM_PLAYLIST_FAILED);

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
        // DissInfo has already applied song_begin and song_num upstream.
        v.setList(parsePlaylistSongs((List<?>) songListObj));
        return v;
    }

    @SuppressWarnings("unchecked")
    private List<SongSearchItem> parsePlaylistSongs(List<?> rows) {
        List<SongSearchItem> out = new ArrayList<>();
        for (Object item : rows) {
            if (!(item instanceof Map)) continue;
            try {
                SongSearchItem si = toSongItem((Map<String, Object>) item);
                if (si.getId() != null && !si.getId().isEmpty()) out.add(si);
            } catch (RuntimeException e) {
                log.warn("QQ playlist song parse skipped: {}", e.getMessage());
            }
        }
        return out;
    }

    AlbumDetailView parseAlbumDetail(Map<String, Object> json, String albumMid, int page, int pageSize) {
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

    ArtistWorksView parseArtistSongs(Map<String, Object> json, String artistMid, int page, int pageSize) {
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

    ArtistWorksView parseArtistAlbums(Map<String, Object> json, String artistMid, int page, int pageSize) {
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

    ArtistDetailView parseArtistDetail(Map<String, Object> json, String id) {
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
    }

    @SuppressWarnings("unchecked")
    List<SongSearchItem> parseCpSearch(Map<String, Object> json) {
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

    SongSearchItem toSongItem(Map<String, Object> s) {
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

    static String qqPlaylistCategoryId(String category) {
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

    static String qqPlaylistSortId(String order) {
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
}
