package pl.codelobby.auth.dto;

/** A code to sign in went to the address (if it has an account): the page sends it back with the ticket. */
public record EmailCodeSentResponse(
        String ticket,
        long resendAfterSeconds
) {
}
