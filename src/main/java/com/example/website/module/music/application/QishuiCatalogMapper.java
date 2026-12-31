package com.example.website.module.music.application;

import com.example.website.module.music.api.dto.AlbumDetailView;
import com.example.website.module.music.api.dto.AlbumSummaryItem;
import com.example.website.module.music.api.dto.MusicSearchType;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.SearchCollectionItem;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class QishuiCatalogMapper {
    private QishuiCatalogMapper() {}

    static SongSearchItem track(JsonNode node) {
        JsonNode b = node.path("base_info"), related = node.path("related_info");
        if (b.path("id").asText("").isEmpty()) return null;
        SongSearchItem s = new SongSearchItem();
        s.setSource(MusicSource.QISHUI);
        s.setId(b.path("id").asText());
        s.setName(b.path("name").asText());
        List<String> names = new ArrayList<>(), ids = new ArrayList<>();
        for (JsonNode a : related.path("artist_links")) {
            names.add(a.path("name").asText());
            ids.add(a.path("id").asText());
        }
        s.setArtist(String.join(" / ", names));
        s.setArtistIds(ids);
        s.setArtistId(ids.isEmpty() ? null : ids.get(0));
        s.setAlbum(related.path("album_link").path("name").asText(null));
        s.setAlbumId(related.path("album_link").path("id").asText(null));
        s.setCoverUrl(imageUrl(node.path("display_info").path("cover_url")));
        long duration = b.path("duration_ms").asLong(0);
        s.setDurationMs(duration);
        s.setDurationSec((int) (duration / 1000));
        // Catalog quality flags describe entitlements, not a verified playable quality.
        s.setAvailableQualities(Collections.emptyList());
        return s;
    }

    static SearchCollectionItem playlist(JsonNode node) {
        JsonNode b = node.path("base_info");
        SearchCollectionItem p = new SearchCollectionItem();
        p.setSource(MusicSource.QISHUI);
        p.setType(MusicSearchType.PLAYLIST);
        p.setId(
                b.path("id").asText()
                        + ":"
                        + b.path("owner_id").asText()
                        + ":"
                        + b.path("type").asInt(2));
        p.setName(b.path("title").asText());
        p.setCoverUrl(imageUrl(node.path("display_info").path("url_cover")));
        p.setTrackCount(node.path("resource_cnt").path("track_cnt").asInt(0));
        p.setCreatorName(node.path("relation_info").path("owner").path("nickname").asText(null));
        p.setPlayCount(node.path("stats").path("count_played").asLong(0));
        return p;
    }

    static SearchCollectionItem artist(JsonNode node) {
        JsonNode b = node.path("base_info");
        if (b.path("id").asText("").isEmpty()) return null;
        SearchCollectionItem a = new SearchCollectionItem();
        a.setSource(MusicSource.QISHUI);
        a.setType(MusicSearchType.ARTIST);
        a.setId(b.path("id").asText());
        a.setName(b.path("name").asText());
        a.setCoverUrl(imageUrl(b.path("url_avatar")));
        a.setTrackCount(b.path("count_tracks").asInt(0));
        return a;
    }

    static SearchCollectionItem searchAlbum(JsonNode track, JsonNode link, String id) {
        SearchCollectionItem a = new SearchCollectionItem();
        a.setSource(MusicSource.QISHUI);
        a.setType(MusicSearchType.ALBUM);
        a.setId(id);
        a.setName(link.path("name").asText(""));
        a.setCoverUrl(imageUrl(track.path("display_info").path("cover_url")));
        JsonNode artists = track.path("related_info").path("artist_links");
        if (artists.isArray() && artists.size() > 0) {
            a.setArtist(artists.get(0).path("name").asText(""));
            a.setArtistId(artists.get(0).path("id").asText(""));
            List<String> ids = new ArrayList<>();
            for (JsonNode ar : artists) ids.add(ar.path("id").asText());
            a.setArtistIds(ids);
        }
        return a;
    }

    static AlbumDetailView albumDetail(String id, int page, int size, JsonNode info, List<SongSearchItem> songs) {
        JsonNode b = info.path("base_info");
        String artist = null;
        JsonNode artists = info.path("related_info").path("artists");
        if (artists.isArray() && artists.size() > 0)
            artist = artists.get(0).path("name").asText(null);
        AlbumDetailView view = new AlbumDetailView();
        view.setId(id);
        view.setSource(MusicSource.QISHUI);
        view.setName(b.path("name").asText());
        view.setCoverUrl(imageUrl(info.path("display").path("url_cover")));
        view.setDescription(b.path("intro").asText(null));
        view.setArtist(artist);
        view.setPublishTime(publishTime(b.path("release_date").asText("")));
        view.setPage(page);
        view.setPageSize(size);
        view.setTotal(b.path("count_tracks").asInt(0));
        view.setList(songs);
        return view;
    }

    static AlbumSummaryItem albumSummary(JsonNode album) {
        JsonNode b = album.path("base_info");
        String albumId = b.path("id").asText("");
        if (albumId.isEmpty()) return null;
        AlbumSummaryItem item = new AlbumSummaryItem();
        item.setId(albumId);
        item.setSource(MusicSource.QISHUI);
        item.setName(b.path("name").asText());
        item.setCoverUrl(imageUrl(album.path("display").path("url_cover")));
        item.setPublishTime(publishTime(b.path("release_date").asText("")));
        item.setTrackCount(b.path("count_tracks").asInt(0));
        item.setDescription(b.path("intro").asText(null));
        List<String> names = new ArrayList<>(), ids = new ArrayList<>();
        for (JsonNode ar : album.path("related_info").path("artists")) {
            names.add(ar.path("name").asText());
            ids.add(ar.path("id").asText());
        }
        item.setArtist(names.isEmpty() ? null : String.join(" / ", names));
        item.setArtistIds(ids);
        item.setArtistId(ids.isEmpty() ? null : ids.get(0));
        return item;
    }

    private static String publishTime(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        try {
            long sec = Long.parseLong(raw);
            if (sec <= 0) return null;
            // Upstream release_date is stored as Beijing midnight epoch seconds; UTC would
            // shift every release to the previous day for Chinese users.
            return Instant.ofEpochSecond(sec).atZone(ZoneOffset.ofHours(8)).toLocalDate().toString();
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    static String imageUrl(JsonNode node) {
        if (node.isTextual()) return node.asText();
        String url = node.path("urls").path(0).asText(null);
        if (url == null) return null;
        String uri = node.path("uri").asText("");
        if (!uri.isEmpty() && url.endsWith("/")) {
            String template = node.path("template_prefix").asText("");
            return url + uri + (template.isEmpty() ? "" : "~" + template + "-image.image");
        }
        return url;
    }
}
