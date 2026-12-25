package pl.codelobby.auth;

import jakarta.persistence.*;

import java.time.Instant;

/** A provider's account that signs in to an account here, by the provider's own id for the person. */
@Entity
@Table(name = "user_identities")
public class UserIdentity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private SignInMethod provider;

    @Column(nullable = false, length = 255)
    private String subject;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "last_used_at", nullable = false)
    private Instant lastUsedAt;

    protected UserIdentity() {
    }

    UserIdentity(User user, SignInMethod provider, String subject, Instant now) {
        this.user = user;
        this.provider = provider;
        this.subject = subject;
        this.createdAt = now;
        this.lastUsedAt = now;
    }

    String getSubject() {
        return subject;
    }
}
