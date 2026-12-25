package pl.codelobby.auth;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import pl.codelobby.auth.dto.SessionResponse;
import pl.codelobby.common.error.ApiException;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;

/**
 * Staying signed in on a device, like in big apps: signing in opens a session whose secret lives
 * in an HttpOnly cookie (scripts cannot read it) and buys short access tokens. Using it moves its
 * end on (30 days without use end it, 90 days end it anyway); signing out, everywhere or after a
 * new password, revokes it on the server.
 */
@Service
public class AuthSessions {

    static final Duration IDLE = Duration.ofDays(30);
    static final Duration LIFETIME = Duration.ofDays(90);

    /** A session in use: who it is and when its cookie should expire. */
    public record Opened(User user, String token, Instant expiresAt) {
    }

    private final AuthSessionRepository sessions;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public AuthSessions(AuthSessionRepository sessions) {
        this(sessions, Clock.systemUTC());
    }

    AuthSessions(AuthSessionRepository sessions, Clock clock) {
        this.sessions = sessions;
        this.clock = clock;
    }

    /** Signing in on this device; of its User-Agent header only a short name is kept. */
    @Transactional
    public Opened open(User user, String userAgent) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant now = clock.instant();
        Instant expiresAt = now.plus(IDLE);
        sessions.save(new AuthSession(user, AccountEmails.hash(token), DeviceLabel.of(userAgent), now, expiresAt));
        return new Opened(user, token, expiresAt);
    }

    /** The cookie came back: the session goes on (its end moves on) or it has ended. */
    @Transactional
    public Opened use(String token) {
        AuthSession session = find(token);
        Instant now = clock.instant();
        if (session == null || !session.activeAt(now)) throw ended();
        Instant limit = session.getCreatedAt().plus(LIFETIME);
        Instant expiresAt = now.plus(IDLE).isBefore(limit) ? now.plus(IDLE) : limit;
        if (!expiresAt.isAfter(now)) throw ended();
        session.use(now, expiresAt);
        return new Opened(session.getUser(), token, expiresAt);
    }

    /** Signing out on this device. */
    @Transactional
    public void revoke(String token) {
        AuthSession session = find(token);
        if (session != null) session.revoke(clock.instant());
    }

    /** Signing out everywhere (also after a new password). */
    @Transactional
    public int revokeAll(Long userId) {
        return sessions.revokeAll(userId, clock.instant());
    }

    @Transactional(readOnly = true)
    public long active(Long userId) {
        return sessions.countActive(userId, clock.instant());
    }

    /**
     * Where the person is signed in now: this device first (known by its cookie), then the others,
     * the last used first.
     */
    @Transactional(readOnly = true)
    public List<SessionResponse> list(Long userId, String currentToken) {
        String current = hash(currentToken);
        return sessions.findActive(userId, clock.instant()).stream()
                .map(session -> new SessionResponse(session.getId(), session.getDevice(), session.getCreatedAt(),
                        session.getLastUsedAt(), session.getTokenHash().equals(current)))
                // The sort is stable: the others keep the order they came in.
                .sorted(Comparator.comparing(SessionResponse::current).reversed())
                .toList();
    }

    /**
     * Signing out on another device: its cookie buys no more access tokens (the last one it has
     * lasts a few minutes more). This device signs out with its own button, which drops the cookie.
     */
    @Transactional
    public void end(Long userId, Long sessionId, String currentToken) {
        Instant now = clock.instant();
        AuthSession session = sessions.lockOwn(sessionId, userId)
                .filter(own -> own.activeAt(now))
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "There is no such session"));
        if (session.getTokenHash().equals(hash(currentToken))) {
            throw new ApiException(HttpStatus.CONFLICT, "CURRENT_SESSION", "This is the session in use; sign out instead");
        }
        session.revoke(now);
    }

    private AuthSession find(String token) {
        String hash = hash(token);
        return hash == null ? null : sessions.lockByTokenHash(hash).orElse(null);
    }

    /** What the database knows a cookie by; null for what cannot be one. */
    private static String hash(String token) {
        if (token == null || token.isBlank() || token.length() > 128) return null;
        return AccountEmails.hash(token.trim());
    }

    private static ApiException ended() {
        return new ApiException(
                HttpStatus.UNAUTHORIZED,
                "SESSION_EXPIRED",
                "The session has ended; sign in again"
        );
    }
}
