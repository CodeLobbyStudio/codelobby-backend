package pl.codelobby.lobby.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.JsonNode;

import java.util.List;

/**
 * Durable, deliberately small view of a Submit job. Never includes test source or hidden output:
 * per test only its result, and only a public test keeps its input and outputs.
 */
public record SubmissionGrade(State state, Result result, Error error) {
    public enum State { QUEUED, RUNNING, FINISHED, FAILED }

    public record Counts(int passed, int total) {}

    public record Result(LobbyRunResponse.Verdict status, Counts publicTests, Counts hiddenTests,
                         Double sandboxCpuTimeMs, Long sandboxPeakMemoryBytes, Benchmark benchmark,
                         @JsonInclude(JsonInclude.Include.NON_NULL) List<Case> tests,
                         /* The time it had for all the tests; unknown for grades from before it varied. */
                         @JsonInclude(JsonInclude.Include.NON_NULL) Integer cpuLimitMs) {
        public Result(LobbyRunResponse.Verdict status, Counts publicTests, Counts hiddenTests,
                      Double sandboxCpuTimeMs, Long sandboxPeakMemoryBytes, Benchmark benchmark) {
            this(status, publicTests, hiddenTests, sandboxCpuTimeMs, sandboxPeakMemoryBytes, benchmark, null, null);
        }
    }

    /** One test of the grade, in the Runner's order; a hidden test has no input or outputs. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Case(String testId, boolean hidden, LobbyRunResponse.TestVerdict status,
                       JsonNode input, JsonNode expectedOutput, JsonNode actualOutput) {}

    /** For its author: test by test what "Run" shows them anyway, of the hidden tests only the totals. */
    public SubmissionGrade withoutHiddenTests() {
        if (result == null || result.tests() == null) return this;
        return withTests(result.tests().stream().filter(test -> !test.hidden()).toList());
    }

    /** The same grade without its tests: for lists of grades. */
    public SubmissionGrade withoutTests() {
        if (result == null || result.tests() == null) return this;
        return withTests(null);
    }

    private SubmissionGrade withTests(List<Case> tests) {
        return new SubmissionGrade(state, new Result(result.status(), result.publicTests(), result.hiddenTests(),
                result.sandboxCpuTimeMs(), result.sandboxPeakMemoryBytes(), result.benchmark(), tests,
                result.cpuLimitMs()), error);
    }

    public record Benchmark(String state, String reason, Double runtimeMs,
                            Double sandboxCpuTimeMs, Long peakMemoryBytes) {}

    public record Error(String code, boolean retryable) {}
}
