package pl.codelobby.lobby;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import pl.codelobby.auth.User;
import pl.codelobby.auth.UserRepository;
import pl.codelobby.common.error.ApiException;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import pl.codelobby.lobby.dto.SubmissionGrade;
import pl.codelobby.task.*;
import pl.codelobby.task.dto.*;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = "DB_PASSWORD=unused")
@ActiveProfiles("test")
@Testcontainers
class SubmissionGradingIntegrationTest {
    private static JavaMethod method() { return new JavaMethod("Solution", "countVowels", List.of("String"), "int"); }

    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired TaskService tasks;
    @Autowired LobbyJoinCodeService lobbies;
    @Autowired LobbyFlowService flow;
    @Autowired SubmissionGradeStore store;
    @Autowired SpeedRankingStore rankings;
    User host, participant, other;
    Long taskId, lobbyId;
    LobbyRunRequest solution;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE app_users RESTART IDENTITY CASCADE");
        host = users.saveAndFlush(new User("host@example.test", "hash"));
        participant = users.saveAndFlush(new User("student@example.test", "hash"));
        other = users.saveAndFlush(new User("other@example.test", "hash"));
        taskId = createTask(new JavaPublicTests("HiddenTests", List.of("hidden-1"), method()));
        var lobby = lobbies.createLobby("Review", host, List.of(taskId), Set.of(ProgrammingLanguage.JAVA), 4, 15);
        lobbyId = lobby.getId();
        flow.join(participant, lobby.getJoinCode());
        flow.join(other, lobby.getJoinCode());
        flow.start(lobbyId, host.getId());
        var workspace = flow.openWorkspace(lobbyId, taskId, participant.getId(), ProgrammingLanguage.JAVA);
        solution = new LobbyRunRequest(workspace.taskVersionId(), ProgrammingLanguage.JAVA,
                List.of(new LobbyRunRequest.File("src/Solution.java", "public class Solution {}")));
    }

    @Test
    void freezesTheFullManifestAndLocksTheFinalSolution() {
        var submitted = flow.submit(lobbyId, taskId, participant.getId(), solution);
        var claim = store.claim().orElseThrow();
        assertEquals(submitted.id(), claim.id());
        assertEquals(List.of("PUBLIC", "HIDDEN"), claim.request().testSuites().stream()
                .map(RunnerSubmission.Suite::visibility).toList());
        assertEquals(solution.files(), claim.request().submissionFiles());
        assertEquals(3, claim.request().taskFiles().size());
        assertTrue(store.claim().isEmpty(), "A live lease excludes another backend worker");
        assertCode("TASK_ALREADY_SUBMITTED", () -> flow.submit(lobbyId, taskId, participant.getId(), solution));
        assertCode("TASK_ALREADY_SUBMITTED", () -> flow.prepareRun(lobbyId, taskId, participant.getId(), solution));
        assertCode("TASK_ALREADY_SUBMITTED", () -> flow.workspace(lobbyId, taskId, participant.getId(), ProgrammingLanguage.JAVA));
        assertEquals(SubmissionGrade.State.QUEUED, flow.submissionGrade(lobbyId, submitted.id(), participant.getId()).state());
        assertCode("SUBMISSION_ACCESS_DENIED", () -> flow.submissionGrade(lobbyId, submitted.id(), other.getId()));
        assertCode("LOBBY_NOT_FINISHED", () -> flow.submissionReview(lobbyId, submitted.id(), host.getId()));
        flow.finish(lobbyId, host.getId());
        assertEquals(solution.files(), flow.submissionReview(lobbyId, submitted.id(), host.getId()).files());
        assertThrows(ApiException.class, () -> flow.submissionReview(lobbyId, submitted.id(), participant.getId()));
    }

    @Test
    void rejectsMissingDuplicateAndTrustedFileOverridesBeforeSaving() {
        for (var edits : List.of(List.<LobbyRunRequest.File>of(), List.of(solution.files().getFirst(), solution.files().getFirst()),
                List.of(new LobbyRunRequest.File("tests/HiddenTests.java", "overridden")))) {
            assertThrows(ApiException.class, () -> flow.submit(lobbyId, taskId, participant.getId(),
                    new LobbyRunRequest(solution.taskVersionId(), ProgrammingLanguage.JAVA, edits)));
        }
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM lobby_submissions", Integer.class));
    }

    @Test
    void concurrentSubmitsSaveExactlyOneSnapshot() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            var attempts = java.util.stream.IntStream.range(0, 2).mapToObj(index -> pool.submit(() -> {
                try { flow.submit(lobbyId, taskId, participant.getId(), solution); return "SAVED"; }
                catch (ApiException exception) { return exception.getCode(); }
            })).toList();
            assertEquals(Set.of("SAVED", "TASK_ALREADY_SUBMITTED"), Set.of(attempts.get(0).get(), attempts.get(1).get()));
        }
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM submission_grading_jobs", Integer.class));
    }

    @Test
    void recoversExpiredLeasesAndIgnoresStaleReplies() {
        var id = flow.submit(lobbyId, taskId, participant.getId(), solution).id();
        var old = store.claim().orElseThrow();
        jdbc.update("UPDATE submission_grading_jobs SET lease_until = now() - interval '1 minute'");
        var recovered = store.claim().orElseThrow();
        assertEquals(old.request(), recovered.request(), "Recovery reuses the exact persisted payload and ID");
        store.save(old, SubmissionGradeStore.failed("STALE", false), true, 1);
        assertEquals(SubmissionGrade.State.QUEUED, store.find(id).orElseThrow().state());
        store.save(recovered, finished(), true, 1);
        assertEquals(finished(), store.find(id).orElseThrow());
        assertTrue(store.claim().isEmpty(), "Terminal results are read from the database, never rerun");
    }

    @Test
    void unfinishedSubmissionsAreOrderedPerUserAcrossLobbiesWithoutBlockingOtherUsers() {
        var first = flow.submit(lobbyId, taskId, participant.getId(), solution).id();
        var secondLobby = lobbies.createLobby("Another session", host, List.of(taskId),
                Set.of(ProgrammingLanguage.JAVA), 4, 15);
        flow.join(participant, secondLobby.getJoinCode());
        flow.start(secondLobby.getId(), host.getId());
        var workspace = flow.openWorkspace(secondLobby.getId(), taskId, participant.getId(), ProgrammingLanguage.JAVA);
        var second = flow.submit(secondLobby.getId(), taskId, participant.getId(), new LobbyRunRequest(
                workspace.taskVersionId(), ProgrammingLanguage.JAVA, solution.files())).id();
        var unrelated = flow.submit(lobbyId, taskId, other.getId(), solution).id();

        var initial = store.claim().orElseThrow();
        assertEquals(first, initial.id());
        store.save(initial, new SubmissionGrade(SubmissionGrade.State.QUEUED, null, null), true, 60);
        assertEquals(unrelated, store.claim().orElseThrow().id(), "Another user's job must get a slot");
        assertTrue(store.claim().isEmpty(), "A queued or running job blocks later jobs of its owner");

        jdbc.update("UPDATE submission_grading_jobs SET next_poll_at = now() WHERE submission_id = ?", first);
        var poll = store.claim().orElseThrow();
        assertEquals(first, poll.id());
        assertTrue(poll.acknowledged());
        store.save(poll, finished(), true, 1);
        assertEquals(second, store.claim().orElseThrow().id(), "Completion admits the owner's next job");
    }

    @Test
    void preservesIdAfterUncertainPostAndPollsOnlyAfterAcknowledgment() {
        flow.submit(lobbyId, taskId, participant.getId(), solution);
        var runner = mock(RunnerSubmissionClient.class);
        var worker = new SubmissionGradeWorker(store, runner);
        when(runner.exchange(any(), eq(false))).thenThrow(new RunnerSubmissionClient.Failure("RUNNER_UNAVAILABLE", true, 5))
                .thenReturn(new SubmissionGrade(SubmissionGrade.State.QUEUED, null, null));
        doReturn(finished()).when(runner).exchange(any(), eq(true));
        worker.poll();
        jdbc.update("UPDATE submission_grading_jobs SET next_poll_at = now()");
        worker.poll();
        jdbc.update("UPDATE submission_grading_jobs SET next_poll_at = now()");
        worker.poll();
        var captured = org.mockito.ArgumentCaptor.forClass(RunnerSubmission.Request.class);
        verify(runner, times(3)).exchange(captured.capture(), anyBoolean());
        assertEquals(1, captured.getAllValues().stream().map(RunnerSubmission.Request::submissionId).distinct().count());
    }

    @Test
    void lostRunnerJobsRequireExplicitRetryWithNewIdAndTheSameSources() {
        var id = flow.submit(lobbyId, taskId, participant.getId(), solution).id();
        var claim = store.claim().orElseThrow();
        store.save(claim, SubmissionGradeStore.failed("RUNNER_JOB_LOST", true), true, 1);
        assertTrue(store.claim().isEmpty());
        flow.finish(lobbyId, host.getId());
        flow.startSubmissionGrading(lobbyId, id, host.getId(), true);
        var retry = store.claim().orElseThrow();
        assertNotEquals(claim.request().submissionId(), retry.request().submissionId());
        assertEquals(claim.request().taskFiles(), retry.request().taskFiles());
        assertEquals(claim.request().submissionFiles(), retry.request().submissionFiles());
        assertFalse(retry.acknowledged());
    }

    @Test
    void legacyGradesCannotBePresentedOrDispatchedAsVerified() {
        var id = flow.submit(lobbyId, taskId, participant.getId(), solution).id();
        jdbc.update("UPDATE submission_grading_jobs SET grading_integrity = NULL WHERE submission_id = ?", id);
        assertTrue(store.claim().isEmpty());
        var grade = flow.submissionGrade(lobbyId, id, participant.getId());
        assertEquals(SubmissionGrade.State.FAILED, grade.state());
        assertEquals("LEGACY_GRADING_UNVERIFIED", grade.error().code());
        assertNull(grade.result());
        jdbc.update("UPDATE lobby_submissions SET public_evaluation = "
                + "'{\"status\":\"ACCEPTED\",\"passedTests\":1,\"totalTests\":1,\"sandboxCpuTimeMs\":1}'::jsonb WHERE id = ?", id);
        flow.finish(lobbyId, host.getId());
        assertNull(flow.submissionReview(lobbyId, id, host.getId()).publicEvaluation());
    }

    @Test
    void legacyTaskRequiresMigrationBeforeRunOrFinalSubmit() {
        jdbc.update("UPDATE lobby_tasks SET java_public_tests = java_public_tests - 'method' WHERE lobby_id = ?", lobbyId);
        assertFalse(flow.workspace(lobbyId, taskId, participant.getId(), ProgrammingLanguage.JAVA).canSubmit());
        assertCode("ISOLATED_TESTS_REQUIRED", () -> flow.prepareRun(lobbyId, taskId, participant.getId(), solution));
        assertCode("ISOLATED_TESTS_REQUIRED", () -> flow.submit(lobbyId, taskId, participant.getId(), solution));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM lobby_submissions", Integer.class));
    }

    @Test
    void rejectsDuplicateCaseIdsAcrossPublicAndHiddenSuites() {
        assertCode("INVALID_JAVA_HIDDEN_TESTS", () -> createTask(new JavaPublicTests("HiddenTests", List.of("public-1"))));
    }

    @Test
    void rankingWaitsForFinalGradesAndClaimsLargeFrozenReports() {
        var entry = flow.submit(lobbyId, taskId, participant.getId(), solution);
        var grading = store.claim().orElseThrow();
        long lobbyTask = jdbc.queryForObject("SELECT lobby_task_id FROM lobby_submissions WHERE id = ?",
                Long.class, entry.id());
        var frozen = Map.of("hidden-suite", "a".repeat(900_000), "public-suite", "a");
        rankings.prepare(lobbyTask, grading.request(), frozen);

        assertTrue(rankings.status(lobbyTask).orElseThrow().pendingGrades());
        assertTrue(rankings.claim().isEmpty());
        flow.finish(lobbyId, host.getId());
        assertTrue(rankings.claim().isEmpty());
        store.save(grading, finished(), true, 0);

        assertFalse(rankings.status(lobbyTask).orElseThrow().pendingGrades());
        var claim = rankings.claim().orElseThrow();
        assertEquals(frozen, claim.suites());
        assertEquals(entry.id(), rankings.entrants(lobbyTask).getFirst().submissionId());
        assertTrue(rankings.claim().isEmpty());
    }

    private Long createTask(JavaPublicTests hidden) {
        return tasks.createTask(host.getId(), new CreateTaskRequest("Task", "Description", TaskDifficulty.EASY,
                List.of(new TaskLanguageRequest(ProgrammingLanguage.JAVA, List.of(
                        new TaskFileRequest("src/Solution.java", TaskFileType.EDITABLE, "public class Solution {}"),
                        new TaskFileRequest("tests/PublicTests.java", TaskFileType.VISIBLE_TEST, "public class PublicTests {}"),
                        new TaskFileRequest("tests/HiddenTests.java", TaskFileType.HIDDEN_TEST, "public class HiddenTests {}")),
                        new JavaPublicTests("PublicTests", List.of("public-1"), method()), hidden))));
    }

    private SubmissionGrade finished() {
        return new SubmissionGrade(SubmissionGrade.State.FINISHED, new SubmissionGrade.Result(
                pl.codelobby.lobby.dto.LobbyRunResponse.Verdict.ACCEPTED, new SubmissionGrade.Counts(1, 1),
                new SubmissionGrade.Counts(1, 1), 12.0, 123L,
                new SubmissionGrade.Benchmark("FAILED", "MEASUREMENT_UNAVAILABLE", null, null, null)), null);
    }

    private void assertCode(String code, org.junit.jupiter.api.function.Executable action) {
        assertEquals(code, assertThrows(ApiException.class, action).getCode());
    }
}
