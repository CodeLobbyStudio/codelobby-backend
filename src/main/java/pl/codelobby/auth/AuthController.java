package pl.codelobby.auth;


import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import pl.codelobby.common.error.ApiException;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import pl.codelobby.auth.dto.SessionResponse;
import pl.codelobby.auth.dto.SignInSessionRequest;
import pl.codelobby.auth.dto.LoginRequest;
import pl.codelobby.auth.dto.LoginResponse;
import pl.codelobby.auth.dto.RegisterRequest;
import pl.codelobby.auth.dto.RegisterResponse;
import pl.codelobby.auth.dto.EmailCodeAgainRequest;
import pl.codelobby.auth.dto.EmailCodeRequest;
import pl.codelobby.auth.dto.EmailCodeSentResponse;
import pl.codelobby.auth.dto.EmailStartRequest;
import pl.codelobby.auth.dto.EmailStartResponse;
import pl.codelobby.auth.dto.EmailLinkRequest;
import pl.codelobby.auth.dto.EmailLinkResponse;
import pl.codelobby.auth.dto.EmailSentResponse;
import pl.codelobby.auth.dto.ForgotPasswordRequest;
import pl.codelobby.auth.dto.ResetPasswordRequest;
import pl.codelobby.auth.dto.ChangePasswordRequest;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    /** The sign-in's state while the browser is at the provider: only for that provider's endpoints. */
    static final String SIGN_IN_STATE_COOKIE = "codelobby_sign_in_state";

    /** Staying signed in on this device: an HttpOnly cookie only the sign-in endpoints get. */
    static final String SESSION_COOKIE = "codelobby_session";

    private final AuthService authService;
    private final JwtService jwtService;
    private final OAuthSignIn oauthSignIn;
    private final AccountEmails emails;
    private final AuthSessions sessions;
    private final AccountSettings settings;
    private final Set<String> origins;

    public AuthController(
            AuthService authService,
            JwtService jwtService,
            OAuthSignIn oauthSignIn,
            AccountEmails emails,
            AuthSessions sessions,
            AccountSettings settings,
            @Value("${app.sign-in.origins:}") String origins
    ) {
        this.settings = settings;
        this.authService = authService;
        this.jwtService = jwtService;
        this.oauthSignIn = oauthSignIn;
        this.emails = emails;
        this.sessions = sessions;
        this.origins = Arrays.stream(origins == null ? new String[0] : origins.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    /** The first sign-in screen: the address was typed, what comes next (a password, signing up)? */
    @PostMapping("/email/start")
    public EmailStartResponse startWithEmail(
            @Valid @RequestBody EmailStartRequest request,
            HttpServletRequest http
    ) {
        return new EmailStartResponse(authService.start(request.email(), http.getRemoteAddr()));
    }

    /** "Zaloguj się kodem": a code by e-mail; the same answer whether the address has an account or not. */
    @PostMapping("/email/code")
    public ResponseEntity<EmailCodeSentResponse> sendCode(
            @Valid @RequestBody EmailStartRequest request,
            HttpServletRequest http
    ) {
        String ticket = authService.sendSignInCode(request.email(), http.getRemoteAddr());
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(new EmailCodeSentResponse(ticket, emails.resendAfterSeconds()));
    }

    /** "Wyślij ponownie": another code for the page that holds the ticket, which gets a new one. */
    @PostMapping("/email/code/resend")
    public ResponseEntity<EmailCodeSentResponse> sendCodeAgain(
            @Valid @RequestBody EmailCodeAgainRequest request,
            HttpServletRequest http
    ) {
        String ticket = authService.sendCodeAgain(request.ticket(), http.getRemoteAddr());
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(new EmailCodeSentResponse(ticket, emails.resendAfterSeconds()));
    }

    /** The code from the e-mail (signing up or in): the address is the person's, who is signed in. */
    @PostMapping("/email/code/verify")
    public ResponseEntity<EmailLinkResponse> verifyCode(
            @Valid @RequestBody EmailCodeRequest request,
            HttpServletRequest http
    ) {
        var opened = emails.enterCode(request.ticket(), request.code());
        var session = sessions.open(opened.user(), http.getHeader(HttpHeaders.USER_AGENT));
        return signedIn(http, session, new EmailLinkResponse(
                jwtService.generateAccessToken(opened.user()), "Bearer", opened.returnTo()));
    }

    /**
     * Registering: the account is created (or, unconfirmed, given the new password) and a code to
     * confirm the address goes to it; the page sends the code back with the ticket from here.
     */
    @PostMapping("/register")
    public ResponseEntity<RegisterResponse> register(
            @Valid @RequestBody RegisterRequest request,
            HttpServletRequest http
    ) {
        RegisterResponse response = authService.register(request, http.getRemoteAddr());

        return ResponseEntity
                .status(HttpStatus.ACCEPTED)
                .body(response);
    }

    /** The confirmation link opened: the address is confirmed and the person signed in. */
    @PostMapping("/email/verify")
    public ResponseEntity<EmailLinkResponse> verifyEmail(
            @Valid @RequestBody EmailLinkRequest request,
            HttpServletRequest http
    ) {
        var opened = emails.confirm(request.token());
        var session = sessions.open(opened.user(), http.getHeader(HttpHeaders.USER_AGENT));
        return signedIn(http, session, new EmailLinkResponse(
                jwtService.generateAccessToken(opened.user()), "Bearer", opened.returnTo()));
    }

    /** "Nie pamiętasz hasła?": the same answer whether the address has an account or not. */
    @PostMapping("/password/forgot")
    public ResponseEntity<EmailSentResponse> forgotPassword(
            @Valid @RequestBody ForgotPasswordRequest request,
            @RequestHeader(name = HttpHeaders.ORIGIN, required = false) String origin,
            HttpServletRequest http
    ) {
        // The network address as the server sees it (a trusted proxy's forwarded one, or the peer).
        authService.forgotPassword(request.email(), origin, request.returnTo(), http.getRemoteAddr());
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(new EmailSentResponse(emails.resendAfterSeconds()));
    }

    /** The password link opened with a new password: it is set and the person signed in. */
    @PostMapping("/password/reset")
    public ResponseEntity<EmailLinkResponse> resetPassword(
            @Valid @RequestBody ResetPasswordRequest request,
            HttpServletRequest http
    ) {
        var opened = authService.resetPassword(request.token(), request.password());
        // A new password signs out every device (someone may have known the old one).
        sessions.revokeAll(opened.user().getId());
        var session = sessions.open(opened.user(), http.getHeader(HttpHeaders.USER_AGENT));
        return signedIn(http, session, new EmailLinkResponse(
                jwtService.generateAccessToken(opened.user()), "Bearer", opened.returnTo()));
    }

    @PostMapping("/login")
    public ResponseEntity<LoginResponse> login(
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest http
            ) {
        User user = authService.authenticate(request);
        var session = sessions.open(user, http.getHeader(HttpHeaders.USER_AGENT));

        return signedIn(http, session, new LoginResponse(jwtService.generateAccessToken(user), "Bearer"));
    }

    /**
     * A new access token for the session cookie (the page calls this when it opens and before its
     * token runs out). The cookie's end moves on; an ended session answers 401 and loses the cookie.
     */
    @PostMapping("/refresh")
    public ResponseEntity<?> refresh(
            @CookieValue(name = SESSION_COOKIE, required = false) String cookie,
            @RequestHeader(name = HttpHeaders.ORIGIN, required = false) String origin,
            HttpServletRequest http
    ) {
        checkOrigin(origin);
        AuthSessions.Opened session;
        try {
            session = sessions.use(cookie);
        } catch (ApiException ended) {
            return ResponseEntity.status(ended.getStatus())
                    .header(HttpHeaders.SET_COOKIE, sessionCookie(http, "", Duration.ZERO).toString())
                    .body(new pl.codelobby.common.error.ApiErrorResponse(
                            ended.getCode(), ended.getMessage(), Instant.now()));
        }
        return signedIn(http, session, new LoginResponse(jwtService.generateAccessToken(session.user()), "Bearer"));
    }

    /** Signing out on this device: the session ends on the server and the cookie goes. */
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(
            @CookieValue(name = SESSION_COOKIE, required = false) String cookie,
            @RequestHeader(name = HttpHeaders.ORIGIN, required = false) String origin,
            HttpServletRequest http
    ) {
        checkOrigin(origin);
        sessions.revoke(cookie);
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, sessionCookie(http, "", Duration.ZERO).toString())
                .build();
    }

    /**
     * A new password, knowing the current one: every other device is signed out, and this one
     * gets a new session.
     */
    @PostMapping("/password/change")
    public ResponseEntity<LoginResponse> changePassword(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody ChangePasswordRequest request,
            HttpServletRequest http
    ) {
        User user = settings.changePassword(Long.valueOf(jwt.getSubject()), request.currentPassword(), request.newPassword());
        var session = sessions.open(user, http.getHeader(HttpHeaders.USER_AGENT));
        return signedIn(http, session, new LoginResponse(jwtService.generateAccessToken(user), "Bearer"));
    }

    /** "Wyloguj ze wszystkich urządzeń": every session of the person ends, this one too. */
    @PostMapping("/logout-everywhere")
    public ResponseEntity<Void> logoutEverywhere(
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest http
    ) {
        sessions.revokeAll(Long.valueOf(jwt.getSubject()));
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, sessionCookie(http, "", Duration.ZERO).toString())
                .build();
    }

    /**
     * The devices the person is signed in on. The access token says whose; the session cookie, which
     * only these endpoints get, says which one is asking.
     */
    @GetMapping("/sessions")
    public List<SessionResponse> sessions(
            @AuthenticationPrincipal Jwt jwt,
            @CookieValue(name = SESSION_COOKIE, required = false) String cookie
    ) {
        return sessions.list(Long.valueOf(jwt.getSubject()), cookie);
    }

    /** Signing out on one of the other devices. */
    @DeleteMapping("/sessions/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void endSession(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long id,
            @CookieValue(name = SESSION_COOKIE, required = false) String cookie,
            @RequestHeader(name = HttpHeaders.ORIGIN, required = false) String origin
    ) {
        checkOrigin(origin);
        sessions.end(Long.valueOf(jwt.getSubject()), id, cookie);
    }

    /**
     * "Kontynuuj z Google / GitHub": sends the browser (in the same tab) to the provider's
     * sign-in, with the state kept in a short-lived cookie for the way back. The page says its
     * own address, which must be one of the allowed ones; returnTo is where to go after.
     */
    @GetMapping("/{provider}/start")
    public ResponseEntity<Void> startSignIn(
            @PathVariable String provider,
            @RequestParam String origin,
            @RequestParam(required = false) String returnTo,
            @RequestParam(required = false) Boolean terms
    ) {
        OAuthSignIn.Redirect redirect = oauthSignIn.start(provider, origin, returnTo, Boolean.TRUE.equals(terms));
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(redirect.location())
                .header(HttpHeaders.SET_COOKIE, stateCookie(provider, redirect.state(), origin, 600).toString())
                .build();
    }

    /** The provider sends the browser back here; it goes on to the app, signed in or with a reason. */
    @GetMapping("/{provider}/callback")
    public ResponseEntity<Void> signInCallback(
            @PathVariable String provider,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String code,
            @RequestParam(required = false) String error,
            @CookieValue(name = SIGN_IN_STATE_COOKIE, required = false) String cookieState
    ) {
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(oauthSignIn.callback(provider, state, cookieState, code, error))
                .header(HttpHeaders.SET_COOKIE, stateCookie(provider, "", null, 0).toString())
                .build();
    }

    /** The page trades the one-time code from the way back for its session token. */
    @PostMapping("/{provider}/session")
    public ResponseEntity<LoginResponse> signInSession(
            @PathVariable String provider,
            @Valid @RequestBody SignInSessionRequest request,
            HttpServletRequest http
            ) {
        User user = oauthSignIn.session(provider, request.code());
        var session = sessions.open(user, http.getHeader(HttpHeaders.USER_AGENT));

        return signedIn(http, session, new LoginResponse(jwtService.generateAccessToken(user), "Bearer"));
    }

    /** The answer of a sign-in: the access token in the body, the session in its cookie. */
    private <T> ResponseEntity<T> signedIn(HttpServletRequest http, AuthSessions.Opened session, T body) {
        Duration left = Duration.between(Instant.now(), session.expiresAt());
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, sessionCookie(http, session.token(), left).toString())
                .body(body);
    }

    /**
     * Strict: only requests from the app's own pages carry it; HttpOnly: scripts cannot read it;
     * Secure on HTTPS (always, on the server); only the sign-in endpoints get it.
     */
    static ResponseCookie sessionCookie(HttpServletRequest http, String value, Duration maxAge) {
        String origin = http.getHeader(HttpHeaders.ORIGIN);
        return ResponseCookie.from(SESSION_COOKIE, value)
                .httpOnly(true)
                .sameSite("Strict")
                .secure(http.isSecure() || (origin != null && origin.startsWith("https://")))
                .path("/api/auth")
                .maxAge(maxAge.isNegative() ? Duration.ZERO : maxAge)
                .build();
    }

    /** The session endpoints answer only the app's own pages (no other site may use the cookie). */
    private void checkOrigin(String origin) {
        if (origin != null && !origins.contains(origin)) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "ORIGIN_NOT_ALLOWED",
                    "This page may not use the session"
            );
        }
    }

    private static ResponseCookie stateCookie(String provider, String value, String origin, long seconds) {
        return ResponseCookie.from(SIGN_IN_STATE_COOKIE, value)
                .httpOnly(true)
                // Sent along when the provider sends the browser back (a top-level navigation).
                .sameSite("Lax")
                .secure(origin != null && origin.startsWith("https://"))
                .path("/api/auth/" + provider)
                .maxAge(seconds)
                .build();
    }
}
