package pl.codelobby.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** The code from the e-mail, with the ticket of the page that asked for it. */
public record EmailCodeRequest(

        @NotBlank
        @Size(max = 128)
        String ticket,

        @NotBlank
        @Pattern(regexp = "\\d{6}")
        String code

) {
}
