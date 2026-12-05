package pl.codelobby.lobby;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import pl.codelobby.common.error.ApiException;
import pl.codelobby.lobby.dto.LobbyRunRequest;

import java.util.List;

@RestController
@RequestMapping("/api/lobbies/{lobbyId}/speed-rankings")
class SpeedRankingController {
    private final SpeedRankingService rankings;

    SpeedRankingController(SpeedRankingService rankings) {
        this.rankings = rankings;
    }

    @GetMapping
    List<SpeedRanking.View> list(@AuthenticationPrincipal Jwt jwt, @PathVariable long lobbyId) {
        return rankings.list(lobbyId, userId(jwt));
    }

    @PostMapping("/{taskId}/prepare")
    List<SpeedRanking.View> prepare(@AuthenticationPrincipal Jwt jwt, @PathVariable long lobbyId, @PathVariable long taskId,
            @Valid @RequestBody LobbyRunRequest reference) {
        long userId = userId(jwt);
        rankings.prepare(lobbyId, taskId, userId, reference);
        return rankings.list(lobbyId, userId);
    }

    private static long userId(Jwt jwt) {
        try {
            return Long.parseLong(jwt == null ? null : jwt.getSubject());
        } catch (NumberFormatException invalid) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Invalid access token");
        }
    }
}
