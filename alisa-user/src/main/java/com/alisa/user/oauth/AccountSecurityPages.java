package com.alisa.user.oauth;

import com.alisa.user.provider.IdentityProviderRegistry;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.qrcode.QRCodeWriter;
import jakarta.servlet.http.HttpServletRequest;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.Serializable;
import java.net.URI;
import java.security.Principal;
import java.time.Instant;
import java.util.Base64;
import javax.imageio.ImageIO;
import org.springframework.http.*;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.util.HtmlUtils;
import org.springframework.web.util.UriUtils;

import static java.nio.charset.StandardCharsets.UTF_8;

@RestController
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(prefix="alisa.oauth", name="enabled", havingValue="true")
final class AccountSecurityPages {
    private static final String SECURITY = "/oauth/account/security";
    private static final String SETUP = AccountSecurityPages.class.getName() + ".setup";
    static final String CODE = """
        <label>动态验证码<input name='code' inputmode='numeric' pattern='[0-9]{6}'
            maxlength='6' autocomplete='one-time-code' required></label>
        """;
    static final String PASSWORD = """
        <label>用户名<input name='username' autocomplete='username' required></label>
        <label>密码<input name='password' type='password' autocomplete='current-password' required></label>
        """;

    private final AccountTotp totp;
    private final IdentityProviderRegistry providers;

    AccountSecurityPages(AccountTotp totp, IdentityProviderRegistry providers) {
        this.totp = totp;
        this.providers = providers;
    }

    private record Setup(String subject, String username, byte[] secret, Instant expiresAt) implements Serializable {}

    @GetMapping(SECURITY)
    ResponseEntity<String> security(Principal user, HttpServletRequest request,
            @RequestParam(required = false) String error) throws IOException {
        String message = settingsNav(request, SECURITY)
            + (error == null ? "" : "<p role='alert'>验证失败，请检查密码或使用新的动态验证码后重试。</p>");
        String expanded = error == null ? "" : " open";
        if (totp.enabled(user.getName())) {
            return page("账号安全", message + "<section><header><h2>两步验证</h2><span class='badge active'>已启用</span></header><p>登录时，除了密码还需要输入身份验证器生成的验证码。</p><details class='management'" + expanded + "><summary>关闭两步验证</summary><p>输入密码和新的动态码确认。</p>"
                + form(request, SECURITY + "/disable", PASSWORD + CODE, "确认关闭") + "</details></section>");
        }
        if (!totp.enrollmentAvailable()) {
            return page("账号安全", message + "<section><h2>两步验证</h2><p>当前环境尚未开放绑定。</p></section>");
        }
        Setup setup = setup(request, user);
        if (setup == null) {
            return page("账号安全", message + "<section><header><h2>两步验证</h2><span class='badge'>未启用</span></header><p>为登录增加一层保护。验证密码后，用身份验证器扫描二维码。</p><details class='management'" + expanded + "><summary class='action primary'>设置两步验证</summary>"
                + form(request, SECURITY + "/start", PASSWORD, "继续绑定") + "</details></section>");
        }
        String secret = AccountTotp.base32(setup.secret());
        String label = "Alisa:" + UriUtils.encode(setup.username(), UTF_8);
        String uri = "otpauth://totp/" + label + "?secret=" + secret + "&issuer=Alisa&digits=6&period=30";
        return page("账号安全", message + "<section><h2>绑定身份验证器</h2>"
            + "<p>在 Microsoft Authenticator 中选择「添加账户 → 其他账户」，扫描二维码后输入 App 显示的验证码。</p>"
            + "<img width='240' height='240' alt='Alisa 两步验证绑定二维码' src='data:image/png;base64,"
            + qr(uri) + "'><details class='setup-key'><summary>手动输入密钥</summary><code>" + secret + "</code></details>"
            + form(request, SECURITY + "/enable", CODE, "启用两步验证") + "</section>");
    }

    @PostMapping(SECURITY + "/start")
    ResponseEntity<Void> start(Principal user, HttpServletRequest request, @RequestParam String username,
            @RequestParam String password) {
        if (!totp.enrollmentAvailable() || totp.enabled(user.getName()) || !passwordMatches(user, username, password)) {
            return redirect(request, true);
        }
        request.getSession().setAttribute(SETUP, new Setup(user.getName(), username.strip(),
            AccountTotp.newSecret(), Instant.now().plusSeconds(600)));
        return redirect(request, false);
    }

    @PostMapping(SECURITY + "/enable")
    ResponseEntity<Void> enable(Principal user, HttpServletRequest request, @RequestParam String code) {
        Setup setup = setup(request, user);
        request.getSession().removeAttribute(SETUP);
        return redirect(request, setup == null || !totp.enrollmentAvailable()
            || !totp.enable(user.getName(), setup.secret(), code));
    }

