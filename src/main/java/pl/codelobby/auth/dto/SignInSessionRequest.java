package pl.codelobby.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** The one-time code a provider sign-in left in the address of the page it came back to. */
public record SignInSessionRequest(
        @NotBlank
        @Size(max = 128)
        String code
) {
}
