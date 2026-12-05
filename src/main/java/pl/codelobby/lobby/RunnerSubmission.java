package pl.codelobby.lobby;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import tools.jackson.databind.JsonNode;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import pl.codelobby.lobby.dto.LobbyRunResponse.TestVerdict;
import pl.codelobby.lobby.dto.LobbyRunResponse.Verdict;
import pl.codelobby.lobby.dto.SubmissionGrade;
import pl.codelobby.task.JavaPublicTests;
import pl.codelobby.task.ProgrammingLanguage;
import pl.codelobby.task.TaskFileType;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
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
        if (!hasIsolatedTests(task)) {
            throw new IllegalArgumentException("ISOLATED_TESTS_REQUIRED");
        }
        if (task.getJavaPublicTests() != null) {
            suites.add(suite(sources, task.getJavaPublicTests(), false));
        }
        boolean hasHiddenSources = sources.stream().anyMatch(file -> file.type() == TaskFileType.HIDDEN_TEST);
        if (hasHiddenSources && task.getJavaHiddenTests() == null) {
            // Do not call a public-only grade a complete Submit result.
            throw new IllegalArgumentException("HIDDEN_TESTS_NOT_CONFIGURED");
        }
        if (task.getJavaHiddenTests() != null) {
            suites.add(suite(sources, task.getJavaHiddenTests(), true));
        }
        return new Request(UUID.randomUUID().toString(), task.versionId(ProgrammingLanguage.JAVA), "JAVA",
                sources, List.copyOf(files), List.copyOf(suites), Limits.USUAL);
    }

    static boolean hasIsolatedTests(LobbyTask task) {
        var publicTests = task.getJavaPublicTests();
        var hiddenTests = task.getJavaHiddenTests();
        return (publicTests != null || hiddenTests != null)
                && (publicTests == null || publicTests.method() != null)
                && (hiddenTests == null || hiddenTests.method() != null);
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

        Request withLimits(Limits other) {
            return new Request(submissionId, taskVersionId, language, taskFiles, submissionFiles, testSuites, other);
        }
    }
    record Suite(String suiteId, String visibility, List<String> testFilePaths, Execution execution, List<Case> cases) {}
    record Execution(String profile, String mainClass, pl.codelobby.task.JavaMethod method) {}
    record Case(String testId) {}

    /**
     * What a solution may use for all the tests of its task together. Four seconds do for almost every task.
     * When the task's own references need more, the limit grows with the slowest of them: a right solution
     * has {@value #SPARE} times its time, as at programming contests, whatever the tests.
     */
    record Limits(int cpuTimeMs, int wallTimeMs, long memoryLimitBytes) {
        private static final int SPARE = 4;
        private static final int LEAST_SPARE = 2;
        static final Limits USUAL = ofCpu(4_000);
        /** The most the engine is asked for (the Runner's EvaluationRequestValidator). */
        static final Limits LONGEST = ofCpu(10_000);

        private static Limits ofCpu(int cpuTimeMs) {
            return new Limits(cpuTimeMs, cpuTimeMs + 6_000, 128_000_000);
        }

        /** In whole seconds. Empty when even the longest limit would leave the participants too little to spare. */
        static java.util.Optional<Limits> forReference(double cpuTimeMs) {
            if (cpuTimeMs * LEAST_SPARE > LONGEST.cpuTimeMs()) return java.util.Optional.empty();
            int seconds = (int) Math.ceil(cpuTimeMs * SPARE / 1000);
            return java.util.Optional.of(ofCpu(Math.clamp(seconds * 1000L, USUAL.cpuTimeMs(), LONGEST.cpuTimeMs())));
        }

        /** Never below the usual: a lobby prepared before the limit was raised keeps up with it. */
        Limits atLeastUsual() {
            return cpuTimeMs < USUAL.cpuTimeMs() ? USUAL : this;
        }
    }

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
                            // The one thing its lecturer can mend is named.
                            "PAYLOAD_TOO_LARGE".equals(error.code())
                                    ? new SubmissionGrade.Error("TASK_TESTS_TOO_LARGE", false)
                                    : "TESTS_BROKEN".equals(error.code())
                                    ? new SubmissionGrade.Error("TASK_TESTS_BROKEN", false)
                                    : new SubmissionGrade.Error("RUNNER_EXECUTION_FAILED", error.retryable()));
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
            require("EXTERNAL_COMPARISON".equals(gradingIntegrity) && status != null && testResults != null
                    && totalTests > 0 && totalTests <= 200 && testResults.size() == totalTests
                    && valid(sandboxCpuTimeMs) && valid(sandboxPeakMemoryBytes));
            var ids = new HashSet<String>();
            var cases = new ArrayList<SubmissionGrade.Case>();
            int index = 0, publicPassed = 0, publicTotal = 0, hiddenPassed = 0, hiddenTotal = 0;
            for (var suite : request.testSuites()) {
                boolean discover = suite.cases().isEmpty();
                int count = 0;
                while (index < totalTests) {
                    var test = testResults.get(index);
                    if (test == null || !suite.suiteId().equals(test.suiteId())) break;
                    require(test.status() != null && suite.visibility().equals(test.visibility())
                            && test.testId() != null && test.testId().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                            && ids.add(test.testId())
                            && (discover || (count < suite.cases().size() && suite.cases().get(count).testId().equals(test.testId()))));
                    index++;
                    count++;
                    boolean passed = test.status() == TestVerdict.ACCEPTED;
                    boolean hidden = !"PUBLIC".equals(suite.visibility());
                    // A hidden test keeps only its result: its input and outputs never leave the Runner's report.
                    cases.add(new SubmissionGrade.Case(test.testId(), hidden, test.status(),
                            hidden ? null : test.input(), hidden ? null : test.expectedOutput(),
                            hidden ? null : test.actualOutput()));
                    if ("PUBLIC".equals(suite.visibility())) {
                        publicTotal++;
                        if (passed) publicPassed++;
                    } else {
                        hiddenTotal++;
                        if (passed) hiddenPassed++;
                    }
                }
                require(count > 0 && (discover || count == suite.cases().size()));
            }
            require(index == totalTests && passedTests == publicPassed + hiddenPassed
                    && (status != Verdict.ACCEPTED || passedTests == totalTests)
                    && (passedTests != totalTests || status == Verdict.ACCEPTED));
            require(benchmark != null);
            return new SubmissionGrade.Result(status,
                    new SubmissionGrade.Counts(publicPassed, publicTotal),
                    new SubmissionGrade.Counts(hiddenPassed, hiddenTotal), sandboxCpuTimeMs, sandboxPeakMemoryBytes,
                    benchmark.sanitized(status), List.copyOf(cases), request.limits().cpuTimeMs());
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Test(String testId, String suiteId, String visibility, TestVerdict status,
                JsonNode input, JsonNode expectedOutput, JsonNode actualOutput) {}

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
