package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

import java.io.InterruptedIOException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QishuiPlaybackClientTests {
    private final TuneFreeV1AuthService auth = mock(TuneFreeV1AuthService.class);
    private final ObjectMapper mapper = new ObjectMapper();

    private QishuiPlaybackClient client(Interceptor interceptor) {
        return new QishuiPlaybackClient(auth,
                new OkHttpClient.Builder().addInterceptor(interceptor).build(), mapper);
    }

    @Test
    void rejectedTokenRetriesOnceWithOriginalQualityAndFirstNonemptyAuthField() {
        when(auth.getToken()).thenReturn("old", "fresh");
        AtomicInteger attempts = new AtomicInteger();
        QishuiPlaybackClient client = client(chain -> {
            assertEquals("/v1/parse", chain.request().url().encodedPath());
            assertEquals(mapper.readTree("{\"source\":\"qs\",\"trackId\":\"01\",\"quality\":\"flac24bit\"}"),
                    mapper.readTree(QishuiClientTests.body(chain.request())));
            if (attempts.incrementAndGet() == 1) {
                assertEquals("Bearer old", chain.request().header("Authorization"));
                return QishuiClientTests.response(chain, "").newBuilder().code(401).build();
            }
            assertEquals("Bearer fresh", chain.request().header("Authorization"));
            return QishuiClientTests.response(chain, "{\"success\":true,\"data\":{"
                    + "\"playUrl\":\"https://audio.test/file\",\"encryption\":{"
                    + "\"spadeA\":\"\",\"spade_a\":\"first\",\"playAuth\":\"second\"}}}");
        });
        QishuiPlaybackClient.ParseResult result = client.parseWithRetry("01", "flac24bit");
        assertEquals("https://audio.test/file", result.playUrl);
        assertEquals("first", result.playAuth);
        assertEquals(2, attempts.get());
        verify(auth, times(2)).invalidate(); // Both the HTTP rejection and retry handler invalidate.
    }

    @Test
    void secondRejectionStopsAfterOneRetry() {
        QishuiPlaybackClient client = client(chain ->
                QishuiClientTests.response(chain, "").newBuilder().code(403).build());
        assertEquals(MusicErrorCode.MISSING_UPSTREAM_TOKEN, assertThrows(MusicBusinessException.class,
                () -> client.parseWithRetry("1", "320k")).getErrorCode());
        verify(auth, times(2)).getToken();
    }

    @Test
    void invalidPayloadsAndNonAuthErrorsFailWithoutRefresh() {
        assertFailure(422, "", "HTTP 422");
        assertFailure(200, "{\"success\":false,\"error\":{\"code\":\"DENIED\"}}", "DENIED");
        assertFailure(200, "{\"success\":true,\"data\":{\"playUrl\":\"https://audio.test/\"}}", "missing");
        assertFailure(200, "{\"success\":true,\"data\":{\"playUrl\":\"file:///invalid\","
                + "\"encryption\":{\"play_auth\":\"value\"}}}", "invalid play URL");
        verify(auth, never()).invalidate();
    }

    private void assertFailure(int status, String body, String message) {
        AtomicInteger attempts = new AtomicInteger();
        QishuiPlaybackClient client = client(chain -> {
            attempts.incrementAndGet();
            return QishuiClientTests.response(chain, body).newBuilder().code(status).build();
        });
        MusicBusinessException error = assertThrows(MusicBusinessException.class,
                () -> client.parseWithRetry("1", "320k"));
        assertEquals(MusicErrorCode.UPSTREAM_PLAY_FAILED, error.getErrorCode());
        assertTrue(error.getMessage().contains(message));
        assertEquals(1, attempts.get());
    }

    @Test
    void timeoutIsReportedWithoutRelogin() {
        QishuiPlaybackClient client = client(chain -> { throw new InterruptedIOException(); });
        assertEquals(MusicErrorCode.UPSTREAM_TIMEOUT, assertThrows(MusicBusinessException.class,
                () -> client.parseWithRetry("1", "320k")).getErrorCode());
        verify(auth).getToken();
        verify(auth, never()).invalidate();
    }
}
