package pl.codelobby.auth.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Not usable yet: the address waits to be confirmed. Signing up, a code went to it, which the page
 * sends back with the ticket; for a new address of an account (no ticket), a link. Asking again
 * (the same request) sends a new one after resendAfterSeconds.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RegisterResponse(
        String email,
        long resendAfterSeconds,
        String ticket
) {

    public RegisterResponse(String email, long resendAfterSeconds) {
        this(email, resendAfterSeconds, null);
    }
}
