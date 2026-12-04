package pl.codelobby.auth;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import pl.codelobby.common.error.ApiException;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** The Google ID token check, with tokens signed by a key of the test's own instead of Google's. */
class GoogleTokenVerifierTest {

    private static final String CLIENT = "client-1.apps.googleusercontent.com";
    private static final String NONCE = "nonce-of-this-sign-in";

    private final KeyPair keys = rsa();
    private final NimbusJwtEncoder encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(
            new RSAKey.Builder((RSAPublicKey) keys.getPublic())
                    .privateKey((RSAPrivateKey) keys.getPrivate())
                    .keyID("test")
                    .build())));
    private final GoogleTokenVerifier verifier = new GoogleTokenVerifier(
            CLIENT,
            NimbusJwtDecoder.withPublicKey((RSAPublicKey) keys.getPublic()).build());

    @Test
    void acceptsAVerifiedGoogleAccountForThisSignIn() {
        var identity = verifier.verify(token(claims -> {}), NONCE);

        assertEquals("1234567890", identity.subject());
        assertEquals("ada@example.com", identity.email());
        assertEquals("Ada", identity.givenName());
        assertEquals("Nowak", identity.familyName());
    }

    @Test
    void acceptsTheIssuerWithoutTheScheme() {
        assertEquals("ada@example.com",
                verifier.verify(token(claims -> claims.issuer("accounts.google.com")), NONCE).email());
    }

    @Test
    void rejectsATokenForAnotherApp() {
        assertCode("GOOGLE_TOKEN_INVALID", token(claims -> claims.audience(List.of("someone-else"))));
    }

    @Test
    void rejectsATokenNotIssuedByGoogle() {
        assertCode("GOOGLE_TOKEN_INVALID", token(claims -> claims.issuer("https://evil.example")));
    }

    @Test
    void rejectsAnExpiredToken() {
        assertCode("GOOGLE_TOKEN_INVALID", token(claims -> claims
                .issuedAt(Instant.now().minusSeconds(7200))
                .expiresAt(Instant.now().minusSeconds(3600))));
    }

    @Test
    void rejectsATokenFromAnotherSignIn() {
        assertCode("GOOGLE_TOKEN_INVALID", token(claims -> claims.claim("nonce", "another-sign-in")));
    }

    @Test
    void rejectsGarbage() {
        assertCode("GOOGLE_TOKEN_INVALID", "not-a-token");
    }

    @Test
    void rejectsAnUnverifiedEmail() {
        assertCode("SIGN_IN_EMAIL_NOT_VERIFIED", token(claims -> claims.claim("email_verified", false)));
    }

    @Test
    void isOffWithoutAClientId() {
        var off = new GoogleTokenVerifier("  ");

        assertFalse(off.enabled());
        var error = assertThrows(ApiException.class, () -> off.verify(token(claims -> {}), NONCE));
        assertEquals("GOOGLE_SIGN_IN_DISABLED", error.getCode());
    }

    private void assertCode(String code, String idToken) {
        var error = assertThrows(ApiException.class, () -> verifier.verify(idToken, NONCE));
        assertEquals(code, error.getCode());
    }

    private String token(Consumer<JwtClaimsSet.Builder> change) {
        var claims = JwtClaimsSet.builder()
                .issuer("https://accounts.google.com")
                .subject("1234567890")
                .audience(List.of(CLIENT))
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(600))
                .claim("nonce", NONCE)
                .claim("email", "ada@example.com")
                .claim("email_verified", true)
                .claim("given_name", "Ada")
                .claim("family_name", "Nowak");
        change.accept(claims);
        return encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(SignatureAlgorithm.RS256).keyId("test").build(),
                claims.build())).getTokenValue();
    }

    private static KeyPair rsa() {
        try {
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
