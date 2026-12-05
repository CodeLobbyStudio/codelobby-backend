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
import pl.codelobby.lobby.dto.LobbyDraftRequest;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import pl.codelobby.lobby.dto.LobbySubmissionGrade;
import pl.codelobby.lobby.dto.LobbySubmissionSummary;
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
    @Autowired SpeedRankingService rankingViews;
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
        assertCode("RESULTS_NOT_PUBLISHED", () -> flow.submissionGrade(lobbyId, submitted.id(), participant.getId()));
        assertEquals(SubmissionGrade.State.QUEUED, flow.submissionGrade(lobbyId, submitted.id(), host.getId()).state());
        var ownTask = flow.details(lobbyId, participant.getId()).tasks().getFirst();
        assertTrue(ownTask.submitted());
        assertEquals(submitted.id(), ownTask.ownSubmissionId());
        assertNull(flow.details(lobbyId, other.getId()).tasks().getFirst().ownSubmissionId());
        assertNull(flow.details(lobbyId, host.getId()).tasks().getFirst().ownSubmissionId());
        assertCode("SUBMISSION_ACCESS_DENIED", () -> flow.submissionGrade(lobbyId, submitted.id(), other.getId()));
        assertCode("LOBBY_NOT_FINISHED", () -> flow.submissionReview(lobbyId, submitted.id(), host.getId()));
        flow.finish(lobbyId, host.getId());
        assertEquals(solution.files(), flow.submissionReview(lobbyId, submitted.id(), host.getId()).files());
        // Its author sees it too, and only their own; nobody else does.
        assertEquals(solution.files(), flow.submissionReview(lobbyId, submitted.id(), participant.getId()).files());
        assertEquals(List.of(submitted.id()), flow.listSubmissions(lobbyId, participant.getId()).stream()
                .map(LobbySubmissionSummary::id).toList());
        assertCode("SUBMISSION_ACCESS_DENIED", () -> flow.submissionReview(lobbyId, submitted.id(), other.getId()));
        assertTrue(flow.listSubmissions(lobbyId, other.getId()).stream().noneMatch(item -> item.id().equals(submitted.id())));
        assertThrows(ApiException.class, () -> flow.submissionFiles(lobbyId, submitted.id(), participant.getId()));
    }

    @Test
    void gradingLimitStartsWhenTheRunnerStartsTheJobNotWhileItWaitsInAQueue() {
        var submitted = flow.submit(lobbyId, taskId, participant.getId(), solution);
        assertTrue(minutesToDeadline(submitted.id()) > 60, "a queued job may wait for the Runner up to two hours");
        var claim = store.claim().orElseThrow();
        store.save(claim, new SubmissionGrade(SubmissionGrade.State.QUEUED, null, null), false, 0);
        assertTrue(minutesToDeadline(submitted.id()) > 60, "Runner backpressure keeps the queue limit");
        claim = store.claim().orElseThrow();
        store.save(claim, new SubmissionGrade(SubmissionGrade.State.QUEUED, null, null), true, 0);
        assertTrue(minutesToDeadline(submitted.id()) > 60, "waiting in the Runner's own queue keeps the queue limit");
        claim = store.claim().orElseThrow();
        store.save(claim, new SubmissionGrade(SubmissionGrade.State.RUNNING, null, null), true, 0);
        double started = minutesToDeadline(submitted.id());
        assertTrue(started > 9 && started <= 10, "grading gets ten minutes once the Runner starts it: " + started);
        claim = store.claim().orElseThrow();
        store.save(claim, new SubmissionGrade(SubmissionGrade.State.RUNNING, null, null), true, 0);
        assertTrue(minutesToDeadline(submitted.id()) <= started, "later polls do not extend the limit");
    }

    private double minutesToDeadline(long submissionId) {
        return jdbc.queryForObject("SELECT extract(epoch FROM deadline_at - now()) / 60 FROM submission_grading_jobs "
                + "WHERE submission_id = ?", Double.class, submissionId);
    }

    @Test
    void finalizesTheLatestDraftExactlyOnceAndPublishesOnlyToItsOwner() {
        var edited = new LobbyRunRequest(solution.taskVersionId(), ProgrammingLanguage.JAVA,
                List.of(new LobbyRunRequest.File("src/Solution.java", "public class Solution { int saved; }")));
        assertEquals(1L, flow.saveDraft(lobbyId, taskId, participant.getId(), new LobbyDraftRequest(0L, edited)));
        assertCode("DRAFT_VERSION_MISMATCH", () ->
                flow.saveDraft(lobbyId, taskId, participant.getId(), new LobbyDraftRequest(0L, solution)));
        var resumed = flow.openWorkspace(lobbyId, taskId, participant.getId(), ProgrammingLanguage.JAVA);
        assertEquals(1L, resumed.draftRevision());
        assertEquals(edited.files().getFirst().content(), resumed.files().getFirst().content());

        jdbc.update("UPDATE lobbies SET ends_at = now() - interval '1 second' WHERE id = ?", lobbyId);
        flow.finishExpired(lobbyId);
        flow.finishExpired(lobbyId);
        var submission = flow.listSubmissions(lobbyId, host.getId()).getFirst();
        assertEquals(1, flow.listSubmissions(lobbyId, host.getId()).size());
        assertEquals(edited.files(), flow.submissionFiles(lobbyId, submission.id(), host.getId()));
        assertCode("LOBBY_NOT_ACTIVE", () -> flow.saveDraft(lobbyId, taskId, participant.getId(),
                new LobbyDraftRequest(1L, solution)));
        assertCode("RESULTS_PENDING", () -> flow.publishResults(lobbyId, host.getId()));
        var claim = store.claim().orElseThrow();
        store.save(claim, finished(), true, 0);
        // The list of grades leaves the tests out; the host's grade of one solution has them.
        assertEquals(List.of(new LobbySubmissionGrade(submission.id(), finished().withoutTests())),
                flow.lobbyGrades(lobbyId, host.getId()));
        assertEquals(finished(), flow.submissionGrade(lobbyId, submission.id(), host.getId()));
        assertEquals(2, flow.submissionGrade(lobbyId, submission.id(), host.getId()).result().tests().size());
        assertThrows(ApiException.class, () -> flow.lobbyGrades(lobbyId, participant.getId()));
        assertCode("LOBBY_HOST_REQUIRED", () -> flow.publishResults(lobbyId, participant.getId()));
        assertCode("RESULTS_NOT_PUBLISHED", () -> flow.submissionGrade(lobbyId, submission.id(), participant.getId()));
        assertTrue(flow.publishResults(lobbyId, host.getId()).resultsPublished());
        var own = flow.submissionGrade(lobbyId, submission.id(), participant.getId());
        assertEquals(finished().withoutHiddenTests(), own);
        assertEquals(1, own.result().tests().size());
        assertFalse(own.result().tests().getFirst().hidden());
        assertEquals(finished().result().hiddenTests(), own.result().hiddenTests());
        assertCode("SUBMISSION_ACCESS_DENIED", () -> flow.submissionGrade(lobbyId, submission.id(), other.getId()));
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
        var grade = flow.submissionGrade(lobbyId, id, host.getId());
        assertEquals(SubmissionGrade.State.FAILED, grade.state());
        assertEquals("LEGACY_GRADING_UNVERIFIED", grade.error().code());
        assertNull(grade.result());
        jdbc.update("UPDATE lobby_submissions SET public_evaluation = "
                + "'{\"status\":\"ACCEPTED\",\"passedTests\":1,\"totalTests\":1,\"sandboxCpuTimeMs\":1}'::jsonb WHERE id = ?", id);
        flow.finish(lobbyId, host.getId());
        assertNull(flow.submissionReview(lobbyId, id, host.getId()).publicEvaluation());
    }

    @Test
    void rerunGradesEverySolutionAgainOnItsFrozenTests() {
        var id = flow.submit(lobbyId, taskId, participant.getId(), solution).id();
        flow.finish(lobbyId, host.getId());
        assertCode("EVALUATION_NOT_REQUESTED", () -> flow.rerunEvaluation(lobbyId, host.getId()));
        flow.requestEvaluation(lobbyId, host.getId());
        assertCode("RESULTS_PENDING", () -> flow.rerunEvaluation(lobbyId, host.getId()));
        var first = store.claim().orElseThrow();
        store.save(first, finished(), true, 0);
        assertCode("LOBBY_HOST_REQUIRED", () -> flow.rerunEvaluation(lobbyId, participant.getId()));

        flow.rerunEvaluation(lobbyId, host.getId());
        assertEquals(SubmissionGrade.State.QUEUED, flow.submissionGrade(lobbyId, id, host.getId()).state());
        var again = store.claim().orElseThrow();
        assertEquals(id, again.id());
        assertNotEquals(first.request().submissionId(), again.request().submissionId(), "A new Runner attempt");
        assertEquals(first.request().testSuites(), again.request().testSuites(), "The tests frozen at submission");
        assertEquals(first.request().submissionFiles(), again.request().submissionFiles());
        // The results wait for the new grades.
        assertCode("RESULTS_PENDING", () -> flow.publishResults(lobbyId, host.getId()));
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
        assertTrue(rankings.claim().isEmpty(), "Measuring waits for the host's Uruchom testy");
        assertCode("LOBBY_HOST_REQUIRED", () -> flow.requestEvaluation(lobbyId, participant.getId()));
        assertTrue(flow.requestEvaluation(lobbyId, host.getId()).evaluationRequested());
        var claim = rankings.claim().orElseThrow();
        assertEquals(frozen, claim.suites());
        assertEquals(entry.id(), rankings.entrants(lobbyTask).getFirst().submissionId());
        assertTrue(rankings.claim().isEmpty());
        assertTrue(rankingViews.list(lobbyId, participant.getId()).isEmpty());
        assertCode("RESULTS_PENDING", () -> flow.publishResults(lobbyId, host.getId()));

        rankings.save(claim, new SpeedRanking.Result(12, 0, 1.05,
                List.of(new SpeedRanking.Entry(entry.id(), 1, 1, 25.0, 0.9, 0.8, 1.0, "FASTER")),
                null, List.of(new SpeedRanking.Reference("MEDIUM", 30.0, 1, 1, 1, "EQUIVALENT")), 42L), true, 0);
        var hostView = rankingViews.list(lobbyId, host.getId()).getFirst();
        assertEquals(1, hostView.entries().size());
        // The Runner's relation to the anchor and the round order seed reach the views unchanged.
        assertEquals("FASTER", hostView.entries().getFirst().relation());
        assertEquals(participant.getId(), hostView.entries().getFirst().userId());
        assertEquals("EQUIVALENT", hostView.references().getFirst().relation());
        assertEquals(42L, hostView.seed());
        assertEquals(12, hostView.rounds());
        flow.publishResults(lobbyId, host.getId());
        var participantRows = rankingViews.list(lobbyId, participant.getId()).getFirst();
        assertEquals(participant.getId(), participantRows.entries().getFirst().userId());
        assertTrue(participantRows.entries().getFirst().mine());
        assertEquals("FASTER", participantRows.entries().getFirst().relation());
        assertEquals("EQUIVALENT", participantRows.references().getFirst().relation());
        assertNull(participantRows.editor());
        // Others see the same row, but not whose it is.
        var otherRow = rankingViews.list(lobbyId, other.getId()).getFirst().entries().getFirst();
        assertNull(otherRow.userId());
        assertFalse(otherRow.mine());
        assertEquals("FASTER", otherRow.relation());
        assertCode("RESULTS_ALREADY_PUBLISHED", () -> flow.requestEvaluation(lobbyId, host.getId()));
    }

    @Test
    void uruchomTestyMeasuresAgainAfterAnUnavailableRanking() {
        var entry = flow.submit(lobbyId, taskId, participant.getId(), solution);
        var grading = store.claim().orElseThrow();
        long lobbyTask = jdbc.queryForObject("SELECT lobby_task_id FROM lobby_submissions WHERE id = ?",
                Long.class, entry.id());
        rankings.prepare(lobbyTask, grading.request(), Map.of("hidden-suite", "a"));
        assertCode("LOBBY_NOT_FINISHED", () -> flow.requestEvaluation(lobbyId, host.getId()));
        flow.finish(lobbyId, host.getId());
        store.save(grading, finished(), true, 0);
        flow.requestEvaluation(lobbyId, host.getId());

        rankings.save(rankings.claim().orElseThrow(),
                new SpeedRanking.Result(0, 0, null, List.of(), "RANKING_ENGINE_UNAVAILABLE"), true, 0);
        assertTrue(rankings.claim().isEmpty(), "An unavailable result is final until the host asks again");
        flow.requestEvaluation(lobbyId, host.getId());
        assertTrue(rankings.claim().isPresent(), "Uruchom testy measures the ranking again");
    }

    @Test
    void gradesAHiddenOnlyTaskAndKeepsItsTestsOutOfTheWorkspace() {
        var signature = new JavaMethod("Solution", "group", List.of("int[][]"), "HashMap");
        long hiddenTaskId = tasks.createTask(host.getId(), new CreateTaskRequest(
                "Matrix", "Group matrix rows", TaskDifficulty.EASY,
                List.of(new TaskLanguageRequest(ProgrammingLanguage.JAVA, List.of(
                        new TaskFileRequest("src/Solution.java", TaskFileType.EDITABLE,
                                "public class Solution {}"),
                        new TaskFileRequest("tests/HiddenTests.java", TaskFileType.HIDDEN_TEST,
                                "public class HiddenTests {}")),
                        null, new JavaPublicTests("HiddenTests", List.of("hidden-matrix"), signature)))));
        var lobby = lobbies.createLobby("Private cases", host, List.of(hiddenTaskId),
                Set.of(ProgrammingLanguage.JAVA), 4, 15);
        flow.join(participant, lobby.getJoinCode());
        flow.start(lobby.getId(), host.getId());

        var workspace = flow.openWorkspace(lobby.getId(), hiddenTaskId, participant.getId(), ProgrammingLanguage.JAVA);
        assertTrue(workspace.canSubmit());
        assertTrue(workspace.publicTests().isEmpty());
        assertEquals(List.of("src/Solution.java"), workspace.files().stream().map(file -> file.path()).toList());
        var edits = new LobbyRunRequest(workspace.taskVersionId(), ProgrammingLanguage.JAVA, solution.files());
        assertCode("PUBLIC_TESTS_NOT_CONFIGURED",
                () -> flow.prepareRun(lobby.getId(), hiddenTaskId, participant.getId(), edits));

        var submission = flow.submit(lobby.getId(), hiddenTaskId, participant.getId(), edits);
        var suites = store.claim().orElseThrow().request().testSuites();
        assertEquals(List.of("HIDDEN"), suites.stream().map(RunnerSubmission.Suite::visibility).toList());
        assertEquals(signature, suites.getFirst().execution().method());
        flow.finish(lobby.getId(), host.getId());
        var review = flow.submissionReview(lobby.getId(), submission.id(), host.getId());
        assertFalse(review.hasPublicTests());
        // The host sees the task as the participant did, without the test sources.
        assertEquals("Matrix", review.title());
        assertEquals("Group matrix rows", review.description());
        assertEquals(List.of("src/Solution.java"), review.taskFiles().stream().map(file -> file.path()).toList());
        assertTrue(review.publicTestIds().isEmpty());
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
                new SubmissionGrade.Benchmark("FAILED", "MEASUREMENT_UNAVAILABLE", null, null, null),
                List.of(new SubmissionGrade.Case("public-1", false,
                                pl.codelobby.lobby.dto.LobbyRunResponse.TestVerdict.ACCEPTED, null, null, null),
                        new SubmissionGrade.Case("hidden-1", true,
                                pl.codelobby.lobby.dto.LobbyRunResponse.TestVerdict.ACCEPTED, null, null, null)), 4000), null);
    }

    private void assertCode(String code, org.junit.jupiter.api.function.Executable action) {
        assertEquals(code, assertThrows(ApiException.class, action).getCode());
    }
}
