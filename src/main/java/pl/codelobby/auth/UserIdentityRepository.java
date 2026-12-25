package pl.codelobby.auth;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface UserIdentityRepository extends JpaRepository<UserIdentity, Long> {

    /** Whose account this provider's account signs in to. */
    @Query("SELECT i.user.id FROM UserIdentity i WHERE i.provider = :provider AND i.subject = :subject")
    Optional<Long> findUserId(@Param("provider") SignInMethod provider, @Param("subject") String subject);

    Optional<UserIdentity> findByUser_IdAndProvider(Long userId, SignInMethod provider);

    @Query("SELECT i.provider FROM UserIdentity i WHERE i.user.id = :userId")
    List<SignInMethod> findProviders(@Param("userId") Long userId);

    @Modifying
    @Query("UPDATE UserIdentity i SET i.lastUsedAt = :at WHERE i.provider = :provider AND i.subject = :subject")
    void use(@Param("provider") SignInMethod provider, @Param("subject") String subject, @Param("at") Instant at);

    @Modifying
    @Query("DELETE FROM UserIdentity i WHERE i.user.id = :userId")
    void deleteForUser(@Param("userId") Long userId);
}
