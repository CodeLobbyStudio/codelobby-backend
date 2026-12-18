package pl.codelobby.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record ForgotPasswordRequest(
        @NotBlank @Email @Size(max = 230) String email,

        /** Where to go after setting the new password (a path in the app, e.g. a lobby invitation). */
        @Size(max = 512) String returnTo
) {
}
