package pl.codelobby.lobby;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface LobbyRepository extends JpaRepository<Lobby, Long> {

    Optional<Lobby> findByJoinCode(String joinCode);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Lobby> findForUpdateByJoinCode(String joinCode);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Lobby> findForUpdateById(Long id);

    @Query("select l.id from Lobby l where l.status = :status and l.endsAt <= :now order by l.endsAt, l.id")
    List<Long> findExpiredIds(LobbyStatus status, Instant now, Pageable page);

    /**
     * Deletes the lobby with everything that belongs to it (the foreign keys cascade) and announces
     * it. The database refuses while there are submissions.
     */
    @Modifying
    @Query(value = "DELETE FROM lobbies WHERE id = :id", nativeQuery = true)
    void deleteWithContents(Long id);

}
