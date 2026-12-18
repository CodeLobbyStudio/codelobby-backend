package pl.codelobby.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** "Wyślij ponownie": the ticket of the page whose code did not come, or ended. */
public record EmailCodeAgainRequest(

        @NotBlank
        @Size(max = 128)
        String ticket

) {
}
