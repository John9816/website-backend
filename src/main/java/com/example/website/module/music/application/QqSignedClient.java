package com.example.website.module.music.application;

import com.example.website.config.OkHttpConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Official QQ Music "zzc sign + ag-1 (AES-128-GCM)" signed/encrypted request channel.
 *
 * <p>Required for account-mutating writes to the special "我喜欢" folder (dirId 201):
 * AddSonglist / DelSonglist. Plaintext musicu.fcg requests to dirId 201 are rejected with
 * business code 80105 regardless of parameters. This channel mirrors the MIT-licensed
 * jixunmoe/qmweb-sign implementation (commit 15305a3) and the verified simple-music client:</p>
 *
 * <ul>
 *   <li>sign and encrypt the SAME JSON payload;</li>
 *   <li>zzc signature = "zzc" + sha1-hex chars[23,14,6,36,16,7,19] + base64(scramble xor sha1 bytes,
 *       stripped of \\ / + =) + sha1-hex chars[16,1,32,12,19,27,8,5], all lowercased;</li>
 *   <li>ag-1 request = base64( IV(12 random bytes) || AES-128-GCM(payload) ), Content-Type text/plain,
 *       Accept application/octet-stream;</li>
 *   <li>endpoint u6.y.qq.com/cgi-bin/musics.fcg?_=ts&encoding=ag-1&sign=... ;</li>
 *   <li>response = XOR each byte with responseKey[i % 21], then UTF-8 decode (lenient) and JSON parse.</li>
 * </ul>
 *
 * <p>No redirect (Cookie must not leak), no retry, no plaintext fallback — a signed write is
 * always sent at most once so an ambiguous timeout never causes a duplicate mutation.</p>
 */
@Component
public class QqSignedClient {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(QqSignedClient.class);
    private static final String ENDPOINT = "https://u6.y.qq.com/cgi-bin/musics.fcg";
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
    private static final MediaType TEXT = MediaType.get("text/plain; charset=utf-8");

    private static final byte[] REQUEST_KEY = new byte[] {
            (byte)189,48,95,16,(byte)208,(byte)255,116,(byte)182,(byte)239,84,(byte)218,(byte)184,53,(byte)181,(byte)225,(byte)207
    };
    private static final int[] RESPONSE_KEY = new int[] {
            122,63,140,29,94,155,47,10,108,77,126,139,31,58,92,157,14,43,111,74,129
    };
    private static final int[] SCRAMBLE = new int[] {
            89,39,179,150,218,82,58,252,177,52,186,123,120,64,242,133,143,161,121,179
    };
    private static final int[] PART1 = new int[] {23,14,6,36,16,7,19};
    private static final int[] PART2 = new int[] {16,1,32,12,19,27,8,5};
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final ObjectMapper mapper;
    private final SecureRandom random = new SecureRandom();
    private final OkHttpClient http;

    public QqSignedClient(ObjectMapper mapper,
                          @Qualifier(OkHttpConfig.CLIENT_MUSIC) OkHttpClient musicHttpClient) {
        this.mapper = mapper;
        this.http = musicHttpClient.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
    }

