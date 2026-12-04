package pl.codelobby.auth.dto;

/** Asked for a link by e-mail; the same answer whether the address has an account or not. */
public record EmailSentResponse(
        long resendAfterSeconds
) {
}
