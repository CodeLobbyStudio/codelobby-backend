package pl.codelobby.auth.dto;

import pl.codelobby.auth.SignInMethod;

import java.time.Instant;
import java.util.List;

public record UserProfileResponse(
        Long id,
        String email,
        Instant createdAt,
        String firstName,
        String lastName,
        String studentNumber,
        Academic academic,
        /** The person chose a password (otherwise one can be set with a link by e-mail). */
        boolean hasPassword,
        /** With what the person can sign in: PASSWORD, GOOGLE, GITHUB, MICROSOFT; may be empty. */
        List<SignInMethod> signInMethods
) {

    /** A confirmed university address; null until there is one. */
    public record Academic(String email, String institution, boolean student, Instant verifiedAt) {
    }
}
