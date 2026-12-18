package com.example.website.module.music.api.dto;

import lombok.Data;

import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Positive;
import javax.validation.constraints.Size;

/**
 * Request body for {@code POST /api/v1/music/recognize} (听歌识曲).
 *
 * <p>The client records a short clip, downsamples it to 8000 Hz mono PCM and
 * computes a NetEase audio fingerprint locally (the afp/wy_fingerprint
 * algorithm TuneFreeNext and the NetEase clients use); this backend only
 * proxies the fingerprint to NetEase's match endpoint and normalises the
 * result. Raw audio is never uploaded.
 *
 * <pre>
 * {
 *   "audioFP":  "&lt;base64-encoded fingerprint&gt;",   // required
 *   "duration": 5,                                  // required, seconds of audio the fingerprint covers
 *   "sessionId": "optional-client-session-id"       // optional, generated server-side when absent
 * }
 * </pre>
 */
@Data
public class RecognizeRequest {

    /** Base64 audio fingerprint produced client-side from 8000 Hz mono PCM. */
    @NotBlank
    @Size(max = 2_000_000)
    private String audioFP;

    /** Length in seconds of the sampled audio the fingerprint was computed from. */
    @NotNull
    @Positive
    private Integer duration;

    /** Optional client session id forwarded to NetEase; generated when absent. */
    @Size(max = 128)
    private String sessionId;
}
