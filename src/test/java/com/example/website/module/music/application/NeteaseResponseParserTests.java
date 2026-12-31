package com.example.website.module.music.application;

import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlaylistDetailView;
import com.example.website.module.music.api.dto.RecognizeResultView;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.example.website.module.music.api.dto.ToplistDetailView;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NeteaseResponseParserTests {
    private final NeteaseResponseParser parser = new NeteaseResponseParser();

    @Test
    void searchSkipsInvalidRowsAndMapsCloudAndLegacySongFields() throws IOException {
        Map<String, Object> response = json("{\"result\":{\"songs\":[null,42,{\"name\":\"No ID\"},{"
                + "\"id\":123,\"name\":\"Track\",\"ar\":[{\"id\":1,\"name\":\"A\"},{\"id\":2,\"name\":\"B\"}],"
                + "\"al\":{\"id\":3,\"name\":\"Album\",\"picId\":42},\"dt\":123456,\"l\":{},\"h\":{},\"sq\":{},\"hr\":{}},"
                + "{\"id\":456,\"artists\":[{\"name\":\"C\"}],\"album\":{\"picUrl\":\"cover\"},\"duration\":5000,\"hMusic\":{}}]}}");

        List<SongSearchItem> songs = parser.parseSearch(response);

        assertEquals(2, songs.size());
        SongSearchItem song = songs.get(0);
        assertEquals(MusicSource.NETEASE, song.getSource());
        assertEquals("123", song.getId());
        assertEquals("Track", song.getName());
        assertEquals("A / B", song.getArtist());
        assertEquals("1", song.getArtistId());
        assertEquals(Arrays.asList("1", "2"), song.getArtistIds());
        assertEquals("3", song.getAlbumId());
        assertEquals("Album", song.getAlbum());
        assertEquals("https://music.163.com/api/img/blur/42?param=130y130", song.getCoverUrl());
        assertEquals(Integer.valueOf(123), song.getDurationSec());
        assertEquals(Long.valueOf(123456), song.getDurationMs());
        assertEquals(Arrays.asList("128k", "320k", "flac", "flac24bit"), song.getAvailableQualities());
        SongSearchItem legacy = songs.get(1);
        assertEquals("C", legacy.getArtist());
        assertEquals("cover", legacy.getCoverUrl());
        assertEquals(Integer.valueOf(5), legacy.getDurationSec());
        assertEquals(Collections.singletonList("320k"), legacy.getAvailableQualities());
    }

    @Test
    void playlistAndToplistSliceBeforeFilteringInvalidTracks() throws IOException {
        Map<String, Object> response = json("{\"playlist\":{\"id\":77,\"trackCount\":9,\"creator\":{\"nickname\":\"Host\"},"
                + "\"tracks\":[{\"id\":1},{\"id\":2},{},{\"id\":4},{\"id\":5}]}}");
        PlaylistDetailView playlist = parser.parsePlaylistDetail(response, "request", 2, 2);
        ToplistDetailView chart = parser.parseToplistDetail(response, "request", 2, 2);
        assertEquals("77", playlist.getId());
        assertEquals("Host", playlist.getCreatorName());
        assertEquals(Integer.valueOf(9), playlist.getTotal());
        assertEquals(1, playlist.getList().size());
        assertEquals("4", playlist.getList().get(0).getId());
        assertEquals(playlist.getList(), chart.getList());
        assertEquals(playlist.getTotal(), chart.getTotal());
    }

    @Test
    void similarSongsExcludeSeedAndMissingIdsBeforeApplyingLimit() throws IOException {
        Map<String, Object> response = json("{\"songs\":[null,{}, {\"id\":1},{\"id\":2},{\"id\":3}]}");
        List<SongSearchItem> songs = parser.parseSimilarSongs(response, "1", 1);
        assertEquals(1, songs.size());
        assertEquals("2", songs.get(0).getId());
    }

    @Test
    void recognitionAcceptsDataWrapperAndKeepsMillisecondOffset() throws IOException {
        RecognizeResultView result = parser.parseRecognizeResult(
                json("{\"data\":{\"song\":{\"id\":42},\"startTime\":\"1789\"}}"));
        assertTrue(result.isMatched());
        assertEquals("42", result.getSong().getId());
        assertEquals(Long.valueOf(1789), result.getStartTimeMs());
    }

    @Test
    void emptyYrcFallsBackToKlyric() throws IOException {
        Map<String, Object> response = json("{\"lrc\":{\"lyric\":\"line\"},\"yrc\":{\"lyric\":\"\"},\"klyric\":{\"lyric\":\"word\"}}");
        assertArrayEquals(new String[]{"line", "word"}, parser.parseLyric(response));
    }

    private Map<String, Object> json(String raw) throws IOException {
        return new ObjectMapper().readValue(raw, new TypeReference<Map<String, Object>>() {});
    }
}
