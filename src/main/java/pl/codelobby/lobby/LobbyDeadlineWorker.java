package pl.codelobby.lobby;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

@Component
class LobbyDeadlineWorker {
    private static final Logger log = LoggerFactory.getLogger(LobbyDeadlineWorker.class);
    private final LobbyRepository lobbies;
    private final LobbyFlowService flow;

    LobbyDeadlineWorker(LobbyRepository lobbies, LobbyFlowService flow) {
        this.lobbies = lobbies;
        this.flow = flow;
    }

    @Scheduled(fixedDelay = 1000)
    void finishExpiredLobbies() {
        for (Long id : lobbies.findExpiredIds(LobbyStatus.ACTIVE, Instant.now(), PageRequest.of(0, 25))) {
            try {
                flow.finishExpired(id);
            } catch (RuntimeException failure) {
                log.warn("Could not finalize expired lobby {}", id, failure);
            }
        }
    }
}
