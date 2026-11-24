package pl.codelobby.lobby.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

public record LobbyDraftRequest(
        @NotNull @PositiveOrZero Long revision,
        @NotNull @Valid LobbyRunRequest solution
) {}
