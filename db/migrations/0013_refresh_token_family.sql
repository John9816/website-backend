-- Apply once before upgrading the API. Existing sessions are adopted lazily.
ALTER TABLE auth_refresh_tokens ADD COLUMN family_id BIGINT NULL;
