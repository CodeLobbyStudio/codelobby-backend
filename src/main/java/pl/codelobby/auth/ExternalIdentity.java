package pl.codelobby.auth;

import java.util.List;

/**
 * Who a sign-in provider (Google, GitHub) says signed in: its stable id for the person, the
 * verified e-mail address the account uses, the name when shared, and any other addresses the
 * provider verified (GitHub keeps several, e.g. a university one added for the student pack).
 */
public record ExternalIdentity(
        String subject,
        String email,
        String givenName,
        String familyName,
        List<String> otherVerifiedEmails
) {

    public ExternalIdentity {
        otherVerifiedEmails = otherVerifiedEmails == null ? List.of() : List.copyOf(otherVerifiedEmails);
    }

    public ExternalIdentity(String subject, String email, String givenName, String familyName) {
        this(subject, email, givenName, familyName, List.of());
    }
}
