package pl.codelobby.auth;

import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;

/** Google: OpenID Connect, the ID token checked against Google's keys, the nonce and our client ID. */
@Component
public class GoogleSignInProvider implements SignInProvider {

    private static final String AUTHORIZE = "https://accounts.google.com/o/oauth2/v2/auth";

    private final GoogleTokenVerifier verifier;
    private final GoogleCodeExchange exchange;

    public GoogleSignInProvider(GoogleTokenVerifier verifier, GoogleCodeExchange exchange) {
        this.verifier = verifier;
        this.exchange = exchange;
    }

    @Override
    public String name() {
        return "google";
    }

    @Override
    public boolean enabled() {
        return verifier.enabled() && exchange.enabled();
    }

    @Override
    public URI authorizeUrl(String redirectUri, String state, String nonce, String codeChallenge) {
        return UriComponentsBuilder.fromUriString(AUTHORIZE)
                .queryParam("client_id", verifier.clientId())
                .queryParam("redirect_uri", redirectUri)
                .queryParam("response_type", "code")
                .queryParam("scope", "openid email profile")
                .queryParam("state", state)
                .queryParam("nonce", nonce)
                .queryParam("code_challenge", codeChallenge)
                .queryParam("code_challenge_method", "S256")
                .queryParam("prompt", "select_account")
                .encode()
                .build()
                .toUri();
    }

    @Override
    public ExternalIdentity identity(String code, String codeVerifier, String redirectUri, String nonce) {
        return verifier.verify(exchange.idToken(code, codeVerifier, redirectUri), nonce);
    }
}
