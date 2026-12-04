package pl.codelobby.auth;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.Optional;

public interface EmailTokenRepository extends JpaRepository<EmailToken, Long> {

    Optional<EmailToken> findByTokenHash(String tokenHash);

    /** How many e-mails of these sorts the person was sent since then: for the sending limit. */
    @Query("SELECT count(t) FROM EmailToken t WHERE t.user.id = :userId AND t.purpose IN :purposes AND t.createdAt > :since")
    long countSentSince(@Param("userId") Long userId, @Param("purposes") Collection<EmailToken.Purpose> purposes,
                        @Param("since") Instant since);

    @Query("SELECT max(t.createdAt) FROM EmailToken t WHERE t.user.id = :userId AND t.purpose IN :purposes")
    Optional<Instant> lastSent(@Param("userId") Long userId, @Param("purposes") Collection<EmailToken.Purpose> purposes);

    /** Once one link worked (or the password changed), the others sent to that person stop working. */
    @Modifying
    @Query("UPDATE EmailToken t SET t.usedAt = :at WHERE t.user.id = :userId AND t.usedAt IS NULL")
    int useAll(@Param("userId") Long userId, @Param("at") Instant at);

    /** The same for some sorts of e-mails only. */
    @Modifying
    @Query("UPDATE EmailToken t SET t.usedAt = :at WHERE t.user.id = :userId AND t.purpose IN :purposes AND t.usedAt IS NULL")
    int useAll(@Param("userId") Long userId, @Param("purposes") Collection<EmailToken.Purpose> purposes, @Param("at") Instant at);

    /**
     * One more try of a code; 0 when it had them all. The row stays locked until the try ends, so
     * guesses sent at the same moment are counted one after another.
     */
    @Modifying
    @Query("UPDATE EmailToken t SET t.codeTries = t.codeTries + 1 WHERE t.id = :id AND t.codeTries < :max AND t.usedAt IS NULL")
    int tryCode(@Param("id") Long id, @Param("max") int max);

    @Modifying
    @Query("DELETE FROM EmailToken t WHERE t.user.id = :userId")
    int deleteForUser(@Param("userId") Long userId);

    /** Housekeeping: links that expired or were used a while ago. */
    @Modifying
    @Query("DELETE FROM EmailToken t WHERE t.expiresAt < :before OR t.usedAt < :before")
    int deleteEndedBefore(@Param("before") Instant before);
}
