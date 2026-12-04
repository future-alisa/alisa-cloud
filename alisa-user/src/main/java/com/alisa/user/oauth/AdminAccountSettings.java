package com.alisa.user.oauth;

import com.alisa.user.mapper.UserMapper;
import com.alisa.user.provider.IdentityProviderRegistry;
import com.alisa.user.service.AccessTokenService;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriUtils;

import static java.nio.charset.StandardCharsets.UTF_8;

@RestController
@RequestMapping("/api/v1/user/account-settings")
@ConditionalOnProperty(prefix = "alisa.oauth", name = "enabled", havingValue = "true")
final class AdminAccountSettings {
    private final AccessTokenService sessions;
    private final AccountTotp totp;
    private final PersonalTokens tokens;
    private final UserMapper users;
    private final IdentityProviderRegistry providers;

    AdminAccountSettings(AccessTokenService sessions, AccountTotp totp, PersonalTokens tokens,
            UserMapper users, IdentityProviderRegistry providers) {
        this.sessions = sessions;
        this.totp = totp;
        this.tokens = tokens;
        this.users = users;
        this.providers = providers;
    }

    record Settings(boolean twoFactorEnabled, boolean enrollmentAvailable, boolean tokensEnabled,
        boolean tenantMode, int maxDays, LocalDate today, Map<String, Map<String, String>> applications,
        List<TenantOption> tenants, List<TokenRow> tokens) {}
    record TenantOption(String id, String name) {}
    record TokenRow(String id, String name, String application, String tenant, Set<String> scopes,
        Instant expiresAt, boolean active, boolean revoked) {}
    record Verify(String password, String code, String ticket) {}
    record Enrollment(String ticket, String qr, String secret) {}
    record CreateToken(String name, String application, String tenant, Set<String> scopes,
        LocalDate expiresOn, String password, String code) {}

    @GetMapping
    public ResponseEntity<Settings> settings(@RequestHeader(value = "Authorization", required = false) String authorization) {
        String owner = owner(authorization);
        var tenants = tokens.tenants(owner).stream().map(t -> new TenantOption(t.id(), t.name())).toList();
        var entries = tokens.list(owner).stream().map(t -> new TokenRow(t.id(), t.name(), t.app(), t.tenant(),
            t.scopes(), Instant.ofEpochSecond(t.expiresAt()), t.active(), t.revoked())).toList();
        return secret(new Settings(totp.enabled(owner), totp.enrollmentAvailable(), tokens.enabled(),
            tokens.tenantMode(), tokens.maxDays(), LocalDate.now(ZoneOffset.UTC), tokens.applications(), tenants, entries));
    }

    @PostMapping("/totp/start")
    public ResponseEntity<Enrollment> start(@RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody Verify input) throws IOException {
        String owner = owner(authorization);
        if (!totp.enrollmentAvailable() || totp.enabled(owner)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前无法绑定身份验证器");
        }
        String username = password(owner, input.password());
        byte[] secret = AccountTotp.newSecret();
        String key = AccountTotp.base32(secret);
        String uri = "otpauth://totp/Alisa:" + UriUtils.encode(username, UTF_8)
            + "?secret=" + key + "&issuer=Alisa&digits=6&period=30";
        return secret(new Enrollment(totp.enrollmentTicket(owner, sessions.accountVersion(owner), secret),
            AccountSecurityPages.qr(uri), key));
    }

    @PostMapping("/totp/enable")
    public ResponseEntity<Void> enable(@RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody Verify input) {
        String owner = owner(authorization);
        if (!totp.confirmEnrollment(owner, sessions.accountVersion(owner), input.ticket(), input.code())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "动态验证码无效，或绑定已过期");
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/totp/disable")
    public ResponseEntity<Void> disable(@RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody Verify input) {
        String owner = owner(authorization);
        password(owner, input.password());
        if (!totp.verify(owner, input.code(), true)) throw invalidCredentials();
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/tokens")
    public ResponseEntity<Map<String, String>> create(@RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody CreateToken input) {
        String owner = owner(authorization);
        if (input.name() == null || input.application() == null || input.expiresOn() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请填写令牌名称、应用和到期日期");
        }
        password(owner, input.password());
        if (totp.enabled(owner) && !totp.verifyLogin(owner, input.code())) throw invalidCredentials();
        return secret(Map.of("token", tokens.create(owner, input.name(), input.application(),
            input.tenant() == null ? "" : input.tenant(), input.scopes() == null ? Set.of() : input.scopes(), input.expiresOn())));
    }

    @DeleteMapping("/tokens/{id}")
    public ResponseEntity<Void> revoke(@RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String id) {
        tokens.revoke(owner(authorization), id);
        return ResponseEntity.noContent().build();
    }

    private String owner(String authorization) {
        String id = sessions.requireFirstPartyUserId(authorization);
        if (!sessions.identity(authorization).tenantId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请使用 Alisa 账号会话");
        }
        return id;
    }

    private String password(String id, String password) {
        var account = users.findUserByID(id);
        if (account == null || password == null) throw invalidCredentials();
        try {
            if (id.equals(AccountBrowserAuthentication.passwordSubject(providers, account.getUsername(), password))) {
                return account.getUsername();
            }
        } catch (BadCredentialsException ignored) {
            // Return the same message for all failed password checks.
        }
        throw invalidCredentials();
    }

    private static ResponseStatusException invalidCredentials() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "密码或动态验证码有误");
    }

    private static <T> ResponseEntity<T> secret(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> rejected(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode()).cacheControl(CacheControl.noStore())
            .body(Map.of("message", exception.getReason() == null ? "请求被拒绝" : exception.getReason()));
    }
}
