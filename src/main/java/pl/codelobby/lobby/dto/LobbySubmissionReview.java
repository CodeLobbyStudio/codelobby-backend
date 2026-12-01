package pl.codelobby.lobby.dto;

import java.util.List;

/**
 * What the host needs to look at one submission as in the editor: the submitted files, the task as the
 * participant saw it (title, description, starter and read-only files, public test ids; never the test
 * sources) and the stored public test run.
 */
public record LobbySubmissionReview(List<LobbyRunRequest.File> files, Evaluation publicEvaluation,
                                    boolean hasPublicTests, String title, String description,
                                    List<LobbyWorkspaceResponse.File> taskFiles, List<String> publicTestIds) {
    public record Evaluation(LobbyRunResponse.Verdict status, int passedTests, int totalTests, Double sandboxCpuTimeMs) {
    }
}
