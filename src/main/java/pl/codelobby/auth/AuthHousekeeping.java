package pl.codelobby.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;

/**
 * Once a day: sessions and e-mail links that ended over a week ago are deleted, and limits on
 * sending e-mails whose windows ended (a day) are forgotten.
 */
@Component
public class AuthHousekeeping {

    private static final Logger log = LoggerFactory.getLogger(AuthHousekeeping.class);
    private static final Duration KEEP = Duration.ofDays(7);

    private final AuthSessionRepository sessions;
    private final EmailTokenRepository tokens;
    private final SendLimits limits;

    public AuthHousekeeping(AuthSessionRepository sessions, EmailTokenRepository tokens, SendLimits limits) {
        this.sessions = sessions;
        this.tokens = tokens;
        this.limits = limits;
    }

    @Scheduled(cron = "${app.auth.housekeeping-cron:0 30 3 * * *}")
    @Transactional
    public void clean() {
        Instant before = Instant.now().minus(KEEP);
        int ended = sessions.deleteEndedBefore(before);
        int links = tokens.deleteEndedBefore(before);
        if (ended + links > 0) log.info("Deleted {} ended sessions and {} used or expired e-mail links", ended, links);
        limits.forgetBefore(Instant.now().minus(Duration.ofDays(2)));
    }
}
