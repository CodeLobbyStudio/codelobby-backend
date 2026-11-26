package pl.codelobby.lobby.dto;

/** One submission's grade in the host's overview of a lobby; grade is null before grading starts. */
public record LobbySubmissionGrade(Long submissionId, SubmissionGrade grade) {}
