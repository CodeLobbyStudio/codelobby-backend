package pl.codelobby.lobby;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import pl.codelobby.lobby.dto.LobbyRunResponse.TestVerdict;
import pl.codelobby.lobby.dto.LobbyRunResponse.Verdict;
import pl.codelobby.lobby.dto.SubmissionGrade;
import pl.codelobby.task.JavaPublicTests;
import pl.codelobby.task.ProgrammingLanguage;
import pl.codelobby.task.TaskFileType;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** The private Runner contract is kept separate from browser DTOs. */
final class RunnerSubmission {
    private RunnerSubmission() {}

    static Request prepare(LobbyTask task, List<LobbyRunRequest.File> files) {
        var sources = task.getFiles().stream()
                .filter(file -> file.getLanguage() == ProgrammingLanguage.JAVA)
                .map(file -> new RunnerClient.SourceFile(file.getPath(), file.getType(), file.getContent())).toList();
        var suites = new ArrayList<Suite>();
        if (task.getJavaPublicTests() == null) {
            throw new IllegalArgumentException("PUBLIC_TESTS_NOT_CONFIGURED");
        }
        if (task.getJavaPublicTests().method() == null || (task.getJavaHiddenTests() != null
                && task.getJavaHiddenTests().method() == null)) {
            throw new IllegalArgumentException("ISOLATED_TESTS_REQUIRED");
        }
        suites.add(suite(sources, task.getJavaPublicTests(), false));
        boolean hasHiddenSources = sources.stream().anyMatch(file -> file.type() == TaskFileType.HIDDEN_TEST);
        if (hasHiddenSources && task.getJavaHiddenTests() == null) {
            // Do not call a public-only grade a complete Submit result.
            throw new IllegalArgumentException("HIDDEN_TESTS_NOT_CONFIGURED");
        }
        if (task.getJavaHiddenTests() != null) {
            suites.add(suite(sources, task.getJavaHiddenTests(), true));
        }
        return new Request(UUID.randomUUID().toString(), task.versionId(ProgrammingLanguage.JAVA), "JAVA",
                sources, List.copyOf(files), List.copyOf(suites), new Limits(2000, 5000, 128_000_000));
    }

    private static Suite suite(List<RunnerClient.SourceFile> sources, JavaPublicTests tests, boolean hidden) {
        var type = hidden ? TaskFileType.HIDDEN_TEST : TaskFileType.VISIBLE_TEST;
        return new Suite(hidden ? "hidden-suite" : "public-suite", hidden ? "HIDDEN" : "PUBLIC",
                sources.stream().filter(file -> file.type() == type).map(RunnerClient.SourceFile::path).toList(),
                new Execution("JAVA_METHOD", tests.mainClass(), tests.method()), tests.testIds().stream().map(Case::new).toList());
    }

