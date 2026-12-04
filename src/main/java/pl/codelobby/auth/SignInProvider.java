package pl.codelobby.auth;

import java.net.URI;

/**
 * A provider to sign in with ("Kontynuuj z Google", "Kontynuuj z GitHub"): where to send the
 * browser, and who signed in once it is back with a code. The shared part (state, PKCE,
 * one-time code for the page) is OAuthSignIn's.
 */
public interface SignInProvider {

    /** As in the addresses: /api/auth/{name}/start. */
    String name();

    boolean enabled();

    /** The provider's sign-in page for this attempt. */
    URI authorizeUrl(String redirectUri, String state, String nonce, String codeChallenge);

    /**
     * Trades the code (server to server, with the client secret and the PKCE verifier) and says
     * who signed in. Throws ApiException SIGN_IN_EMAIL_NOT_VERIFIED for an account without a
     * verified e-mail, anything else when the provider refuses.
     */
    ExternalIdentity identity(String code, String codeVerifier, String redirectUri, String nonce);
}
