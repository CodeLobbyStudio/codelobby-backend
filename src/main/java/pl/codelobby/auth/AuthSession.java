package pl.codelobby.auth;

import jakarta.persistence.*;

import java.time.Instant;

/** Signed in on one device: a hash of the session cookie, sliding until its lifetime ends. */
@Entity
@Table(name = "auth_sessions")
public class AuthSession {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(name = "token_hash", nullable = false, length = 64)
    private String tokenHash;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "last_used_at", nullable = false)
    private Instant lastUsedAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    /** The browser and the system, "Chrome, Windows" (DeviceLabel); null when unknown. */
    @Column(name = "device", length = 40)
    private String device;

    protected AuthSession() {
    }

    AuthSession(User user, String tokenHash, String device, Instant now, Instant expiresAt) {
        this.user = user;
        this.tokenHash = tokenHash;
        this.device = device;
        this.createdAt = now;
        this.lastUsedAt = now;
        this.expiresAt = expiresAt;
    }

    Long getId() {
        return id;
    }

    User getUser() {
        return user;
    }

    String getTokenHash() {
        return tokenHash;
    }

    String getDevice() {
        return device;
    }

    Instant getCreatedAt() {
        return createdAt;
    }

    Instant getLastUsedAt() {
        return lastUsedAt;
    }

    Instant getExpiresAt() {
        return expiresAt;
    }

    boolean activeAt(Instant now) {
        return revokedAt == null && expiresAt.isAfter(now);
    }

    void use(Instant now, Instant expiresAt) {
        this.lastUsedAt = now;
        this.expiresAt = expiresAt;
    }

    void revoke(Instant at) {
        if (revokedAt == null) revokedAt = at;
    }
}
