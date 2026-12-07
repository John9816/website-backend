package com.example.website.module.music.application;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * QQ Music login credential obtained from a QR login. Serialized to JSON then AES-GCM
 * encrypted by {@link QqCredentialStore}. Never exposed to clients in raw form.
 *
 * Field names mirror the reverse-engineered QQ Music login response (musicu QQLogin / Login).
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class QqCredential {
    /** Account id used by current signed-in reads; mirrors str_musicid when upstream returns it. */
    private String musicid;
    /** Encrypted UIN (str_musicid / encryptUin), used by QQ Music web account endpoints. */
    private String strMusicid;
    /** Numeric UIN (musicid / uin), used by GetPlaylistByUin. */
    private String numericUin;
    /** Playback/session key (musickey). Sent upstream as authst / qm_keyst. */
    private String musickey;
    /** Optional refresh token returned by login. */
    private String refreshToken;
    /** Optional refresh key returned by login. */
    private String refreshKey;
    /** Optional openid returned by WeChat/QQ connect login. */
    private String openid;
    /** Optional access token returned by connect login. */
    private String accessToken;
    /** Device guid returned by login, used in comm for signed-in reads. */
    private String guid;
    /** loginType: 1 = WeChat, 2 = QQ connect. */
    private Integer loginType;
    /** Nickname returned by login, for display only. */
    private String nickname;
    /** Avatar URL returned by login, for display only. */
    private String avatarUrl;
    /** When this credential was obtained. */
    private Instant obtainedAt;
    /** When it expires, if upstream reports one; null = unknown. */
    private Instant expiresAt;

    public static QqCredential empty() {
        return new QqCredential();
    }
}
