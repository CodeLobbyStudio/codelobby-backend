package pl.codelobby.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** The address typed on the first sign-in screen (what comes next?), or the one a code goes to. */
public record EmailStartRequest(

        @NotBlank
        @Email
        @Size(max = 230)
        String email

) {

    public EmailStartRequest {
        if (email != null) {
            email = email.trim();
        }
    }
}
