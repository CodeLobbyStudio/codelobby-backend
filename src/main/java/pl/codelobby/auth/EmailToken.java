package pl.codelobby.auth;

import jakarta.persistence.*;

import java.time.Instant;

/**
 * A one-time link sent by e-mail; only the token's SHA-256 is stored. For a code (SIGN_UP,
 * SIGN_IN) the token is the ticket the page that asked for it keeps, and the code works only with it.
 */
@Entity
@Table(name = "email_tokens")
public class EmailToken {

    public enum Purpose { VERIFY, RESET, CHANGE, SIGN_UP, SIGN_IN }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Purpose purpose;

    @Column(name = "token_hash", nullable = false, length = 64)
    private String tokenHash;

    /** VERIFY, SIGN_UP: the password chosen when registering, set on the account once it is confirmed. */
    @Column(name = "password_hash")
    private String passwordHash;

    @Column(name = "return_to", length = 512)
    private String returnTo;

    /** CHANGE: the new address, which becomes the account's when the link is opened. */
    @Column(name = "new_email", length = 320)
    private String newEmail;

    /** SIGN_UP, SIGN_IN: the hash of the ticket and the code together. */
    @Column(name = "code_hash", length = 64)
    private String codeHash;

    /** How many times a code was tried with this ticket. */
    @Column(name = "code_tries", nullable = false)
    private int codeTries;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "used_at")
    private Instant usedAt;

    protected EmailToken() {
    }

    EmailToken(User user, Purpose purpose, String tokenHash, String passwordHash, String returnTo,
               Instant createdAt, Instant expiresAt) {
        this.user = user;
        this.purpose = purpose;
        this.tokenHash = tokenHash;
        this.passwordHash = passwordHash;
        this.returnTo = returnTo;
        this.createdAt = createdAt;
        this.expiresAt = expiresAt;
    }

    EmailToken withNewEmail(String newEmail) {
        this.newEmail = newEmail;
        return this;
    }

    EmailToken withCode(String codeHash) {
        this.codeHash = codeHash;
        return this;
    }

    String getCodeHash() {
        return codeHash;
    }

    String getNewEmail() {
        return newEmail;
    }

    Long getId() {
        return id;
    }

    User getUser() {
        return user;
    }

    Purpose getPurpose() {
        return purpose;
    }

    String getPasswordHash() {
        return passwordHash;
    }

    String getReturnTo() {
        return returnTo;
    }

    boolean usableAt(Instant now) {
        return usedAt == null && expiresAt.isAfter(now);
    }

    boolean isUsed() {
        return usedAt != null;
    }

    void use(Instant at) {
        if (usedAt == null) usedAt = at;
    }
}
