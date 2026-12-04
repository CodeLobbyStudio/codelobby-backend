package pl.codelobby.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** The token from a link sent by e-mail. */
public record EmailLinkRequest(
        @NotBlank @Size(max = 128) String token
) {
}
