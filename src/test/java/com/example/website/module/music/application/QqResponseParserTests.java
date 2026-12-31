package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlaylistDetailView;
import com.example.website.module.music.api.dto.SongSearchItem;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class QqResponseParserTests {
    private final QqResponseParser parser = new QqResponseParser();

    @Test
    void mapsSongFieldsAndKeepsArtistAndQualityOrder() {
        Map<String, Object> song = json("mid", "track", "title", "Title", "name", "Alternate",
                "singer", Arrays.asList(json("name", "A", "mid", "a"), json("singerName", "B", "singerMid", "b")),
                "album", json("mid", "record", "title", "Album"), "interval", "181",
                "file", json("size_128mp3", 12, "size_320mp3", 0, "size_flac", "35", "size_hires", 88));

        SongSearchItem item = parser.toSongItem(song);

        assertEquals(MusicSource.QQ, item.getSource());
        assertEquals("track", item.getId());
        assertEquals("Title", item.getName());
        assertEquals("A / B", item.getArtist());
        assertEquals("a", item.getArtistId());
        assertEquals(Arrays.asList("a", "b"), item.getArtistIds());
        assertEquals("record", item.getAlbumId());
        assertEquals("Album", item.getAlbum());
        assertEquals("https://y.gtimg.cn/music/photo_new/T002R500x500M000record.jpg", item.getCoverUrl());
        assertEquals(Integer.valueOf(181), item.getDurationSec());
        assertEquals(Long.valueOf(181000), item.getDurationMs());
        assertEquals(Arrays.asList("128k", "flac", "flac24bit"), item.getAvailableQualities());
    }

    @Test
    void legacyPlaylistSlicesBeforeSkippingInvalidRowsWithoutBackfilling() {
        List<?> rows = Arrays.asList(json("mid", "a"), json("mid", "b"), json("mid", "c"),
                "malformed", json("title", "Missing mid"), json("mid", "keep"), json("mid", "next"));
        Map<String, Object> playlist = json("disstid", 123, "dissname", "Mix", "desc", "A&amp;B",
                "songnum", "7", "mtime", 0, "ctime", 42, "songlist", rows);

        PlaylistDetailView detail = parser.parsePlaylistDetail(json("cdlist", singletonList(playlist)), "req", 2, 3);

        assertEquals("123", detail.getId());
        assertEquals("Mix", detail.getName());
        assertEquals("A&B", detail.getDescription());
        assertEquals("42", detail.getUpdateTime());
        assertEquals(2, detail.getPage());
        assertEquals(3, detail.getPageSize());
        assertEquals(Integer.valueOf(7), detail.getTotal());
        assertEquals(1, detail.getList().size());
        assertEquals("keep", detail.getList().get(0).getId());
    }

    @Test
    void playlistSkipsOnlyTheSongWhoseMappingThrows() {
        Map<String, Object> bad = new LinkedHashMap<String, Object>() {
            @Override public Object get(Object key) {
                throw new IllegalArgumentException("invalid song");
            }
        };
        Map<String, Object> playlist = json("songlist", Arrays.asList(json("mid", "first"), bad, json("mid", "last")));
        PlaylistDetailView detail = parser.parsePlaylistDetail(json("cdlist", singletonList(playlist)), "req", 1, 3);
        assertEquals(2, detail.getList().size());
        assertEquals("first", detail.getList().get(0).getId());
        assertEquals("last", detail.getList().get(1).getId());
    }

    @Test
    void cpSearchFallsBackToNumericSongIdAndLegacySizeFields() {
        List<?> rows = Arrays.asList(null, json("songname", "No ID"),
                json("songid", 123, "songorig", "Song", "singerName", "Artist", "singerMid", "a",
                        "albummid", "album", "size320mp3", "100", "sizeflac", 0));
        List<SongSearchItem> songs = parser.parseCpSearch(json("data", json("song", json("list", rows))));
        assertEquals(1, songs.size());
        SongSearchItem song = songs.get(0);
        assertEquals("123", song.getId());
        assertEquals("Song", song.getName());
        assertEquals("Artist", song.getArtist());
        assertEquals("a", song.getArtistId());
        assertEquals("album", song.getAlbumId());
        assertEquals(singletonList("320k"), song.getAvailableQualities());
    }

    @Test
    void dissInfoPreservesNestedPlaylistBusinessError() {
        Map<String, Object> response = json("req_1", json("data", json("code", 0, "subcode", 4000)));
        MusicBusinessException failure = assertThrows(MusicBusinessException.class,
                () -> parser.parseDissInfoPlaylistDetail(response, "123", 1, 10));
        assertEquals(MusicErrorCode.UPSTREAM_PLAYLIST_FAILED, failure.getErrorCode());
    }

    private static Map<String, Object> json(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) map.put((String) pairs[i], pairs[i + 1]);
        return map;
    }
}
