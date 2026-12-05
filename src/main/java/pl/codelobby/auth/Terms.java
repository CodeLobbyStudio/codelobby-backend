package pl.codelobby.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * The terms (Regulamin) in force: their version, as the page shows it ("Obowiązuje od"). A new
 * account records the version it accepted, and when.
 */
@Component
public class Terms {

    private final String version;

    public Terms(@Value("${app.terms.version:2026-12-17}") String version) {
        this.version = version.trim();
    }

    public String version() {
        return version;
    }

    /** Records that the person accepted the terms in force. */
    void accept(User user) {
        if (!version.equals(user.getTermsVersion())) user.acceptTerms(version, Instant.now());
    }
}
