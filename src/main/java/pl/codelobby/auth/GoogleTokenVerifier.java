package pl.codelobby.auth;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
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
import pl.codelobby.common.error.ApiException;

import java.util.Set;

/**
 * Checks the ID token Google returns for the sign-in code: signed with Google's keys, issued by
 * Google, for this app's client ID, not expired, carrying the nonce this sign-in started with,
 * and for a verified e-mail address. Without a configured client ID, signing in with Google is off.
 */
@Component
public class GoogleTokenVerifier {

    private static final String GOOGLE_KEYS = "https://www.googleapis.com/oauth2/v3/certs";
    private static final Set<String> GOOGLE_ISSUERS =
            Set.of("https://accounts.google.com", "accounts.google.com");

    private final String clientId;
    private final JwtDecoder decoder;

    @Autowired
    public GoogleTokenVerifier(@Value("${app.google.client-id:}") String clientId) {
        this(clientId, clientId == null || clientId.isBlank()
                ? null
                : NimbusJwtDecoder.withJwkSetUri(GOOGLE_KEYS)
                        .jwsAlgorithm(SignatureAlgorithm.RS256)
                        .build());
    }

    /** With any decoder, for tests that sign their own tokens. */
    GoogleTokenVerifier(String clientId, JwtDecoder decoder) {
        this.clientId = clientId == null ? "" : clientId.trim();
        this.decoder = this.clientId.isEmpty() ? null : decoder;
        if (this.decoder instanceof NimbusJwtDecoder nimbus) {
            nimbus.setJwtValidator(validator(this.clientId));
        }
    }

    public boolean enabled() {
        return decoder != null;
    }

    public String clientId() {
        return clientId;
    }

    public ExternalIdentity verify(String idToken, String nonce) {
        if (!enabled()) {
            throw new ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "GOOGLE_SIGN_IN_DISABLED",
                    "Signing in with Google is not configured"
            );
        }
        Jwt token;
        try {
            token = decoder.decode(idToken);
        } catch (JwtException invalid) {
            throw invalidToken();
        }
        // The nonce ties the token to the sign-in this server started: a replayed token fails.
        if (nonce == null || !nonce.equals(token.getClaimAsString("nonce"))) {
            throw invalidToken();
        }
        String email = token.getClaimAsString("email");
        if (email == null || email.isBlank() || !Boolean.TRUE.equals(token.getClaimAsBoolean("email_verified"))) {
            throw new ApiException(
                    HttpStatus.UNAUTHORIZED,
                    "SIGN_IN_EMAIL_NOT_VERIFIED",
                    "The Google account has no verified e-mail address"
            );
        }
        return new ExternalIdentity(
                token.getSubject(),
                email,
                token.getClaimAsString("given_name"),
                token.getClaimAsString("family_name")
        );
    }

    static OAuth2TokenValidator<Jwt> validator(String clientId) {
        OAuth2TokenValidator<Jwt> issuer = token -> GOOGLE_ISSUERS.contains(token.getClaimAsString("iss"))
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Not issued by Google", null));
        OAuth2TokenValidator<Jwt> audience = token -> token.getAudience() != null
                && token.getAudience().contains(clientId)
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Issued for another app", null));
        return new DelegatingOAuth2TokenValidator<>(new JwtTimestampValidator(), issuer, audience);
    }

    private static ApiException invalidToken() {
        return new ApiException(
                HttpStatus.UNAUTHORIZED,
                "GOOGLE_TOKEN_INVALID",
                "The Google sign-in could not be verified"
        );
    }
}
