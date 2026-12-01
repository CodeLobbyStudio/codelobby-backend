package pl.codelobby.lobby.dto;

import java.time.Instant;

public record LobbySubmissionSummary(Long id, Long userId, Long taskId, String title, Instant submittedAt) {
}
