package dev.ledgerline.api.auth;

import dev.ledgerline.api.auth.UserAccount.MerchantAccount;
import dev.ledgerline.api.versioning.ApiVersion;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The dashboard session (FR-1.22): sign in, sign out, and who am I.
 *
 * <p>Login verifies the Argon2id password hash and stores a {@link MerchantPrincipal} in the HTTP
 * session through the same {@link SecurityContextRepository} the filter chain uses, so subsequent
 * requests are authenticated by the session cookie alone. The session id never appears in a URL,
 * the cookie is {@code HttpOnly}, {@code SameSite=Lax} and {@code Secure} outside development, and
 * the CSRF token (cookie {@code ll_csrf}, header {@code X-CSRF-Token}) is required on mutating
 * session requests by {@link SecurityConfig}.
 *
 * <p>An unknown email still runs a password comparison against a dummy hash, so the response time
 * does not reveal whether the account exists; both failures are the same
 * {@code 401 invalid_credentials}.
 */
@RestController
public class AuthController {

    private final AccountDirectory directory;
    private final PasswordEncoder passwords;
    private final SecurityContextRepository sessions;
    private final CurrentMerchant currentMerchant;
    private final boolean demoMode;
    private final String dummyHash;

    public AuthController(AccountDirectory directory, PasswordEncoder passwords, SecurityContextRepository sessions,
            CurrentMerchant currentMerchant, @Value("${ledgerline.sim.enabled:false}") boolean demoMode) {
        this.directory = directory;
        this.passwords = passwords;
        this.sessions = sessions;
        this.currentMerchant = currentMerchant;
        this.demoMode = demoMode;
        this.dummyHash = passwords.encode("dummy-password-never-matches");
    }

    /** {@code POST /auth/login}; 200 with the session, or 401 {@code invalid_credentials}. */
    @PostMapping("/auth/login")
    public SessionResponse login(@Valid @RequestBody LoginRequest request, CsrfToken csrfToken,
            HttpServletRequest http, HttpServletResponse response) {
        UserAccount user = directory.findByEmail(request.email()).orElse(null);
        String hash = user == null ? dummyHash : user.passwordHash();
        boolean matches = passwords.matches(request.password(), hash);
        if (user == null || !matches) {
            throw new InvalidCredentialsException();
        }

        MerchantPrincipal principal = new MerchantPrincipal(user.merchantId(), ApiVersion.DEFAULT, user.id());
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(principal, null,
                List.of(new SimpleGrantedAuthority(Authorities.SESSION))));
        SecurityContextHolder.setContext(context);
        // a new session id on privilege change: a pre-login session id must not become authenticated
        http.getSession(true);
        http.changeSessionId();
        sessions.saveContext(context, http, response);

        // reading the token materializes the deferred one, which writes the ll_csrf cookie (K26)
        response.setHeader("X-CSRF-Token", csrfToken.getToken());
        return session(user, csrfToken.getToken());
    }

    /** {@code POST /auth/logout}; 204 and the session is gone. */
    @PostMapping("/auth/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(HttpServletRequest http) {
        HttpSession session = http.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
    }

    /**
     * {@code GET /auth/me}; the session the cookie represents.
     *
     * <p>Also delivers the CSRF token: reading it materializes the deferred token, which makes
     * {@link SecurityConfig}'s {@code CookieCsrfTokenRepository} write the {@code ll_csrf} cookie,
     * and the same value is returned in the {@code X-CSRF-Token} response header for clients that
     * prefer headers to cookies.
     */
    @GetMapping("/auth/me")
    public SessionResponse me(CsrfToken csrfToken, HttpServletResponse response) {
        String token = csrfToken.getToken();
        response.setHeader("X-CSRF-Token", token);
        String userId = currentMerchant.userId()
                .orElseThrow(() -> new AuthenticationCredentialsNotFoundException("this request has no dashboard user"));
        return session(directory.requireUser(userId), token);
    }

    private SessionResponse session(UserAccount user, String csrfToken) {
        MerchantAccount merchant = directory.merchant(user.merchantId());
        return new SessionResponse(
                new SessionResponse.UserView(user.id(), user.email(), user.name(), user.role(), user.createdAt()),
                new SessionResponse.MerchantView(merchant.id().value(), merchant.name(), merchant.feeBps(),
                        merchant.fixedFeeMinor(), merchant.defaultApiVersion().value(), merchant.createdAt()),
                csrfToken, demoMode);
    }

    /** The contract's {@code LoginRequest}. */
    public record LoginRequest(@NotBlank @Email String email, @NotBlank String password) {
    }
}
