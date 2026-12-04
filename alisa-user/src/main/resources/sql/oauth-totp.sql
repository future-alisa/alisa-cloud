CREATE TABLE IF NOT EXISTS oauth_account_totp (
    user_id VARCHAR(100) PRIMARY KEY,
    encrypted_secret VARBINARY(64) NOT NULL,
    last_step BIGINT NOT NULL,
    attempt_step BIGINT NOT NULL DEFAULT 0,
    attempts INTEGER NOT NULL DEFAULT 0
);
