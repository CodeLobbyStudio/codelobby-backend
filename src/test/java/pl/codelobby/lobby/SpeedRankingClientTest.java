package pl.codelobby.lobby;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import pl.codelobby.common.error.ApiException;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SpeedRankingClientTest {
    private final RunnerSubmission.Request request = new RunnerSubmission.Request("saved-id", "task-v1", "JAVA",
            List.of(), List.of(), List.of(new RunnerSubmission.Suite("hidden-suite", "HIDDEN",
                    List.of("HiddenTests.java"), new RunnerSubmission.Execution("JAVA_METHOD", "HiddenTests",
                            new pl.codelobby.task.JavaMethod("Solution", "f", List.of("int"), "int")), List.of())),
            RunnerSubmission.Limits.LONGEST);
    private HttpServer server;
    private SpeedRankingClient client;
    private int status = 200;
    private String body;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/speed-ranking/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, data.length);
            try (var stream = exchange.getResponseBody()) { stream.write(data); }
        });
        server.start();
        client = new SpeedRankingClient("http://127.0.0.1:" + server.getAddress().getPort(), "a".repeat(64), "");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void readsTheTestsAndHowLongTheReferencesTook() {
        body = "{\"suites\":{\"hidden-suite\":\"abc\"},\"cpuTimeMs\":812.5}";
        var frozen = client.freeze(request);
        assertEquals(Map.of("hidden-suite", "abc"), frozen.suites());
        assertEquals(812.5, frozen.cpuTimeMs());
        body = "{\"cpuTimeMs\":1900}";
        assertEquals(1900, client.verifyReferences(check()));
        body = "{\"suites\":{\"another\":\"abc\"},\"cpuTimeMs\":1}";
        assertEquals("RANKING_INVALID_RESPONSE", code(() -> client.freeze(request)));
        body = "{\"suites\":{\"hidden-suite\":\"abc\"}}";
        assertEquals("RANKING_INVALID_RESPONSE", code(() -> client.freeze(request)));
    }

    @Test
    void tellsApartWrongReferencesSlowOnesAndTooLargeTests() {
        body = "{}";
        status = 400;
        assertEquals("RANKING_REFERENCE_REJECTED", code(() -> client.freeze(request)));
        assertEquals("RANKING_REFERENCE_REJECTED", code(() -> client.verifyReferences(check())));
        status = 422;
        assertEquals("RANKING_REFERENCE_TOO_SLOW", code(() -> client.freeze(request)));
        assertEquals("RANKING_REFERENCE_TOO_SLOW", code(() -> client.verifyReferences(check())));
        status = 413;
        assertEquals("RANKING_TESTS_TOO_LARGE", code(() -> client.freeze(request)));
        status = 503;
        assertEquals("RANKING_RUNNER_UNAVAILABLE", code(() -> client.freeze(request)));
    }

    @Test
    void tellsTheLecturerWhatIsWrongWithTheirOwnTests() {
        status = 400;
        body = "{\"code\":\"TESTS_BROKEN\",\"message\":\"Przypadek „a”: argument nr 1 ma być typu ListNode.\",\"retryable\":false}";
        var refused = assertThrows(ApiException.class, () -> client.freeze(request));
        assertEquals("RANKING_TESTS_BROKEN", refused.getCode());
        assertEquals("Przypadek „a”: argument nr 1 ma być typu ListNode.", refused.getMessage());
        body = "not json";
        assertEquals("RANKING_REFERENCE_REJECTED", code(() -> client.freeze(request)));
    }

    @Test
    void theLimitLeavesFourTimesTheSlowestReferenceWithinBounds() {
        assertEquals(new RunnerSubmission.Limits(4000, 10000, 128_000_000), limit(0));
        assertEquals(4000, limit(300).cpuTimeMs());
        assertEquals(4000, limit(1000).cpuTimeMs());
        assertEquals(5000, limit(1001).cpuTimeMs());
        assertEquals(8000, limit(2000).cpuTimeMs());
        assertEquals(14000, limit(2000).wallTimeMs());
        assertEquals(10000, limit(2600).cpuTimeMs());
        assertEquals(10000, limit(5000).cpuTimeMs());
        assertTrue(RunnerSubmission.Limits.forReference(5001).isEmpty());
        var before = new RunnerSubmission.Limits(2000, 5000, 128_000_000);
        assertEquals(RunnerSubmission.Limits.USUAL, before.atLeastUsual());
        assertEquals(limit(2000), limit(2000).atLeastUsual());
    }

    @Test
    void aRankingMayLeaveOutASolutionThatCouldNotBeMeasuredButHasToNameIt() {
        var entry = new SpeedRanking.Entry(1, 1, 1, 10, 1, 1, 1, null);
        assertTrue(result(List.of(entry), List.of(2L)).valid(Set.of(1L, 2L)));
        assertFalse(result(List.of(entry), List.of()).valid(Set.of(1L, 2L)));
        assertFalse(result(List.of(entry), List.of(3L)).valid(Set.of(1L, 2L)));
        assertFalse(result(List.of(entry), List.of(1L)).valid(Set.of(1L, 2L)));
        assertFalse(result(List.of(), List.of(1L, 2L)).valid(Set.of(1L, 2L)));
        assertTrue(result(List.of(entry), null).valid(Set.of(1L)));
    }

    private static SpeedRanking.Result result(List<SpeedRanking.Entry> entries, List<Long> unmeasured) {
        return new SpeedRanking.Result(8, 0, 1.05, entries, null, List.of(), 1L, unmeasured);
    }

    private static RunnerSubmission.Limits limit(double referenceMs) {
        return RunnerSubmission.Limits.forReference(referenceMs).orElseThrow();
    }

    private SpeedRanking.ReferenceCheck check() {
        return new SpeedRanking.ReferenceCheck(new SpeedRanking.Frozen(request, Map.of("hidden-suite", "abc")), Map.of());
    }

    private static String code(org.junit.jupiter.api.function.Executable call) {
        return assertThrows(ApiException.class, call).getCode();
    }
}
