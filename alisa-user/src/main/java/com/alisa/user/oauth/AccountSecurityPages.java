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
        String message = "<nav><a href='" + path(request, PersonalTokenPages.TOKENS) + "'>个人访问令牌</a></nav>"
            + (error == null ? "" : "<p role='alert'>验证失败，请检查密码或使用新的动态验证码后重试。</p>");
        if (totp.enabled(user.getName())) {
            return page("账号安全", message + "<h2>两步验证已启用</h2><p>关闭时需要验证密码和动态验证码。请等待身份验证器生成新的验证码再使用。</p>"
                + form(request, SECURITY + "/disable", PASSWORD + CODE, "关闭两步验证"));
        }
        if (!totp.enrollmentAvailable()) {
            return page("账号安全", message + "<h2>两步验证</h2><p>当前环境尚未开放绑定。</p>");
        }
        Setup setup = setup(request, user);
        if (setup == null) {
            return page("账号安全", message + "<h2>两步验证</h2><p>验证密码后即可绑定身份验证器。</p>"
                + form(request, SECURITY + "/start", PASSWORD, "开始绑定"));
        }
        String secret = AccountTotp.base32(setup.secret());
        String label = "Alisa:" + UriUtils.encode(setup.username(), UTF_8);
        String uri = "otpauth://totp/" + label + "?secret=" + secret + "&issuer=Alisa&digits=6&period=30";
        return page("账号安全", message + "<h2>绑定身份验证器</h2>"
            + "<p>打开 Microsoft Authenticator，添加「其他账户」，扫描下方二维码。</p>"
            + "<img width='240' height='240' alt='Alisa 两步验证绑定二维码' src='data:image/png;base64,"
            + qr(uri) + "'><p>也可手动输入密钥 <code>" + secret + "</code></p>"
            + form(request, SECURITY + "/enable", CODE, "启用两步验证"));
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

    static ResponseEntity<String> page(String title, String content) {
        return page(HttpStatus.OK, title, content);
    }

    static ResponseEntity<String> page(HttpStatus status, String title, String content) {
        return ResponseEntity.status(status).contentType(new MediaType("text", "html", UTF_8)).cacheControl(CacheControl.noStore())
            .header("Content-Security-Policy", "default-src 'none'; img-src data:; style-src 'unsafe-inline'; "
                + "form-action 'self'; frame-ancestors 'none'; base-uri 'none'")
            .body("""
                <!doctype html><html lang='zh-CN'><meta charset='utf-8'>
                <meta name='viewport' content='width=device-width,initial-scale=1'>
                <title>%s</title><style>
                body{font:16px system-ui;max-width:42rem;margin:3rem auto;padding:0 1rem;color:#243346}
                label{display:block;margin:1rem 0}input{display:block;margin-top:.25rem;max-width:95%%}
                input[type='checkbox']{display:inline;margin:0 .5rem 0 0}input,button{font:inherit;padding:.5rem}code{overflow-wrap:anywhere}
                </style><main><h1>%s</h1>%s</main></html>
                """.formatted(title, title, content));
    }
}
