package pl.codelobby.lobby;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import pl.codelobby.common.error.ApiException;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import pl.codelobby.lobby.dto.LobbyWorkspaceResponse;
import pl.codelobby.task.ProgrammingLanguage;
import pl.codelobby.task.TaskFileType;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
        boolean host = member.getRole() == LobbyRole.HOST;
        if (!host && !lobby.resultsPublished()) return List.of();
        LobbyStatus status = lobby.effectiveStatus(Instant.now());
        boolean author = status == LobbyStatus.WAITING && host;
        return lobby.getTasks().stream().filter(RunnerSubmission::hasIsolatedTests)
                .map(task -> view(task, author, status, host ? null : userId))
                .filter(row -> row != null).toList();
    }

    public void prepare(long lobbyId, long taskId, long userId, SpeedRanking.Preparation solution) {
        if (!runner.enabled()) throw error(HttpStatus.CONFLICT, "RANKING_DISABLED", "Speed ranking is unavailable");
        var variants = solution.references() == null ? Map.<String, List<LobbyRunRequest.File>>of()
                : solution.references();
        var reference = transactions.execute(transaction -> {
            var task = waitingTask(lobbyId, taskId, userId, false);
            // Additional references only under the task's own keys (FAST and SLOW for older lobbies).
            var keys = slots(task).stream().filter(slot -> !slot.anchor()).map(SpeedRanking.Slot::key)
                    .collect(java.util.stream.Collectors.toSet());
            if (!keys.containsAll(variants.keySet())) {
                throw error(HttpStatus.BAD_REQUEST, "RANKING_REFERENCE_LEVELS",
                        "Supply only the task's additional references");
            }
            if (solution.language() != ProgrammingLanguage.JAVA
                    || !solution.taskVersionId().equals(task.versionId(ProgrammingLanguage.JAVA))) {
                throw error(HttpStatus.CONFLICT, "TASK_VERSION_MISMATCH", "Reload the task before preparing the ranking");
            }
            var paths = editablePaths(task);
            WorkspaceEdits.validate(Set.copyOf(paths), solution.files(), true);
            try {
                var prepared = RunnerSubmission.prepare(task, solution.files());
                WorkspaceEdits.validateEffectiveSize(prepared.taskFiles(), solution.files());
                for (var files : variants.values()) {
                    WorkspaceEdits.validate(Set.copyOf(paths), files, true);
                    WorkspaceEdits.validateEffectiveSize(prepared.taskFiles(), files);
                }
                return prepared;
            } catch (IllegalArgumentException invalid) {
                throw error(HttpStatus.UNPROCESSABLE_CONTENT, "RANKING_TESTS_REQUIRED", "Configure isolated Java tests");
            }
        });
        // Given the longest limit first: how long they take is what the task's own limit is made of.
        var unhurried = reference.withLimits(RunnerSubmission.Limits.LONGEST);
        var frozen = runner.freeze(unhurried);
        double slowest = variants.isEmpty() ? frozen.cpuTimeMs() : Math.max(frozen.cpuTimeMs(),
                runner.verifyReferences(new SpeedRanking.ReferenceCheck(
                        new SpeedRanking.Frozen(unhurried, frozen.suites()), variants)));
        var limited = reference.withLimits(RunnerSubmission.Limits.forReference(slowest)
                .orElseThrow(SpeedRankingClient::tooSlow));
        transactions.executeWithoutResult(transaction -> {
            // Same lock as lobby start: a running lobby can never change its frozen suite.
            var task = waitingTask(lobbyId, taskId, userId, true);
            store.prepare(task.getId(), limited, frozen.suites(), variants);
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

    private SpeedRanking.View view(LobbyTask task, boolean author, LobbyStatus lobbyStatus, Long participantId) {
        var current = store.status(task.getId());
        List<String> editableFiles = author && runner.enabled() ? editablePaths(task) : List.of();
        var editor = editableFiles.isEmpty() ? null : new SpeedRanking.Editor(task.getFiles().stream()
                .filter(file -> file.getLanguage() == ProgrammingLanguage.JAVA
                        && (file.getType() == TaskFileType.EDITABLE || file.getType() == TaskFileType.READ_ONLY))
                .map(file -> new LobbyWorkspaceResponse.File(file.getPath(), file.getType(), file.getContent())).toList(),
                savedReferences(task));
        String version = task.versionId(ProgrammingLanguage.JAVA);
        if (current.isEmpty()) {
            return editableFiles.isEmpty() ? null : new SpeedRanking.View(task.getTaskId(), version, task.getTitle(),
                    "UNCONFIGURED", editableFiles, 0, 0, null, List.of(), null, List.of(), slots(task), editor, null);
        }
        var state = current.get();
        var result = state.result();
        if (result != null) {
            var owners = store.owners(task.getId());
            // A participant sees everyone, the others without who they are.
            var rows = result.entries().stream().filter(entry -> owners.containsKey(entry.submissionId()))
                    .map(entry -> {
                        Long owner = owners.get(entry.submissionId());
                        boolean mine = participantId != null && participantId.equals(owner);
                        return new SpeedRanking.Row(participantId == null || mine ? owner : null, mine,
                                entry.bestRank(), entry.worstRank(), entry.cpuMs(), entry.relativeTime(),
                                entry.lower(), entry.upper(), entry.relation());
                    }).toList();
            return new SpeedRanking.View(task.getTaskId(), version, task.getTitle(), result.reason() == null ? "READY" : "UNAVAILABLE",
                    List.of(), result.rounds(), result.discardedRounds(), result.minimumRatio(), rows, result.reason(),
                    result.references(), slots(task), null, result.seed());
        }
        String status = "PREPARED";
        if (lobbyStatus == LobbyStatus.FINISHED) {
            if (state.blockedGrades()) status = "GRADING_BLOCKED";
            else if (state.pendingGrades()) status = "WAITING_FOR_GRADES";
            else status = state.acknowledged() ? "RUNNING" : "QUEUED";
        }
        return new SpeedRanking.View(task.getTaskId(), version, task.getTitle(), status, editableFiles,
                0, 0, null, List.of(), null, List.of(), slots(task), editor, null);
    }

    private static final List<SpeedRanking.Slot> LEGACY_SLOTS = List.of(
            new SpeedRanking.Slot("SLOW", null, false),
            new SpeedRanking.Slot("MEDIUM", null, true),
            new SpeedRanking.Slot("FAST", null, false));

    /**
     * The task's references in the author's order: the anchor under MEDIUM, the others R1…R5 by
     * number. Lobbies whose task had no references keep the slow, medium and fast places.
     */
    static List<SpeedRanking.Slot> slots(LobbyTask task) {
        var references = task.getJavaReferences();
        if (references.isEmpty()) return LEGACY_SLOTS;
        var slots = new ArrayList<SpeedRanking.Slot>();
        for (int index = 0; index < references.size(); index++) {
            var reference = references.get(index);
            slots.add(new SpeedRanking.Slot(reference.anchor() ? "MEDIUM" : "R" + (index + 1),
                    reference.label(), reference.anchor()));
        }
        return List.copyOf(slots);
    }

    /** What the host last prepared, or else the task's own references to start from. */
    private Map<String, List<LobbyRunRequest.File>> savedReferences(LobbyTask task) {
        var prepared = store.referenceFiles(task.getId());
        if (!prepared.isEmpty()) return prepared;
        var references = task.getJavaReferences();
        var slots = slots(task);
        var files = new HashMap<String, List<LobbyRunRequest.File>>();
        for (int index = 0; index < references.size(); index++) {
            files.put(slots.get(index).key(), references.get(index).files().stream()
                    .map(file -> new LobbyRunRequest.File(file.path(), file.content())).toList());
        }
        return Map.copyOf(files);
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
