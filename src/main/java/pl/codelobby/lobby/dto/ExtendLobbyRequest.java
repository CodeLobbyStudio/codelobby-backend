package pl.codelobby.lobby.dto;

import jakarta.validation.constraints.*;

/** How many minutes the host adds to the running session. */
public record ExtendLobbyRequest(@NotNull @Min(1) @Max(60) Integer minutes) {
}
