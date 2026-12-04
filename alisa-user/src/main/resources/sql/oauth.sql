-- Spring Authorization Server 1.0.4 schemas (Apache-2.0); execute manually before enabling OAuth.
CREATE TABLE oauth2_registered_client (
    id varchar(100) NOT NULL,
    client_id varchar(100) NOT NULL,
    client_id_issued_at timestamp DEFAULT CURRENT_TIMESTAMP NOT NULL,
    client_secret varchar(200) DEFAULT NULL,
    client_secret_expires_at timestamp DEFAULT NULL,
    client_name varchar(200) NOT NULL,
    client_authentication_methods varchar(1000) NOT NULL,
    authorization_grant_types varchar(1000) NOT NULL,
    redirect_uris varchar(1000) DEFAULT NULL,
    scopes varchar(1000) NOT NULL,
    client_settings varchar(2000) NOT NULL,
    token_settings varchar(2000) NOT NULL,
    PRIMARY KEY (id)
);

/*
IMPORTANT:
    If using PostgreSQL, update ALL columns defined with 'blob' to 'text',
    as PostgreSQL does not support the 'blob' data type.
*/
CREATE TABLE oauth2_authorization (
    id varchar(100) NOT NULL,
    registered_client_id varchar(100) NOT NULL,
    principal_name varchar(200) NOT NULL,
    authorization_grant_type varchar(100) NOT NULL,
    authorized_scopes varchar(1000) DEFAULT NULL,
    attributes blob DEFAULT NULL,
    state varchar(500) DEFAULT NULL,
    authorization_code_value blob DEFAULT NULL,
    authorization_code_issued_at timestamp DEFAULT NULL,
    authorization_code_expires_at timestamp DEFAULT NULL,
    authorization_code_metadata blob DEFAULT NULL,
    access_token_value blob DEFAULT NULL,
    access_token_issued_at timestamp DEFAULT NULL,
    access_token_expires_at timestamp DEFAULT NULL,
    access_token_metadata blob DEFAULT NULL,
    access_token_type varchar(100) DEFAULT NULL,
    access_token_scopes varchar(1000) DEFAULT NULL,
    oidc_id_token_value blob DEFAULT NULL,
    oidc_id_token_issued_at timestamp DEFAULT NULL,
    oidc_id_token_expires_at timestamp DEFAULT NULL,
    oidc_id_token_metadata blob DEFAULT NULL,
    refresh_token_value blob DEFAULT NULL,
    refresh_token_issued_at timestamp DEFAULT NULL,
    refresh_token_expires_at timestamp DEFAULT NULL,
    refresh_token_metadata blob DEFAULT NULL,
    PRIMARY KEY (id)
);

CREATE TABLE oauth2_authorization_consent (
    registered_client_id varchar(100) NOT NULL,
    principal_name varchar(200) NOT NULL,
    authorities varchar(1000) NOT NULL,
    PRIMARY KEY (registered_client_id, principal_name)
);


CREATE TABLE alisa_oauth_application (
 client_id varchar(100) NOT NULL PRIMARY KEY,
 owner_id varchar(100) NOT NULL,
 application_id varchar(100) NOT NULL,
 kind varchar(20) NOT NULL,
 enabled boolean NOT NULL DEFAULT true
);


CREATE TABLE alisa_oauth_refresh_history (
    token_hash varchar(64) PRIMARY KEY,
    authorization_id varchar(100) NOT NULL,
    registered_client_id varchar(100) NOT NULL,
    expires_at timestamp NOT NULL
);
CREATE INDEX idx_oauth_refresh_history_expiry ON alisa_oauth_refresh_history(expires_at);

CREATE TABLE IF NOT EXISTS oauth_account_totp (
    user_id VARCHAR(100) PRIMARY KEY,
    encrypted_secret VARBINARY(64) NOT NULL,
    last_step BIGINT NOT NULL,
    attempt_step BIGINT NOT NULL DEFAULT 0,
    attempts INTEGER NOT NULL DEFAULT 0
);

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
