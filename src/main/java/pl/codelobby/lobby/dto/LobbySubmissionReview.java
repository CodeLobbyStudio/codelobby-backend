package pl.codelobby.lobby.dto;

import java.util.List;

public record LobbySubmissionReview(List<LobbyRunRequest.File> files, Evaluation publicEvaluation) {
    public record Evaluation(LobbyRunResponse.Verdict status, int passedTests, int totalTests, Double sandboxCpuTimeMs) {
    }
}
