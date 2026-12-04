package com.alisa.user.oauth;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.security.Principal;
import java.time.*;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.util.HtmlUtils;

import static com.alisa.user.oauth.AccountSecurityPages.*;

@RestController
@ConditionalOnProperty(prefix = "alisa.oauth", name = "enabled", havingValue = "true")
final class PersonalTokenPages {
    static final String TOKENS = "/oauth/account/tokens";
    private final PersonalTokens tokens;
    private final AccountTotp totp;
    private final AccountSecurityPages security;

    PersonalTokenPages(PersonalTokens tokens, AccountTotp totp, AccountSecurityPages security) {
        this.tokens = tokens;
        this.totp = totp;
        this.security = security;
    }

    @GetMapping(TOKENS)
    ResponseEntity<String> list(Principal user, HttpServletRequest request, @RequestParam(required = false) String error) {
        var html = new StringBuilder(settingsNav(request, TOKENS));
        if (error != null) html.append("<p role='alert'>身份验证失败，请检查密码和动态验证码。</p>");
        if (tokens.enabled()) {
            html.append("<p>每枚令牌用于一个应用，只能访问已选择且当前账号有权访问的功能。</p>");
            var tenants = tokens.tenants(user.getName());
            if (tokens.tenantMode() && tenants.isEmpty()) {
                html.append("<p>加入一个启用的租户后即可创建令牌。</p>");
            }
            if (tokens.applications().isEmpty()) html.append("<p>当前环境没有可授权的应用。</p>");
            var selection = new StringBuilder();
            if (tokens.tenantMode() && !tenants.isEmpty()) {
                selection.append("<label>租户<select name='tenant' required>");
                for (var tenant : tenants) {
                    selection.append("<option value='").append(escape(tenant.id())).append("'>")
                        .append(escape(tenant.name())).append("</option>");
                }
                selection.append("</select></label>");
            }
            if (!tokens.tenantMode() || !tenants.isEmpty()) {
                LocalDate today = LocalDate.now(ZoneOffset.UTC);
                String code = totp.enabled(user.getName()) ? CODE : "";
                tokens.applications().forEach((app, scopes) -> {
                    html.append("<details class='token-create'><summary>为 ").append(escape(app)).append(" 创建令牌</summary>");
                    var fields = new StringBuilder("<input type='hidden' name='app' value='").append(escape(app))
                        .append("'><label>令牌名称<input name='name' maxlength='100' required></label>")
                        .append("<label>到期日期（UTC 00:00）<input type='date' name='expiresOn' required min='")
                        .append(today.plusDays(1)).append("' max='").append(today.plusDays(tokens.maxDays()))
                        .append("' value='").append(today.plusDays(Math.min(30, tokens.maxDays()))).append("'></label>")
                        .append(selection).append("<fieldset><legend>权限范围</legend>");
                    scopes.forEach((scope, label) -> fields.append("<label><input type='checkbox' name='scopes' value='")
                        .append(escape(scope)).append("'>").append(escape(label)).append(" <code>")
                        .append(escape(scope)).append("</code></label>"));
                    html.append(form(request, TOKENS, fields.append("</fieldset>").append(PASSWORD).append(code).toString(),
                        "生成令牌")).append("</details>");
                });
            }
        } else {
            html.append("<p>当前环境已停用个人访问令牌。</p>");
        }

        html.append("<h2>已创建的令牌</h2>");
        var entries = tokens.list(user.getName());
        if (entries.isEmpty()) html.append("<p>暂无个人访问令牌。</p>");
        for (var entry : entries) {
            String status = entry.revoked() ? "已撤销" : entry.active() ? "有效期内" : "已过期";
            html.append("<section><header><h3>").append(escape(entry.name())).append("</h3><span class='badge")
                .append(entry.active() ? " active" : "").append("'>").append(status).append("</span></header><p>")
                .append(escape(entry.app())).append(entry.tenant().isBlank() ? "" : " · " + escape(entry.tenant()))
                .append("</p><p>到期时间 ").append(Instant.ofEpochSecond(entry.expiresAt()))
                .append("</p><code>").append(escape(String.join(" ", entry.scopes()))).append("</code>");
            if (!entry.revoked()) {
                html.append(form(request, TOKENS + "/" + entry.id() + "/revoke", "", "撤销"));
            }
            html.append("</section>");
        }
        return page("个人访问令牌", html.toString());
    }

    @PostMapping(TOKENS)
    ResponseEntity<String> create(Principal user, HttpServletRequest request, @RequestParam String app,
            @RequestParam String name, @RequestParam(defaultValue = "") String tenant,
            @RequestParam(required = false) Set<String> scopes,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate expiresOn,
            @RequestParam String username, @RequestParam String password, @RequestParam(required = false) String code) {
        if (!security.passwordMatches(user, username, password)
                || (totp.enabled(user.getName()) && !totp.verifyLogin(user.getName(), code))) {
            return redirect(request, "?error");
        }
        final String token;
        try {
            token = tokens.create(user.getName(), name, app, tenant, scopes == null ? Set.of() : scopes, expiresOn);
        } catch (org.springframework.web.server.ResponseStatusException exception) {
            if (exception.getStatusCode().value() != 400) throw exception;
            return page(HttpStatus.BAD_REQUEST, "无法创建个人访问令牌", "<p>" + escape(exception.getReason())
                + "</p><p><a href='" + path(request, TOKENS) + "'>返回令牌设置</a></p>");
        }
        return page("个人访问令牌已生成", "<section><p>请现在复制令牌。离开此页后无法再次查看明文。</p><code id='personal-token'>"
            + escape(token) + "</code><p><a href='" + path(request, TOKENS) + "'>返回令牌列表</a></p></section>");
    }

    @PostMapping(TOKENS + "/{id}/revoke")
    ResponseEntity<String> revoke(Principal user, HttpServletRequest request, @PathVariable String id) {
        tokens.revoke(user.getName(), id);
        return redirect(request, "");
    }

    private static ResponseEntity<String> redirect(HttpServletRequest request, String suffix) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
            .location(URI.create(OAuthBrowserPaths.path(request, TOKENS) + suffix)).build();
    }

    private static String escape(String value) {
        return HtmlUtils.htmlEscape(value);
    }
}
