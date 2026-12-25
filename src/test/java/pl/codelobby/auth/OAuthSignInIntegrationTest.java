package pl.codelobby.auth;

import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.util.MultiValueMap;
import org.springframework.web.util.UriComponentsBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import pl.codelobby.common.error.ApiException;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Signing in with a provider over HTTP: off to the provider, back with a code, and the page
 * trading the one-time code for its session. Google's side (code exchange, ID token check) is
 * stood in; GitHub runs with test keys up to its sign-in page.
 */
@ActiveProfiles("test")
@Testcontainers
@SpringBootTest(properties = {
        "DB_PASSWORD=unused",
        "app.sign-in.origins=http://localhost:5187,http://127.0.0.1:5187",
        "app.github.client-id=gh-client",
        "app.github.client-secret=gh-secret"
})
@AutoConfigureMockMvc
class OAuthSignInIntegrationTest {

    private static final String APP = "http://localhost:5187";
    private static final String CLIENT = "client-1.apps.googleusercontent.com";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres =
            new PostgreSQLContainer("postgres:17-alpine")
                    .withDatabaseName("codelobby_test");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JwtDecoder jwtDecoder;

    @MockitoBean
    private GoogleTokenVerifier verifier;

    @MockitoBean
    private GoogleCodeExchange exchange;

    @BeforeEach
    void setUp() {
        userRepository.deleteAll();
        when(verifier.enabled()).thenReturn(true);
        when(verifier.clientId()).thenReturn(CLIENT);
        when(exchange.enabled()).thenReturn(true);
    }

    @Test
    void sendsTheBrowserToGoogleWithStatePkceAndNonce() throws Exception {
        MvcResult start = start("google", APP, "/lobbies/join");
        var google = query(start);

        assertTrue(start.getResponse().getRedirectedUrl().startsWith("https://accounts.google.com/o/oauth2/v2/auth?"));
        assertEquals(CLIENT, google.getFirst("client_id"));
        assertEquals("code", google.getFirst("response_type"));
        assertEquals("http://localhost:5187/api/auth/google/callback", decode(google.getFirst("redirect_uri")));
        assertEquals("S256", google.getFirst("code_challenge_method"));
        assertNotNull(google.getFirst("nonce"));
        Cookie cookie = start.getResponse().getCookie(AuthController.SIGN_IN_STATE_COOKIE);
        assertEquals(google.getFirst("state"), cookie.getValue());
        assertTrue(cookie.isHttpOnly());
        assertEquals("/api/auth/google", cookie.getPath());
    }

    @Test
    void sendsTheBrowserToGitHub() throws Exception {
        MvcResult start = start("github", "http://127.0.0.1:5187", null);
        var github = query(start);

        assertTrue(start.getResponse().getRedirectedUrl().startsWith("https://github.com/login/oauth/authorize?"));
        assertEquals("gh-client", github.getFirst("client_id"));
        assertEquals("http://127.0.0.1:5187/api/auth/github/callback", decode(github.getFirst("redirect_uri")));
        assertNotNull(github.getFirst("code_challenge"));
        assertEquals("/api/auth/github",
                start.getResponse().getCookie(AuthController.SIGN_IN_STATE_COOKIE).getPath());
    }

