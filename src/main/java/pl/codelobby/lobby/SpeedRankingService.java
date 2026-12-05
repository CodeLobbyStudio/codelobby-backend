package pl.codelobby.lobby;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import pl.codelobby.common.error.ApiException;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import pl.codelobby.task.ProgrammingLanguage;
import pl.codelobby.task.TaskFileType;

import java.time.Instant;
import java.util.List;
import java.util.Set;

@Service
class SpeedRankingService {
    private final LobbyRepository lobbies;
    private final LobbyMemberRepository members;
    private final SpeedRankingStore store;
    private final SpeedRankingClient runner;
    private final TransactionTemplate transactions;

    SpeedRankingService(LobbyRepository lobbies, LobbyMemberRepository members, SpeedRankingStore store,
            SpeedRankingClient runner, TransactionTemplate transactions) {
        this.lobbies = lobbies;
        this.members = members;
        this.store = store;
        this.runner = runner;
        this.transactions = transactions;
    }

    @Transactional(readOnly = true)
    public List<SpeedRanking.View> list(long lobbyId, long userId) {
        var lobby = lobbies.findById(lobbyId).orElseThrow(SpeedRankingService::notFound);
        var member = members.findByLobby_IdAndUser_Id(lobbyId, userId).orElseThrow(SpeedRankingService::forbidden);
        boolean waiting = lobby.effectiveStatus(Instant.now()) == LobbyStatus.WAITING;
        boolean author = waiting && member.getRole() == LobbyRole.HOST;
        return lobby.getTasks().stream().filter(task -> task.getJavaPublicTests() != null
                        && task.getJavaPublicTests().method() != null)
                .map(task -> view(task, author, lobby.effectiveStatus(Instant.now())))
                .filter(row -> row != null).toList();
    }

    public void prepare(long lobbyId, long taskId, long userId, LobbyRunRequest solution) {
        if (!runner.enabled()) throw error(HttpStatus.CONFLICT, "RANKING_DISABLED", "Speed ranking is unavailable");
        var reference = transactions.execute(transaction -> {
            var task = waitingTask(lobbyId, taskId, userId, false);
            if (solution.language() != ProgrammingLanguage.JAVA
                    || !solution.taskVersionId().equals(task.versionId(ProgrammingLanguage.JAVA))) {
                throw error(HttpStatus.CONFLICT, "TASK_VERSION_MISMATCH", "Reload the task before preparing the ranking");
            }
            var paths = editablePaths(task);
            WorkspaceEdits.validate(Set.copyOf(paths), solution.files(), true);
            try {
                var prepared = RunnerSubmission.prepare(task, solution.files());
                WorkspaceEdits.validateEffectiveSize(prepared.taskFiles(), solution.files());
                return prepared;
            } catch (IllegalArgumentException invalid) {
                throw error(HttpStatus.UNPROCESSABLE_CONTENT, "RANKING_TESTS_REQUIRED", "Configure isolated Java tests");
            }
        });
        var frozen = runner.freeze(reference);
        transactions.executeWithoutResult(transaction -> {
            // Same lock as lobby start: a running lobby can never change its frozen suite.
            var task = waitingTask(lobbyId, taskId, userId, true);
            store.prepare(task.getId(), reference, frozen);
        });
    }

    private LobbyTask waitingTask(long lobbyId, long taskId, long userId, boolean lock) {
        var lobby = (lock ? lobbies.findForUpdateById(lobbyId) : lobbies.findById(lobbyId))
                .orElseThrow(SpeedRankingService::notFound);
        if (!lobby.getHost().getId().equals(userId)) throw forbidden();
        if (lobby.getStatus() != LobbyStatus.WAITING) {
            throw error(HttpStatus.CONFLICT, "RANKING_ALREADY_STARTED", "Prepare the speed ranking before the lobby starts");
        }
        return lobby.getTasks().stream().filter(task -> task.getTaskId().equals(taskId))
                .findFirst().orElseThrow(SpeedRankingService::notFound);
    }

    private SpeedRanking.View view(LobbyTask task, boolean author, LobbyStatus lobbyStatus) {
        var current = store.status(task.getId());
        List<String> editableFiles = author && runner.enabled() ? editablePaths(task) : List.of();
        String version = task.versionId(ProgrammingLanguage.JAVA);
        if (current.isEmpty()) {
            return editableFiles.isEmpty() ? null : new SpeedRanking.View(task.getTaskId(), version, task.getTitle(),
                    "UNCONFIGURED", editableFiles, 0, 0, null, List.of(), null);
        }
        var state = current.get();
        var result = state.result();
        if (result != null) {
            var owners = store.owners(task.getId());
            var rows = result.entries().stream().map(entry -> new SpeedRanking.Row(owners.get(entry.submissionId()),
                    entry.bestRank(), entry.worstRank(), entry.cpuMs(), entry.relativeTime(),
                    entry.lower(), entry.upper())).toList();
            return new SpeedRanking.View(task.getTaskId(), version, task.getTitle(), result.reason() == null ? "READY" : "UNAVAILABLE",
                    List.of(), result.rounds(), result.discardedRounds(), result.minimumRatio(), rows, result.reason());
        }
        String status = "PREPARED";
        if (lobbyStatus == LobbyStatus.FINISHED) {
            if (state.blockedGrades()) status = "GRADING_BLOCKED";
            else if (state.pendingGrades()) status = "WAITING_FOR_GRADES";
            else status = state.acknowledged() ? "RUNNING" : "QUEUED";
        }
        return new SpeedRanking.View(task.getTaskId(), version, task.getTitle(), status, editableFiles,
                0, 0, null, List.of(), null);
    }

    private static List<String> editablePaths(LobbyTask task) {
        return task.getFiles().stream().filter(file -> file.getLanguage() == ProgrammingLanguage.JAVA
                && file.getType() == TaskFileType.EDITABLE).map(LobbyTaskFile::getPath).sorted().toList();
    }

    private static ApiException notFound() {
        return error(HttpStatus.NOT_FOUND, "LOBBY_NOT_FOUND", "Lobby or task not found");
    }

    private static ApiException forbidden() {
        return error(HttpStatus.FORBIDDEN, "RANKING_FORBIDDEN", "Lobby access required");
    }

    private static ApiException error(HttpStatus status, String code, String message) {
        return new ApiException(status, code, message);
    }
}
