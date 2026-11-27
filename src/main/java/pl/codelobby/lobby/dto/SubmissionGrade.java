package pl.codelobby.lobby.dto;

/** Durable, deliberately small view of a Submit job. Never includes test source or hidden output. */
public record SubmissionGrade(State state, Result result, Error error) {
    public enum State { QUEUED, RUNNING, FINISHED, FAILED }

    public record Counts(int passed, int total) {}

    public record Result(LobbyRunResponse.Verdict status, Counts publicTests, Counts hiddenTests,
                         Double sandboxCpuTimeMs, Long sandboxPeakMemoryBytes, Benchmark benchmark) {}

    public record Benchmark(String state, String reason, Double runtimeMs,
                            Double sandboxCpuTimeMs, Long peakMemoryBytes) {}

    public record Error(String code, boolean retryable) {}
}
