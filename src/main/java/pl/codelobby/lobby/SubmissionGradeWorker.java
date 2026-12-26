package pl.codelobby.lobby;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import pl.codelobby.lobby.dto.SubmissionGrade;

import java.time.Instant;

@Component
@ConditionalOnProperty(name = "app.runner.grading-enabled", havingValue = "true", matchIfMissing = true)
class SubmissionGradeWorker {
    private static final Logger log = LoggerFactory.getLogger(SubmissionGradeWorker.class);
    private final SubmissionGradeStore store;
    private final RunnerSubmissionClient runner;

    SubmissionGradeWorker(SubmissionGradeStore store, RunnerSubmissionClient runner) {
        this.store = store;
        this.runner = runner;
    }

    @Scheduled(fixedDelayString = "${app.runner.poll-delay-ms:1000}")
    void poll() {
        // HTTP runs outside transactions and row locks. Leases recover after backend restarts.
        for (int count = 0; count < 4; count++) {
            var next = store.claim();
            if (next.isEmpty()) return;
            process(next.get());
        }
    }

    private void process(SubmissionGradeStore.Claim claim) {
        if (Instant.now().isAfter(claim.deadline())) {
            store.save(claim, SubmissionGradeStore.failed("GRADING_TIMEOUT", true), claim.acknowledged(), 1);
            return;
        }
        try {
            var grade = claim.frozenSuites().isEmpty() ? runner.exchange(claim.request(), claim.acknowledged())
                    : runner.exchange(claim.request(), false, claim.frozenSuites());
            store.save(claim, grade, true, 1);
        } catch (RunnerSubmissionClient.Failure exception) {
            if (exception.retryable) {
                store.save(claim, new SubmissionGrade(claim.acknowledged()
                        ? SubmissionGrade.State.RUNNING : SubmissionGrade.State.QUEUED, null, null),
                        claim.acknowledged(), exception.retrySeconds);
            } else {
                store.save(claim, SubmissionGradeStore.failed(exception.code,
                        "RUNNER_JOB_LOST".equals(exception.code)), claim.acknowledged(), 1);
                log.warn("Submission {} grading stopped: {}", claim.id(), exception.code);
            }
        }
    }
}

/** Off in a process that does one thing beside the server and exits (ShowLobby): it must not take work. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "app.workers.enabled", havingValue = "true", matchIfMissing = true)
@EnableScheduling
class SubmissionSchedulingConfiguration {}
