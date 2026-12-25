package pl.codelobby.lobby;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import pl.codelobby.auth.JwtService;
import pl.codelobby.auth.User;
import pl.codelobby.auth.UserRepository;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import pl.codelobby.task.*;
import pl.codelobby.task.dto.*;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Lobby versions from the database triggers, through LISTEN/NOTIFY, to a real event stream. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"DB_PASSWORD=unused", "app.lobby-events.ping=PT1S"})
@ActiveProfiles("test")
@Testcontainers
class LobbyEventsIntegrationTest {
    private static final Pattern VERSION = Pattern.compile("\"version\":(\\d+)");

    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired JwtService jwt;
    @Autowired TaskService tasks;
    @Autowired LobbyJoinCodeService lobbies;
    @Autowired LobbyFlowService flow;
    @Autowired SubmissionGradeStore grades;
    @Autowired SpeedRankingStore rankings;
    @Autowired LobbyEvents events;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final List<InputStream> open = new ArrayList<>();
    User host, participant, outsider;
    long taskId, lobbyId;

    @BeforeEach
    void setUp() throws Exception {
        // No RESTART IDENTITY: every test gets fresh user ids, so request budgets never carry over.
        jdbc.execute("TRUNCATE app_users CASCADE");
        host = users.saveAndFlush(new User("events-host@example.test", "hash"));
        participant = users.saveAndFlush(new User("events-student@example.test", "hash"));
        outsider = users.saveAndFlush(new User("events-outsider@example.test", "hash"));
        taskId = tasks.createTask(host.getId(), new CreateTaskRequest("Task", "Description", TaskDifficulty.EASY,
                List.of(new TaskLanguageRequest(ProgrammingLanguage.JAVA, List.of(
                        new TaskFileRequest("src/Solution.java", TaskFileType.EDITABLE, "public class Solution {}"),
                        new TaskFileRequest("tests/PublicTests.java", TaskFileType.VISIBLE_TEST, "public class PublicTests {}"),
                        new TaskFileRequest("tests/HiddenTests.java", TaskFileType.HIDDEN_TEST, "public class HiddenTests {}")),
                        new JavaPublicTests("PublicTests", List.of("public-1"), method()),
                        new JavaPublicTests("HiddenTests", List.of("hidden-1"), method())))));
        var lobby = lobbies.createLobby("Live", host, List.of(taskId), Set.of(ProgrammingLanguage.JAVA), 4, 15);
        lobbyId = lobby.getId();
        flow.join(participant, lobby.getJoinCode());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!events.listening() && System.nanoTime() < deadline) Thread.sleep(50);
        assertTrue(events.listening(), "The LISTEN connection is up");
    }

    @Test
    void applicationSessionsCannotIdleInATransactionOrRunLongStatements() {
        assertEquals("30s", jdbc.queryForObject("SHOW statement_timeout", String.class));
        assertEquals("1min", jdbc.queryForObject("SHOW idle_in_transaction_session_timeout", String.class));
    }

    @AfterEach
    void closeStreams() throws Exception {
        for (var stream : open) stream.close();
    }

    @Test
    void memberStreamStartsAtTheCurrentVersionAndAnnouncesEveryVisibleChange() throws Exception {
        long joined = version();
        assertTrue(joined > 0, "Creating tasks and joining counted as changes");
        var response = stream(token(host));
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("text/event-stream"));
        assertTrue(response.headers().firstValue("ETag").isEmpty(), "The stream is never buffered for an ETag");
        assertEquals("no", response.headers().firstValue("X-Accel-Buffering").orElseThrow());
        var lines = lines(response.body());
        assertEquals("retry: 3000", next(lines));
        assertEquals("event: lobby", next(lines));
        assertEquals("id: " + joined, next(lines));
        assertEquals("data: {\"lobbyId\":" + lobbyId + ",\"version\":" + joined + "}", next(lines));
        assertEquals("", next(lines));
        awaitStreams(1);

        flow.start(lobbyId, host.getId());
        long started = awaitVersionAbove(lines, joined);
        assertEquals(started, version());

        var workspace = flow.openWorkspace(lobbyId, taskId, participant.getId(), ProgrammingLanguage.JAVA);
        long opened = awaitVersionAbove(lines, started);
        var submission = flow.submit(lobbyId, taskId, participant.getId(), new LobbyRunRequest(workspace.taskVersionId(),
                ProgrammingLanguage.JAVA, List.of(new LobbyRunRequest.File("src/Solution.java", "class Solution {}"))));
        long submitted = awaitVersionAbove(lines, opened);
        // The insert of the submission and of its grading job may arrive as two events.
        while (version() > submitted) submitted = awaitVersionAbove(lines, submitted);

        // Worker bookkeeping (leases, poll times, an unchanged grade) is invisible: no new version.
        var claim = grades.claim().orElseThrow();
        jdbc.update("UPDATE submission_grading_jobs SET next_poll_at = now() + interval '1 minute', "
                + "lease_until = now() + interval '1 minute' WHERE submission_id = ?", submission.id());
        jdbc.update("UPDATE submission_grading_jobs SET grade = grade, terminal = terminal WHERE submission_id = ?",
                submission.id());
        assertEquals(submitted, version());

        // A grade change is announced.
        grades.save(claim, new pl.codelobby.lobby.dto.SubmissionGrade(
                pl.codelobby.lobby.dto.SubmissionGrade.State.RUNNING, null, null), true, 1);
        long graded = awaitVersionAbove(lines, submitted);
        assertEquals(graded, version());

        // A ranking counts when prepared, not when a worker leases it.
        long lobbyTask = jdbc.queryForObject("SELECT lobby_task_id FROM lobby_submissions WHERE id = ?",
                Long.class, submission.id());
        rankings.prepare(lobbyTask, claim.request(), Map.of("hidden-suite", "a"));
        long prepared = awaitVersionAbove(lines, graded);
        jdbc.update("UPDATE lobby_task_speed_rankings SET lease_token = gen_random_uuid(), lease_until = now(), "
                + "started_at = now(), next_poll_at = now() WHERE lobby_task_id = ?", lobbyTask);
        assertEquals(prepared, version());
        jdbc.update("UPDATE lobby_task_speed_rankings SET acknowledged = TRUE WHERE lobby_task_id = ?", lobbyTask);
        assertEquals(prepared + 1, awaitVersionAbove(lines, prepared));

        // Heartbeat comments keep the stream open (one second in this test, 20 s by default).
        awaitLine(lines, ": ping"::equals);
    }

    @Test
    void theHostHearsOfLeavingAndOfALateParticipantAndMembersOfAddedTime() throws Exception {
        long waiting = version();
        var hosts = lines(stream(token(host)).body());
        assertEquals("retry: 3000", next(hosts));
        awaitStreams(1);

        flow.leave(lobbyId, participant.getId());
        assertEquals(waiting + 1, awaitVersionAbove(hosts, waiting));

        flow.start(lobbyId, host.getId());
        long started = awaitVersionAbove(hosts, waiting + 1);
        flow.join(outsider, flow.details(lobbyId, host.getId()).joinCode());
        assertEquals(started + 1, awaitVersionAbove(hosts, started));

        var members = lines(stream(token(outsider)).body());
        awaitStreams(2);
        flow.extend(lobbyId, host.getId(), 5);
        assertEquals(started + 2, awaitVersionAbove(members, started + 1));
    }

    @Test
    void deletingTheLobbyIsAnnouncedOnceAndEndsTheMembersStreams() throws Exception {
        long before = version();
        var response = stream(token(participant));
        var lines = lines(response.body());
        assertEquals("retry: 3000", next(lines));
        awaitStreams(1);

        flow.delete(lobbyId, host.getId());

        // One event above the last version, in the usual shape; the page asks again and gets 404.
        assertEquals("id: " + (before + 1), awaitLine(lines, line -> line.startsWith("id: ") && !line.equals("id: " + before)));
        assertEquals("data: {\"lobbyId\":" + lobbyId + ",\"version\":" + (before + 1) + "}", next(lines));
        assertEquals(404, get("/api/lobbies/" + lobbyId, token(participant), null).statusCode());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (events.streams(lobbyId) > 0 && System.nanoTime() < deadline) Thread.sleep(20);
        assertEquals(0, events.streams(lobbyId));
        Thread.sleep(1500);
        assertTrue(lines.stream().noneMatch(": ping"::equals), "The stream has ended, no heartbeat follows");
        var again = stream(token(participant));
        assertEquals(404, again.statusCode());
    }

    @Test
    void onlyMembersMaySubscribe() throws Exception {
        var outsiderStream = stream(token(outsider));
        assertEquals(403, outsiderStream.statusCode());
        assertTrue(new String(outsiderStream.body().readAllBytes(), StandardCharsets.UTF_8)
                .contains("LOBBY_ACCESS_DENIED"));
        var unknown = stream(token(outsider), lobbyId + 1000);
        assertEquals(404, unknown.statusCode());
        unknown.body().close();
        var anonymous = http.send(HttpRequest.newBuilder(events(lobbyId)).GET().build(),
                HttpResponse.BodyHandlers.discarding());
        assertEquals(401, anonymous.statusCode());
        assertEquals(0, events.streams(lobbyId));

        var participantStream = stream(token(participant));
        assertEquals(200, participantStream.statusCode());
        assertEquals("retry: 3000", next(lines(participantStream.body())));
    }

    @Test
    void eachUserMayKeepFourStreamsOpenWithoutTouchingTheReadBudget() throws Exception {
        String token = token(participant);
        List<HttpResponse<InputStream>> streams = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            var response = stream(token);
            assertEquals(200, response.statusCode());
            streams.add(response);
        }
        var fifth = stream(token);
        assertEquals(429, fifth.statusCode());
        assertTrue(Long.parseLong(fifth.headers().firstValue("Retry-After").orElseThrow()) >= 1);
        fifth.body().close();
        assertEquals(200, get("/api/lobbies/" + lobbyId, token, null).statusCode(),
                "Open streams hold no read permits");

        // A closed stream returns its permit once the server notices (at the latest at the next ping).
        streams.getFirst().body().close();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        int status;
        do {
            Thread.sleep(300);
            var again = stream(token);
            status = again.statusCode();
            if (status != 200) again.body().close();
        } while (status != 200 && System.nanoTime() < deadline);
        assertEquals(200, status);
    }

    @Test
    void lobbyReadsRevalidateWithAnEtag() throws Exception {
        String token = token(host);
        var first = get("/api/lobbies/" + lobbyId, token, null);
        assertEquals(200, first.statusCode());
        assertEquals("no-cache, private", first.headers().firstValue("Cache-Control").orElseThrow());
        String etag = first.headers().firstValue("ETag").orElseThrow();
        assertTrue(first.body().contains("\"version\":" + version()));

        var unchanged = get("/api/lobbies/" + lobbyId, token, etag);
        assertEquals(304, unchanged.statusCode());
        assertEquals("", unchanged.body());

        flow.start(lobbyId, host.getId());
        var changed = get("/api/lobbies/" + lobbyId, token, etag);
        assertEquals(200, changed.statusCode());
        assertNotEquals(etag, changed.headers().firstValue("ETag").orElseThrow());

        var list = get("/api/lobbies", token, null);
        assertEquals(200, list.statusCode());
        assertEquals("no-cache, private", list.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals(304, get("/api/lobbies", token, list.headers().firstValue("ETag").orElseThrow()).statusCode());
        // Other resources keep no-store and get no ETag.
        var task = get("/api/tasks/" + taskId, token, null);
        assertEquals("no-store", task.headers().firstValue("Cache-Control").orElseThrow());
        assertTrue(task.headers().firstValue("ETag").isEmpty());
    }

    @Test
    void codeRunsAreLimitedByATokenBucketWithRetryAfter() throws Exception {
        String token = token(participant);
        for (int i = 0; i < 6; i++) {
            var response = http.send(HttpRequest.newBuilder(URI.create(base() + "/api/lobbies/" + lobbyId
                            + "/tasks/" + taskId + "/run")).header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
            if (i < 5) {
                assertNotEquals(429, response.statusCode(), "A burst of five runs is allowed");
            } else {
                assertEquals(429, response.statusCode());
                long retryAfter = Long.parseLong(response.headers().firstValue("Retry-After").orElseThrow());
                assertTrue(retryAfter >= 1 && retryAfter <= 3, "Next token in three seconds: " + retryAfter);
                assertTrue(response.body().contains("RATE_LIMIT_EXCEEDED"));
            }
        }
    }

    private long version() {
        return jdbc.queryForObject("SELECT version FROM lobbies WHERE id = ?", Long.class, lobbyId);
    }

    private String token(User user) {
        return jwt.generateAccessToken(user);
    }

    private String base() {
        return "http://127.0.0.1:" + port;
    }

    private URI events(long lobby) {
        return URI.create(base() + "/api/lobbies/" + lobby + "/events");
    }

    private HttpResponse<InputStream> stream(String token) throws Exception {
        return stream(token, lobbyId);
    }

    private HttpResponse<InputStream> stream(String token, long lobby) throws Exception {
        var response = http.send(HttpRequest.newBuilder(events(lobby)).header("Authorization", "Bearer " + token)
                .header("Accept", "text/event-stream").GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        open.add(response.body());
        return response;
    }

    private HttpResponse<String> get(String path, String token, String etag) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base() + path)).header("Authorization", "Bearer " + token);
        if (etag != null) request.header("If-None-Match", etag);
        return http.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private void awaitStreams(int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (events.streams(lobbyId) < count && System.nanoTime() < deadline) Thread.sleep(20);
        assertEquals(count, events.streams(lobbyId));
    }

    private static BlockingQueue<String> lines(InputStream body) {
        BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        Thread.ofVirtual().start(() -> {
            try (var reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
                for (String line; (line = reader.readLine()) != null; ) lines.add(line);
            } catch (Exception closed) {
                // The test closed the stream.
            }
        });
        return lines;
    }

    private static String next(BlockingQueue<String> lines) throws InterruptedException {
        String line = lines.poll(10, TimeUnit.SECONDS);
        assertNotNull(line, "No event within ten seconds");
        return line;
    }

    private static String awaitLine(BlockingQueue<String> lines, Predicate<String> wanted) throws InterruptedException {
        while (true) {
            String line = next(lines);
            if (wanted.test(line)) return line;
        }
    }

    /** Skips older events and heartbeats; returns the first announced version above the given one. */
    private long awaitVersionAbove(BlockingQueue<String> lines, long seen) throws InterruptedException {
        while (true) {
            var matcher = VERSION.matcher(awaitLine(lines, line -> line.startsWith("data: ")));
            assertTrue(matcher.find());
            long announced = Long.parseLong(matcher.group(1));
            if (announced > seen) return announced;
        }
    }

    private static JavaMethod method() {
        return new JavaMethod("Solution", "countVowels", List.of("String"), "int");
    }
}
