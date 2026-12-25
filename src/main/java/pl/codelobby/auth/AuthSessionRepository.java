package pl.codelobby.auth;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface AuthSessionRepository extends JpaRepository<AuthSession, Long> {

    /**
     * The session of a cookie, to change it. The lock keeps a refresh and signing out in order: a
     * refresh that read the session first would otherwise write it back as not ended.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM AuthSession s WHERE s.tokenHash = :tokenHash")
    Optional<AuthSession> lockByTokenHash(@Param("tokenHash") String tokenHash);

    /** One of the person's sessions, to end it. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM AuthSession s WHERE s.id = :id AND s.user.id = :userId")
    Optional<AuthSession> lockOwn(@Param("id") Long id, @Param("userId") Long userId);

    @Query("""
            SELECT s FROM AuthSession s WHERE s.user.id = :userId AND s.revokedAt IS NULL AND s.expiresAt > :now
            ORDER BY s.lastUsedAt DESC, s.id DESC""")
    List<AuthSession> findActive(@Param("userId") Long userId, @Param("now") Instant now);

    /** Signed out everywhere: every session of the person stops working. */
    @Modifying
    @Query("UPDATE AuthSession s SET s.revokedAt = :at WHERE s.user.id = :userId AND s.revokedAt IS NULL")
    int revokeAll(@Param("userId") Long userId, @Param("at") Instant at);

    @Query("SELECT count(s) FROM AuthSession s WHERE s.user.id = :userId AND s.revokedAt IS NULL AND s.expiresAt > :now")
    long countActive(@Param("userId") Long userId, @Param("now") Instant now);

    @Modifying
    @Query("DELETE FROM AuthSession s WHERE s.user.id = :userId")
    int deleteForUser(@Param("userId") Long userId);

    /** Housekeeping: sessions that ended (expired or signed out) a while ago. */
    @Modifying
    @Query("DELETE FROM AuthSession s WHERE s.expiresAt < :before OR s.revokedAt < :before")
    int deleteEndedBefore(@Param("before") Instant before);
}
