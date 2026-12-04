package com.alisa.user.oauth;

import com.alisa.security.AccessFailure;
import com.alisa.security.RequestIdentity;
import com.alisa.user.tenant.TenantDirectory;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

final class PersonalTokens {
    private static final String PREFIX = "alisa_pat_";
    private static final SecureRandom RANDOM = new SecureRandom();
    private final JdbcTemplate jdbc;
    private final OAuthProperties properties;
    private final boolean enabled;
    private final int maxDays;
    private TenantDirectory tenants;

    PersonalTokens(JdbcTemplate jdbc, OAuthProperties properties, boolean enabled, int maxDays) {
        if (maxDays < 1 || maxDays > 365) throw new IllegalArgumentException("PAT max-days must be between 1 and 365");
        this.jdbc = jdbc;
        this.properties = properties;
        this.enabled = enabled;
        this.maxDays = maxDays;
    }

    @Autowired(required = false)
    void tenantDirectory(TenantDirectory tenants) {
        this.tenants = tenants;
    }

    boolean enabled() { return enabled; }
    int maxDays() { return maxDays; }
    boolean tenantMode() { return tenants != null; }
    List<TenantDirectory.Tenant> tenants(String owner) {
        return tenants == null ? List.of() : tenants.list(owner).stream().filter(TenantDirectory.Tenant::enabled).toList();
    }
    Map<String, Map<String, String>> applications() { return properties.getApplications(); }
    static boolean matches(String value) { return value != null && value.startsWith(PREFIX); }

    record Entry(String id, String owner, String name, String app, String tenant, String tenantVersion,
                 Set<String> scopes, long expiresAt, boolean revoked) {
        boolean active() { return !revoked && expiresAt > Instant.now().getEpochSecond(); }
        String clientId() { return "pat:" + id; }
        RequestIdentity identity() {
            return new RequestIdentity(owner, owner, true, clientId(), app, scopes, tenant, false);
        }
    }

    String create(String owner, String name, String app, String tenant, Set<String> scopes, LocalDate date) {
        if (!enabled) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "个人令牌未启用");
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        if (name.isBlank() || name.strip().length() > 100 || !date.isAfter(today) || date.isAfter(today.plusDays(maxDays))
                || scopes.isEmpty() || !properties.getApplications().containsKey(app)
                || !properties.catalog(app).keySet().containsAll(scopes)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请检查令牌名称、权限范围和到期日期");
        }
        String scope = String.join(" ", new TreeSet<>(scopes));
        if (scope.length() > 1000) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "所选权限范围过多");
        String tenantVersion = "";
        if (tenantMode()) {
            if (tenant.isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择租户");
            tenantVersion = tenants.tokenVersion(tenant, owner);
        } else if (!tenant.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前环境未启用租户");
        }
        String id = UUID.randomUUID().toString();
        byte[] secret = new byte[32];
        RANDOM.nextBytes(secret);
        String token = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        jdbc.update("""
            insert into oauth_personal_token
                (id,token_hash,owner_id,name,application_id,tenant_id,tenant_version,scopes,expires_at,created_at)
            values (?,?,?,?,?,?,?,?,?,?)
            """, id, hash(token), owner, name.strip(), app, tenant, tenantVersion, scope,
            date.atStartOfDay(ZoneOffset.UTC).toEpochSecond(), Instant.now().getEpochSecond());
        return token;
    }

    List<Entry> list(String owner) {
        return jdbc.query("select * from oauth_personal_token where owner_id=? order by created_at desc,id",
            PersonalTokens::read, owner);
    }

    void revoke(String owner, String id) {
        jdbc.update("update oauth_personal_token set revoked_at=? where owner_id=? and id=? and revoked_at is null",
            Instant.now().getEpochSecond(), owner, id);
    }

    Entry require(String token) {
        if (!enabled || !token.matches(PREFIX + "[A-Za-z0-9_-]{43}")) throw inactive();
        var result = jdbc.query("select * from oauth_personal_token where token_hash=?", PersonalTokens::read, hash(token));
        if (result.isEmpty()) throw inactive();
        Entry entry = result.get(0);
        boolean matchesTenantMode = tenantMode() ? !entry.tenant().isBlank() : entry.tenant().isBlank();
        if (!entry.active() || !properties.getApplications().containsKey(entry.app())
                || !properties.catalog(entry.app()).keySet().containsAll(entry.scopes())
                || !matchesTenantMode) throw inactive();
        if (tenantMode()) {
            try {
                tenants.validateTokenVersion(entry.tenant(), entry.owner(), entry.tenantVersion());
            } catch (ResponseStatusException exception) {
                throw inactive();
            }
        }
        return entry;
    }

    private static AccessFailure inactive() {
        return new AccessFailure(401, "Inactive personal access token");
    }

    private static Entry read(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Entry(row.getString("id"), row.getString("owner_id"), row.getString("name"),
            row.getString("application_id"), row.getString("tenant_id"), row.getString("tenant_version"),
            Set.copyOf(Arrays.asList(row.getString("scopes").split(" "))), row.getLong("expires_at"),
            row.getObject("revoked_at") != null);
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }
}
