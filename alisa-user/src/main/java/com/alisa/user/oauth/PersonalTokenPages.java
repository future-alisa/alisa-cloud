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
    private static final String COPY_TOKEN = """
        const token = document.querySelector('#personal-token');
        const status = document.querySelector('#copy-status');
        document.querySelector('#copy-token').addEventListener('click', async () => {
          try {
            await navigator.clipboard.writeText(token.value);
            status.textContent = '已复制';
          } catch {
            token.focus();
            token.select();
            status.textContent = '已选中，请手动复制';
          }
        });
        """;
    private final PersonalTokens tokens;
    private final AccountTotp totp;
    private final AccountSecurityPages security;

    PersonalTokenPages(PersonalTokens tokens, AccountTotp totp, AccountSecurityPages security) {
        this.tokens = tokens;
        this.totp = totp;
        this.security = security;
    }

    @GetMapping(TOKENS)
    ResponseEntity<String> list(Principal user, HttpServletRequest request,
            @RequestParam(name = "new", required = false) String create,
            @RequestParam(required = false) String app) {
        var tenants = tokens.tenants(user.getName());
        boolean canCreate = tokens.enabled() && !tokens.applications().isEmpty()
            && (!tokens.tenantMode() || !tenants.isEmpty());
        String nav = settingsNav(request, TOKENS);
        if (create != null && canCreate) {
            if (app == null && tokens.applications().size() == 1) {
                app = tokens.applications().keySet().iterator().next();
            }
            if (app != null && tokens.applications().containsKey(app)) {
                return creationForm(user, request, app, "", "", "", Set.of(), null, null);
            }
            var options = new StringBuilder();
            tokens.applications().keySet().forEach(id -> options.append("<option>").append(escape(id)).append("</option>"));
            return page("创建个人访问令牌", nav + "<section><h2>选择应用</h2><form method='get' action='"
                + path(request, TOKENS) + "'><input type='hidden' name='new' value='1'>"
                + "<label>应用<select name='app' required><option value=''>请选择应用</option>"
                + options + "</select></label><button>继续</button></form></section>");
        }

        var html = new StringBuilder(nav).append("<header class='page-heading'><div><h2>我的令牌</h2>"
            + "<p>用个人令牌从命令行或脚本访问 Alisa API。</p></div>");
        if (canCreate) html.append("<a class='action primary' href='")
            .append(path(request, TOKENS)).append("?new=1'>创建令牌</a>");
        html.append("</header>");
        if (!canCreate) {
            String message = !tokens.enabled() ? "当前环境已停用个人访问令牌。"
                : tokens.applications().isEmpty() ? "当前环境没有可授权的应用。" : "加入一个启用的租户后即可创建令牌。";
            html.append("<p>").append(message).append("</p>");
        }

        var entries = tokens.list(user.getName());
        if (entries.isEmpty()) html.append("<section class='empty'><h3>暂无个人访问令牌</h3></section>");
        for (var entry : entries) {
            boolean active = entry.active();
            String status = entry.revoked() ? "已撤销" : active ? "有效期内" : "已过期";
            Instant expires = Instant.ofEpochSecond(entry.expiresAt());
            html.append("<section class='token-row'><header><h3>").append(escape(entry.name())).append("</h3><span class='badge")
                .append(active ? " active" : "").append("'>").append(status).append("</span></header><p>")
                .append(escape(entry.app())).append(entry.tenant().isBlank() ? "" : " · 租户 " + escape(entry.tenant()))
                .append(" · 到期 <time datetime='").append(expires).append("'>")
                .append(expires.atOffset(ZoneOffset.UTC).toLocalDate()).append(" 00:00 UTC</time></p><div class='scopes'>");
            entry.scopes().stream().sorted().forEach(scope -> html.append("<code>").append(escape(scope)).append("</code>"));
            html.append("</div>");
            if (!entry.revoked()) {
                html.append("<details class='management'><summary>撤销令牌</summary>"
                    + "<p>撤销后，使用此令牌的请求将立即失效。</p>")
                    .append(form(request, TOKENS + "/" + entry.id() + "/revoke", "", "确认撤销"))
                    .append("</details>");
            }
            html.append("</section>");
        }
        return page("个人访问令牌", html.toString());
    }

    private ResponseEntity<String> creationForm(Principal user, HttpServletRequest request, String app,
            String name, String tenant, String username, Set<String> selectedScopes, LocalDate expiresOn, String error) {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        LocalDate date = expiresOn == null ? today.plusDays(Math.min(90, tokens.maxDays())) : expiresOn;
        var fields = new StringBuilder("<input type='hidden' name='app' value='").append(escape(app))
            .append("'><fieldset><legend>基本信息</legend><div class='field-grid'>")
            .append("<label>令牌名称<input name='name' maxlength='100' required placeholder='例如：本地 CLI' value='")
            .append(escape(name)).append("'></label>")
            .append("<label>到期日期 <small>UTC 00:00</small><input type='date' name='expiresOn' required min='")
            .append(today.plusDays(1)).append("' max='").append(today.plusDays(tokens.maxDays()))
            .append("' value='").append(date).append("'></label></div>");
        if (tokens.tenantMode()) {
            fields.append("<label>租户<select name='tenant' required><option value=''>请选择租户</option>");
            for (var option : tokens.tenants(user.getName())) {
                fields.append("<option value='").append(escape(option.id())).append("'")
                    .append(option.id().equals(tenant) ? " selected" : "").append(">")
                    .append(escape(option.name())).append("</option>");
            }
            fields.append("</select></label>");
        }
        fields.append("</fieldset><fieldset><legend>权限范围</legend><div class='scope-options'>");
        tokens.applications().get(app).forEach((scope, label) -> fields.append("<label class='scope-option'>"
            + "<input type='checkbox' name='scopes' value='").append(escape(scope)).append("'")
            .append(selectedScopes.contains(scope) ? " checked" : "").append("><span>").append(escape(label))
            .append("<br><code>").append(escape(scope)).append("</code></span></label>"));
        fields.append("</div></fieldset><fieldset><legend>验证身份</legend>")
            .append(PASSWORD.replace("name='username'", "name='username' value='" + escape(username) + "'"));
        if (totp.enabled(user.getName())) fields.append(CODE);
        fields.append("</fieldset>");
        String alert = error == null ? "" : "<p role='alert'>" + escape(error) + "</p>";
        return page(error == null ? HttpStatus.OK : HttpStatus.BAD_REQUEST, "创建个人访问令牌",
            settingsNav(request, TOKENS) + "<section><header><h2>" + escape(app) + "</h2><a href='"
                + path(request, TOKENS) + "?new=1'>选择应用</a></header>" + alert
                + form(request, TOKENS, fields.toString(), "生成令牌") + "</section>");
    }

    @PostMapping(TOKENS)
    ResponseEntity<String> create(Principal user, HttpServletRequest request, @RequestParam String app,
            @RequestParam String name, @RequestParam(defaultValue = "") String tenant,
            @RequestParam(required = false) Set<String> scopes,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate expiresOn,
            @RequestParam String username, @RequestParam String password, @RequestParam(required = false) String code) {
        Set<String> selected = scopes == null ? Set.of() : scopes;
        if (!tokens.enabled() || !tokens.applications().containsKey(app)) {
            return ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create(OAuthBrowserPaths.path(request, TOKENS))).build();
        }
        if (!security.passwordMatches(user, username, password)
                || (totp.enabled(user.getName()) && !totp.verifyLogin(user.getName(), code))) {
            return creationForm(user, request, app, name, tenant, username, selected, expiresOn, "验证失败，请检查密码或使用新的动态验证码。");
        }
        final String token;
        try {
            token = tokens.create(user.getName(), name, app, tenant, selected, expiresOn);
        } catch (org.springframework.web.server.ResponseStatusException exception) {
            if (exception.getStatusCode().value() != 400) throw exception;
            return creationForm(user, request, app, name, tenant, username, selected, expiresOn, exception.getReason());
        }
        return page(HttpStatus.OK, "个人访问令牌已生成", "<section><p>请现在复制令牌。离开此页后无法再次查看明文。</p>"
            + "<label>令牌<input readonly id='personal-token' value='" + escape(token) + "'></label>"
            + "<button type='button' id='copy-token'>复制令牌</button><span role='status' id='copy-status'></span><p><a href='" + path(request, TOKENS) + "'>返回令牌列表</a></p></section>", COPY_TOKEN);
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
