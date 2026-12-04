CREATE TABLE IF NOT EXISTS oauth_personal_token (
    id VARCHAR(36) PRIMARY KEY,
    token_hash CHAR(64) NOT NULL UNIQUE,
    owner_id VARCHAR(100) NOT NULL,
    name VARCHAR(100) NOT NULL,
    application_id VARCHAR(100) NOT NULL,
    tenant_id VARCHAR(100) NOT NULL,
    tenant_version VARCHAR(100) NOT NULL,
    scopes VARCHAR(1000) NOT NULL,
    expires_at BIGINT NOT NULL,
    created_at BIGINT NOT NULL,
    revoked_at BIGINT,
    INDEX oauth_personal_token_owner (owner_id)
);
