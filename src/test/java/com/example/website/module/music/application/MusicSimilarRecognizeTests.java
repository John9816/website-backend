package com.example.website.module.music.application;

import com.example.website.module.music.api.dto.RecognizeResultView;
import com.example.website.module.music.api.dto.SongSearchItem;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MusicSimilarRecognizeTests {

    private static Response json(okhttp3.Interceptor.Chain chain, String body) {
        return new Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(ResponseBody.create(body, MediaType.get("application/json")))
                .build();
    }

    private static String bodyOf(okhttp3.Request request) throws java.io.IOException {
        okio.Buffer buffer = new okio.Buffer();
        request.body().writeTo(buffer);
        return buffer.readUtf8();
    }

    @Test
    void qqSimilarResolvesMidToNumericIdAndFlattensGroups() {
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            String body = bodyOf(chain.request());
            if (body.contains("get_song_detail_yqq")) {
                return json(chain, "{\"code\":0,\"req_1\":{\"code\":0,\"data\":{\"track_info\":"
                        + "{\"id\":97773,\"mid\":\"seedMid\",\"title\":\"Seed\"}}}}");
            }
            assertTrue(body.contains("GetSimilarSongs"));
            assertTrue(body.contains("97773"));
            return json(chain, "{\"code\":0,\"req_1\":{\"code\":0,\"data\":{\"song\":["
                    + "{\"title_template\":\"x\",\"song\":["
                    + "{\"mid\":\"seedMid\",\"title\":\"Seed\",\"singer\":[{\"mid\":\"a1\",\"name\":\"A\"}],\"interval\":200},"
                    + "{\"mid\":\"m2\",\"title\":\"Two\",\"singer\":[{\"mid\":\"a2\",\"name\":\"B\"}],"
                    + "\"album\":{\"mid\":\"al2\",\"name\":\"Album2\"},\"interval\":180,"
                    + "\"file\":{\"size_320mp3\":1,\"size_flac\":1}}]},"
                    + "{\"title_template\":\"y\",\"song\":["
                    + "{\"mid\":\"m2\",\"title\":\"Two again\",\"singer\":[{\"mid\":\"a2\",\"name\":\"B\"}]},"
                    + "{\"mid\":\"m3\",\"title\":\"Three\",\"singer\":[{\"mid\":\"a3\",\"name\":\"C\"}]}]}"
                    + "]}}}");
        }).build();

        List<SongSearchItem> songs = new QqMusicClient(client, new ObjectMapper())
                .fetchSimilarSongs("seedMid", 20);
        assertEquals(2, songs.size());
        assertEquals("m2", songs.get(0).getId());
        assertEquals("Two", songs.get(0).getName());
        assertEquals("B", songs.get(0).getArtist());
        assertTrue(songs.get(0).getAvailableQualities().contains("flac"));
        assertEquals("m3", songs.get(1).getId());
    }

    @Test
    void qqSimilarReturnsEmptyOnUpstreamFailure() {
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            throw new java.io.IOException("down");
        }).build();
        assertTrue(new QqMusicClient(client, new ObjectMapper())
                .fetchSimilarSongs("12345", 20).isEmpty());
    }

    @Test
    void neteaseSimilarParsesSongsAndDropsSeed() {
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            assertEquals("interface.music.163.com", chain.request().url().host());
            assertTrue(bodyOf(chain.request()).startsWith("params="));
            return json(chain, "{\"code\":200,\"songs\":["
                    + "{\"id\":111,\"name\":\"Seed\",\"artists\":[{\"id\":1,\"name\":\"A\"}],"
                    + "\"album\":{\"id\":9,\"name\":\"Al\",\"picUrl\":\"https://x/y.jpg\"},\"duration\":200000},"
                    + "{\"id\":222,\"name\":\"Similar\",\"artists\":[{\"id\":2,\"name\":\"B\"}],"
                    + "\"album\":{\"id\":10,\"name\":\"Al2\",\"picUrl\":\"https://x/z.jpg\"},\"duration\":180000}"
                    + "]}");
        }).build();

        List<SongSearchItem> songs = new NeteaseMusicClient(client, new ObjectMapper())
                .fetchSimilarSongs("111", 20);
        assertEquals(1, songs.size());
        assertEquals("222", songs.get(0).getId());
        assertEquals("Similar", songs.get(0).getName());
        assertEquals(180, songs.get(0).getDurationSec());
    }

    @Test
    void recognizeParsesMatchedSongAndStartTime() {
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            assertTrue(chain.request().url().encodedPath().contains("/eapi/music/audio/match"));
            return json(chain, "{\"code\":200,\"result\":{\"type\":1,\"startTime\":42000,\"song\":"
                    + "{\"id\":333,\"name\":\"Matched\",\"ar\":[{\"id\":3,\"name\":\"C\"}],"
                    + "\"al\":{\"id\":11,\"name\":\"Al3\",\"picUrl\":\"https://x/m.jpg\"},\"dt\":210000}}}");
        }).build();

        RecognizeResultView view = new NeteaseMusicClient(client, new ObjectMapper())
                .recognize("ZmFrZS1mcA==", 5, null);
        assertTrue(view.isMatched());
        assertEquals("333", view.getSong().getId());
        assertEquals("Matched", view.getSong().getName());
        assertEquals(42000L, view.getStartTimeMs());
    }

    @Test
    void recognizeReturnsUnmatchedWhenNoSong() {
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain ->
                json(chain, "{\"code\":200,\"result\":{\"type\":0}}")).build();
        RecognizeResultView view = new NeteaseMusicClient(client, new ObjectMapper())
                .recognize("ZmFrZS1mcA==", 5, "s1");
        assertFalse(view.isMatched());
    }

    @Test
    void cryptoProducesUppercaseHexAndIsDeterministic() {
        String eapi = NeteaseCrypto.eapiParams("/v1/discovery/simiSong", "{\"songid\":\"111\"}");
        assertEquals(eapi, NeteaseCrypto.eapiParams("/v1/discovery/simiSong", "{\"songid\":\"111\"}"));
        assertTrue(eapi.matches("[0-9A-F]+"));
        assertEquals(0, eapi.length() % 32);
        String linux = NeteaseCrypto.linuxApiEparams("/music/audio/match", "{\"audioFP\":\"x\"}");
        assertTrue(linux.matches("[0-9A-F]+"));
        assertEquals(0, linux.length() % 32);
    }
}
