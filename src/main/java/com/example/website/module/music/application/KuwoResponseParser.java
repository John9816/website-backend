package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.module.music.api.dto.AlbumDetailView;
import com.example.website.module.music.api.dto.AlbumSummaryItem;
import com.example.website.module.music.api.dto.ArtistDetailView;
import com.example.website.module.music.api.dto.ArtistWorksView;
import com.example.website.module.music.api.dto.MusicSearchType;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlaylistDetailView;
import com.example.website.module.music.api.dto.PlaylistItem;
import com.example.website.module.music.api.dto.PlaylistListView;
import com.example.website.module.music.api.dto.SearchCollectionItem;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.example.website.module.music.api.dto.ToplistDetailView;
import com.example.website.module.music.api.dto.ToplistItem;
import okhttp3.HttpUrl;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.example.website.module.music.application.MusicValueUtils.asString;
import static com.example.website.module.music.application.MusicValueUtils.firstNonEmpty;
import static com.example.website.module.music.application.MusicValueUtils.idsFromMaps;
import static com.example.website.module.music.application.MusicValueUtils.idsFromValue;

final class KuwoResponseParser {
    @SuppressWarnings("unchecked")
    String parseLyric(Map<String, Object> json) {
        Integer code = asInt(json.get("code"));
        if (code != null && code != 200) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_LYRIC_FAILED,
                    "kuwo lyric business error code=" + code);
        }
        Object dataObj = json.get("data");
        if (!(dataObj instanceof Map)) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_LYRIC_FAILED,
                    "kuwo lyric response has no data");
        }
        Object rows = ((Map<String, Object>) dataObj).get("lrclist");
        if (!(rows instanceof List)) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_LYRIC_FAILED,
                    "kuwo lyric response has no lrclist");
        }
        StringBuilder lrc = new StringBuilder();
        for (Object row : (List<?>) rows) {
            if (!(row instanceof Map)) continue;
            Map<String, Object> line = (Map<String, Object>) row;
            String text = asString(line.get("lineLyric"));
            String time = asString(line.get("time"));
            if (text == null || time == null) continue;
            String tag = toLrcTime(time);
            if (tag == null) continue;
            if (lrc.length() > 0) lrc.append('\n');
            lrc.append(tag).append(text);
        }
        if (lrc.length() == 0) {
            throw new MusicBusinessException(MusicErrorCode.UPSTREAM_LYRIC_FAILED,
                    "kuwo lyric response is empty");
        }
        return lrc.toString();
    }

    private static String toLrcTime(String rawSeconds) {
        try {
            long centiseconds = Math.round(Double.parseDouble(rawSeconds.trim()) * 100D);
            if (centiseconds < 0) return null;
            long minutes = centiseconds / 6000L;
            long seconds = (centiseconds % 6000L) / 100L;
            long fraction = centiseconds % 100L;
            return String.format(Locale.ROOT, "[%02d:%02d.%02d]", minutes, seconds, fraction);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    List<SongSearchItem> parseSearch(Map<String, Object> json) {
        Object abslistObj = json.get("abslist");
        if (!(abslistObj instanceof List)) return Collections.emptyList();

        List<SongSearchItem> out = new ArrayList<>();
        for (Object item : (List<?>) abslistObj) {
            if (!(item instanceof Map)) continue;
            Map<String, Object> s = (Map<String, Object>) item;
            SongSearchItem v = new SongSearchItem();
            v.setSource(MusicSource.KUWO);
            v.setId(firstNonEmpty(asString(s.get("DC_TARGETID")), asString(s.get("MUSICRID"))));
            v.setName(firstNonEmpty(asString(s.get("NAME")), asString(s.get("SONGNAME"))));
            v.setArtist(asString(s.get("ARTIST")));
            setArtistIds(v, s);
            v.setAlbum(asString(s.get("ALBUM")));
            v.setAlbumId(firstNonEmpty(asString(s.get("ALBUMID")), asString(s.get("albumid"))));
            v.setCoverUrl(kuwoCoverUrl(s));
            Integer durSec = asInt(s.get("DURATION"));
            if (durSec != null) {
                v.setDurationSec(durSec);
                v.setDurationMs((long) durSec * 1000L);
            }
            v.setAvailableQualities(qualitiesFromNminfo(asString(s.get("N_MINFO"))));
            if (v.getId() != null && !v.getId().isEmpty()) {
                out.add(v);
            }
        }
        return out;
    }

    private SongSearchItem toSongItem(Map<String, Object> s) {
        SongSearchItem si = new SongSearchItem();
        si.setSource(MusicSource.KUWO);
        si.setId(firstNonEmpty(
                asString(s.get("id")),
                asString(s.get("musicrid")),
                asString(s.get("MUSICRID"))));
        si.setName(firstNonEmpty(asString(s.get("name")), asString(s.get("songname"))));
        si.setArtist(firstNonEmpty(asString(s.get("artist")), asString(s.get("ARTIST")), asString(s.get("FARTIST"))));
        setArtistIds(si, s);
        si.setAlbum(firstNonEmpty(asString(s.get("album")), asString(s.get("ALBUM")), asString(s.get("FALBUM"))));
        si.setAlbumId(firstNonEmpty(asString(s.get("albumid")), asString(s.get("albumId")), asString(s.get("ALBUMID"))));
        si.setCoverUrl(kuwoCoverUrl(s));
        Integer dur = asInt(s.get("duration"));
        if (dur == null) dur = asInt(s.get("DURATION"));
        if (dur != null) {
            si.setDurationSec(dur);
            si.setDurationMs((long) dur * 1000L);
        }
        si.setAvailableQualities(qualitiesFromNminfo(firstNonEmpty(asString(s.get("N_MINFO")), asString(s.get("MINFO")))));
        return si;
    }

    private void setArtistIds(SongSearchItem item, Map<String, Object> song) {
        List<String> ids = Collections.emptyList();
        for (String key : new String[]{"allartistid", "ALLARTISTID", "artistids", "ARTISTIDS", "artistIdList", "artistid", "ARTISTID", "artist_id", "artistId", "DC_ARTISTID"}) {
            ids = idsFromValue(song.get(key), "id", "artistid", "artist_id", "artistId", "mid");
            if (!ids.isEmpty()) break;
        }
        if (ids.isEmpty()) {
            ids = idsFromMaps(song.get("artist"), "id", "artistid", "artist_id", "artistId", "mid");
        }
        item.setArtistIds(ids);
        item.setArtistId(ids.isEmpty() ? null : ids.get(0));
    }

    @SuppressWarnings("unchecked")
    NeteaseMusicClient.CollectionSearchResult parseCollectionSearch(Map<String, Object> json, MusicSearchType type) {
        Object rows = json.get("abslist");
        if (!(rows instanceof List)) rows = json.get("albumlist");
        List<SearchCollectionItem> out = new ArrayList<>();
        if (rows instanceof List) for (Object row : (List<?>) rows) {
            if (!(row instanceof Map)) continue;
            Map<String, Object> s = (Map<String, Object>) row;
            SearchCollectionItem item = new SearchCollectionItem();
            item.setSource(MusicSource.KUWO); item.setType(type);
            if (type == MusicSearchType.ARTIST) {
                item.setId(firstNonEmpty(asString(s.get("ARTISTID")), asString(s.get("artistid")), asString(s.get("DC_TARGETID")), asString(s.get("id"))));
                item.setName(firstNonEmpty(asString(s.get("ARTIST")), asString(s.get("name"))));
                item.setCoverUrl(firstNonEmpty(asString(s.get("hts_PICPATH")), asString(s.get("PICPATH")), asString(s.get("artistpic"))));
                item.setTrackCount(asInt(firstNonEmpty(asString(s.get("SONGNUM")), asString(s.get("songnum")))));
            } else if (type == MusicSearchType.ALBUM) {
                item.setId(firstNonEmpty(asString(s.get("albumid")), asString(s.get("id")), asString(s.get("DC_TARGETID"))));
                item.setName(firstNonEmpty(asString(s.get("name")), asString(s.get("album")), asString(s.get("ALBUM"))));
                item.setArtist(firstNonEmpty(asString(s.get("artist")), asString(s.get("ARTIST")), asString(s.get("fartist"))));
                String artistId = firstNonEmpty(asString(s.get("artistid")), asString(s.get("ARTISTID")), asString(s.get("artist_id")), asString(s.get("artistId")));
                if (artistId != null) {
                    item.setArtistId(artistId);
                    item.setArtistIds(Collections.singletonList(artistId));
                }
                item.setCoverUrl(firstNonEmpty(asString(s.get("hts_img")), asString(s.get("img")), asString(s.get("pic"))));
                item.setTrackCount(asInt(firstNonEmpty(asString(s.get("musiccnt")), asString(s.get("songnum")))));
                item.setPlayCount(asLongObj(firstNonEmpty(asString(s.get("PLAYCNT")), asString(s.get("playcnt")))));
            } else {
                item.setId(firstNonEmpty(asString(s.get("playlistid")), asString(s.get("id")), asString(s.get("DC_TARGETID"))));
                item.setName(firstNonEmpty(asString(s.get("name")), asString(s.get("title"))));
                item.setCreatorName(firstNonEmpty(asString(s.get("nickname")), asString(s.get("uname"))));
                item.setCoverUrl(firstNonEmpty(asString(s.get("hts_pic")), asString(s.get("pic")), asString(s.get("img"))));
                item.setTrackCount(asInt(firstNonEmpty(asString(s.get("songnum")), asString(s.get("total")))));
                item.setPlayCount(asLongObj(firstNonEmpty(asString(s.get("playcnt")), asString(s.get("listencnt")))));
            }
            if (item.getId() != null && !item.getId().isEmpty() && item.getName() != null && !item.getName().isEmpty()) out.add(item);
        }
        Long total = asLongObj(firstNonEmpty(asString(json.get("TOTAL")), asString(json.get("total")), asString(json.get("HIT"))));
        return new NeteaseMusicClient.CollectionSearchResult(total == null ? (long) out.size() : total, out);
    }

    @SuppressWarnings("unchecked")
    SongSearchItem parseSongInfo(Map<String, Object> json, String id) {
        Object d = json.get("data");
        if (!(d instanceof Map)) return null;
        Map<String, Object> data = (Map<String, Object>) d;
        String name = asString(data.get("name"));
        String artist = asString(data.get("artist"));
        if (name == null || name.isEmpty() || artist == null || artist.isEmpty()) {
            return null;
        }

        SongSearchItem v = new SongSearchItem();
        v.setSource(MusicSource.KUWO);
        v.setId(id);
        v.setName(name);
        v.setArtist(artist);
        setArtistIds(v, data);
        v.setAlbum(asString(data.get("album")));
        v.setCoverUrl(firstNonEmpty(asString(data.get("pic")), asString(data.get("albumpic")),
                asString(data.get("artistpic")), asString(data.get("hts_PICPATH")),
                asString(data.get("PICPATH"))));
        Integer duration = asInt(data.get("duration"));
        if (duration == null) duration = parseSongTimeMinutes(asString(data.get("songTimeMinutes")));
        if (duration != null && duration > 0) {
            v.setDurationSec(duration);
            v.setDurationMs((long) duration * 1000L);
        }
        return v;
    }

    private static Integer parseSongTimeMinutes(String value) {
        if (value == null) return null;
        String[] parts = value.trim().split(":");
        try {
            if (parts.length == 2) return Integer.parseInt(parts[0]) * 60 + Integer.parseInt(parts[1]);
            if (parts.length == 3) return Integer.parseInt(parts[0]) * 3600
                    + Integer.parseInt(parts[1]) * 60 + Integer.parseInt(parts[2]);
        } catch (NumberFormatException ignored) {
            // An invalid duration does not invalidate the song.
            return null;
        }
        return null;
    }

    List<ToplistItem> parseToplists(Map<String, Object> json) {
        List<ToplistItem> out = new ArrayList<>();
        walkTree(json, out);
        return out;
    }

    @SuppressWarnings("unchecked")
    private void walkTree(Map<String, Object> node, List<ToplistItem> out) {
        String sourceid = asString(node.get("sourceid"));
        if (sourceid != null && !sourceid.isEmpty()) {
            ToplistItem t = new ToplistItem();
            t.setSource(MusicSource.KUWO);
            t.setId(sourceid);
            t.setName(firstNonEmpty(asString(node.get("name")), asString(node.get("disname"))));
            t.setCoverUrl(firstNonEmpty(
                    asString(node.get("pic")),
                    asString(node.get("picurl")),
                    asString(node.get("img"))));
            t.setDescription(asString(node.get("info")));
            t.setUpdateTime(asString(node.get("pub")));
            out.add(t);
        }
        Object children = node.get("child");
        if (!(children instanceof List)) return;
        for (Object c : (List<?>) children) {
            if (c instanceof Map) walkTree((Map<String, Object>) c, out);
        }
    }

    @SuppressWarnings("unchecked")
    PlaylistListView parsePlaylistList(Map<String, Object> json, int page, int pageSize) {
        PlaylistListView v = new PlaylistListView();
        v.setSource(MusicSource.KUWO);
        v.setPage(page);
        v.setPageSize(pageSize);
        v.setList(Collections.emptyList());

        Object dataObj = json.get("data");
        if (!(dataObj instanceof Map)) return v;
        Map<String, Object> data = (Map<String, Object>) dataObj;
        Long total = asLongObj(data.get("total"));
        if (total != null) v.setTotal(total);

        Object listObj = data.get("data");
        if (!(listObj instanceof List)) return v;

        List<PlaylistItem> out = new ArrayList<>();
        for (Object item : (List<?>) listObj) {
            if (!(item instanceof Map)) continue;
            Map<String, Object> s = (Map<String, Object>) item;
            PlaylistItem p = new PlaylistItem();
            p.setSource(MusicSource.KUWO);
            p.setId(asString(s.get("id")));
            p.setName(asString(s.get("name")));
            p.setCoverUrl(firstNonEmpty(asString(s.get("img")), asString(s.get("pic"))));
            p.setDescription(firstNonEmpty(asString(s.get("info")), asString(s.get("desc"))));
            p.setCreatorName(asString(s.get("uname")));
            p.setTrackCount(asInt(s.get("total")));
            p.setPlayCount(asLongObj(s.get("listencnt")));
            if (p.getId() != null && !p.getId().isEmpty()) out.add(p);
        }
        v.setList(out);
        return v;
    }

    ToplistDetailView parseToplistDetail(Map<String, Object> json, String reqId, int page, int pageSize) {
        ToplistDetailView v = new ToplistDetailView();
        v.setId(reqId);
        v.setSource(MusicSource.KUWO);
        v.setPage(page);
        v.setPageSize(pageSize);
        v.setList(Collections.emptyList());

        v.setName(asString(json.get("name")));
        v.setCoverUrl(firstNonEmpty(
                asString(json.get("pic")),
                asString(json.get("picurl")),
                asString(json.get("img"))));
        v.setDescription(asString(json.get("info")));
        v.setUpdateTime(asString(json.get("pub")));
        Integer total = asInt(json.get("total"));
        if (total == null) total = asInt(json.get("num"));
        v.setTotal(total);

        v.setList(songsFromRows(json.get("musiclist")));
        return v;
    }

    PlaylistDetailView parsePlaylistDetail(Map<String, Object> json, String reqId, int page, int pageSize) {
        PlaylistDetailView v = new PlaylistDetailView();
        v.setId(reqId);
        v.setSource(MusicSource.KUWO);
        v.setPage(page);
        v.setPageSize(pageSize);
        v.setList(Collections.emptyList());

        String playlistId = asString(json.get("id"));
        if (playlistId != null && !playlistId.isEmpty()) v.setId(playlistId);
        v.setName(firstNonEmpty(asString(json.get("title")), asString(json.get("name"))));
        v.setCoverUrl(firstNonEmpty(asString(json.get("pic")), asString(json.get("img"))));
        v.setDescription(firstNonEmpty(asString(json.get("info")), asString(json.get("desc"))));
        v.setCreatorName(asString(json.get("uname")));
        v.setPlayCount(asLongObj(json.get("playnum")));
        Object updateTime = json.get("abstime");
        if (updateTime != null) v.setUpdateTime(asString(updateTime));
        Integer total = asInt(json.get("total"));
        if (total == null) total = asInt(json.get("validtotal"));
        v.setTotal(total);

        v.setList(songsFromRows(json.get("musiclist")));
        return v;
    }

    @SuppressWarnings("unchecked")
    List<SongSearchItem> songsFromRows(Object rows) {
        if (!(rows instanceof List)) return Collections.emptyList();
        List<SongSearchItem> songs = new ArrayList<>();
        for (Object row : (List<?>) rows) {
            if (!(row instanceof Map)) continue;
            SongSearchItem song = toSongItem((Map<String, Object>) row);
            if (song.getId() != null && !song.getId().isEmpty()) songs.add(song);
        }
        return songs;
    }

    AlbumDetailView parseAlbumDetail(Map<String, Object> json, String id, int page, int pageSize,
            List<SongSearchItem> songs) {
        String artistId = firstNonEmpty(asString(json.get("artistid")), asString(json.get("artistId")));
        if (artistId != null) {
            for (SongSearchItem song : songs) {
                if (song.getArtistIds() == null || song.getArtistIds().isEmpty()) {
                    song.setArtistId(artistId);
                    song.setArtistIds(Collections.singletonList(artistId));
                }
            }
        }
        Integer total = asInt(json.get("songnum"));
        if (total == null) total = asInt(json.get("total"));
        return new AlbumDetailView(id, MusicSource.KUWO,
                firstNonEmpty(asString(json.get("name")), asString(json.get("album"))),
                kuwoAlbumCoverUrl(json), asString(json.get("info")), asString(json.get("artist")),
                firstNonEmpty(asString(json.get("pub")), asString(json.get("releasedate"))),
                page, pageSize, total, songs);
    }

    @SuppressWarnings("unchecked")
    ArtistWorksView parseArtistWorks(Map<String, Object> json, String artistId, String type, int page, int pageSize) {
        Integer total = asInt(json.get("total"));
        if ("album".equals(type)) {
            List<AlbumSummaryItem> albums = new ArrayList<>();
            Object rows = json.get("albumlist");
            if (rows instanceof List) {
                for (Object row : (List<?>) rows) {
                    Map<String, Object> album = row instanceof Map ? (Map<String, Object>) row : null;
                    if (album == null) continue;
                    String id = firstNonEmpty(asString(album.get("albumid")), asString(album.get("id")));
                    if (id == null || id.isEmpty()) continue;
                    String primaryArtistId = firstNonEmpty(asString(album.get("artistid")), artistId);
                    albums.add(new AlbumSummaryItem(id, MusicSource.KUWO, asString(album.get("name")),
                            asString(album.get("artist")), primaryArtistId,
                            primaryArtistId == null ? Collections.emptyList() : Collections.singletonList(primaryArtistId),
                            kuwoAlbumCoverUrl(album), firstNonEmpty(asString(album.get("pub")), asString(album.get("releasedate"))),
                            asInt(album.get("musiccnt")), asString(album.get("info"))));
                }
            }
            return new ArtistWorksView(artistId, MusicSource.KUWO, "album", page, pageSize,
                    total, Collections.emptyList(), albums);
        }
        List<SongSearchItem> songs = songsFromRows(json.get("musiclist"));
        return new ArtistWorksView(artistId, MusicSource.KUWO, "song", page, pageSize,
                total, songs, Collections.emptyList());
    }

    @SuppressWarnings("unchecked")
    void fillArtistInfoByExactId(ArtistDetailView view, String id, Map<String, Object> json) {
        Object dataObj = json.get("data");
        if (!(dataObj instanceof Map)) return;
        Object rows = ((Map<String, Object>) dataObj).get("artistList");
        if (!(rows instanceof List)) return;

        for (Object row : (List<?>) rows) {
            if (!(row instanceof Map)) continue;
            Map<String, Object> artist = (Map<String, Object>) row;
            String artistId = firstNonEmpty(asString(artist.get("id")), asString(artist.get("artistid")));
            if (!id.equals(artistId)) continue;
            view.setName(asString(artist.get("name")));
            view.setCoverUrl(firstNonEmpty(asString(artist.get("pic300")), asString(artist.get("pic")), asString(artist.get("pic120"))));
            view.setSongCount(asInt(artist.get("musicNum")));
            view.setAlbumCount(asInt(artist.get("albumNum")));
            return;
        }
    }

    void fillArtistInfoFromWorks(ArtistDetailView view, Map<String, Object> json) {
        view.setName(asString(json.get("artist")));
        view.setSongCount(asInt(json.get("total")));
    }

    @SuppressWarnings("unchecked")
    void fillArtistInfoFromSearch(ArtistDetailView view, String id, Map<String, Object> json) {
        Object rows = json.get("abslist");
        if (!(rows instanceof List)) return;

        Map<String, Object> nameMatch = null;
        for (Object row : (List<?>) rows) {
            if (!(row instanceof Map)) continue;
            Map<String, Object> artist = (Map<String, Object>) row;
            String artistId = firstNonEmpty(asString(artist.get("ARTISTID")), asString(artist.get("artistid")), asString(artist.get("DC_TARGETID")));
            String name = firstNonEmpty(asString(artist.get("ARTIST")), asString(artist.get("name")));
            if (id.equals(artistId)) {
                fillArtistInfoFromSearchRow(view, artist);
                return;
            }
            if (nameMatch == null && view.getName().equals(name)) {
                nameMatch = artist;
            }
        }
        if (nameMatch != null) fillArtistInfoFromSearchRow(view, nameMatch);
    }

    private void fillArtistInfoFromSearchRow(ArtistDetailView view, Map<String, Object> artist) {
        String description = firstNonEmpty(asString(artist.get("desc")), asString(artist.get("info")));
        if (!isEmpty(description)) {
            view.setDescription(description.replace("&nbsp;", " ").replace("\n", ""));
        }
        if (isEmpty(view.getCoverUrl())) {
            view.setCoverUrl(firstNonEmpty(asString(artist.get("hts_PICPATH")), asString(artist.get("PICPATH")), asString(artist.get("artistpic"))));
        }
        if (view.getSongCount() == null) {
            view.setSongCount(asInt(firstNonEmpty(asString(artist.get("SONGNUM")), asString(artist.get("songnum")))));
        }
        if (view.getAlbumCount() == null) {
            view.setAlbumCount(asInt(firstNonEmpty(asString(artist.get("ALBUMNUM")), asString(artist.get("albumnum")))));
        }
    }

    /**
     * {@code N_MINFO} is a semicolon-separated list like
     * {@code bitrate:128,format:mp3,size:...;bitrate:320,format:mp3,size:...}.
     * We only check for substring hints — the authoritative quality is
     * {@code actualQuality} from /play, per spec §6.4.
     */
    private List<String> qualitiesFromNminfo(String nminfo) {
        List<String> q = new ArrayList<>();
        if (nminfo == null || nminfo.isEmpty()) return q;
        String lower = nminfo.toLowerCase();
        if (lower.contains("bitrate:128") || lower.contains("128kmp3") || lower.contains("128k"))  q.add("128k");
        if (lower.contains("bitrate:320") || lower.contains("320kmp3") || lower.contains("320k"))  q.add("320k");
        if (lower.contains("flac"))                                                                q.add("flac");
        return q;
    }

    private static Integer asInt(Object v) {
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return Integer.parseInt(((String) v).trim()); } catch (NumberFormatException e) { return null; }
        }
        return null;
    }

    private static Long asLongObj(Object v) {
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            try { return Long.parseLong(((String) v).trim()); } catch (NumberFormatException e) { return null; }
        }
        return null;
    }

    private static String kuwoCoverUrl(Map<String, Object> s) {
        // Search includes both album artwork and a small landscape MV frame.
        // Prefer the album; cropping the MV frame into a player cover magnifies it.
        String cover = firstNonEmpty(
                asString(s.get("albumpic")),
                asString(s.get("pic")),
                absoluteKuwoImage(asString(s.get("web_albumpic_short")), "star/albumcover"),
                asString(s.get("hts_MVPIC")),
                absoluteKuwoImage(asString(s.get("MVPIC")), "wmvpic"),
                absoluteKuwoImage(asString(s.get("web_artistpic_short")), "star/starheads"),
                absoluteKuwoImage(asString(s.get("PICPATH")), "star/starheads"));
        if (cover == null) return null;
        HttpUrl url = HttpUrl.parse(cover);
        if (url == null || !(url.host().equals("kuwo.cn") || url.host().endsWith(".kuwo.cn"))) {
            return cover;
        }
        // Only replace the verified album thumbnail size. MV/artist paths and
        // artwork that is already larger keep their original URL.
        String thumbnailPrefix = "/star/albumcover/120/";
        if (!url.encodedPath().startsWith(thumbnailPrefix)) return cover;
        return url.newBuilder()
                .encodedPath("/star/albumcover/500/" + url.encodedPath().substring(thumbnailPrefix.length()))
                .build().toString();
    }

    private static String kuwoAlbumCoverUrl(Map<String, Object> album) {
        String url = firstNonEmpty(asString(album.get("hts_img")), asString(album.get("img")));
        if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
            return url.replaceFirst("^http://", "https://");
        }
        String path = firstNonEmpty(url, asString(album.get("pic")));
        return absoluteKuwoImage(path, "star/albumcover");
    }

    private static String absoluteKuwoImage(String path, String basePath) {
        if (path == null || path.isEmpty()) return null;
        if (path.startsWith("http://") || path.startsWith("https://")) return path;
        String normalizedPath = path.replaceAll("^/+", "");
        return "https://img1.kuwo.cn/" + basePath + "/" + normalizedPath;
    }

    static boolean isEmpty(String v) {
        return v == null || v.isEmpty();
    }
}
