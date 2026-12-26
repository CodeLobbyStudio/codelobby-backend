package pl.codelobby.lobby;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import pl.codelobby.lobby.dto.LobbySubmissionSummary;

import java.util.List;
import java.util.Optional;

interface LobbySubmissionRepository extends JpaRepository<LobbySubmission, Long> {
    boolean existsByLobbyTaskAndUserId(LobbyTask task, Long userId);

    @Query("""
            select s.lobbyTask.task.id as taskId, s.id as submissionId from LobbySubmission s
            where s.lobbyTask.lobby.id = :lobbyId and s.userId = :userId
            """)
    List<OwnSubmission> findOwnSubmissions(Long lobbyId, Long userId);

    interface OwnSubmission {
        Long getTaskId();
        Long getSubmissionId();
    }

    @Query("""
            select new pl.codelobby.lobby.dto.LobbySubmissionSummary(
                s.id, s.userId, s.lobbyTask.task.id, s.lobbyTask.titleSnapshot, s.submittedAt)
            from LobbySubmission s where s.lobbyTask.lobby.id = :lobbyId
            order by s.submittedAt desc, s.id desc
            """)
    List<LobbySubmissionSummary> summarize(Long lobbyId);

    /** The solutions of one participant. */
    @Query("""
            select new pl.codelobby.lobby.dto.LobbySubmissionSummary(
                s.id, s.userId, s.lobbyTask.task.id, s.lobbyTask.titleSnapshot, s.submittedAt)
            from LobbySubmission s where s.lobbyTask.lobby.id = :lobbyId and s.userId = :userId
            order by s.submittedAt desc, s.id desc
            """)
    List<LobbySubmissionSummary> summarizeOwn(Long lobbyId, Long userId);

    Optional<LobbySubmission> findByIdAndLobbyTask_Lobby_Id(Long submissionId, Long lobbyId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from LobbySubmission s where s.id = :submissionId and s.lobbyTask.lobby.id = :lobbyId")
    Optional<LobbySubmission> findForUpdate(Long submissionId, Long lobbyId);
}
