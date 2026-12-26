package pl.codelobby.lobby;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import pl.codelobby.common.error.ApiException;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import pl.codelobby.lobby.dto.LobbyRunResponse;
import pl.codelobby.task.JavaPublicTests;
import pl.codelobby.task.ProgrammingLanguage;
import pl.codelobby.task.TaskFileType;
import tools.jackson.databind.JsonNode;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

@Component
public class RunnerClient {

    private final RestClient client;
    private final String internalKey;

    public RunnerClient(
            @Value("${app.runner.base-url}") String baseUrl,
            @Value("${app.runner.internal-key}") String internalKey
    ) {
        var httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        var requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(65));

        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(requestFactory).build();
        this.internalKey = internalKey;
    }

    public LobbyRunResponse run(Run run) {
        if (internalKey.length() < 32) {
            throw unavailable();
        }

        String requestId = UUID.randomUUID().toString();
        List<String> testPaths = run.taskFiles().stream()
                .filter(file -> file.type() == TaskFileType.VISIBLE_TEST)
                .map(SourceFile::path)
                .toList();
        JavaPublicTests tests = run.tests();
        var suite = new Suite("public-suite", "PUBLIC", testPaths,
                new Execution("JAVA_METHOD", tests.mainClass(), tests.method()),
                tests.testIds().stream().map(Case::new).toList());
        var request = new RunEnvelope(requestId, run.taskVersionId(), "JAVA",
                run.taskFiles(), run.files(), List.of(suite), run.limits());

        RunReply reply;
        try {
            reply = client.post()
                    .uri(run.frozenSuite() == null ? "/internal/v1/runs" : "/internal/v1/frozen-runs")
                    .header("X-CodeLobby-Internal-Key", internalKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(run.frozenSuite() == null ? request : new FrozenRun(request, run.frozenSuite()))
                    .retrieve()
                    .body(RunReply.class);
        } catch (RestClientResponseException exception) {
            int status = exception.getStatusCode().value();
            if (status == 429) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "RUNNER_BUSY",
                        "Runner admission is temporarily busy");
            }
            if (status == 413) {
                // The files' own size was checked before: only the tests' data can be too much.
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "TASK_TESTS_TOO_LARGE",
                        "The tests hold more data than one suite may have");
            }
            if (status == 400 && exception.getResponseBodyAsString().contains("\"TESTS_BROKEN\"")) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "TASK_TESTS_BROKEN",
                        "The tests of this task fail by themselves");
            }
            if (status == 400 || status == 422) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "RUN_INPUT_REJECTED",
                        "The task configuration or source files could not be run");
            }
            if (status == 504) {
                throw timeout();
            }
            throw unavailable();
        } catch (ResourceAccessException exception) {
            if (exception.getCause() instanceof java.net.http.HttpTimeoutException
                    || exception.getCause() instanceof java.net.SocketTimeoutException) {
                throw timeout();
            }
            throw unavailable();
        } catch (RestClientException exception) {
            throw invalidReply();
        }

        return toPublicResponse(reply, requestId, run.taskVersionId(), tests.testIds());
    }

    private LobbyRunResponse toPublicResponse(
            RunReply reply,
            String requestId,
            String taskVersionId,
            List<String> expectedTests
    ) {
        if (reply == null || !requestId.equals(reply.requestId())
                || !taskVersionId.equals(reply.taskVersionId()) || reply.result() == null) {
            throw invalidReply();
        }

        var result = reply.result();
        boolean discover = expectedTests.isEmpty();
        if (!"EXTERNAL_COMPARISON".equals(result.gradingIntegrity()) || result.status() == null || result.testResults() == null
                || result.totalTests() < 1 || result.totalTests() > 200
                || (!discover && result.totalTests() != expectedTests.size())
                || result.testResults().size() != result.totalTests()
                || (result.sandboxCpuTimeMs() != null
                    && (!Double.isFinite(result.sandboxCpuTimeMs()) || result.sandboxCpuTimeMs() < 0))) {
            throw invalidReply();
        }

        var ids = new HashSet<String>();
        for (int index = 0; index < result.totalTests(); index++) {
            var test = result.testResults().get(index);
            if (test == null || !"PUBLIC".equals(test.visibility()) || test.status() == null
                    || test.testId() == null || !test.testId().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                    || !ids.add(test.testId()) || (!discover && !expectedTests.get(index).equals(test.testId()))) {
                throw invalidReply();
            }
        }

        long passed = result.testResults().stream()
                .filter(test -> test.status() == LobbyRunResponse.TestVerdict.ACCEPTED).count();
        if (result.passedTests() != passed
                || (result.status() == LobbyRunResponse.Verdict.ACCEPTED && passed != result.totalTests())) {
            throw invalidReply();
        }

        List<LobbyRunResponse.Test> tests = result.testResults().stream()
                .map(test -> new LobbyRunResponse.Test(test.testId(), test.status(),
                        test.input(), test.expectedOutput(), test.actualOutput(),
                        bounded(test.stdout()), bounded(test.stderr())))
                .toList();
        return new LobbyRunResponse(requestId, taskVersionId,
                new LobbyRunResponse.Result(result.status(), result.passedTests(), result.totalTests(), tests,
                        bounded(result.compileOutput()), result.sandboxCpuTimeMs()));
    }

    /** The runner cuts long texts itself; more than it ever sends is not shown at all. */
    private static String bounded(String text) {
        return text == null || text.length() > 20_000 ? null : text;
    }

    private ApiException timeout() {
        return new ApiException(HttpStatus.GATEWAY_TIMEOUT, "RUNNER_TIMEOUT",
                "Runner did not return a result in time");
    }

    private ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "RUNNER_UNAVAILABLE",
                "Runner is temporarily unavailable");
    }

    private ApiException invalidReply() {
        return new ApiException(HttpStatus.BAD_GATEWAY, "RUNNER_INVALID_RESPONSE",
                "Runner returned an invalid result");
    }

    record Run(String taskVersionId, List<SourceFile> taskFiles, List<LobbyRunRequest.File> files,
               JavaPublicTests tests, String frozenSuite, RunnerSubmission.Limits limits) {
        static Run prepare(String versionId, List<SourceFile> taskFiles, JavaPublicTests tests,
                           LobbyRunRequest request) {
            if (request.language() != ProgrammingLanguage.JAVA) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "RUN_LANGUAGE_UNSUPPORTED",
                        "Public Run is currently available for Java only");
            }
            if (!versionId.equals(request.taskVersionId())) {
                throw new ApiException(HttpStatus.CONFLICT, "TASK_VERSION_MISMATCH",
                        "Reload the workspace before running tests");
            }
            if (tests == null) {
                throw new ApiException(HttpStatus.CONFLICT, "PUBLIC_TESTS_NOT_CONFIGURED",
                        "This task version does not have a public Java test configuration");
            }
            if (tests.method() == null) {
                throw new ApiException(HttpStatus.CONFLICT, "ISOLATED_TESTS_REQUIRED",
                        "This task uses legacy shared-sandbox tests. Migrate its tests and create a new lobby.");
            }

            var editablePaths = new HashSet<String>();
            for (SourceFile file : taskFiles) {
                if (file.type() == TaskFileType.EDITABLE) {
                    editablePaths.add(file.path());
                }
            }
            WorkspaceEdits.validate(editablePaths, request.files(), false);
            WorkspaceEdits.validateEffectiveSize(taskFiles, request.files());
            return new Run(versionId, taskFiles, request.files(), tests, null, RunnerSubmission.Limits.USUAL);
        }

        Run withFrozenSuite(String suite) {
            return suite == null ? this : new Run(taskVersionId, taskFiles, files, tests, suite, limits);
        }

        Run withLimits(RunnerSubmission.Limits other) {
            return new Run(taskVersionId, taskFiles, files, tests, frozenSuite, other);
        }
    }

    record SourceFile(String path, TaskFileType type, String content) {
    }

    private record RunEnvelope(String requestId, String taskVersionId, String language, List<SourceFile> taskFiles,
                               List<LobbyRunRequest.File> submissionFiles, List<Suite> testSuites,
                               RunnerSubmission.Limits limits) {
    }

    private record FrozenRun(RunEnvelope request, String suite) {}

    private record Suite(String suiteId, String visibility, List<String> testFilePaths,
                         Execution execution, List<Case> cases) {
    }

    private record Execution(String profile, String mainClass, pl.codelobby.task.JavaMethod method) {
    }

    private record Case(String testId) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record RunReply(String requestId, String taskVersionId, RunnerResult result) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record RunnerResult(LobbyRunResponse.Verdict status, int passedTests, int totalTests,
                                List<RunnerTest> testResults, String compileOutput, Double sandboxCpuTimeMs,
                                String gradingIntegrity) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record RunnerTest(String testId, String visibility, LobbyRunResponse.TestVerdict status,
                              JsonNode input, JsonNode expectedOutput, JsonNode actualOutput,
                              String stdout, String stderr) {
    }
}
