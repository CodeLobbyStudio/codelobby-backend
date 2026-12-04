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
import org.springframework.web.util.UriComponentsBuilder;
import pl.codelobby.common.error.ApiException;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** Signing in with Microsoft, with ID tokens signed by a key of the test's own instead of Microsoft's. */
class MicrosoftSignInProviderTest {

    private static final String CLIENT = "11111111-2222-3333-4444-555555555555";
    private static final String PWR = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
    private static final String NONCE = "nonce-of-this-sign-in";

    private final KeyPair keys = rsa();
    private final NimbusJwtEncoder encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(
            new RSAKey.Builder((RSAPublicKey) keys.getPublic())
                    .privateKey((RSAPrivateKey) keys.getPrivate())
                    .keyID("test")
                    .build())));
    private String answer;
    private final MicrosoftSignInProvider provider = new MicrosoftSignInProvider(CLIENT, "secret",
            (code, verifier, redirectUri) -> {
                assertEquals("code-1", code);
                assertEquals("verifier-1", verifier);
                return answer;
            },
            NimbusJwtDecoder.withPublicKey((RSAPublicKey) keys.getPublic()).build());

    @Test
    void sendsTheBrowserToMicrosoftForAnyOrganizationOrPersonalAccount() {
        var url = UriComponentsBuilder.fromUri(provider.authorizeUrl(
                "http://localhost:5187/api/auth/microsoft/callback", "state-1", NONCE, "challenge-1")).build();

        assertEquals("login.microsoftonline.com", url.getHost());
        assertEquals("/common/oauth2/v2.0/authorize", url.getPath());
        assertEquals(CLIENT, url.getQueryParams().getFirst("client_id"));
        assertEquals("code", url.getQueryParams().getFirst("response_type"));
        assertEquals("openid%20email%20profile", url.getQueryParams().getFirst("scope"));
        assertEquals("S256", url.getQueryParams().getFirst("code_challenge_method"));
        assertEquals(NONCE, url.getQueryParams().getFirst("nonce"));
        assertTrue(provider.enabled());
        assertFalse(new MicrosoftSignInProvider("", "", (a, b, c) -> "", null).enabled());
    }

    @Test
    void aUniversityAccountWhoseDomainTheUniversityOwnsSignsIn() {
        answer = token(PWR, claims -> claims
                .claim("email", "200200@student.pwr.edu.pl")
                .claim("xms_edov", true)
                .claim("given_name", "Ada")
                .claim("family_name", "Nowak"));

        var identity = identity();

        assertEquals("200200@student.pwr.edu.pl", identity.email());
        assertEquals(PWR + ":object-1", identity.subject());
        assertEquals("Ada", identity.givenName());
        assertEquals("Nowak", identity.familyName());
    }

    @Test
    void aPersonalMicrosoftAccountSignsInWithItsName() {
        answer = token(MicrosoftSignInProvider.PERSONAL_ACCOUNTS, claims -> claims
                .claim("email", "ada@outlook.com")
                .claim("name", "Ada Maria Nowak"));

        var identity = identity();

        assertEquals("ada@outlook.com", identity.email());
        assertEquals("Ada Maria", identity.givenName());
        assertEquals("Nowak", identity.familyName());
    }

    @Test
    void anOrganizationAddressNobodyProvedDoesNotSignIn() {
        // Any organization can write any address into its accounts ("nOAuth"): not without xms_edov.
        answer = token(PWR, claims -> claims.claim("email", "rektor@pwr.edu.pl"));
        assertCode("SIGN_IN_EMAIL_NOT_VERIFIED");

        answer = token(PWR, claims -> claims.claim("email", "rektor@pwr.edu.pl").claim("xms_edov", false));
        assertCode("SIGN_IN_EMAIL_NOT_VERIFIED");

        answer = token(PWR, claims -> claims.claim("xms_edov", true));
        assertCode("SIGN_IN_EMAIL_NOT_VERIFIED");
    }

    @Test
    void refusesTokensFromAnotherOrganizationAppOrSignIn() {
        answer = token(PWR, claims -> claims.claim("email", "a@pwr.edu.pl").claim("xms_edov", true)
                .issuer("https://login.microsoftonline.com/" + MicrosoftSignInProvider.PERSONAL_ACCOUNTS + "/v2.0"));
        assertCode("MICROSOFT_TOKEN_INVALID");

        answer = token(PWR, claims -> claims.claim("email", "a@pwr.edu.pl").claim("xms_edov", true)
                .audience(List.of("another-app")));
        assertCode("MICROSOFT_TOKEN_INVALID");

        answer = token(PWR, claims -> claims.claim("email", "a@pwr.edu.pl").claim("xms_edov", true)
                .claim("nonce", "another-sign-in"));
        assertCode("MICROSOFT_TOKEN_INVALID");

        answer = token(PWR, claims -> claims.claim("email", "a@pwr.edu.pl").claim("xms_edov", true)
                .issuedAt(Instant.now().minusSeconds(7200)).expiresAt(Instant.now().minusSeconds(3600)));
        assertCode("MICROSOFT_TOKEN_INVALID");
    }

    private ExternalIdentity identity() {
        return provider.identity("code-1", "verifier-1", "http://localhost:5187/api/auth/microsoft/callback", NONCE);
    }

    private void assertCode(String code) {
        var failure = assertThrows(ApiException.class, this::identity);
        assertEquals(code, failure.getCode());
    }

    private String token(String tenant, Consumer<JwtClaimsSet.Builder> change) {
        var claims = JwtClaimsSet.builder()
                .issuer("https://login.microsoftonline.com/" + tenant + "/v2.0")
                .audience(List.of(CLIENT))
                .subject("pairwise-1")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(3600))
                .claim("tid", tenant)
                .claim("oid", "object-1")
                .claim("nonce", NONCE);
        change.accept(claims);
        return encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(SignatureAlgorithm.RS256).keyId("test").build(), claims.build())).getTokenValue();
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
