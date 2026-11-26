package pl.codelobby.lobby.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import pl.codelobby.lobby.LobbyRole;
import pl.codelobby.lobby.LobbyStatus;
import pl.codelobby.task.ProgrammingLanguage;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

public record LobbyDetailsResponse(
        Long id,
        String name,
        String joinCode,
        String joinUrl,
        LobbyStatus status,
        LobbyRole role,
        Long hostId,
        int maxParticipants,
        int durationMinutes,
        Instant startedAt,
        Instant endsAt,
        Set<ProgrammingLanguage> allowedLanguages,
        long memberCount,
        List<Member> members,
        List<Task> tasks,
        boolean speedRankingAvailable,
        boolean resultsPublished,
        boolean evaluationRequested,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<ParticipantProgress> participantProgress,
        /** The lobby's change counter, the same number its event stream announces. */
        long version
) {
    public record Member(Long userId, LobbyRole role,
                         @JsonInclude(JsonInclude.Include.NON_NULL) String displayName) {
    }

    public record Task(Long taskId, String title, int position, boolean submitted,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Long ownSubmissionId) {
    }

    public record ParticipantProgress(Long userId, String emailId,
                                      @JsonInclude(JsonInclude.Include.NON_NULL) String studentNumber,
                                      Map<Long, TaskProgress> tasks) {
    }

    public enum TaskProgress { OPENED, SUBMITTED }
}
