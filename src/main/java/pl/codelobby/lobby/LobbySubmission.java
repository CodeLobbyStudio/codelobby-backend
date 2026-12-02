package pl.codelobby.lobby;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import pl.codelobby.lobby.dto.LobbySubmissionReview.Evaluation;

import java.time.Instant;
import java.util.List;

@Entity
@Table(name = "lobby_submissions")
class LobbySubmission {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "lobby_task_id", nullable = false)
    private LobbyTask lobbyTask;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "submitted_at", nullable = false)
    private Instant submittedAt;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    private List<LobbyRunRequest.File> files;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "public_evaluation", columnDefinition = "jsonb")
    private Evaluation publicEvaluation;

    @Column(name = "public_evaluation_integrity", length = 32)
    private String publicEvaluationIntegrity;

    protected LobbySubmission() {
    }

    LobbySubmission(LobbyTask lobbyTask, Long userId, Instant submittedAt, List<LobbyRunRequest.File> files) {
        this.lobbyTask = lobbyTask;
        this.userId = userId;
        this.submittedAt = submittedAt;
        this.files = List.copyOf(files);
    }

    Long getId() {
        return id;
    }

    Long getUserId() {
        return userId;
    }

    LobbyTask getLobbyTask() {
        return lobbyTask;
    }

    List<LobbyRunRequest.File> getFiles() {
        return List.copyOf(files);
    }

    Evaluation getPublicEvaluation() {
        return "EXTERNAL_COMPARISON".equals(publicEvaluationIntegrity) ? publicEvaluation : null;
    }

    void savePublicEvaluation(Evaluation evaluation) {
        publicEvaluation = evaluation;
        publicEvaluationIntegrity = "EXTERNAL_COMPARISON";
    }
}
