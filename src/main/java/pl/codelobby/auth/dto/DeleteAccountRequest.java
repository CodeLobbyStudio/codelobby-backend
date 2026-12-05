package pl.codelobby.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** The account's address typed again, and the password when the account has one. */
public record DeleteAccountRequest(
        @NotBlank @Size(max = 320) String confirmEmail,
        @Size(max = 72) String password
) {
}
