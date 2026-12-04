package pl.codelobby.auth.dto;

/** A link from an e-mail worked: the session, and where the person was going (or null). */
public record EmailLinkResponse(
        String accessToken,
        String tokenType,
        String returnTo
) {
}
