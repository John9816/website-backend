CREATE TABLE IF NOT EXISTS music_listen_event (
    user_id BIGINT NOT NULL,
    event_id CHAR(36) NOT NULL,
    source VARCHAR(64) NOT NULL,
    song_id VARCHAR(255) NOT NULL,
    track_name VARCHAR(512) NOT NULL,
    artist VARCHAR(512) NOT NULL,
    played_seconds INT NOT NULL,
    started TINYINT NOT NULL,
    played_at DATETIME NOT NULL,
    PRIMARY KEY (user_id, event_id),
    KEY idx_listen_event_time (user_id, played_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
