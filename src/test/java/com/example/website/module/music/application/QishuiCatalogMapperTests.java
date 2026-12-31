package com.example.website.module.music.application;

import com.example.website.module.music.api.dto.AlbumSummaryItem;
import com.example.website.module.music.api.dto.MusicSearchType;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.SearchCollectionItem;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class QishuiCatalogMapperTests {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void playlistKeepsCompositeIdDefaultTypeAndLongPlayCount() throws Exception {
        SearchCollectionItem item = QishuiMusicClient.playlist(mapper.readTree(
                "{\"base_info\":{\"id\":\"001\",\"owner_id\":\"09\",\"title\":\"收藏\"},"
                + "\"display_info\":{\"url_cover\":\"https://img.test/p\"},"
                + "\"relation_info\":{\"owner\":{\"nickname\":\"小明\"}},"
                + "\"resource_cnt\":{\"track_cnt\":\"32\"},\"stats\":{\"count_played\":\"5000000000\"}}"));
        assertEquals(MusicSource.QISHUI, item.getSource());
        assertEquals(MusicSearchType.PLAYLIST, item.getType());
        assertEquals("001:09:2", item.getId());
        assertEquals("收藏", item.getName());
        assertEquals("小明", item.getCreatorName());
        assertEquals("https://img.test/p", item.getCoverUrl());
        assertEquals(32, item.getTrackCount().intValue());
        assertEquals(5_000_000_000L, item.getPlayCount().longValue());
    }

    @Test
    void artistUsesFirstAvatarUrlAndSkipsMissingIds() throws Exception {
        SearchCollectionItem artist = QishuiMusicClient.artist(mapper.readTree(
                "{\"base_info\":{\"id\":\"a\",\"name\":\"甲\",\"count_tracks\":\"8\","
                + "\"url_avatar\":{\"urls\":[\"https://img.test/\",\"ignored\"],"
                + "\"uri\":\"avatar\",\"template_prefix\":\"small\"}}}"));
        assertEquals(MusicSource.QISHUI, artist.getSource());
        assertEquals(MusicSearchType.ARTIST, artist.getType());
        assertEquals("a", artist.getId());
        assertEquals("甲", artist.getName());
        assertEquals("https://img.test/avatar~small-image.image", artist.getCoverUrl());
        assertEquals(8, artist.getTrackCount().intValue());
        assertNull(QishuiMusicClient.artist(mapper.createObjectNode()));
    }

    @Test
    void albumPreservesArtistOrderAndBeijingReleaseDay() throws Exception {
        AlbumSummaryItem album = QishuiCatalogMapper.albumSummary(mapper.readTree(
                "{\"base_info\":{\"id\":\"al\",\"name\":\"合集\",\"release_date\":1704038400,\"count_tracks\":6},"
                + "\"display\":{\"url_cover\":\"cover\"},\"related_info\":{\"artists\":["
                + "{\"id\":\"b\",\"name\":\"乙\"},{\"id\":\"a\",\"name\":\"甲\"}]}}"));
        assertEquals(MusicSource.QISHUI, album.getSource());
        assertEquals("al", album.getId());
        assertEquals("合集", album.getName());
        assertEquals("cover", album.getCoverUrl());
        assertEquals("2024-01-01", album.getPublishTime());
        assertEquals(6, album.getTrackCount().intValue());
        assertEquals("乙 / 甲", album.getArtist());
        assertEquals("b", album.getArtistId());
        assertEquals(Arrays.asList("b", "a"), album.getArtistIds());
        assertNull(QishuiCatalogMapper.albumSummary(mapper.createObjectNode()));
    }
}
