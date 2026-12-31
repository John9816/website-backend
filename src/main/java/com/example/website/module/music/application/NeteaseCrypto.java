package com.example.website.module.music.application;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.ProviderException;

/**
 * Request encryption for NetEase endpoints that have no plain {@code /api/*}
 * variant (similar songs, audio-fingerprint match). The existing client only
 * uses unencrypted official GETs; these two features need one of the client
 * protocols, so both publicly documented schemes are implemented and the
 * caller tries them in order:
 *
 * <ul>
 *   <li><b>eapi</b> (mobile clients): AES-128-ECB over
 *       {@code path + "-36cd479b6b5-" + json + "-36cd479b6b5-" + md5("nobody"+path+"use"+json+"md5forencrypt")},
 *       hex-uppercase, posted as form field {@code params} to
 *       {@code https://interface.music.163.com/eapi<path>}.</li>
 *   <li><b>linuxapi</b> (Linux client): AES-128-ECB over a JSON envelope
 *       {@code {"method":"POST","url":"https://music.163.com/api<path>","params":{...}}},
 *       hex-uppercase, posted as form field {@code eparams} to
 *       {@code https://music.163.com/api/linux/forward}.</li>
 * </ul>
 *
 * Keys are the well-known constants extracted from the official clients and
 * reproduced by every public NetEase API implementation. The weapi scheme
 * (double AES-CBC + RSA) is intentionally not implemented: its RSA modulus
 * could not be verified from public sources at writing time, and eapi /
 * linuxapi cover the same endpoints.
 */
final class NeteaseCrypto {

    private static final String EAPI_KEY = "e82ckenh8dichen8";
    private static final String LINUX_API_KEY = "rFgB&h#%2?^eDg:Q";
    private static final String EAPI_SEPARATOR = "-36cd479b6b5-";

    private NeteaseCrypto() {
    }

    /** eapi {@code params} form value for {@code path} (e.g. {@code /v1/discovery/simiSong}). */
    static String eapiParams(String path, String json) {
        String apiPath = "/api" + path;
        String digest = md5Hex("nobody" + apiPath + "use" + json + "md5forencrypt");
        String text = apiPath + EAPI_SEPARATOR + json + EAPI_SEPARATOR + digest;
        return hexUpper(aesEcb(text.getBytes(StandardCharsets.UTF_8), EAPI_KEY));
    }

    /** linuxapi {@code eparams} form value wrapping the same JSON payload. */
    static String linuxApiEparams(String path, String json) {
        String envelope = "{\"method\":\"POST\",\"url\":\"https://music.163.com/api" + path
                + "\",\"params\":" + json + "}";
        return hexUpper(aesEcb(envelope.getBytes(StandardCharsets.UTF_8), LINUX_API_KEY));
    }

    private static byte[] aesEcb(byte[] plain, String key) {
        try {
            Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
            cipher.init(Cipher.ENCRYPT_MODE,
                    new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "AES"));
            return cipher.doFinal(plain);
        } catch (GeneralSecurityException | ProviderException | IllegalArgumentException | IllegalStateException e) {
            throw new IllegalStateException("netease request encryption failed", e);
        }
    }

    private static String md5Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (NoSuchAlgorithmException | ProviderException e) {
            throw new IllegalStateException("md5 unavailable", e);
        }
    }

    private static String hexUpper(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02X", b));
        return sb.toString();
    }
}
