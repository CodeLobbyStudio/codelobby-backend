package pl.codelobby.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** The new address, and the current password when the account has one. */
public record ChangeEmailRequest(
        @NotBlank @Email @Size(max = 230) String email,
        @Size(max = 72) String password
) {
}