    /** zzc signature over the exact plaintext JSON payload. */
    static String zzcSign(String payload) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-1").digest(payload.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(40);
        for (byte b : digest) hex.append(String.format("%02X", b & 0xff));
        String h = hex.toString();
        StringBuilder sb = new StringBuilder();
        sb.append("zzc");
        for (int i : PART1) sb.append(h.charAt(i));
        byte[] middle = new byte[SCRAMBLE.length];
        for (int i = 0; i < SCRAMBLE.length; i++) {
            int v = Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
            middle[i] = (byte) (SCRAMBLE[i] ^ v);
        }
        String b64 = Base64.getEncoder().encodeToString(middle).replaceAll("[\\\\/+=]", "");
        sb.append(b64);
        for (int i : PART2) sb.append(h.charAt(i));
        return sb.toString().toLowerCase(java.util.Locale.ROOT);
    }

    /** ag-1 request body = base64( IV || AES-128-GCM(plaintext) ). */
    static String ag1Encrypt(String payload) throws Exception {
        byte[] iv = new byte[IV_BYTES];
        randomIv(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(REQUEST_KEY, "AES"), new GCMParameterSpec(TAG_BITS, iv));
        byte[] ct = cipher.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return Base64.getEncoder().encodeToString(out);
    }

    private static void randomIv(byte[] iv) {
        // static helper uses a local SecureRandom so ag1Encrypt can remain static
        new SecureRandom().nextBytes(iv);
    }

    /** XOR-decode an ag-1 response into lenient UTF-8 text. */
    static String ag1Decode(byte[] data) {
        byte[] out = new byte[data.length];
        for (int i = 0; i < data.length; i++) out[i] = (byte) (data[i] ^ RESPONSE_KEY[i % RESPONSE_KEY.length]);
        return new String(out, StandardCharsets.UTF_8); // lenient: invalid UTF-8 -> replacement char
    }

    /**
     * Send a signed+encrypted write. {@code payload} is the full JSON object (comm + envelope).
     * Returns the parsed response root JsonNode. Never retries or falls back.
     */
    public JsonNode post(String cookie, Map<String, Object> payload) {
        String body;
        try {
            body = mapper.writeValueAsString(payload);
        } catch (IOException e) {
            throw new IllegalStateException("serialize signed request", e);
        }
        String url = ENDPOINT + "?_=" + System.currentTimeMillis()
                + "&encoding=ag-1&sign=" + signQuiet(body);
        String encrypted = encryptQuiet(body);
        Request req = new Request.Builder().url(url)
                .header("User-Agent", UA)
                .header("Referer", "https://y.qq.com/")
                .header("Cookie", cookie == null ? "" : cookie)
                .header("Content-Type", "text/plain")
                .header("Accept", "application/octet-stream")
                .post(RequestBody.create(encrypted, TEXT))
                .build();
        try (Response resp = http.newCall(req).execute()) {
            if (resp.body() == null) throw new IllegalStateException("empty signed response");
            byte[] raw = resp.body().bytes();
            String text = ag1Decode(raw);
            try {
                return mapper.readTree(text);
            } catch (IOException e) {
                log.warn("QQ signed response not JSON (first 200 chars): {}",
                        text.length() > 200 ? text.substring(0, 200) : text);
                throw new IllegalStateException("signed response not JSON", e);
            }
        } catch (IOException e) {
            throw new IllegalStateException("signed request failed: " + e.getMessage(), e);
        }
    }

    private static String signQuiet(String body) {
        try {
            return zzcSign(body);
        } catch (Exception e) {
            // Keep checked and runtime failures under the same client error.
            throw new IllegalStateException("zzc sign failed", e);
        }
    }

    private static String encryptQuiet(String body) {
        try {
            return ag1Encrypt(body);
        } catch (Exception e) {
            // Keep checked and runtime failures under the same client error.
            throw new IllegalStateException("ag-1 encrypt failed", e);
        }
    }

    /** Build the exact comm block used by the verified simple-music client. */
    public static Map<String, Object> comm(String uin, String musicKey) {
        int gtk = hash33(musicKey == null ? "" : musicKey);
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("uin", uin);
        c.put("format", "json");
        c.put("authst", musicKey);
        c.put("ct", 24);
        c.put("cv", 4747474);
        c.put("platform", "yqq.json");
        c.put("g_tk", gtk);
        c.put("g_tk_new_20200303", gtk);
        c.put("inCharset", "utf-8");
        c.put("outCharset", "utf-8");
        c.put("notice", 0);
        c.put("needNewCode", 1);
        return c;
    }

    private static int hash33(String value) {
        int h = 5381;
        for (int i = 0; i < value.length(); i++) {
            h = (int) ((h + ((h << 5) & 0xffffffffL)) & 0xffffffffL);
            h = (int) ((h + value.charAt(i)) & 0xffffffffL);
        }
        return h & 0x7fffffff;
    }
}
