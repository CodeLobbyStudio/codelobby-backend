package pl.codelobby.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

/**
 * Trades the sign-in code Google sent back for Google's tokens, server to server, with the
 * client secret and the PKCE verifier: only this server, which started the sign-in, can.
 */
@Component
public class GoogleCodeExchange {

    private static final URI TOKEN = URI.create("https://oauth2.googleapis.com/token");

    private final String clientId;
    private final String clientSecret;
    private final RestClient client;

    public GoogleCodeExchange(
            @Value("${app.google.client-id:}") String clientId,
            @Value("${app.google.client-secret:}") String clientSecret
    ) {
        this.clientId = clientId == null ? "" : clientId.trim();
        this.clientSecret = clientSecret == null ? "" : clientSecret.trim();
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(Duration.ofSeconds(8));
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    public boolean enabled() {
        return !clientId.isEmpty() && !clientSecret.isEmpty();
    }

    /** The ID token for the code; throws if Google refuses the code. */
    public String idToken(String code, String verifier, String redirectUri) {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("grant_type", "authorization_code");
        form.add("code", code);
        form.add("code_verifier", verifier);
        form.add("redirect_uri", redirectUri);
        form.add("client_id", clientId);
        form.add("client_secret", clientSecret);
        Map<String, Object> tokens = client.post().uri(TOKEN)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form)
                .retrieve()
                .body(new ParameterizedTypeReference<Map<String, Object>>() {});
        Object idToken = tokens == null ? null : tokens.get("id_token");
        if (!(idToken instanceof String value) || value.isBlank()) {
            throw new IllegalStateException("Google returned no ID token");
        }
        return value;
    }
}
