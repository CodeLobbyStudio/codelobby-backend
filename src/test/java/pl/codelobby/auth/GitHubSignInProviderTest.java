package pl.codelobby.auth;

import org.junit.jupiter.api.Test;
import org.springframework.web.util.UriComponentsBuilder;
import pl.codelobby.common.error.ApiException;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Signing in with GitHub, with GitHub's answers stood in by the test. */
class GitHubSignInProviderTest {

    private static GitHubSignInProvider provider(Map<String, Object> user, List<Map<String, Object>> emails) {
        return new GitHubSignInProvider("gh-client", "gh-secret", new GitHubSignInProvider.GitHubApi() {
            public String accessToken(String code, String codeVerifier, String redirectUri) {
                assertEquals("code-1", code);
                assertEquals("verifier-1", codeVerifier);
                return "gh-token";
            }

            public Map<String, Object> user(String accessToken) {
                assertEquals("gh-token", accessToken);
                return user;
            }

            public List<Map<String, Object>> emails(String accessToken) {
                return emails;
            }
        });
    }

    @Test
    void asksGitHubForTheAccountAndItsEmailWithPkce() {
        var url = UriComponentsBuilder.fromUri(provider(Map.of(), List.of())
                        .authorizeUrl("http://127.0.0.1:5187/api/auth/github/callback", "state-1", "nonce", "challenge-1"))
                .build();

        assertEquals("github.com", url.getHost());
        assertEquals("/login/oauth/authorize", url.getPath());
        assertEquals("gh-client", url.getQueryParams().getFirst("client_id"));
        assertEquals("state-1", url.getQueryParams().getFirst("state"));
        assertEquals("challenge-1", url.getQueryParams().getFirst("code_challenge"));
        assertEquals("S256", url.getQueryParams().getFirst("code_challenge_method"));
        assertEquals("read:user%20user:email", url.getQueryParams().getFirst("scope"));
    }

    @Test
    void signsInWithThePrimaryVerifiedEmailAndTheName() {
        var identity = provider(
                Map.of("id", 42, "login", "ada", "name", "Ada Maria Nowak"),
                List.of(
                        Map.of("email", "old@example.com", "primary", false, "verified", true),
                        Map.of("email", "ada@example.com", "primary", true, "verified", true)))
                .identity("code-1", "verifier-1", "http://127.0.0.1:5187/api/auth/github/callback", "nonce");

        assertEquals("42", identity.subject());
        assertEquals("ada@example.com", identity.email());
        assertEquals("Ada Maria", identity.givenName());
        assertEquals("Nowak", identity.familyName());
        assertEquals(List.of("old@example.com"), identity.otherVerifiedEmails());
    }

    @Test
    void passesOnOtherVerifiedAddressesForTheUniversity() {
        var identity = provider(
                Map.of("id", 42, "login", "ada", "name", "Ada Nowak"),
                List.of(
                        Map.of("email", "ada@example.com", "primary", true, "verified", true),
                        Map.of("email", "123456@student.pwr.edu.pl", "primary", false, "verified", true),
                        Map.of("email", "654321@student.pwr.edu.pl", "primary", false, "verified", false)))
                .identity("code-1", "verifier-1", "uri", "nonce");

        assertEquals("ada@example.com", identity.email());
        assertEquals(List.of("123456@student.pwr.edu.pl"), identity.otherVerifiedEmails());
    }

    @Test
    void leavesTheNameToTheProfileWhenGitHubHasOnlyOneWord() {
        var identity = provider(
                Map.of("id", 7, "login", "jan", "name", "jan"),
                List.of(Map.of("email", "jan@example.com", "primary", true, "verified", true)))
                .identity("code-1", "verifier-1", "uri", "nonce");

        assertNull(identity.givenName());
        assertNull(identity.familyName());
    }

    @Test
    void refusesAnAccountWithoutAVerifiedPrimaryEmail() {
        var github = provider(
                Map.of("id", 7, "login", "jan"),
                List.of(Map.of("email", "jan@example.com", "primary", true, "verified", false)));

        var error = assertThrows(ApiException.class,
                () -> github.identity("code-1", "verifier-1", "uri", "nonce"));
        assertEquals("SIGN_IN_EMAIL_NOT_VERIFIED", error.getCode());
    }

    @Test
    void refusesAnAnswerWithoutTheAccountsNumber() {
        var github = provider(
                Map.of("login", "jan"),
                List.of(Map.of("email", "jan@example.com", "primary", true, "verified", true)));

        assertThrows(IllegalStateException.class, () -> github.identity("code-1", "verifier-1", "uri", "nonce"));
    }

    @Test
    void isOffWithoutBothKeys() {
        assertFalse(new GitHubSignInProvider("gh-client", "", null).enabled());
        assertTrue(new GitHubSignInProvider("gh-client", "gh-secret", null).enabled());
    }
}
