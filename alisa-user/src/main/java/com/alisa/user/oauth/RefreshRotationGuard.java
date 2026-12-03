package com.alisa.user.oauth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2RefreshTokenAuthenticationToken;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

final class RefreshRotationGuard implements AuthenticationProvider {
    private final AuthenticationProvider delegate;
    private final OAuth2AuthorizationService authorizations;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    RefreshRotationGuard(AuthenticationProvider delegate, OAuth2AuthorizationService authorizations, JdbcTemplate jdbc) {
        this.delegate = delegate;
        this.authorizations = authorizations;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Override
    public Authentication authenticate(Authentication authentication) {
        var request = (OAuth2RefreshTokenAuthenticationToken) authentication;
        if (!(request.getPrincipal() instanceof OAuth2ClientAuthenticationToken client) || !client.isAuthenticated()) {
            return delegate.authenticate(authentication);
        }
        var result = transaction.execute(status -> rotate(request, client.getRegisteredClient().getId()));
        // Commit the revocation before returning the protocol error.
        if (result == null) throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_GRANT);
        return result;
    }

    private Authentication rotate(OAuth2RefreshTokenAuthenticationToken request, String clientId) {
        String presented = request.getRefreshToken();
        var authorization = authorizations.findByToken(presented, OAuth2TokenType.REFRESH_TOKEN);
        if (authorization != null && clientId.equals(authorization.getRegisteredClientId())) {
            // A concurrent rotation or grant revocation must finish before we re-read the token.
            jdbc.queryForList("select id from oauth2_authorization where id=? for update", String.class, authorization.getId());
            authorization = authorizations.findByToken(presented, OAuth2TokenType.REFRESH_TOKEN);
        }
        String hash = hash(presented);
        var reused = jdbc.queryForList("""
            select authorization_id from alisa_oauth_refresh_history
            where token_hash=? and registered_client_id=? and expires_at>?
            """, String.class, hash, clientId, Timestamp.from(Instant.now()));
        if (!reused.isEmpty()) {
            jdbc.update("delete from oauth2_authorization where id=? and registered_client_id=?", reused.get(0), clientId);
            return null;
        }

        var response = delegate.authenticate(request);
        if (authorization != null && authorization.getRefreshToken() != null) {
            var latest = authorizations.findById(authorization.getId());
            var expiry = authorization.getRefreshToken().getToken().getExpiresAt();
            if (latest != null && latest.getRefreshToken() != null && expiry != null
                    && !presented.equals(latest.getRefreshToken().getToken().getTokenValue())) {
                jdbc.update("delete from alisa_oauth_refresh_history where expires_at<=?", Timestamp.from(Instant.now()));
                jdbc.update("insert into alisa_oauth_refresh_history values (?,?,?,?)",
                    hash, authorization.getId(), clientId, Timestamp.from(expiry));
            }
        }
        return response;
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public boolean supports(Class<?> authentication) {
        return delegate.supports(authentication);
    }
}