    @PostMapping(SECURITY + "/disable")
    ResponseEntity<Void> disable(Principal user, HttpServletRequest request, @RequestParam String username,
            @RequestParam String password, @RequestParam String code) {
        return redirect(request, !passwordMatches(user, username, password) || !totp.verify(user.getName(), code, true));
    }

    boolean passwordMatches(Principal user, String username, String password) {
        try {
            return user.getName().equals(AccountBrowserAuthentication.passwordSubject(providers, username, password));
        } catch (BadCredentialsException exception) {
            return false;
        }
    }

    private static Setup setup(HttpServletRequest request, Principal user) {
        var session = request.getSession(false);
        if (session == null || !(session.getAttribute(SETUP) instanceof Setup setup)
                || !user.getName().equals(setup.subject()) || !Instant.now().isBefore(setup.expiresAt())) return null;
        return setup;
    }

    private static ResponseEntity<Void> redirect(HttpServletRequest request, boolean error) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
            .location(URI.create(OAuthBrowserPaths.path(request, SECURITY) + (error ? "?error" : ""))).build();
    }

    static String path(HttpServletRequest request, String path) {
        return HtmlUtils.htmlEscape(OAuthBrowserPaths.path(request, path));
    }

    static String form(HttpServletRequest request, String action, String fields, String button) {
        var csrf = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        return "<form method='post' action='" + path(request, action) + "'><input type='hidden' name='"
            + HtmlUtils.htmlEscape(csrf.getParameterName()) + "' value='" + HtmlUtils.htmlEscape(csrf.getToken())
            + "'>" + fields + "<button>" + button + "</button></form>";
    }

    private static String qr(String uri) throws IOException {
        com.google.zxing.common.BitMatrix matrix;
        try {
            matrix = new QRCodeWriter().encode(uri, BarcodeFormat.QR_CODE, 240, 240);
        } catch (com.google.zxing.WriterException exception) {
            throw new IOException("Unable to generate enrollment QR code", exception);
        }
        var image = new BufferedImage(matrix.getWidth(), matrix.getHeight(), BufferedImage.TYPE_BYTE_BINARY);
        for (int y = 0; y < matrix.getHeight(); y++) {
            for (int x = 0; x < matrix.getWidth(); x++) {
                image.setRGB(x, y, matrix.get(x, y) ? 0xff000000 : 0xffffffff);
            }
        }
        var output = new ByteArrayOutputStream();
        ImageIO.write(image, "png", output);
        return Base64.getEncoder().encodeToString(output.toByteArray());
    }

    static String settingsNav(HttpServletRequest request, String current) {
        String home = "/admin/auth".equals(request.getContextPath()) ? "/admin/" : path(request, "/oauth/apps");
        return "<nav aria-label='账号设置'><a href='" + home + "'>返回管理台</a>"
            + settingsLink(request, current, SECURITY, "账号安全")
            + settingsLink(request, current, PersonalTokenPages.TOKENS, "个人访问令牌") + "</nav>";
    }

    private static String settingsLink(HttpServletRequest request, String current, String route, String label) {
        return "<a href='" + path(request, route) + "'" + (current.equals(route) ? " aria-current='page'" : "")
            + ">" + label + "</a>";
    }

    static ResponseEntity<String> page(String title, String content) {
        return page(HttpStatus.OK, title, content);
    }

    static ResponseEntity<String> page(HttpStatus status, String title, String content) {
        return page(status, title, content, null);
    }

    static ResponseEntity<String> page(HttpStatus status, String title, String content, String script) {
        String nonce = script == null ? null : java.util.UUID.randomUUID().toString();
        String scriptPolicy = nonce == null ? "" : "script-src 'nonce-" + nonce + "'; ";
        String scriptTag = nonce == null ? "" : "<script nonce='" + nonce + "'>" + script + "</script>";
        return ResponseEntity.status(status).contentType(new MediaType("text", "html", UTF_8)).cacheControl(CacheControl.noStore())
            .header("Content-Security-Policy", "default-src 'none'; img-src data:; style-src 'unsafe-inline'; "
                + scriptPolicy + "form-action 'self'; frame-ancestors 'none'; base-uri 'none'")
            .body("""
                <!doctype html><html lang='zh-CN'><meta charset='utf-8'>
                <meta name='viewport' content='width=device-width,initial-scale=1'>
                <title>%s</title><style>
                *{box-sizing:border-box}
                body{font:15px/1.6 system-ui,sans-serif;margin:0;padding:36px 20px;background:#f4f7fc;color:#202d44}
                main{max-width:760px;margin:auto}
                .brand{display:flex;align-items:center;gap:10px;font-size:24px;font-weight:750;margin-bottom:24px}
                .brand span{display:grid;place-items:center;width:34px;height:36px;border-radius:10px;background:#4358d8;color:white;font-size:19px}
                h1{font-size:30px;letter-spacing:-.03em;margin:0 0 18px}h2,h3{line-height:1.3;margin:0}
                h2{font-size:19px}h3{font-size:16px}p{margin:10px 0;color:#4d607a}
                nav{display:flex;flex-wrap:wrap;gap:6px;margin:0 0 20px;border-bottom:1px solid #dce4f1;padding-bottom:10px}
                a{color:#354bc4}nav a{padding:6px 10px;border-radius:8px;text-decoration:none}
                nav a[aria-current='page']{background:#e5eaff;color:#293cb1;font-weight:650}
                section{background:white;border:1px solid #dce4f1;border-radius:15px;padding:22px;margin:14px 0}
                section header{display:flex;align-items:center;justify-content:space-between;gap:12px}
                .badge{font-size:13px;background:#eff2f8;color:#465775;border-radius:999px;padding:3px 10px;white-space:nowrap}
                .badge.active{background:#e2f5ed;color:#17634c}
                label{display:block;margin:13px 0;font-weight:550}
                input,select,button{font:inherit;border-radius:8px}
                input:not([type='checkbox']):not([type='hidden']),select{display:block;width:min(100%%,25rem);margin-top:5px;padding:8px 10px;border:1px solid #aab8cc;background:white;color:inherit}
                input[type='checkbox']{margin-right:.55em;accent-color:#4358d8}
                button{border:1px solid transparent;background:#4358d8;color:white;font-weight:650;padding:8px 14px;cursor:pointer}
                button:hover{background:#3348c4}
                form[action$='/disable'] button,form[action$='/revoke'] button{background:white;color:#9c273e;border-color:#dca8b2}
                form[action$='/disable'] button:hover,form[action$='/revoke'] button:hover{background:#fff0f3}
                fieldset{margin:16px 0;padding:0 14px;border:1px solid #dce4f1;border-radius:10px}
                legend{font-weight:650;padding:0 5px}summary{cursor:pointer;font-weight:650}
                img{display:block;max-width:100%%;height:auto;border:1px solid #dce4f1;border-radius:12px;margin:14px 0}
                code{overflow-wrap:anywhere;color:#2e438d;background:#eef2fb;border-radius:5px;padding:2px 5px}
                input#personal-token{width:100%%;padding:12px;font-family:monospace}
                #copy-status{padding-left:12px;color:#17634c}
                .page-heading{display:flex;align-items:flex-start;justify-content:space-between;gap:16px}
                .page-heading p{margin:5px 0 0}
                .action{display:inline-block;padding:8px 13px;border-radius:8px;text-decoration:none}
                .primary{background:#4358d8;color:white;font-weight:650;white-space:nowrap}
                .management{margin-top:16px}.management summary:not(.primary){font-size:14px;color:#354bc4}
                .management form{margin-top:12px}
                form[action$='/disable'] button,form[action$='/revoke'] button{background:#a5273b}
                .empty{text-align:center;padding:36px 16px;color:#4d607a}
                .scopes{display:flex;flex-wrap:wrap;gap:6px}
                fieldset{border:0;border-top:1px solid #dce4f1;padding:12px 0;margin:16px 0 0;min-width:0}
                legend{padding-right:9px}small{font-weight:400;color:#4d607a}
                .field-grid{display:grid;grid-template-columns:1fr 1fr;gap:14px}
                .scope-option{display:flex;align-items:flex-start;border:1px solid #dce4f1;padding:10px 12px;border-radius:8px;gap:5px;margin:6px 0}
                .scope-option input{margin-top:.38em}
                @media(max-width:530px){.field-grid{grid-template-columns:1fr;gap:0}.page-heading{flex-wrap:wrap}}
                .setup-key{margin:10px 0}.setup-key code{display:inline-block;margin-top:8px}
                [role='alert']{padding:10px 14px;border-radius:8px;color:#942e44;background:#ffedf0}
                :focus-visible{outline:3px solid #5267e8;outline-offset:3px}
                @media(max-width:480px){body{padding:22px 14px}section{padding:16px}}
                </style><main>%s<h1>%s</h1>%s</main>%s</html>
                """.formatted(title, OAuthAccountPage.BRAND, title, content, scriptTag));
    }
}
