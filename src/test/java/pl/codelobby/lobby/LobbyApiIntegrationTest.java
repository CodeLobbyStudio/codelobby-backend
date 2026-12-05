package pl.codelobby.lobby;

import com.jayway.jsonpath.JsonPath;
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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import pl.codelobby.auth.JwtService;
import pl.codelobby.auth.User;
import pl.codelobby.auth.UserRepository;
import pl.codelobby.common.error.ApiException;
import pl.codelobby.task.*;
import pl.codelobby.task.dto.*;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Uses an isolated database and real JWT filters; never calls Runner or executes source files. */
@SpringBootTest(properties = {"DB_PASSWORD=unused", "spring.jpa.open-in-view=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class LobbyApiIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired JwtService jwt;
    @Autowired TaskService tasks;
    @Autowired LobbyFlowService flow;
    @Autowired LobbyRepository lobbies;
    @Autowired org.springframework.transaction.support.TransactionTemplate transactions;
    User host, student, outsider;
    String hostToken, studentToken, outsiderToken;
    long first, second;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE app_users CASCADE");
        host = users.saveAndFlush(new User("host-api@example.test", "hash"));
        student = users.saveAndFlush(new User("student-api@example.test", "hash"));
        outsider = users.saveAndFlush(new User("outsider-api@example.test", "hash"));
        hostToken = jwt.generateAccessToken(host);
        studentToken = jwt.generateAccessToken(student);
        outsiderToken = jwt.generateAccessToken(outsider);
        first = task(host, "First");
        second = task(host, "Second");
    }

    @Test
    void createsConfiguredLobbyAtomicallyWithHostAndOrderedTaskSnapshots() throws Exception {
        long id = create("[" + second + "," + first + "]", 20, 120);
        mvc.perform(get("/api/lobbies/{id}", id).header("Authorization", "Bearer " + hostToken))
                .andExpect(status().isOk()).andExpect(jsonPath("$.role").value("HOST"))
                .andExpect(jsonPath("$.status").value("WAITING"))
                .andExpect(jsonPath("$.maxParticipants").value(20)).andExpect(jsonPath("$.durationMinutes").value(120))
                .andExpect(jsonPath("$.members.length()").value(1))
                .andExpect(jsonPath("$.tasks[0].taskId").value(second)).andExpect(jsonPath("$.tasks[0].position").value(0))
                .andExpect(jsonPath("$.tasks[1].taskId").value(first));
        assertEquals(16, jdbc.queryForObject("SELECT count(*) FROM lobby_task_files", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM lobby_members WHERE role='HOST'", Integer.class));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM lobby_languages", Integer.class));
    }

    @Test
    void rejectsUnboundedTaskSnapshotsBeforeReadingOrCopyingTasks() throws Exception {
        String ids = java.util.stream.LongStream.rangeClosed(1, 21).mapToObj(value -> Long.toString(value))
                .collect(java.util.stream.Collectors.joining(",", "[", "]"));
        mvc.perform(post("/api/lobbies").header("Authorization", "Bearer " + hostToken)
                        .contentType(MediaType.APPLICATION_JSON).content(body(ids, 2, 5)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM lobbies", Integer.class));
    }

    @Test
    void rejectsInvalidLimitsSelectionAndForeignTasksWithoutPartialWrites() throws Exception {
        long foreign = task(outsider, "Foreign");
        for (String invalid : List.of(body("[]", 2, 5), body("[" + first + "," + first + "]", 2, 5),
                body("[" + first + ",9223372036854775807]", 2, 5), body("[" + first + "," + foreign + "]", 2, 5),
                body("[" + first + "]", 1, 5), body("[" + first + "]", 21, 5),
                body("[" + first + "]", 2, 4), body("[" + first + "]", 2, 121),
                body("[" + first + "]", 2, 5).replace("[\"JAVA\",\"CPP\"]", "[]"),
                body("[" + first + "]", 2, 5).replace("CPP", "PYTHON"))) {
            int status = mvc.perform(post("/api/lobbies").header("Authorization", "Bearer " + hostToken)
                            .contentType(MediaType.APPLICATION_JSON).content(invalid)).andReturn().getResponse().getStatus();
            assertTrue(status == 400 || status == 403 || status == 404, "Unexpected status: " + status);
            for (String table : List.of("lobbies", "lobby_members", "lobby_tasks", "lobby_task_files", "lobby_languages")) {
                assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class), table);
            }
        }
        mvc.perform(post("/api/lobbies").contentType(MediaType.APPLICATION_JSON).content(body("[" + first + "]", 2, 5)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void joinsIdempotentlyAndRestrictsDetailsAndLifecycleToTheirRoles() throws Exception {
        long id = create("[" + first + "]", 2, 5);
        String code = flow.details(id, host.getId()).joinCode();
        join(studentToken, "  " + code.toLowerCase(java.util.Locale.ROOT) + "  ").andExpect(status().isOk());
        join(studentToken, code).andExpect(status().isOk()).andExpect(jsonPath("$.memberCount").value(2))
                .andExpect(jsonPath("$.members.length()").value(1));
        join(outsiderToken, code).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LOBBY_FULL"));
        join(outsiderToken, "bad!").andExpect(status().isBadRequest());
        mvc.perform(get("/api/lobbies/{id}", id).header("Authorization", "Bearer " + outsiderToken))
                .andExpect(status().isForbidden());
        action(id, "start", studentToken).andExpect(status().isForbidden());
        action(id, "finish", hostToken).andExpect(status().isConflict());
        action(id, "start", hostToken).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));
        var active = flow.details(id, host.getId());
        assertEquals(Duration.ofMinutes(5), Duration.between(active.startedAt(), active.endsAt()));
        action(id, "start", hostToken).andExpect(status().isConflict());
        action(id, "finish", studentToken).andExpect(status().isForbidden());
        action(id, "finish", hostToken).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("FINISHED"));
        action(id, "finish", hostToken).andExpect(status().isOk());
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM lobby_members", Integer.class));
    }

    @Test
    void showsTheWaitingRoomToTwoParticipantsAndRejectsUnknownJoinsAndOnesAfterTheEnd() throws Exception {
        long id = create("[" + first + "]", 3, 5);
        String code = flow.details(id, host.getId()).joinCode();
        mvc.perform(post("/api/users/me").header("Authorization", "Bearer " + studentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"firstName\":\"Anna\",\"lastName\":\"Kowalska\"}"))
                .andExpect(status().isOk());
        // The number comes from a university address Google or GitHub verified.
        jdbc.update("""
                UPDATE app_users SET academic_email = '001234@student.pwr.edu.pl',
                    academic_institution = 'Politechnika Wrocławska', academic_student = TRUE,
                    academic_verified_at = now(), student_number = '001234'
                WHERE id = ?""", student.getId());
        join(studentToken, code).andExpect(status().isOk());
        join(outsiderToken, code).andExpect(status().isOk());
        for (String token : List.of(hostToken, studentToken, outsiderToken)) {
            var response = mvc.perform(get("/api/lobbies/{id}", id).header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.memberCount").value(3))
                    .andExpect(jsonPath("$.tasks[0].taskId").value(first));
            if (token.equals(hostToken)) {
                response.andExpect(jsonPath("$.members.length()").value(3))
                        .andExpect(jsonPath("$.members[1].displayName").value("Anna Kowalska"))
                        .andExpect(jsonPath("$.members[1].email").doesNotExist())
                        .andExpect(jsonPath("$.participantProgress[0].studentNumber").value("001234"))
                        .andExpect(jsonPath("$.participantProgress[1].studentNumber").doesNotExist());
            } else {
                response.andExpect(jsonPath("$.members.length()").value(1))
                        .andExpect(jsonPath("$.members[1]").doesNotExist())
                        .andExpect(jsonPath("$.participantProgress").doesNotExist());
            }
            String json = response.andReturn().getResponse().getContentAsString();
            for (String secret : List.of("password", "private-source-913", "HiddenTests.java")) assertFalse(json.contains(secret));
        }
        User late = users.saveAndFlush(new User("late-api@example.test", "hash"));
        String lateToken = jwt.generateAccessToken(late);
        join(lateToken, code.equals("ZZZZZZZZ") ? "YYYYYYYY" : "ZZZZZZZZ").andExpect(status().isNotFound());
        flow.start(id, host.getId());
        flow.finish(id, host.getId());
        join(lateToken, code).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LOBBY_NOT_WAITING"));
        mvc.perform(get("/api/lobbies/{id}", id).header("Authorization", "Bearer " + hostToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FINISHED"))
                .andExpect(jsonPath("$.participantProgress[0].studentNumber").value("001234"));
        mvc.perform(get("/api/lobbies/{id}", id)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/lobbies/{id}", Long.MAX_VALUE).header("Authorization", "Bearer " + hostToken))
                .andExpect(status().isNotFound());
    }

    @Test
    void concurrentJoinsCannotClaimTheSameLastSeat() throws Exception {
        long id = create("[" + first + "]", 2, 5);
        String code = flow.details(id, host.getId()).joinCode();
        CountDownLatch ready = new CountDownLatch(2), start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var results = List.of(student, outsider).stream().map(user -> pool.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Join barrier timed out");
                try { flow.join(user, code); return "JOINED"; }
                catch (ApiException exception) { return exception.getCode(); }
            })).toList();
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            assertEquals(Set.of("JOINED", "LOBBY_FULL"), Set.of(results.get(0).get(20, TimeUnit.SECONDS), results.get(1).get(20, TimeUnit.SECONDS)));
        }
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM lobby_members", Integer.class));
    }

    @Test
    void freezesEveryLanguageAndHidesAllTestSourcesFromWorkspaceAndDetails() throws Exception {
        long id = create("[" + first + "]", 3, 5);
        flow.join(student, flow.details(id, host.getId()).joinCode());
        String path = "/api/lobbies/" + id + "/tasks/" + first + "/workspace";
        mvc.perform(get(path).header("Authorization", "Bearer " + studentToken)).andExpect(status().isConflict());
        jdbc.update("UPDATE tasks SET title='Changed',description='Changed description' WHERE id=?", first);
        jdbc.update("UPDATE task_files SET content='Changed source' WHERE task_language_id IN (SELECT id FROM task_languages WHERE task_id=?)", first);
        flow.start(id, host.getId());
        for (String language : List.of("JAVA", "CPP")) {
            String json = mvc.perform(get(path).param("language", language).header("Authorization", "Bearer " + studentToken))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.title").value("First"))
                    .andExpect(jsonPath("$.description").value("Original description"))
                    .andExpect(jsonPath("$.files.length()").value(2)).andReturn().getResponse().getContentAsString();
            assertTrue(json.contains("starter " + language));
            for (String secret : List.of("private-source-913", "public-source-814", "HiddenTests.java", "PublicTests.java", "Changed source", "Changed description")) {
                assertFalse(json.contains(secret), language + " leaked " + secret);
            }
        }
        assertNull(flow.details(id, student.getId()).participantProgress());
        mvc.perform(post(path).header("Authorization", "Bearer " + studentToken)).andExpect(status().isOk());
        assertEquals(1, flow.details(id, host.getId()).participantProgress().stream()
                .filter(p -> p.userId().equals(student.getId()) && !p.tasks().isEmpty()).count());
        jdbc.update("UPDATE lobbies SET ends_at=? WHERE id=?", java.sql.Timestamp.from(Instant.now().minusSeconds(1)), id);
        mvc.perform(get(path).header("Authorization", "Bearer " + studentToken)).andExpect(status().isConflict());
        assertEquals(LobbyStatus.FINISHED, flow.details(id, host.getId()).status());
        join(outsiderToken, flow.details(id, host.getId()).joinCode()).andExpect(status().isConflict());
    }

    @Test
    void snapshotsTheTasksReferencesUnderTheKeysTheRunnerReports() throws Exception {
        var references = List.of(
                new pl.codelobby.task.JavaReference("Słaby", false,
                        List.of(new pl.codelobby.task.JavaReference.File("src/Solution.java", "slow"))),
                new pl.codelobby.task.JavaReference("Średni", true,
                        List.of(new pl.codelobby.task.JavaReference.File("src/Solution.java", "medium"))),
                new pl.codelobby.task.JavaReference("Dobry", false,
                        List.of(new pl.codelobby.task.JavaReference.File("src/Solution.java", "fast"))));
        var variants = List.of(ProgrammingLanguage.JAVA, ProgrammingLanguage.CPP).stream().map(language ->
                new TaskLanguageRequest(language, List.of(
                        new TaskFileRequest("src/Solution.java", TaskFileType.EDITABLE, "starter"),
                        new TaskFileRequest("tests/HiddenTests.java", TaskFileType.HIDDEN_TEST, "private")),
                        null, null, language == ProgrammingLanguage.JAVA ? references : null)).toList();
        long ranked = tasks.createTask(host.getId(),
                new CreateTaskRequest("Ranked", "Description", TaskDifficulty.EASY, variants));
        long id = create("[" + ranked + "," + first + "]", 20, 120);

        transactions.executeWithoutResult(status -> {
            var lobbyTasks = lobbies.findById(id).orElseThrow().getTasks();
            var withReferences = lobbyTasks.stream().filter(task -> task.getTaskId() == ranked).findFirst().orElseThrow();
            assertEquals(references, withReferences.getJavaReferences());
            assertEquals(List.of(new SpeedRanking.Slot("R1", "Słaby", false),
                    new SpeedRanking.Slot("MEDIUM", "Średni", true),
                    new SpeedRanking.Slot("R3", "Dobry", false)), SpeedRankingService.slots(withReferences));
            var plain = lobbyTasks.stream().filter(task -> task.getTaskId() == first).findFirst().orElseThrow();
            assertEquals(List.of("SLOW", "MEDIUM", "FAST"),
                    SpeedRankingService.slots(plain).stream().map(SpeedRanking.Slot::key).toList());
        });
    }

    private long task(User author, String title) {
        var variants = List.of(ProgrammingLanguage.JAVA, ProgrammingLanguage.CPP).stream().map(language ->
                new TaskLanguageRequest(language, List.of(
                        new TaskFileRequest("src/Solution.java", TaskFileType.EDITABLE, "starter " + language),
                        new TaskFileRequest("src/Helpers.java", TaskFileType.READ_ONLY, "helper " + language),
                        new TaskFileRequest("tests/PublicTests.java", TaskFileType.VISIBLE_TEST, "public-source-814"),
                        new TaskFileRequest("tests/HiddenTests.java", TaskFileType.HIDDEN_TEST, "private-source-913")))).toList();
        return tasks.createTask(author.getId(), new CreateTaskRequest(title, "Original description", TaskDifficulty.EASY, variants));
    }

    private long create(String ids, int seats, int minutes) throws Exception {
        String json = mvc.perform(post("/api/lobbies").header("Authorization", "Bearer " + hostToken)
                        .contentType(MediaType.APPLICATION_JSON).content(body(ids, seats, minutes)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return JsonPath.<Number>read(json, "$.id").longValue();
    }

    private String body(String ids, int seats, int minutes) {
        return """
                {"name":"Configured lobby","taskIds":%s,"allowedLanguages":["JAVA","CPP"],"maxParticipants":%d,"durationMinutes":%d}
                """.formatted(ids, seats, minutes);
    }

    private ResultActions join(String token, String code) throws Exception {
        return mvc.perform(post("/api/lobbies/join").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"" + code + "\"}"));
    }

    private ResultActions action(long id, String action, String token) throws Exception {
        return mvc.perform(post("/api/lobbies/" + id + "/" + action).header("Authorization", "Bearer " + token));
    }
}
