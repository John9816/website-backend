package com.example.website.module.music.application;

import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlayInfo;
import lombok.extern.slf4j.Slf4j;
import lombok.RequiredArgsConstructor;

import static com.example.website.module.music.application.PlayMetadataEnricher.isEmpty;

@Slf4j
@RequiredArgsConstructor
final class PlaybackCache {
    private static final long PLAY_TTL_SEC = 1800L;
    private static final long PLAY_EXPIRY_SAFETY_SEC = 30L;

    private final MusicCache cache;

    static String key(MusicSource source, String sid, PlaybackQualityRequest quality,
            boolean dlPrimary, boolean lxPrimary) {
        return "music:play:" + source.getValue() + ":" + sid + ":" + quality.getCacheValue()
                + (lxPrimary ? ":lx" : dlPrimary ? ":dl74520" : "");
    }

    PlayInfo get(String key) {
        PlayInfo cached = cache.get(key, PlayInfo.class);
        // TTL accounts for upstream expiry. Never probe the URL on a cache hit.
        if (cached == null || isEmpty(cached.getPlayUrl())) return null;
        PlayInfo response = copyPlayInfo(cached);
        response.setFromCache(Boolean.TRUE);
        return response;
    }

    void put(String key, PlayInfo info) {
        long ttlSeconds = PLAY_TTL_SEC;
        Integer upstreamExpiry = info == null ? null : info.getExpireSec();
        if (upstreamExpiry != null) {
            long safeTtl = upstreamExpiry.longValue() - PLAY_EXPIRY_SAFETY_SEC;
            if (safeTtl <= 0L) {
                log.debug("Skipping play URL cache because upstream expiry is too close: expireSec={}", upstreamExpiry);
                return;
            }
            ttlSeconds = Math.min(ttlSeconds, safeTtl);
        }
        // Route only response copies. Cache the absolute upstream URL so each hit gets a fresh ticket.
        PlayInfo stored = copyPlayInfo(info);
        stored.setFromCache(null);
        stored.setProxyPlayUrl(null);
        cache.put(key, stored, ttlSeconds);
    }

    static PlayInfo copyPlayInfo(PlayInfo src) {
        PlayInfo p = new PlayInfo();
        p.setId(src.getId());
        p.setSource(src.getSource());
        p.setActualSource(src.getActualSource());
        p.setActualId(src.getActualId());
        p.setLyricMatch(src.getLyricMatch());
        p.setName(src.getName());
        p.setArtist(src.getArtist());
        p.setAlbum(src.getAlbum());
        p.setCoverUrl(src.getCoverUrl());
        p.setDurationSec(src.getDurationSec());
        p.setPlayUrl(src.getPlayUrl());
        p.setProxyPlayUrl(src.getProxyPlayUrl());
        p.setRequestedQuality(src.getRequestedQuality());
        p.setActualQuality(src.getActualQuality());
        p.setFileSize(src.getFileSize());
        p.setExpireSec(src.getExpireSec());
        p.setFromCache(src.getFromCache());
        p.setDirectUrl(src.getDirectUrl());
        p.setPlayAuth(src.getPlayAuth());
        p.setLyric(src.getLyric());
        return p;
    }
}
