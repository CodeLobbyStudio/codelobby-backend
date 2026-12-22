package pl.codelobby.lobby;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import pl.codelobby.lobby.dto.LobbyRunResponse;
import pl.codelobby.task.JavaMethod;
import pl.codelobby.task.JavaPublicTests;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RunnerClientTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private HttpServer server;
    private String result;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/runs", exchange -> {
            String id = json.readTree(exchange.getRequestBody().readAllBytes()).get("requestId").asString();
            byte[] data = ("{\"requestId\":\"" + id + "\",\"taskVersionId\":\"task-v1\",\"result\":" + result + "}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, data.length);
            try (var stream = exchange.getResponseBody()) { stream.write(data); }
        });
        server.start();
    }

    @AfterEach void stop() { server.stop(0); }

    @Test
    void theAuthorOfARunSeesWhatTheirProgramPrintedAndThrew() {
        result = """
                {"gradingIntegrity":"EXTERNAL_COMPARISON","status":"RUNTIME_ERROR","passedTests":0,"totalTests":1,
                 "testResults":[{"testId":"p1","visibility":"PUBLIC","status":"RUNTIME_ERROR","input":[1],
                   "stdout":"ślad","stderr":"java.lang.ArithmeticException: / by zero"}],"compileOutput":null}""";
        LobbyRunResponse.Test test = run().testResults().getFirst();
        assertEquals("ślad", test.stdout());
        assertEquals("java.lang.ArithmeticException: / by zero", test.stderr());
        assertNull(run().compileOutput());
    }

    @Test
    void theCompilersWordsArePassedOnUnlessTheyAreOverTheLimit() {
        result = compilation("src/Solution.java:3: error: missing return statement");
        assertEquals("src/Solution.java:3: error: missing return statement", run().compileOutput());
        result = compilation("x".repeat(20_001));
        assertNull(run().compileOutput());
    }

    private static String compilation(String output) {
        return """
                {"gradingIntegrity":"EXTERNAL_COMPARISON","status":"COMPILATION_ERROR","passedTests":0,"totalTests":1,
                 "testResults":[{"testId":"p1","visibility":"PUBLIC","status":"NOT_RUN"}],"compileOutput":"%s"}"""
                .formatted(output);
    }

    private LobbyRunResponse.Result run() {
        var client = new RunnerClient("http://127.0.0.1:" + server.getAddress().getPort(), "a".repeat(64));
        var tests = new JavaPublicTests("PublicTests", List.of("p1"),
                new JavaMethod("Solution", "half", List.of("int"), "int"));
        return client.run(new RunnerClient.Run("task-v1", List.of(), List.of(), tests, null, RunnerSubmission.Limits.USUAL)).result();
    }
}
