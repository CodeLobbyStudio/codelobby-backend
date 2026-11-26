package pl.codelobby.lobby;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.time.Instant;
import java.time.Duration;
import java.util.stream.Collectors;

@Component
class SpeedRankingWorker {
    private static final Duration WINDOW = Duration.ofHours(2);
    private final SpeedRankingStore store;
    private final SpeedRankingClient runner;

    SpeedRankingWorker(SpeedRankingStore store, SpeedRankingClient runner) {
        this.store = store;
        this.runner = runner;
    }

    @Scheduled(fixedDelay = 3000)
    void poll() {
        if (runner.enabled()) store.claim().ifPresent(this::process);
    }

    private void process(SpeedRankingStore.Claim claim) {
        if (claim.startedAt().plus(WINDOW).isBefore(Instant.now())) {
            store.save(claim, SpeedRanking.Result.unavailable("RANKING_TIMEOUT"), false, 0);
            return;
        }
        // The lobby lock in claim fences the last Submit before this fresh read.
        if (store.status(claim.task()).orElseThrow().pendingGrades()) {
            store.save(claim, null, claim.acknowledged(), 5);
            return;
        }
        var entrants = store.entrants(claim.task());
        if (entrants.isEmpty()) {
            store.save(claim, SpeedRanking.Result.unavailable("NO_ACCEPTED_SOLUTIONS"), false, 0);
            return;
        }
        var request = new SpeedRanking.Request(claim.jobId(), new SpeedRanking.Frozen(claim.reference(), claim.suites()),
                entrants, claim.variants());
        try {
            var reply = runner.exchange(request, claim.acknowledged());
            var ids = entrants.stream().map(SpeedRanking.Entrant::submissionId).collect(Collectors.toSet());
            if (reply == null || !request.id().equals(reply.id())
                    || (reply.result() != null && !reply.result().valid(ids, claim.variants().keySet()))) {
                store.save(claim, SpeedRanking.Result.unavailable("RANKING_INVALID_RESPONSE"), false, 0);
                return;
            }
            store.save(claim, reply.result(), true, 5);
        } catch (RestClientResponseException failure) {
            int status = failure.getStatusCode().value();
            if (status == 404 && claim.acknowledged()) {
                store.save(claim, null, false, 5);
            } else if (status == 429 || status == 503) {
                // The Runner is busy: release the lease and come back when it says, not a failure.
                store.save(claim, null, claim.acknowledged(), RunnerSubmissionClient.retryAfter(failure, 10, 60));
            } else if (status >= 500) {
                store.save(claim, null, claim.acknowledged(), 5);
            } else {
                store.save(claim, SpeedRanking.Result.unavailable("RANKING_INPUT_REJECTED"), false, 0);
            }
        } catch (RestClientException failure) {
            store.save(claim, null, claim.acknowledged(), 5);
        }
    }
}
