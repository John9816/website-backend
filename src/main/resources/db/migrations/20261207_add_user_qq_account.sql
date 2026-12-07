-- Per-user QQ Music account credentials (AES-GCM encrypted at rest).
-- Mirrors user_qishui_account; used for QQ Music QR login + personalized daily recommendations.
CREATE TABLE IF NOT EXISTS user_qq_account (
    user_id                BIGINT      NOT NULL,
    encrypted_credential   LONGTEXT    NOT NULL,
    binding_id             VARCHAR(36) NOT NULL,
    version                BIGINT      NOT NULL DEFAULT 0,
    created_at             DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at             DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id),
    CONSTRAINT fk_user_qq_account_user FOREIGN KEY (user_id)
        REFERENCES users (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Encrypted per-user QQ Music account credentials';
