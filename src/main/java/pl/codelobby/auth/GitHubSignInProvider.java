package pl.codelobby.auth;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import pl.codelobby.common.error.ApiException;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * GitHub (OAuth app): the code traded for an access token with the client secret and PKCE, then
 * the account and its primary, verified e-mail read from GitHub's API. The access token is used
 * only here and then dropped.
 */
@Component
public class GitHubSignInProvider implements SignInProvider {

    private static final String AUTHORIZE = "https://github.com/login/oauth/authorize";

    private final String clientId;
    private final String clientSecret;
    private final GitHubApi github;

    @Autowired
    public GitHubSignInProvider(
            @Value("${app.github.client-id:}") String clientId,
            @Value("${app.github.client-secret:}") String clientSecret
    ) {
        this(clientId, clientSecret, null);
    }

    /** With any answers from GitHub, for tests. */
    GitHubSignInProvider(String clientId, String clientSecret, GitHubApi github) {
        this.clientId = clientId == null ? "" : clientId.trim();
        this.clientSecret = clientSecret == null ? "" : clientSecret.trim();
        this.github = github != null ? github : http(this.clientId, this.clientSecret);
    }

    @Override
    public String name() {
        return "github";
    }

    @Override
    public boolean enabled() {
        return !clientId.isEmpty() && !clientSecret.isEmpty();
    }

    @Override
    public URI authorizeUrl(String redirectUri, String state, String nonce, String codeChallenge) {
        return UriComponentsBuilder.fromUriString(AUTHORIZE)
                .queryParam("client_id", clientId)
                .queryParam("redirect_uri", redirectUri)
                // The account's name and its e-mail addresses (to find the verified primary one).
                .queryParam("scope", "read:user user:email")
                .queryParam("state", state)
                .queryParam("code_challenge", codeChallenge)
                .queryParam("code_challenge_method", "S256")
                .queryParam("allow_signup", "true")
                .encode()
                .build()
                .toUri();
    }

    @Override
    public ExternalIdentity identity(String code, String codeVerifier, String redirectUri, String nonce) {
        String token = github.accessToken(code, codeVerifier, redirectUri);
        Map<String, Object> user = github.user(token);
        var verified = github.emails(token).stream()
                .filter(entry -> Boolean.TRUE.equals(entry.get("verified")))
                .filter(entry -> entry.get("email") instanceof String)
                .toList();
        String email = verified.stream()
                .filter(entry -> Boolean.TRUE.equals(entry.get("primary")))
                .map(entry -> (String) entry.get("email"))
                .findFirst()
                .orElseThrow(() -> new ApiException(
                        HttpStatus.UNAUTHORIZED,
                        "SIGN_IN_EMAIL_NOT_VERIFIED",
                        "The GitHub account has no verified primary e-mail address"
                ));
        // Other verified addresses: a university one (e.g. for the student pack) names the university.
        var others = verified.stream()
                .map(entry -> (String) entry.get("email"))
                .filter(other -> !other.equalsIgnoreCase(email))
                .toList();
        // The number stays when the login or the address changes; without it nobody can be told apart.
        Object id = user.get("id");
        if (id == null) throw new IllegalStateException("GitHub did not say whose account it is");
        String[] name = names(user.get("name"));
        return new ExternalIdentity(String.valueOf(id), email, name[0], name[1], others);
    }

    /** "Ada Maria Nowak" → "Ada Maria" and "Nowak"; a single word or none gives no name. */
    static String[] names(Object value) {
        if (!(value instanceof String text) || text.isBlank()) return new String[] {null, null};
        String name = text.strip().replaceAll("\\s+", " ");
        int last = name.lastIndexOf(' ');
        if (last <= 0) return new String[] {null, null};
        return new String[] {name.substring(0, last), name.substring(last + 1)};
    }

    /** GitHub's token endpoint and the API calls signing in needs. */
    interface GitHubApi {
        String accessToken(String code, String codeVerifier, String redirectUri);

        Map<String, Object> user(String accessToken);

        List<Map<String, Object>> emails(String accessToken);
    }

    private static GitHubApi http(String clientId, String clientSecret) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(Duration.ofSeconds(8));
        RestClient client = RestClient.builder()
                .requestFactory(factory)
                .defaultHeader("User-Agent", "CodeLobby")
                .build();
        return new GitHubApi() {
            @Override
            public String accessToken(String code, String codeVerifier, String redirectUri) {
                var form = new LinkedMultiValueMap<String, String>();
                form.add("client_id", clientId);
                form.add("client_secret", clientSecret);
                form.add("code", code);
                form.add("code_verifier", codeVerifier);
                form.add("redirect_uri", redirectUri);
                Map<String, Object> answer = client.post()
                        .uri("https://github.com/login/oauth/access_token")
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .body(form)
                        .retrieve()
                        .body(new ParameterizedTypeReference<Map<String, Object>>() {});
                // GitHub answers 200 with an "error" field for a bad or used code.
                Object token = answer == null ? null : answer.get("access_token");
                if (!(token instanceof String value) || value.isBlank()) {
                    throw new IllegalStateException("GitHub refused the sign-in code");
                }
                return value;
            }

            @Override
            public Map<String, Object> user(String accessToken) {
                return client.get().uri("https://api.github.com/user")
                        .accept(MediaType.parseMediaType("application/vnd.github+json"))
                        .headers(headers -> headers.setBearerAuth(accessToken))
                        .retrieve()
                        .body(new ParameterizedTypeReference<Map<String, Object>>() {});
            }

            @Override
            public List<Map<String, Object>> emails(String accessToken) {
                List<Map<String, Object>> emails = client.get().uri("https://api.github.com/user/emails")
                        .accept(MediaType.parseMediaType("application/vnd.github+json"))
                        .headers(headers -> headers.setBearerAuth(accessToken))
                        .retrieve()
                        .body(new ParameterizedTypeReference<List<Map<String, Object>>>() {});
                return emails == null ? List.of() : emails;
            }
        };
    }
}
