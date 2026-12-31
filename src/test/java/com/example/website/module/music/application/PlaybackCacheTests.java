package com.example.website.module.music.application;

import com.example.website.config.PerformanceMetrics;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlayInfo;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class PlaybackCacheTests {
    @Test
    void aliasesShareKeysOnlyWithinTheSameResolverMode() {
        MusicSource source = MusicSource.NETEASE;
        PlaybackQualityRequest alias = PlaybackQualityRequest.parse(source, "flac");
        PlaybackQualityRequest canonical = PlaybackQualityRequest.parse(source, "lossless");
        String key = PlaybackCache.key(source, "1", canonical, false, false);
        assertEquals(key, PlaybackCache.key(source, "1", alias, false, false));
        assertEquals(key + ":dl74520", PlaybackCache.key(source, "1", alias, true, false));
        PlaybackQualityRequest qq = PlaybackQualityRequest.parse(MusicSource.QQ, null);
        assertEquals(PlaybackCache.key(MusicSource.QQ, "1", qq, false, false) + ":lx",
                PlaybackCache.key(MusicSource.QQ, "1", qq, true, true));
    }

    @Test
    void expiryMarginAndResponseCopiesProtectTheCachedUrl() {
        AtomicLong now = new AtomicLong();
        MusicCache store = new MusicCache(new PerformanceMetrics(), now::get);
        PlaybackCache cache = new PlaybackCache(store);
        PlayInfo info = new PlayInfo();
        info.setPlayUrl("https://example.test/song");
        info.setProxyPlayUrl("old-ticket");
        info.setFromCache(true);
        info.setExpireSec(30);
        cache.put("key", info);
        assertNull(cache.get("key"));

        info.setExpireSec(31);
        cache.put("key", info);
        assertNull(store.get("key", PlayInfo.class).getFromCache());
        assertEquals("old-ticket", info.getProxyPlayUrl());
        PlayInfo hit = cache.get("key");
        assertTrue(hit.getFromCache());
        assertNull(hit.getProxyPlayUrl());
        hit.setProxyPlayUrl("new-ticket");
        assertNull(cache.get("key").getProxyPlayUrl());
        now.set(1001L);
        assertNull(cache.get("key"));
    }
}
