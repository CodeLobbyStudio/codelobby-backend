package pl.codelobby.auth;

import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * The university and student number on a profile come only from a university address a
 * sign-in provider (Google, GitHub) verified: nobody types them in. The university is the
 * address's domain, the number its local part where that is the number (123456@student.pwr.edu.pl).
 * One account per university address.
 */
@Service
public class AcademicVerification {

    private final AcademicDomains domains;
    private final UserRepository users;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public AcademicVerification(AcademicDomains domains, UserRepository users) {
        this(domains, users, Clock.systemUTC());
    }

    AcademicVerification(AcademicDomains domains, UserRepository users, Clock clock) {
        this.domains = domains;
        this.users = users;
        this.clock = clock;
    }

    /**
     * At sign-in with a provider: the best university address among the verified ones (one with
     * a student number first, then a student's, then any) confirms the university, once.
     */
    void confirmVerified(User user, Collection<String> verifiedEmails) {
        if (user.getAcademicEmail() != null) return;
        record Found(String email, AcademicDomains.Academic academic) {
        }
        List<Found> found = new ArrayList<>();
        for (String raw : verifiedEmails) {
            if (raw == null) continue;
            String email = raw.trim().toLowerCase(Locale.ROOT);
            domains.of(email).ifPresent(academic -> found.add(new Found(email, academic)));
        }
        found.stream()
                .sorted(Comparator
                        .comparing((Found it) -> it.academic().studentNumber() == null)
                        .thenComparing(it -> !it.academic().student()))
                .filter(it -> users.findByAcademicEmail(it.email()).isEmpty())
                .findFirst()
                .ifPresent(it -> user.confirmAcademic(
                        it.email(),
                        it.academic().institution(),
                        it.academic().student(),
                        it.academic().studentNumber(),
                        Instant.now(clock)));
    }
}