    record Request(String submissionId, String taskVersionId, String language,
                   List<RunnerClient.SourceFile> taskFiles, List<LobbyRunRequest.File> submissionFiles,
                   List<Suite> testSuites, Limits limits) {
        Request newAttempt() {
            return new Request(UUID.randomUUID().toString(), taskVersionId, language,
                    taskFiles, submissionFiles, testSuites, limits);
        }
    }
    record Suite(String suiteId, String visibility, List<String> testFilePaths, Execution execution, List<Case> cases) {}
    record Execution(String profile, String mainClass, pl.codelobby.task.JavaMethod method) {}
    record Case(String testId) {}
    record Limits(int cpuTimeMs, int wallTimeMs, long memoryLimitBytes) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Job(String submissionId, String taskVersionId, String contractVersion, String state,
               Instant createdAt, Result result, JobError error) {
        SubmissionGrade sanitized(Request request) {
            require(request.submissionId().equals(submissionId) && request.taskVersionId().equals(taskVersionId)
                    && "1.0.0-draft.2".equals(contractVersion) && createdAt != null);
            return switch (state == null ? "" : state) {
                case "QUEUED", "RUNNING" -> {
                    require(result == null && error == null);
                    yield new SubmissionGrade(SubmissionGrade.State.valueOf(state), null, null);
                }
                case "FAILED" -> {
                    require(result == null && error != null && error.code() != null);
                    // Raw error messages can contain engine diagnostics; expose a backend-owned code only.
                    yield new SubmissionGrade(SubmissionGrade.State.FAILED, null,
                            new SubmissionGrade.Error("RUNNER_EXECUTION_FAILED", error.retryable()));
                }
                case "FINISHED" -> {
                    require(result != null && error == null);
                    yield new SubmissionGrade(SubmissionGrade.State.FINISHED, result.sanitized(request), null);
                }
                default -> throw new IllegalArgumentException("Invalid Runner job state");
            };
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record JobError(String code, boolean retryable) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Result(Verdict status, int passedTests, int totalTests, List<Test> testResults,
                  Double sandboxCpuTimeMs, Long sandboxPeakMemoryBytes, Benchmark benchmark,
                  String gradingIntegrity) {
        SubmissionGrade.Result sanitized(Request request) {
            int expected = request.testSuites().stream().mapToInt(suite -> suite.cases().size()).sum();
            require("EXTERNAL_COMPARISON".equals(gradingIntegrity) && status != null && testResults != null && totalTests == expected && testResults.size() == expected
                    && valid(sandboxCpuTimeMs) && valid(sandboxPeakMemoryBytes));
            int index = 0, publicPassed = 0, publicTotal = 0, hiddenPassed = 0, hiddenTotal = 0;
            for (var suite : request.testSuites()) {
                for (var testCase : suite.cases()) {
                    var test = testResults.get(index++);
                    require(test != null && test.status() != null && testCase.testId().equals(test.testId())
                            && suite.suiteId().equals(test.suiteId()) && suite.visibility().equals(test.visibility()));
                    boolean passed = test.status() == TestVerdict.ACCEPTED;
                    if ("PUBLIC".equals(suite.visibility())) {
                        publicTotal++;
                        if (passed) publicPassed++;
                    } else {
                        hiddenTotal++;
                        if (passed) hiddenPassed++;
                    }
                }
            }
            require(passedTests == publicPassed + hiddenPassed
                    && (status != Verdict.ACCEPTED || passedTests == totalTests)
                    && (passedTests != totalTests || status == Verdict.ACCEPTED));
            require(benchmark != null);
            return new SubmissionGrade.Result(status,
                    new SubmissionGrade.Counts(publicPassed, publicTotal),
                    new SubmissionGrade.Counts(hiddenPassed, hiddenTotal), sandboxCpuTimeMs, sandboxPeakMemoryBytes,
                    benchmark.sanitized(status));
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Test(String testId, String suiteId, String visibility, TestVerdict status) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Benchmark(String state, Metrics metrics, String reason) {
        Benchmark(String state, Metrics metrics) {
            this(state, metrics, null);
        }

        SubmissionGrade.Benchmark sanitized(Verdict verdict) {
            require(state != null);
            if ("SUCCEEDED".equals(state)) {
                require(verdict == Verdict.ACCEPTED && metrics != null && metrics.runtimeMs() != null
                        && metrics.sandboxCpuTimeMs() != null && metrics.peakMemoryBytes() != null
                        && valid(metrics.runtimeMs()) && valid(metrics.sandboxCpuTimeMs()) && valid(metrics.peakMemoryBytes()));
                return new SubmissionGrade.Benchmark(state, null, metrics.runtimeMs(),
                        metrics.sandboxCpuTimeMs(), metrics.peakMemoryBytes());
            }
            require(metrics == null);
            if (verdict == Verdict.ACCEPTED) {
                if ("SKIPPED".equals(state) && "PLANNED_LOBBY_RANKING".equals(reason)) {
                    return new SubmissionGrade.Benchmark(state, reason, null, null, null);
                }
                require("FAILED".equals(state));
            } else {
                require("SKIPPED".equals(state));
            }
            return new SubmissionGrade.Benchmark(state,
                    "FAILED".equals(state) ? "MEASUREMENT_UNAVAILABLE" : "NOT_ACCEPTED", null, null, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Metrics(Double runtimeMs, Double sandboxCpuTimeMs, Long peakMemoryBytes) {}

    private static boolean valid(Double value) { return value == null || Double.isFinite(value) && value >= 0; }
    private static boolean valid(Long value) { return value == null || value >= 0; }
    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid Runner Submit response");
    }
}