    @Test
    void signsInOnTheWayBackAndHandsThePageAOneTimeCode() throws Exception {
        var google = query(start("google", APP, "/lobbies/join"));
        String state = google.getFirst("state");
        when(exchange.idToken(eq("google-code"), anyString(), eq(APP + "/api/auth/google/callback")))
                .thenAnswer(call -> {
                    // The verifier sent with the code matches the challenge sent to Google.
                    assertEquals(google.getFirst("code_challenge"), challenge(call.getArgument(1)));
                    return "id-token";
                });
        when(verifier.verify("id-token", google.getFirst("nonce"))).thenReturn(identity("Ada.Nowak@Example.com"));

        var page = UriComponentsBuilder.fromUri(URI.create(callback("google", state, state, "google-code", null))).build();

        assertEquals("/login/google", page.getPath());
        assertEquals("/lobbies/join", decode(page.getQueryParams().getFirst("returnTo")));
        String code = page.getQueryParams().getFirst("code");
        String token = session("google", code);
        var user = userRepository.findByEmail("ada.nowak@example.com").orElseThrow();
        assertEquals("Ada Nowak", user.getDisplayName());
        assertEquals(user.getId().toString(), jwtDecoder.decode(token).getSubject());
        // The code works once, and only for the provider it came from.
        mockMvc.perform(post("/api/auth/google/session").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + code + "\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("SIGN_IN_CODE_INVALID"));
    }

    @Test
    void signsInToAnAccountRegisteredWithAPasswordForTheSameEmail() throws Exception {
        var existing = userRepository.saveAndFlush(
                new User("ola@example.com", passwordEncoder.encode("Haslo-123456")));
        var google = query(start("google", APP, null));
        when(exchange.idToken(eq("google-code"), anyString(), anyString())).thenReturn("id-token");
        when(verifier.verify("id-token", google.getFirst("nonce"))).thenReturn(identity("ola@example.com"));

        String back = callback("google", google.getFirst("state"), google.getFirst("state"), "google-code", null);
        String token = session("google", UriComponentsBuilder.fromUri(URI.create(back)).build()
                .getQueryParams().getFirst("code"));

        assertEquals(existing.getId().toString(), jwtDecoder.decode(token).getSubject());
        assertEquals(1, userRepository.count());
        assertNull(userRepository.findById(existing.getId()).orElseThrow().getDisplayName());
    }

    @Test
    void refusesAWayBackToAnotherBrowser() throws Exception {
        var google = query(start("google", APP, null));

        assertEquals(APP + "/login?provider=google&error=failed",
                callback("google", google.getFirst("state"), "someone-elses-state", "google-code", null));
        assertEquals(0, userRepository.count());
    }

    @Test
    void refusesAStateStartedWithAnotherProvider() throws Exception {
        var github = query(start("github", APP, null));
        String state = github.getFirst("state");

        assertEquals(APP + "/login?provider=google&error=expired",
                callback("google", state, state, "code", null));
    }

    @Test
    void returnsToTheSignInPageWhenThePersonCancels() throws Exception {
        var github = query(start("github", APP, "/lobbies"));
        String state = github.getFirst("state");

        assertEquals(APP + "/login?provider=github&error=cancelled&returnTo=/lobbies",
                callback("github", state, state, null, "access_denied"));
    }

    @Test
    void saysWhenTheProviderDoesNotVouchForTheEmail() throws Exception {
        var google = query(start("google", APP, null));
        when(exchange.idToken(anyString(), anyString(), anyString())).thenReturn("id-token");
        when(verifier.verify("id-token", google.getFirst("nonce"))).thenThrow(new ApiException(
                HttpStatus.UNAUTHORIZED, "SIGN_IN_EMAIL_NOT_VERIFIED", "unverified"));

        assertEquals(APP + "/login?provider=google&error=email",
                callback("google", google.getFirst("state"), google.getFirst("state"), "google-code", null));
    }

    @Test
    void saysWhenTheAddressBelongsToAnotherAccountOfTheProvider() throws Exception {
        var first = query(start("google", APP, null));
        when(exchange.idToken(anyString(), anyString(), anyString())).thenReturn("id-token");
        when(verifier.verify("id-token", first.getFirst("nonce")))
                .thenReturn(new ExternalIdentity("first-owner", "biuro@firma.pl", "Ada", "Nowak"));
        callback("google", first.getFirst("state"), first.getFirst("state"), "google-code", null);

        var next = query(start("google", APP, "/lobbies"));
        when(verifier.verify("id-token", next.getFirst("nonce")))
                .thenReturn(new ExternalIdentity("next-owner", "biuro@firma.pl", "Jan", "Kowalski"));
        assertEquals(APP + "/login?provider=google&error=other-account&returnTo=/lobbies",
                callback("google", next.getFirst("state"), next.getFirst("state"), "google-code", null));
        assertEquals(1, userRepository.count());
    }

    @Test
    void forgetsAStateItDidNotStart() throws Exception {
        assertEquals("http://127.0.0.1:5187/login?provider=google&error=expired",
                callback("google", "unknown", "unknown", "google-code", null));
    }

    @Test
    void startsOnlyFromTheAppsOwnAddresses() throws Exception {
        mockMvc.perform(get("/api/auth/google/start").param("origin", "https://evil.example"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SIGN_IN_ORIGIN_NOT_ALLOWED"));
    }

    @Test
    void knowsOnlyItsProviders() throws Exception {
        mockMvc.perform(get("/api/auth/facebook/start").param("origin", APP))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SIGN_IN_PROVIDER_UNKNOWN"));
    }

    @Test
    void doesNotSendThePageToAnotherSiteAfterSigningIn() throws Exception {
        var google = query(start("google", APP, "//evil.example/steal"));

        assertEquals(APP + "/login?provider=google&error=cancelled",
                callback("google", google.getFirst("state"), google.getFirst("state"), null, "access_denied"));
    }

    private MvcResult start(String provider, String origin, String returnTo) throws Exception {
        var request = get("/api/auth/" + provider + "/start").param("origin", origin);
        if (returnTo != null) request.param("returnTo", returnTo);
        return mockMvc.perform(request).andExpect(status().isFound()).andReturn();
    }

    private String callback(String provider, String state, String cookie, String code, String error) throws Exception {
        var request = get("/api/auth/" + provider + "/callback").param("state", state)
                .cookie(new Cookie(AuthController.SIGN_IN_STATE_COOKIE, cookie));
        if (code != null) request.param("code", code);
        if (error != null) request.param("error", error);
        MvcResult result = mockMvc.perform(request).andExpect(status().isFound()).andReturn();
        assertEquals(0, result.getResponse().getCookie(AuthController.SIGN_IN_STATE_COOKIE).getMaxAge());
        return result.getResponse().getRedirectedUrl();
    }

    private String session(String provider, String code) throws Exception {
        var result = mockMvc.perform(post("/api/auth/" + provider + "/session").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + code + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.accessToken");
    }

    private static MultiValueMap<String, String> query(MvcResult start) {
        return UriComponentsBuilder.fromUri(URI.create(start.getResponse().getRedirectedUrl()))
                .build().getQueryParams();
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static String challenge(String verifier) throws Exception {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
    }

    private static ExternalIdentity identity(String email) {
        return new ExternalIdentity("sub-" + email.toLowerCase(), email, "Ada", "Nowak");
    }
}
