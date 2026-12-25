package pl.codelobby.lobby;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import pl.codelobby.auth.JwtService;
import pl.codelobby.auth.User;
import pl.codelobby.auth.UserRepository;
import pl.codelobby.common.error.ApiException;
import pl.codelobby.lobby.dto.LobbyDraftRequest;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import pl.codelobby.task.JavaMethod;
import pl.codelobby.task.JavaPublicTests;
import pl.codelobby.task.ProgrammingLanguage;
import pl.codelobby.task.TaskDifficulty;
import pl.codelobby.task.TaskFileType;
import pl.codelobby.task.TaskService;
import pl.codelobby.task.dto.CreateTaskRequest;
import pl.codelobby.task.dto.TaskFileRequest;
import pl.codelobby.task.dto.TaskLanguageRequest;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** What may still change in a lobby after it was created: who is in it and how long it lasts. */
@SpringBootTest(properties = "DB_PASSWORD=unused")
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class LobbyLifecycleIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired JwtService jwt;
    @Autowired TaskService tasks;
    @Autowired LobbyJoinCodeService lobbies;
    @Autowired LobbyFlowService flow;
    @Autowired LobbyRepository lobbyRows;
    @Autowired SpeedRankingStore rankings;
    @Autowired TransactionTemplate transactions;
    User host, student, late, outsider;
    long taskId, lobbyId;
    String code;

    @BeforeEach
    void setUp() {
        // No RESTART IDENTITY: every test gets fresh user ids, so request budgets never carry over.
        jdbc.execute("TRUNCATE app_users CASCADE");
        host = users.saveAndFlush(new User("host-life@example.test", "hash"));
        student = users.saveAndFlush(new User("student-life@example.test", "hash"));
        late = users.saveAndFlush(new User("late-life@example.test", "hash"));
        outsider = users.saveAndFlush(new User("outsider-life@example.test", "hash"));
        taskId = tasks.createTask(host.getId(), new CreateTaskRequest("Task", "Description", TaskDifficulty.EASY,
                List.of(new TaskLanguageRequest(ProgrammingLanguage.JAVA, List.of(
                        new TaskFileRequest("src/Solution.java", TaskFileType.EDITABLE, "public class Solution {}"),
                        new TaskFileRequest("tests/PublicTests.java", TaskFileType.VISIBLE_TEST, "public class PublicTests {}"),
                        new TaskFileRequest("tests/HiddenTests.java", TaskFileType.HIDDEN_TEST, "public class HiddenTests {}")),
                        new JavaPublicTests("PublicTests", List.of("public-1"), method()),
                        new JavaPublicTests("HiddenTests", List.of("hidden-1"), method())))));
        lobby(3, 15);
        flow.join(student, code);
    }

    // Joining late

    @Test
    void aLateParticipantJoinsTheRunningSessionAndKeepsItsEnd() throws Exception {
        var started = flow.start(lobbyId, host.getId());
        long before = version();

        join(late).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.role").value("PARTICIPANT"))
                .andExpect(jsonPath("$.memberCount").value(3))
                .andExpect(jsonPath("$.members.length()").value(1))
                .andExpect(jsonPath("$.participantProgress").doesNotExist());

        var hosts = flow.details(lobbyId, host.getId());
        assertEquals(started.endsAt().toEpochMilli(), hosts.endsAt().toEpochMilli(), "The end is the same for everyone");
        assertEquals(15, hosts.durationMinutes());
        assertTrue(hosts.version() > before, "The host's page hears of it");
        assertEquals(List.of(student.getId(), late.getId()), hosts.participantProgress().stream()
                .map(progress -> progress.userId()).toList());
        // Joining again changes nothing.
        join(late).andExpect(status().isOk());
        assertEquals(hosts.version(), version());
    }

    @Test
    void aLateParticipantsWorkIsCollectedAndGradedLikeTheOthers() {
        flow.start(lobbyId, host.getId());
        flow.join(late, code);
        // One opens the task and writes, the other joined late and never opened it.
        var workspace = flow.openWorkspace(lobbyId, taskId, late.getId(), ProgrammingLanguage.JAVA);
        assertTrue(workspace.canSubmit());
        var written = new LobbyRunRequest(workspace.taskVersionId(), ProgrammingLanguage.JAVA,
                List.of(new LobbyRunRequest.File("src/Solution.java", "public class Solution { int late; }")));
        flow.saveDraft(lobbyId, taskId, late.getId(), new LobbyDraftRequest(0L, written));

        flow.finish(lobbyId, host.getId());

        var collected = flow.listSubmissions(lobbyId, host.getId());
        assertEquals(List.of(late.getId()), collected.stream().map(submission -> submission.userId()).toList());
        assertEquals(written.files(), flow.submissionFiles(lobbyId, collected.getFirst().id(), host.getId()));
        assertEquals(1, flow.lobbyGrades(lobbyId, host.getId()).size());
        assertEquals(2, flow.details(lobbyId, host.getId()).participantProgress().size());
    }

    @Test
    void lateJoiningNeedsAFreeSeatAndASessionThatStillRuns() throws Exception {
        flow.start(lobbyId, host.getId());
        flow.join(late, code);
        join(outsider).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LOBBY_FULL"));

        lobby(3, 15);
        flow.start(lobbyId, host.getId());
        // Past its end the session is over, also before the deadline worker closes it.
        jdbc.update("UPDATE lobbies SET ends_at = now() - interval '1 minute' WHERE id = ?", lobbyId);
        join(outsider).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LOBBY_NOT_WAITING"));
        flow.finishExpired(lobbyId);
        join(outsider).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LOBBY_NOT_WAITING"));
        assertEquals(1, members());
    }

    @Test
    void theLastSeatOfARunningSessionGoesToOnePerson() throws Exception {
        flow.start(lobbyId, host.getId());
        CountDownLatch ready = new CountDownLatch(2), start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var results = List.of(late, outsider).stream().map(user -> pool.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Join barrier timed out");
                return outcome(() -> flow.join(user, code));
            })).toList();
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            assertEquals(Set.of("OK", "LOBBY_FULL"),
                    Set.of(results.get(0).get(20, TimeUnit.SECONDS), results.get(1).get(20, TimeUnit.SECONDS)));
        }
        assertEquals(3, members());
    }

    @Test
    void joiningWhileTheHostEndsTheSessionIsRefused() throws Exception {
        flow.start(lobbyId, host.getId());
        assertEquals("LOBBY_NOT_WAITING", during(() -> flow.finish(lobbyId, host.getId()), () -> flow.join(late, code)));
        assertEquals(2, members());
    }

    // More time

    @Test
    void theHostAddsTimeForEveryoneAndTheDurationGrowsWithTheEnd() throws Exception {
        var started = flow.start(lobbyId, host.getId());
        long before = version();

        extend(host, "{\"minutes\":5}").andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("HOST"))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.durationMinutes").value(20));

        var seen = flow.details(lobbyId, student.getId());
        assertEquals(started.endsAt().plusSeconds(5 * 60).toEpochMilli(), seen.endsAt().toEpochMilli());
        assertEquals(started.startedAt().toEpochMilli(), seen.startedAt().toEpochMilli());
        assertEquals(20, seen.durationMinutes());
        assertEquals(before + 1, seen.version(), "One change, one event for the members' pages");
        assertEquals(seen.endsAt(), flow.workspace(lobbyId, taskId, student.getId(), ProgrammingLanguage.JAVA).endsAt());
    }

    @Test
    void aSessionLastsAtMostFourHoursInAll() throws Exception {
        lobby(3, 120);
        flow.start(lobbyId, host.getId());
        flow.extend(lobbyId, host.getId(), 60);
        var longest = flow.extend(lobbyId, host.getId(), 60);
        assertEquals(240, longest.durationMinutes());

        extend(host, "{\"minutes\":1}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("LOBBY_TIME_LIMIT"));

        var unchanged = flow.details(lobbyId, host.getId());
        assertEquals(240, unchanged.durationMinutes());
        assertEquals(java.time.Duration.ofMinutes(240),
                java.time.Duration.between(unchanged.startedAt(), unchanged.endsAt()));
    }

    @Test
    void onlyTheHostAddsTimeAndOnlyToARunningSession() throws Exception {
        extend(host, "{\"minutes\":5}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("LOBBY_NOT_ACTIVE"));
        flow.start(lobbyId, host.getId());
        extend(student, "{\"minutes\":5}").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("LOBBY_HOST_REQUIRED"));
        extend(outsider, "{\"minutes\":5}").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("LOBBY_ACCESS_DENIED"));
        for (String invalid : List.of("{\"minutes\":0}", "{\"minutes\":-5}", "{\"minutes\":61}", "{}", "{\"minutes\":null}")) {
            extend(host, invalid).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
        mvc.perform(post("/api/lobbies/{id}/extend", lobbyId).contentType(MediaType.APPLICATION_JSON)
                .content("{\"minutes\":5}")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/lobbies/{id}/extend", Long.MAX_VALUE).header("Authorization", bearer(host))
                .contentType(MediaType.APPLICATION_JSON).content("{\"minutes\":5}")).andExpect(status().isNotFound());
        assertEquals(15, flow.details(lobbyId, host.getId()).durationMinutes());

        // Past its end the session cannot come back, closed by the worker or not yet.
        jdbc.update("UPDATE lobbies SET ends_at = now() - interval '1 minute' WHERE id = ?", lobbyId);
        extend(host, "{\"minutes\":5}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("LOBBY_NOT_ACTIVE"));
        flow.finishExpired(lobbyId);
        extend(host, "{\"minutes\":5}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("LOBBY_NOT_ACTIVE"));
    }

    @Test
    void timeAddedJustBeforeTheEndKeepsTheSessionFromBeingClosed() throws Exception {
        flow.start(lobbyId, host.getId());
        flow.openWorkspace(lobbyId, taskId, student.getId(), ProgrammingLanguage.JAVA);
        jdbc.update("UPDATE lobbies SET ends_at = now() + interval '2 seconds' WHERE id = ?", lobbyId);

        // The worker found the session at its old end while the host's change was being written.
        during(() -> {
            var extended = flow.extend(lobbyId, host.getId(), 5);
            sleepPast(extended.endsAt().minusSeconds(5 * 60));
            return extended;
        }, () -> {
            flow.finishExpired(lobbyId);
            return null;
        });

        assertEquals(LobbyStatus.ACTIVE, flow.details(lobbyId, host.getId()).status());
        assertEquals("ACTIVE", jdbc.queryForObject("SELECT status FROM lobbies WHERE id = ?", String.class, lobbyId));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM lobby_submissions", Integer.class));
    }

    @Test
    void timeCannotBeAddedOnceTheWorkerIsClosingTheSession() throws Exception {
        flow.start(lobbyId, host.getId());
        String outcome = during(() -> {
            jdbc.update("UPDATE lobbies SET ends_at = now() - interval '1 minute' WHERE id = ?", lobbyId);
            flow.finishExpired(lobbyId);
            return null;
        }, () -> flow.extend(lobbyId, host.getId(), 5));
        assertEquals("LOBBY_NOT_ACTIVE", outcome);
        assertEquals("FINISHED", jdbc.queryForObject("SELECT status FROM lobbies WHERE id = ?", String.class, lobbyId));
    }

    // Deleting

    @Test
    void theHostDeletesAWaitingLobbyWithEverythingThatBelongsToIt() throws Exception {
        long lobbyTask = jdbc.queryForObject("SELECT id FROM lobby_tasks WHERE lobby_id = ?", Long.class, lobbyId);
        transactions.executeWithoutResult(status -> rankings.prepare(lobbyTask,
                RunnerSubmission.prepare(lobbyRows.findById(lobbyId).orElseThrow().getTasks().getFirst(),
                        List.of(new LobbyRunRequest.File("src/Solution.java", "public class Solution {}"))),
                java.util.Map.of("hidden-suite", "a")));
        long deleted = lobbyId;
        lobby(3, 15);

        mvc.perform(delete("/api/lobbies/{id}", deleted).header("Authorization", bearer(host)))
                .andExpect(status().isNoContent()).andExpect(content().string(""));

        for (User member : List.of(host, student)) {
            mvc.perform(get("/api/lobbies/{id}", deleted).header("Authorization", bearer(member)))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("LOBBY_NOT_FOUND"));
        }
        assertTrue(flow.listForMember(student.getId()).isEmpty());
        // The host's other lobby and the task itself stay.
        assertEquals(List.of(lobbyId), flow.listForMember(host.getId()).stream().map(lobby -> lobby.id()).toList());
        for (String table : List.of("lobbies", "lobby_members", "lobby_languages", "lobby_tasks")) {
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class), table);
        }
        assertEquals(3, jdbc.queryForObject("SELECT count(*) FROM lobby_task_files", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM lobby_task_speed_rankings", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM tasks", Integer.class));
        mvc.perform(delete("/api/lobbies/{id}", deleted).header("Authorization", bearer(host)))
                .andExpect(status().isNotFound());
    }

    @Test
    void onlyTheHostDeletesAndOnlyBeforeTheStart() throws Exception {
        mvc.perform(delete("/api/lobbies/{id}", lobbyId)).andExpect(status().isUnauthorized());
        mvc.perform(delete("/api/lobbies/{id}", lobbyId).header("Authorization", bearer(student)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("LOBBY_HOST_REQUIRED"));
        mvc.perform(delete("/api/lobbies/{id}", lobbyId).header("Authorization", bearer(outsider)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("LOBBY_ACCESS_DENIED"));
        flow.start(lobbyId, host.getId());
        mvc.perform(delete("/api/lobbies/{id}", lobbyId).header("Authorization", bearer(host)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LOBBY_ALREADY_STARTED"));
        flow.finish(lobbyId, host.getId());
        mvc.perform(delete("/api/lobbies/{id}", lobbyId).header("Authorization", bearer(host)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LOBBY_ALREADY_STARTED"));
        assertEquals(2, members());
    }

    @Test
    void joiningAndStartingWaitForTheDeletionAndFindNoLobby() throws Exception {
        assertEquals("LOBBY_NOT_FOUND", during(() -> remove(lobbyId), () -> flow.join(late, code)));
        lobby(3, 15);
        assertEquals("LOBBY_NOT_FOUND", during(() -> remove(lobbyId), () -> flow.start(lobbyId, host.getId())));
        lobby(3, 15);
        assertEquals("LOBBY_ALREADY_STARTED", during(() -> flow.start(lobbyId, host.getId()), () -> remove(lobbyId)));
        assertEquals(1, members());
    }

    @Test
    void theDatabaseItselfRefusesToDeleteALobbyWithSomebodysWork() {
        flow.start(lobbyId, host.getId());
        var workspace = flow.openWorkspace(lobbyId, taskId, student.getId(), ProgrammingLanguage.JAVA);
        flow.submit(lobbyId, taskId, student.getId(), new LobbyRunRequest(workspace.taskVersionId(),
                ProgrammingLanguage.JAVA, List.of(new LobbyRunRequest.File("src/Solution.java", "class Solution {}"))));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                () -> jdbc.update("DELETE FROM lobbies WHERE id = ?", lobbyId));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM lobby_submissions", Integer.class));
    }

    // Leaving

    @Test
    void aParticipantLeavesTheWaitingRoomAndMayComeBack() throws Exception {
        lobby(2, 15);
        flow.join(student, code);
        assertEquals("LOBBY_FULL", outcome(() -> flow.join(late, code)));
        long before = version();

        leave(student).andExpect(status().isNoContent()).andExpect(content().string(""));

        assertEquals(before + 1, version(), "The host's page hears of it");
        var hosts = flow.details(lobbyId, host.getId());
        assertEquals(1, hosts.memberCount());
        assertTrue(hosts.participantProgress().isEmpty());
        mvc.perform(get("/api/lobbies/{id}", lobbyId).header("Authorization", bearer(student)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("LOBBY_ACCESS_DENIED"));
        leave(student).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("LOBBY_ACCESS_DENIED"));

        // The seat is free for anybody with the code, the same person too.
        join(student).andExpect(status().isOk());
        assertEquals(2, members());
    }

    @Test
    void theHostCannotLeaveAndNobodyLeavesAfterTheStart() throws Exception {
        leave(host).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LOBBY_HOST_CANNOT_LEAVE"));
        leave(outsider).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("LOBBY_ACCESS_DENIED"));
        mvc.perform(delete("/api/lobbies/{id}/members/me", lobbyId)).andExpect(status().isUnauthorized());
        mvc.perform(delete("/api/lobbies/{id}/members/me", Long.MAX_VALUE).header("Authorization", bearer(student)))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("LOBBY_NOT_FOUND"));

        flow.start(lobbyId, host.getId());
        leave(student).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LOBBY_ALREADY_STARTED"));
        flow.finish(lobbyId, host.getId());
        leave(student).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LOBBY_ALREADY_STARTED"));
        assertEquals(2, members());
    }

    @Test
    void leavingAtTheMomentOfTheStartIsDecidedByTheLobbysLock() throws Exception {
        assertEquals("LOBBY_ALREADY_STARTED", during(() -> flow.start(lobbyId, host.getId()), () -> {
            flow.leave(lobbyId, student.getId());
            return null;
        }));
        assertEquals(2, members());

        // The seat that has just been left goes to the one who was waiting for it.
        lobby(2, 15);
        flow.join(student, code);
        assertEquals("OK", during(() -> {
            flow.leave(lobbyId, student.getId());
            return null;
        }, () -> flow.join(late, code)));
        assertEquals(List.of(late.getId()), flow.details(lobbyId, host.getId()).participantProgress().stream()
                .map(progress -> progress.userId()).toList());
    }

    private ResultActions leave(User user) throws Exception {
        return mvc.perform(delete("/api/lobbies/{id}/members/me", lobbyId).header("Authorization", bearer(user)));
    }

    private Object remove(long id) {
        flow.delete(id, host.getId());
        return null;
    }

    private ResultActions extend(User user, String body) throws Exception {
        return mvc.perform(post("/api/lobbies/{id}/extend", lobbyId).header("Authorization", bearer(user))
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static void sleepPast(java.time.Instant moment) {
        try {
            while (java.time.Instant.now().isBefore(moment.plusMillis(100))) Thread.sleep(50);
        } catch (InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
        }
    }

    private void lobby(int seats, int minutes) {
        var lobby = lobbies.createLobby("Session", host, List.of(taskId), Set.of(ProgrammingLanguage.JAVA), seats, minutes);
        lobbyId = lobby.getId();
        code = lobby.getJoinCode();
    }

    private long version() {
        return jdbc.queryForObject("SELECT version FROM lobbies WHERE id = ?", Long.class, lobbyId);
    }

    private int members() {
        return jdbc.queryForObject("SELECT count(*) FROM lobby_members WHERE lobby_id = ?", Integer.class, lobbyId);
    }

    private ResultActions join(User user) throws Exception {
        return mvc.perform(post("/api/lobbies/join").header("Authorization", bearer(user))
                .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"" + code + "\"}"));
    }

    private String bearer(User user) {
        return "Bearer " + jwt.generateAccessToken(user);
    }

    /**
     * Runs the first change in a transaction that is still open when the second one is asked for, so
     * the second has to wait for the lobby's row and decide on what the first one left behind.
     */
    private String during(Supplier<?> first, Supplier<?> second) throws Exception {
        try (var pool = Executors.newSingleThreadExecutor()) {
            var waiting = transactions.execute(status -> {
                first.get();
                var asked = pool.submit(() -> outcome(second));
                assertThrows(java.util.concurrent.TimeoutException.class, () -> asked.get(400, TimeUnit.MILLISECONDS),
                        "The second change waits for the first one's transaction");
                return asked;
            });
            return waiting.get(20, TimeUnit.SECONDS);
        }
    }

    private static String outcome(Supplier<?> action) {
        try {
            action.get();
            return "OK";
        } catch (ApiException refused) {
            return refused.getCode();
        }
    }

    private static JavaMethod method() {
        return new JavaMethod("Solution", "countVowels", List.of("String"), "int");
    }
}
