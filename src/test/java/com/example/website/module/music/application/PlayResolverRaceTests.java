package com.example.website.module.music.application;

import com.example.website.module.music.api.dto.MusicQuality;
import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlayInfo;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.example.website.module.music.application.PlayResolverConfig.PlayResolver;
import com.example.website.module.settings.application.SysConfigService;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PlayResolverRaceTests {
    private final SysConfigService settings = mock(SysConfigService.class);
    private final PlayResolverConfig config = new PlayResolverConfig(settings);
    private final LxScriptClient lx = mock(LxScriptClient.class);
    private final QqMusicClient qq = mock(QqMusicClient.class);
    private final NeteaseMusicClient netease = mock(NeteaseMusicClient.class);
    private final TuneFreeV1PlayClient v1 = mock(TuneFreeV1PlayClient.class);
    private final PlayMetadataEnricher enricher = new PlayMetadataEnricher(qq, netease, null, null, Runnable::run);
    private final PlayResolverAttempts attempts = new PlayResolverAttempts(null, config, enricher, qq, null, null, v1);
    private final PlaybackCache cache = new PlaybackCache(new MusicCache());
    private final PlaybackQualityRequest quality = PlaybackQualityRequest.parse(MusicSource.QQ, null);

    private PlayResolverRace race(Executor executor) {
        return new PlayResolverRace(cache, attempts, config, enricher, executor, 600L, null, lx);
    }

    @Test
    void primarySwitchIsLiveAndExcludesNeteaseAndQishui() {
        PlayResolverRace race = race(Runnable::run);
        when(lx.isPrimary()).thenReturn(true, false);
        assertFalse(race.useLxPrimary(MusicSource.NETEASE));
        assertFalse(race.useLxPrimary(MusicSource.QISHUI));
        assertTrue(race.useLxPrimary(MusicSource.QQ));
        assertFalse(race.useLxPrimary(MusicSource.QQ));
    }

    @Test
    void earlyScriptSuccessSkipsBuiltIns() {
        assertEquals("script", resolve(Runnable::run).getPlayUrl());
        verifyNoInteractions(v1);
    }

    @Test
    void afterHeadStartBuiltInSuccessTakesPrecedence() {
        PlayInfo builtIn = new PlayInfo();
        builtIn.setPlayUrl("built-in");
        when(v1.play(MusicSource.QQ, "1", MusicQuality.K320)).thenReturn(builtIn);
        assertSame(builtIn, resolve(new DeferredScriptExecutor()));
        assertEquals("built-in", cache.get("key").getPlayUrl());
    }

    @Test
    void afterHeadStartBuiltInFailureRecoversScriptResult() {
        assertEquals("script", resolve(new DeferredScriptExecutor()).getPlayUrl());
        verify(v1).play(MusicSource.QQ, "1", MusicQuality.K320);
        assertEquals("script", cache.get("key").getPlayUrl());
    }

    private PlayInfo resolve(Executor executor) {
        when(settings.getValue(MusicPlaybackService.CFG_PLAY_RESOLVER_ORDER)).thenReturn(Optional.of("primary"));
        when(lx.isEnabled()).thenReturn(true);
        when(lx.primaryTimeoutMs()).thenReturn(9000L);
        PlayInfo script = new PlayInfo();
        script.setPlayUrl("script");
        when(lx.resolve(MusicSource.QQ, "1", MusicQuality.K320, null, 4000L, true)).thenReturn(script);
        try (MusicRequestBudget.Scope ignored = MusicRequestBudget.start(10, TimeUnit.SECONDS)) {
            return race(executor).resolve(MusicSource.QQ, quality, "1", "key", false, true);
        }
    }

    // Complete LX only when the hedge submits its first built-in resolver.
    private static final class DeferredScriptExecutor implements Executor {
        private Runnable script;

        @Override
        public void execute(Runnable task) {
            if (script == null) {
                script = task;
            } else {
                script.run();
                task.run();
            }
        }
    }

    @Test
    void crossSourceAttemptPreservesRequestedAndMatchedRecordingIds() {
        SongSearchItem original = song("1");
        when(qq.fetchSongInfo("1")).thenReturn(original);
        when(netease.search(PlayMetadataEnricher.buildFallbackKeyword(original), 1, 3))
                .thenReturn(Collections.singletonList(song("2")));
        PlayInfo alt = new PlayInfo();
        alt.setPlayUrl("alternate");
        when(v1.play(MusicSource.NETEASE, "2", MusicQuality.K320)).thenReturn(alt);
        try (MusicRequestBudget.Scope ignored = MusicRequestBudget.start(5, TimeUnit.SECONDS)) {
            PlayMetadataEnricher.SongMetaLookup lookup = enricher.lookup(MusicSource.QQ, "1");
            lookup.start(MusicRequestBudget.deadlineNanos());
            PlayInfo result = attempts.attempt(PlayResolver.CROSS_SOURCE, MusicSource.QQ, quality, "1", lookup);
            assertEquals(MusicSource.QQ, result.getSource());
            assertEquals("1", result.getId());
            assertEquals(MusicSource.NETEASE, result.getActualSource());
            assertEquals("2", result.getActualId());
        }
    }

    private SongSearchItem song(String id) {
        SongSearchItem song = new SongSearchItem();
        song.setId(id);
        song.setName("Song");
        song.setArtist("Artist");
        return song;
    }
}
