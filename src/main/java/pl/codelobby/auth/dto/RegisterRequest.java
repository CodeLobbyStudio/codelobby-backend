package pl.codelobby.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record RegisterRequest(

        @NotBlank
        @Email
        @Size(max = 230)
        String email,

        /** Left out: an account without a password, which signs in with codes by e-mail. */
        @Size(min = 8, max = 72)
        @Pattern(regexp = "(?s).*\\S.*")
        String password,

        /** Where to go after confirming the address (a path in the app, e.g. a lobby invitation). */
        @Size(max = 512)
        String returnTo,

        /** The sign-up form said that making the account accepts the terms. */
        Boolean acceptTerms

) {

    public RegisterRequest(String email, String password) {
        this(email, password, null, null);
    }


    public RegisterRequest {
        if (email != null) {
            email = email.trim();
        }
    }
}
