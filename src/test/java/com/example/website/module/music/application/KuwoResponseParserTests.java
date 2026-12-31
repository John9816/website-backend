package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlaylistDetailView;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class KuwoResponseParserTests {
    private final KuwoResponseParser parser = new KuwoResponseParser();

    @Test
    void searchSkipsInvalidRowsAndPrefersAlbumArtworkOverMvFrames() throws IOException {
        Map<String, Object> response = json("{\"abslist\":[null,42,{\"NAME\":\"No ID\"},{"
                + "\"DC_TARGETID\":\"123\",\"MUSICRID\":\"MUSIC_123\",\"SONGNAME\":\"Track\","
                + "\"ARTIST\":\"A / B\",\"ALLARTISTID\":\"11,22\",\"ALBUMID\":\"99\","
                + "\"web_albumpic_short\":\"120/art.jpg\",\"hts_MVPIC\":\"https://img1.kuwo.cn/mv.jpg\","
                + "\"DURATION\":\" 185 \",\"N_MINFO\":\"FLAC;bitrate:320;128kmp3\"}]}");

        List<SongSearchItem> songs = parser.parseSearch(response);

        assertEquals(1, songs.size());
        SongSearchItem song = songs.get(0);
        assertEquals(MusicSource.KUWO, song.getSource());
        assertEquals("123", song.getId());
        assertEquals("Track", song.getName());
        assertEquals("A / B", song.getArtist());
        assertEquals("11", song.getArtistId());
        assertEquals(Arrays.asList("11", "22"), song.getArtistIds());
        assertEquals("99", song.getAlbumId());
        assertEquals("https://img1.kuwo.cn/star/albumcover/500/art.jpg", song.getCoverUrl());
        assertEquals(Integer.valueOf(185), song.getDurationSec());
        assertEquals(Long.valueOf(185000), song.getDurationMs());
        assertEquals(Arrays.asList("128k", "320k", "flac"), song.getAvailableQualities());
    }

    @Test
    void playlistKeepsTheUpstreamPageAndLeavesExternalCoverSizesAlone() throws IOException {
        Map<String, Object> response = json("{\"id\":7,\"title\":\"Mix\",\"validtotal\":\"8\","
                + "\"musiclist\":[{},\"bad\",{\"musicrid\":\"9\",\"songname\":\"Song\",\"MINFO\":\"320k\","
                + "\"albumpic\":\"https://example.org/star/albumcover/120/art.jpg\"}]}");

        PlaylistDetailView page = parser.parsePlaylistDetail(response, "requested", 3, 3);

        assertEquals("7", page.getId());
        assertEquals("Mix", page.getName());
        assertEquals(3, page.getPage());
        assertEquals(Integer.valueOf(8), page.getTotal());
        assertEquals(1, page.getList().size());
        SongSearchItem song = page.getList().get(0);
        assertEquals("9", song.getId());
        assertEquals("Song", song.getName());
        assertEquals("https://example.org/star/albumcover/120/art.jpg", song.getCoverUrl());
        assertEquals(Collections.singletonList("320k"), song.getAvailableQualities());
    }

    @Test
    void lyricSkipsBadTimesAndPreservesUpstreamErrorCode() throws IOException {
        Map<String, Object> response = json("{\"data\":{\"lrclist\":[null,{\"time\":\"bad\",\"lineLyric\":\"x\"},"
                + "{\"time\":\"61.25\",\"lineLyric\":\"line\"}]}}");
        assertEquals("[01:01.25]line", parser.parseLyric(response));
        response.put("code", 403);
        MusicBusinessException error = assertThrows(MusicBusinessException.class, () -> parser.parseLyric(response));
        assertEquals(MusicErrorCode.UPSTREAM_LYRIC_FAILED, error.getErrorCode());
    }

    private Map<String, Object> json(String raw) throws IOException {
        return new ObjectMapper().readValue(raw, new TypeReference<Map<String, Object>>() {});
    }
}
