package com.example.website.module.music.api.dto;

import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

/** Client-facing QQ account view. Deliberately separate from the encrypted credential model. */
@Getter
@Setter
public class QqAccountView {
    private boolean bound;
    private String status;
    private String sessionId;
    /** Base64 PNG of the QR code, for display. */
    private String qrcode;
    /** Optional QR image URL. */
    private String qrcodeUrl;
    private Instant expiresAt;
    private Instant sessionExpiresAt;
    private String nickname;
    private String avatarUrl;
    private Integer pollIntervalSeconds;
}
