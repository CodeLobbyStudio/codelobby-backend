package pl.codelobby.lobby;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import pl.codelobby.lobby.dto.SubmissionGrade;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class RunnerSubmissionClientTest {
    private static pl.codelobby.task.JavaMethod method() {
        return new pl.codelobby.task.JavaMethod("Solution", "countVowels", List.of("String"), "int");
    }

    HttpServer server;
    RunnerSubmissionClient client;
    int status;
    String body;
    AtomicReference<String> method = new AtomicReference<>();
    RunnerSubmission.Request request = new RunnerSubmission.Request("saved-id", "task-v1", "JAVA", List.of(), List.of(),
            List.of(new RunnerSubmission.Suite("public-suite", "PUBLIC", List.of("PublicTests.java"),
                            new RunnerSubmission.Execution("JAVA_METHOD", "PublicTests", method()), List.of(new RunnerSubmission.Case("p1"))),
                    new RunnerSubmission.Suite("hidden-suite", "HIDDEN", List.of("HiddenTests.java"),
                            new RunnerSubmission.Execution("JAVA_METHOD", "HiddenTests", method()), List.of(new RunnerSubmission.Case("h1")))),
            new RunnerSubmission.Limits(2000, 5000, 128000000));

    @BeforeEach
    void start() throws Exception {
        status = 200;
        body = finished();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/evaluation-jobs", exchange -> {
            method.set(exchange.getRequestMethod());
            assertEquals("a".repeat(64), exchange.getRequestHeaders().getFirst("X-CodeLobby-Internal-Key"));
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("Retry-After", "12");
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, data.length);
            try (var stream = exchange.getResponseBody()) { stream.write(data); }
        });
        server.start();
        client = new RunnerSubmissionClient("http://127.0.0.1:" + server.getAddress().getPort(), "a".repeat(64));
    }

    @AfterEach void stop() { server.stop(0); }

    @Test
    void mapsFinalCountersAndNeverCopiesHiddenOutputsOrEngineLogs() {
        var grade = client.exchange(request, false);
        assertEquals("POST", method.get());
        assertEquals(SubmissionGrade.State.FINISHED, grade.state());
        assertEquals(new SubmissionGrade.Counts(1, 1), grade.result().hiddenTests());
        assertEquals("SUCCEEDED", grade.result().benchmark().state());
        // Test by test: the public test keeps its input and outputs, the hidden one only its result.
        var tests = grade.result().tests();
        assertEquals(List.of("p1", "h1"), tests.stream().map(SubmissionGrade.Case::testId).toList());
        assertFalse(tests.get(0).hidden());
        assertEquals("[1, 2]", tests.get(0).input().asString());
        assertEquals("3", tests.get(0).expectedOutput().toString());
        assertTrue(tests.get(1).hidden());
        assertNull(tests.get(1).input());
        assertNull(tests.get(1).actualOutput());
        String exposed = JsonMapper.builder().build().writeValueAsString(grade);
        assertFalse(exposed.contains("SECRET"));
        assertFalse(exposed.contains("stderr"));
        client.exchange(request, true);
        assertEquals("GET", method.get());
    }

    @Test
    void benchmarkFailureDoesNotChangeAcceptedGrade() {
        body = finished().replace("\"state\":\"SUCCEEDED\",\"metrics\":{\"runtimeMs\":10,\"sandboxCpuTimeMs\":9,\"peakMemoryBytes\":100}",
                "\"state\":\"FAILED\",\"metrics\":null");
        var grade = client.exchange(request, true);
        assertEquals("ACCEPTED", grade.result().status().name());
        assertEquals("FAILED", grade.result().benchmark().state());
        assertNull(grade.result().benchmark().runtimeMs());
    }

    @Test
    void rejectsWrongIdsVisibilitiesAndCounts() {
        for (String invalid : List.of(finished().replace("saved-id", "other-id"),
                finished().replace("\"passedTests\":2", "\"passedTests\":1"),
                finished().replace("\"visibility\":\"HIDDEN\"", "\"visibility\":\"PUBLIC\""),
                finished().replace("\"runtimeMs\":10", "\"runtimeMs\":-1"))) {
            body = invalid;
            assertEquals("RUNNER_INVALID_RESPONSE", assertThrows(RunnerSubmissionClient.Failure.class,
                    () -> client.exchange(request, true)).code);
        }
    }

    @Test
    void rejectsUnverifiedAndMissingGradingIntegrity() {
        for (String invalid : List.of(
                finished().replace("\"EXTERNAL_COMPARISON\"", "\"HOST_TESTS_IN_PARTICIPANT_SANDBOX\""),
                finished().replace("\"gradingIntegrity\":\"EXTERNAL_COMPARISON\",", ""))) {
            body = invalid;
            assertEquals("RUNNER_INVALID_RESPONSE", assertThrows(RunnerSubmissionClient.Failure.class,
                    () -> client.exchange(request, true)).code);
        }
    }

    @Test
    void distinguishesBackpressureMissingJobsAndAuthErrors() {
        status = 429;
        var busy = assertThrows(RunnerSubmissionClient.Failure.class, () -> client.exchange(request, false));
        assertTrue(busy.retryable);
        assertEquals(12, busy.retrySeconds);
        status = 503;
        var unavailable = assertThrows(RunnerSubmissionClient.Failure.class, () -> client.exchange(request, false));
        assertTrue(unavailable.retryable, "A busy Runner is backpressure, not a failed grade");
        assertEquals("RUNNER_UNAVAILABLE", unavailable.code);
        assertEquals(12, unavailable.retrySeconds);
        status = 404;
        var lost = assertThrows(RunnerSubmissionClient.Failure.class, () -> client.exchange(request, true));
        assertEquals("RUNNER_JOB_LOST", lost.code);
        assertFalse(lost.retryable, "Missing jobs must not be automatically resubmitted");
        status = 401;
        assertEquals("RUNNER_CONFIGURATION_ERROR", assertThrows(RunnerSubmissionClient.Failure.class,
                () -> client.exchange(request, true)).code);
    }

    @Test
    void treatsInfrastructureFailureAsFailedRatherThanWrongAnswer() {
        body = """
                {"submissionId":"saved-id","taskVersionId":"task-v1","contractVersion":"1.0.0-draft.2",
                 "state":"FAILED","createdAt":"2026-11-28T10:00:00Z","result":null,
                 "error":{"code":"EXECUTION_INFRASTRUCTURE_ERROR","message":"SECRET diagnostic","retryable":true}}
                """;
        var grade = client.exchange(request, true);
        assertEquals(SubmissionGrade.State.FAILED, grade.state());
        assertNull(grade.result());
        assertTrue(grade.error().retryable());
        assertEquals("RUNNER_EXECUTION_FAILED", grade.error().code());
    }

    @Test
    void namesTestsThatHoldTooMuchDataSoThatTheirAuthorCanMendThem() {
        body = """
                {"submissionId":"saved-id","taskVersionId":"task-v1","contractVersion":"1.0.0-draft.2",
                 "state":"FAILED","createdAt":"2026-11-28T10:00:00Z","result":null,
                 "error":{"code":"PAYLOAD_TOO_LARGE","message":"Invalid evaluation request.","retryable":false}}
                """;
        var error = client.exchange(request, true).error();
        assertEquals("TASK_TESTS_TOO_LARGE", error.code());
        assertFalse(error.retryable());
    }

    private String finished() {
        return """
                {"submissionId":"saved-id","taskVersionId":"task-v1","contractVersion":"1.0.0-draft.2",
                 "state":"FINISHED","createdAt":"2026-11-28T10:00:00Z","error":null,"result":{
                  "gradingIntegrity":"EXTERNAL_COMPARISON","status":"ACCEPTED","passedTests":2,"totalTests":2,"sandboxCpuTimeMs":10,"sandboxPeakMemoryBytes":100,
                  "testResults":[{"testId":"p1","suiteId":"public-suite","visibility":"PUBLIC","status":"ACCEPTED",
                     "input":"[1, 2]","expectedOutput":3,"actualOutput":3},
                    {"testId":"h1","suiteId":"hidden-suite","visibility":"HIDDEN","status":"ACCEPTED",
                     "input":"SECRET input","actualOutput":"SECRET output","stderr":"SECRET diagnostic"}],
                  "compileOutput":"SECRET compiler","benchmark":{"state":"SUCCEEDED","metrics":{"runtimeMs":10,"sandboxCpuTimeMs":9,"peakMemoryBytes":100}}
                }}
                """;
    }
}
