package com.alisa.user.oauth;

import com.alisa.identity.AuthenticationRejectedException;
import com.alisa.identity.IdentityCredentials;
import com.alisa.user.provider.IdentityProviderRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.Serializable;
import java.time.Instant;
import java.util.Map;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.web.authentication.WebAuthenticationDetails;

final class AccountBrowserAuthentication implements AuthenticationProvider {
    private static final String PENDING = AccountBrowserAuthentication.class.getName() + ".pending";
    private final IdentityProviderRegistry providers;
    private final AccountTotp totp;
    private final com.alisa.user.service.AccessTokenService tokens;

    AccountBrowserAuthentication(IdentityProviderRegistry providers, AccountTotp totp, com.alisa.user.service.AccessTokenService tokens) {
        this.providers = providers;
        this.totp = totp;
        this.tokens = tokens;
    }

    record Pending(String subject, Instant expiresAt) implements Serializable {
        boolean valid() {
            return Instant.now().isBefore(expiresAt);
        }
    }

    record LoginDetails(WebAuthenticationDetails web, boolean secondStep, Pending pending, String code) {
        @Override
        public String toString() {
            return web.toString();
        }
    }

    private static final class SecondStepRequired extends AuthenticationException {
        private final String subject;

        SecondStepRequired(String subject) {
            super("Two-step verification required");
            this.subject = subject;
        }
    }

    static Pending pending(HttpServletRequest request) {
        var session = request.getSession(false);
        return session == null ? null : (Pending) session.getAttribute(PENDING);
    }

    static LoginDetails details(HttpServletRequest request) {
        Pending pending = pending(request);
        var session = request.getSession(false);
        if (session != null) session.removeAttribute(PENDING);
        return new LoginDetails(new WebAuthenticationDetails(request),
            "totp".equals(request.getParameter("step")), pending, request.getParameter("code"));
    }

    static void failure(HttpServletRequest request, HttpServletResponse response, AuthenticationException exception)
            throws IOException {
        if (exception instanceof SecondStepRequired required) {
            request.getSession().setAttribute(PENDING, new Pending(required.subject, Instant.now().plusSeconds(300)));
            request.changeSessionId();
            response.sendRedirect(OAuthBrowserPaths.path(request, "/login?step=totp"));
        } else {
            response.sendRedirect(OAuthBrowserPaths.path(request, "/login?error"));
        }
    }

    @Override
    public boolean supports(Class<?> type) {
        return UsernamePasswordAuthenticationToken.class.isAssignableFrom(type);
    }

    @Override
    public Authentication authenticate(Authentication input) {
        if (!(input.getDetails() instanceof LoginDetails details)) throw invalid();
        String subject;
        if (details.secondStep()) {
            Pending pending = details.pending();
            if (pending == null || !pending.valid() || !totp.verifyLogin(pending.subject(), details.code())) {
                throw invalid();
            }
            subject = pending.subject();
        } else {
            subject = passwordSubject(providers, input.getName(), input.getCredentials().toString());
            if (totp.enabled(subject)) throw new SecondStepRequired(subject);
        }
        var principal = User.withUsername(subject).password("").authorities("USER", tokens.browserVersionAuthority(subject)).build();
        var authentication = UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
        authentication.setDetails(details.web());
        return authentication;
    }

    static String passwordSubject(IdentityProviderRegistry providers, String username, String password) {
        try {
            return providers.authenticate("local", new IdentityCredentials("password",
                Map.of("username", username, "password", password))).subject();
        } catch (AuthenticationRejectedException | org.springframework.web.server.ResponseStatusException exception) {
            throw invalid();
        }
    }

    private static BadCredentialsException invalid() {
        return new BadCredentialsException("Invalid credentials");
    }
}
