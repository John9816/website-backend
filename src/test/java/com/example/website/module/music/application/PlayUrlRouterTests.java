package com.example.website.module.music.application;

import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlayInfo;
import com.example.website.module.settings.application.SysConfigService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PlayUrlRouterTests {
    private final LxStreamTicket tickets = mock(LxStreamTicket.class);
    private final PlayUrlRouter router = new PlayUrlRouter(tickets);

    @Test
    void keepsCdnUrlAndEncodesTheEntireProxyFallback() {
        String url = "https://wx.music.tc.qq.com/song.m4a?vkey=a+b&part=1";
        PlayInfo info = track(url);

        assertSame(info, router.attachProxyPlayUrl(info));
        assertEquals(url, info.getPlayUrl());
        assertEquals("/_media?url=https%3A%2F%2Fwx.music.tc.qq.com%2Fsong.m4a%3Fvkey%3Da%2Bb%26part%3D1",
                info.getProxyPlayUrl());
        verifyNoInteractions(tickets);
    }

    @Test
    void mediaProxyAllowlistIncludesHostsOutsideProbeScope() {
        PlayInfo info = track("https://audio.gtimg.cn/song");
        router.attachProxyPlayUrl(info);
        assertEquals("https://audio.gtimg.cn/song", info.getPlayUrl());
        assertEquals("/_media?url=https%3A%2F%2Faudio.gtimg.cn%2Fsong", info.getProxyPlayUrl());
        verifyNoInteractions(tickets);
    }

    @Test
    void issuesTicketForPublicIp() {
        assertTicketRoute("https://1.2.3.4/decrypt?token=abc");
    }

    @Test
    void issuesTicketForDomainOutsideAllowlist() {
        assertTicketRoute("https://music.126.net.example.org/song");
    }

    private void assertTicketRoute(String url) {
        PlayInfo info = track(url);
        info.setProxyPlayUrl("/_media?url=stale");
        when(tickets.issue(url)).thenReturn("signed");

        router.attachProxyPlayUrl(info);

        assertEquals("/api/public/music/lx/stream?ticket=signed", info.getPlayUrl());
        assertNull(info.getProxyPlayUrl());
        verify(tickets).issue(url);
    }

    @Test
    void leavesPrivateAndLocalUrlsUntouchedWithoutRelayingThem() {
        for (String host : new String[]{"10.0.0.1", "172.16.0.1", "192.168.1.1", "127.0.0.1",
                "169.254.169.254", "100.64.0.1", "localhost", "[::1]", "audio.internal"}) {
            String url = "http://" + host + "/song";
            PlayInfo info = router.attachProxyPlayUrl(track(url));
            assertEquals(url, info.getPlayUrl());
            assertNull(info.getProxyPlayUrl());
        }
        verifyNoInteractions(tickets);
    }

    @Test
    void leavesActualQishuiSourceAndRelativeStreamsUntouched() {
        String url = "https://audio.example.org/song";
        PlayInfo info = track(url);
        info.setActualSource(MusicSource.QISHUI);
        router.attachProxyPlayUrl(info);
        assertEquals(url, info.getPlayUrl());
        assertNull(info.getProxyPlayUrl());
        String stream = "/api/public/music/lx/stream?ticket=existing";
        assertEquals(stream, router.attachProxyPlayUrl(track(stream)).getPlayUrl());
        verifyNoInteractions(tickets);
    }

    @Test
    void eachCacheHitGetsItsOwnTicketWithoutRewritingTheCachedUrl() {
        MusicCache cache = new MusicCache();
        String key = "music:play:qq:song:flac";
        String url = "https://audio.example.org/song";
        PlayInfo cached = track(url);
        cached.setName("Title");
        cached.setArtist("Artist");
        cached.setCoverUrl("cover");
        cache.put(key, cached, 60L);
        when(tickets.issue(url)).thenReturn("first", "second");
        MusicPlaybackService service = new MusicPlaybackService(cache, mock(SysConfigService.class),
                mock(QqMusicClient.class), mock(ChkszNeteaseMusicClient.class), mock(QqTextFallbackClient.class),
                Runnable::run, mock(MusicMetrics.class), mock(QishuiMusicClient.class), mock(QishuiParseClient.class),
                router, mock(PlayMetadataEnricher.class));

        PlayInfo first = service.play("qq", "song", "flac");
        PlayInfo second = service.play("qq", "song", "flac");

        assertEquals(Boolean.TRUE, first.getFromCache());
        assertEquals(Boolean.TRUE, second.getFromCache());
        assertEquals("/api/public/music/lx/stream?ticket=first", first.getPlayUrl());
        assertEquals("/api/public/music/lx/stream?ticket=second", second.getPlayUrl());
        verify(tickets, times(2)).issue(url);
        assertEquals(url, cache.get(key, PlayInfo.class).getPlayUrl());
        assertNull(cached.getProxyPlayUrl());
        assertNull(cached.getFromCache());
    }

    private PlayInfo track(String url) {
        PlayInfo info = new PlayInfo();
        info.setSource(MusicSource.QQ);
        info.setId("song");
        info.setPlayUrl(url);
        return info;
    }
}
