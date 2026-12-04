package pl.codelobby.auth;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import pl.codelobby.common.error.ApiException;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

/**
 * Microsoft (Entra ID): school and work accounts of any organization (the university's Microsoft
 * 365, e.g. 123456@student.pwr.edu.pl) and personal Microsoft accounts. The code is traded for an
 * ID token with the client secret and PKCE, and the token is checked: Microsoft's keys, issued for
 * the account's own organization, for this app, not expired, with this sign-in's nonce.
 *
 * <p>The e-mail address counts only when Microsoft vouches for it: a personal account's address,
 * or an organization's address whose domain the organization proved it owns ({@code xms_edov}).
 * An organization can write any address into its accounts, so an unproven one must not open an
 * existing CodeLobby account (the "nOAuth" mistake).
 */
@Component
public class MicrosoftSignInProvider implements SignInProvider {

    private static final String AUTHORITY = "https://login.microsoftonline.com/common/oauth2/v2.0";
    private static final String KEYS = "https://login.microsoftonline.com/common/discovery/v2.0/keys";
    /** The organization of personal Microsoft accounts (outlook.com, hotmail.com, live.com). */
    static final String PERSONAL_ACCOUNTS = "9188040d-6c67-4c5b-b112-36a304b66dad";

    private final String clientId;
    private final String clientSecret;
    private final MicrosoftApi microsoft;
    private final JwtDecoder decoder;

    @Autowired
    public MicrosoftSignInProvider(
            @Value("${app.microsoft.client-id:}") String clientId,
            @Value("${app.microsoft.client-secret:}") String clientSecret
    ) {
        this(clientId, clientSecret, null, NimbusJwtDecoder.withJwkSetUri(KEYS)
                .jwsAlgorithm(SignatureAlgorithm.RS256)
                .build());
    }

    /** With any token endpoint and signing keys, for tests. */
    MicrosoftSignInProvider(String clientId, String clientSecret, MicrosoftApi microsoft, JwtDecoder decoder) {
        this.clientId = clientId == null ? "" : clientId.trim();
        this.clientSecret = clientSecret == null ? "" : clientSecret.trim();
        this.microsoft = microsoft != null ? microsoft : http(this.clientId, this.clientSecret);
        this.decoder = decoder;
        if (decoder instanceof NimbusJwtDecoder nimbus) nimbus.setJwtValidator(validator(this.clientId));
    }

    @Override
    public String name() {
        return "microsoft";
    }

    @Override
    public boolean enabled() {
        return !clientId.isEmpty() && !clientSecret.isEmpty();
    }

    @Override
    public URI authorizeUrl(String redirectUri, String state, String nonce, String codeChallenge) {
        return UriComponentsBuilder.fromUriString(AUTHORITY + "/authorize")
                .queryParam("client_id", clientId)
                .queryParam("response_type", "code")
                .queryParam("response_mode", "query")
                .queryParam("redirect_uri", redirectUri)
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
        Jwt token;
        try {
            token = decoder.decode(microsoft.idToken(code, codeVerifier, redirectUri));
        } catch (JwtException invalid) {
            throw invalidToken();
        }
        if (nonce == null || !nonce.equals(token.getClaimAsString("nonce"))) throw invalidToken();
        String tenant = token.getClaimAsString("tid");
        String email = token.getClaimAsString("email");
        boolean vouched = PERSONAL_ACCOUNTS.equals(tenant) || truthy(token.getClaims().get("xms_edov"));
        if (email == null || email.isBlank() || !email.contains("@") || !vouched) {
            throw new ApiException(
                    HttpStatus.UNAUTHORIZED,
                    "SIGN_IN_EMAIL_NOT_VERIFIED",
                    "Microsoft did not confirm this account's e-mail address"
            );
        }
        String given = token.getClaimAsString("given_name");
        String family = token.getClaimAsString("family_name");
        if (given == null || family == null) {
            String[] name = GitHubSignInProvider.names(token.getClaimAsString("name"));
            given = name[0];
            family = name[1];
        }
        // The person within their organization: oid is the same across apps, tid names the organization.
        String person = token.getClaimAsString("oid") != null ? token.getClaimAsString("oid") : token.getSubject();
        return new ExternalIdentity(tenant + ":" + person, email, given, family);
    }

    /** xms_edov comes as true, "true" or 1 depending on the account. */
    private static boolean truthy(Object value) {
        return Boolean.TRUE.equals(value) || "true".equalsIgnoreCase(String.valueOf(value)) || "1".equals(String.valueOf(value));
    }

    /**
     * Issued for this app, in time, and by the account's own organization: the issuer must be
     * https://login.microsoftonline.com/{tid}/v2.0 with the token's own tid.
     */
    static OAuth2TokenValidator<Jwt> validator(String clientId) {
        OAuth2TokenValidator<Jwt> issuer = token -> {
            String tenant = token.getClaimAsString("tid");
            String expected = "https://login.microsoftonline.com/" + tenant + "/v2.0";
            return tenant != null && tenant.matches("[0-9a-fA-F-]{36}") && expected.equals(token.getClaimAsString("iss"))
                    ? OAuth2TokenValidatorResult.success()
                    : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Wrong issuer", null));
        };
        OAuth2TokenValidator<Jwt> audience = token -> token.getAudience() != null && token.getAudience().contains(clientId)
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Wrong audience", null));
        return new DelegatingOAuth2TokenValidator<>(new JwtTimestampValidator(Duration.ofSeconds(60)), issuer, audience);
    }

    private static ApiException invalidToken() {
        return new ApiException(
                HttpStatus.UNAUTHORIZED,
                "MICROSOFT_TOKEN_INVALID",
                "Microsoft's answer could not be verified"
        );
    }

    /** Microsoft's token endpoint: the sign-in code for an ID token. */
    interface MicrosoftApi {
        String idToken(String code, String codeVerifier, String redirectUri);
    }

    private static MicrosoftApi http(String clientId, String clientSecret) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(Duration.ofSeconds(8));
        RestClient client = RestClient.builder().requestFactory(factory).build();
        return (code, codeVerifier, redirectUri) -> {
            var form = new LinkedMultiValueMap<String, String>();
            form.add("client_id", clientId);
            form.add("client_secret", clientSecret);
            form.add("grant_type", "authorization_code");
            form.add("code", code);
            form.add("code_verifier", codeVerifier);
            form.add("redirect_uri", redirectUri);
            form.add("scope", "openid email profile");
            Map<String, Object> tokens = client.post().uri(AUTHORITY + "/token")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
                    .retrieve()
                    .body(new ParameterizedTypeReference<Map<String, Object>>() {});
            Object idToken = tokens == null ? null : tokens.get("id_token");
            if (!(idToken instanceof String value) || value.isBlank()) {
                throw new IllegalStateException("Microsoft returned no ID token");
            }
            return value;
        };
    }
}
