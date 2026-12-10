package pl.codelobby.auth;

import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Staying signed in: the session cookie, short access tokens from it, signing out (everywhere). */
@ActiveProfiles("test")
@Testcontainers
@SpringBootTest(properties = {
        "DB_PASSWORD=unused",
        "app.sign-in.origins=http://localhost:5187,https://codelobby.dev"
})
@AutoConfigureMockMvc
class AuthSessionsIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres =
            new PostgreSQLContainer("postgres:17-alpine")
                    .withDatabaseName("codelobby_test");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository users;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JwtDecoder jwtDecoder;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoBean
    private AccountMailer mailer;

    @BeforeEach
    void setUp() {
        users.deleteAll();
        jdbc.update("DELETE FROM send_limits");
        User user = new User("ada@poczta.pl", passwordEncoder.encode("Haslo-1234"));
        user.verifyEmail(Instant.now());
        users.saveAndFlush(user);
    }

    @Test
    void signingInGivesAShortAccessTokenAndAStrictHttpOnlySessionCookie() throws Exception {
        MvcResult login = login("http://localhost:5187").andExpect(status().isOk()).andReturn();

        String cookie = login.getResponse().getHeader("Set-Cookie");
        assertTrue(cookie.startsWith(AuthController.SESSION_COOKIE + "="), cookie);
        assertTrue(cookie.contains("Path=/api/auth"), cookie);
        assertTrue(cookie.contains("HttpOnly"), cookie);
        assertTrue(cookie.contains("SameSite=Strict"), cookie);
        assertTrue(cookie.contains("Max-Age=2592000") || cookie.contains("Max-Age=2591999"), cookie);
        assertFalse(cookie.contains("Secure"), "plain HTTP locally");
        var token = jwtDecoder.decode(JsonPath.read(login.getResponse().getContentAsString(), "$.accessToken"));
        assertEquals(Duration.ofMinutes(15), Duration.between(token.getIssuedAt(), token.getExpiresAt()));

        // On HTTPS (the server) the cookie is Secure.
        assertTrue(login("https://codelobby.dev").andReturn().getResponse().getHeader("Set-Cookie").contains("Secure"));
    }

    @Test
    void theSessionCookieBuysNewAccessTokensUntilSigningOut() throws Exception {
        Cookie session = session();

        String refreshed = JsonPath.read(refresh(session, "http://localhost:5187")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andReturn().getResponse().getContentAsString(), "$.accessToken");
        mockMvc.perform(get("/api/users/me").header("Authorization", "Bearer " + refreshed))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("ada@poczta.pl"));

        mockMvc.perform(post("/api/auth/logout").cookie(session).header("Origin", "http://localhost:5187"))
                .andExpect(status().isNoContent());
        refresh(session, "http://localhost:5187")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("SESSION_EXPIRED"));
    }

    @Test
    void withoutACookieOrFromAnotherSiteThereIsNoToken() throws Exception {
        mockMvc.perform(post("/api/auth/refresh"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("SESSION_EXPIRED"));
        refresh(new Cookie(AuthController.SESSION_COOKIE, "made-up"), null).andExpect(status().isUnauthorized());
        refresh(session(), "https://evil.example")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ORIGIN_NOT_ALLOWED"));
    }

    @Test
    void anEndedSessionStopsWorking() throws Exception {
        Cookie session = session();
        jdbc.update("UPDATE auth_sessions SET expires_at = now() - interval '1 minute'");

        refresh(session, null).andExpect(status().isUnauthorized());
    }

    @Test
    void signingOutEverywhereEndsEverySessionOfThePerson() throws Exception {
        Cookie laptop = session();
        Cookie lab = session();
        String token = JsonPath.read(refresh(laptop, null).andReturn().getResponse().getContentAsString(), "$.accessToken");

        mockMvc.perform(post("/api/auth/logout-everywhere").header("Authorization", "Bearer " + token))
                .andExpect(status().isNoContent());

        refresh(laptop, null).andExpect(status().isUnauthorized());
        refresh(lab, null).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/auth/logout-everywhere")).andExpect(status().isUnauthorized());
    }

    @Test
    void aNewPasswordByEmailSignsOutOtherDevices() throws Exception {
        Cookie other = session();
        mockMvc.perform(post("/api/auth/password/forgot").header("Origin", "http://localhost:5187")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"ada@poczta.pl\"}"))
                .andExpect(status().isAccepted());
        var mail = org.mockito.ArgumentCaptor.forClass(AccountMailer.Mail.class);
        org.mockito.Mockito.verify(mailer).send(mail.capture());
        String token = org.springframework.web.util.UriComponentsBuilder.fromUriString(mail.getValue().link())
                .build().getQueryParams().getFirst("token");

        MvcResult reset = mockMvc.perform(post("/api/auth/password/reset").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + token + "\",\"password\":\"Nowe-haslo-1\"}"))
                .andExpect(status().isOk()).andReturn();

        refresh(other, null).andExpect(status().isUnauthorized());
        Cookie here = new Cookie(AuthController.SESSION_COOKIE, cookieValue(reset));
        refresh(here, null).andExpect(status().isOk());
    }

    @Test
    void listsWhereThePersonIsSignedInWithThisDeviceFirst() throws Exception {
        // Another account than in the tests above: sign-in attempts per address are limited per minute.
        User ola = verified("ola@poczta.pl");
        MvcResult login = mockMvc.perform(post("/api/auth/login").header("Origin", "http://localhost:5187")
                        .header("User-Agent", CHROME_ON_WINDOWS).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"ola@poczta.pl\",\"password\":\"Haslo-1234\"}"))
                .andExpect(status().isOk()).andReturn();
        Cookie here = new Cookie(AuthController.SESSION_COOKIE, cookieValue(login));
        sessions.open(ola, "Mozilla/5.0 (iPhone; CPU iPhone OS 18_6 like Mac OS X) Version/26.1 Mobile/15E148 Safari/604.1");
        sessions.open(ola, null);
        String ended = sessions.open(ola, CHROME_ON_WINDOWS).token();
        sessions.revoke(ended);
        sessions.open(verified("ktos@poczta.pl"), CHROME_ON_WINDOWS);
        jdbc.update("UPDATE auth_sessions SET last_used_at = now() - interval '2 days' WHERE device = 'Safari, iPhone'");
        jdbc.update("UPDATE auth_sessions SET last_used_at = now() - interval '9 days' WHERE revoked_at IS NULL "
                + "AND device = 'Chrome, Windows' AND user_id = ?", ola.getId());

        mockMvc.perform(get("/api/auth/sessions").header("Authorization", bearer(ola)).cookie(here))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[0].length()").value(5))
                .andExpect(jsonPath("$[0].id").isNumber())
                .andExpect(jsonPath("$[0].device").value("Chrome, Windows"))
                .andExpect(jsonPath("$[0].createdAt").isString())
                .andExpect(jsonPath("$[0].lastUsedAt").isString())
                .andExpect(jsonPath("$[0].current").value(true))
                // Unknown is null; the last used comes before the older one.
                .andExpect(jsonPath("$[1].device").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$[1].current").value(false))
                .andExpect(jsonPath("$[2].device").value("Safari, iPhone"))
                .andExpect(jsonPath("$[2].current").value(false));
        // Without the cookie (or with someone else's) no device is this one.
        mockMvc.perform(get("/api/auth/sessions").header("Authorization", bearer(ola)))
                .andExpect(status().isOk()).andExpect(jsonPath("$[?(@.current == true)]").isEmpty());
        // Of the header only the short name is kept.
        assertFalse(jdbc.queryForList("SELECT * FROM auth_sessions").toString().contains("Mozilla"));
        mockMvc.perform(get("/api/auth/sessions")).andExpect(status().isUnauthorized());
    }

    @Test
    void signsOutOneOfTheOtherDevices() throws Exception {
        User ola = verified("ola@poczta.pl");
        Cookie here = new Cookie(AuthController.SESSION_COOKIE, sessions.open(ola, null).token());
        Cookie lab = new Cookie(AuthController.SESSION_COOKIE, sessions.open(ola, CHROME_ON_WINDOWS).token());
        long labId = idOf(ola, "Chrome, Windows");

        endSession(ola, labId, here, "http://localhost:5187").andExpect(status().isNoContent());

        refresh(lab, null).andExpect(status().isUnauthorized());
        refresh(here, null).andExpect(status().isOk());
        mockMvc.perform(get("/api/auth/sessions").header("Authorization", bearer(ola)).cookie(here))
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].current").value(true));
        endSession(ola, labId, here, null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SESSION_NOT_FOUND"));
    }

    @Test
    void refusesToEndTheSessionInUseSomeoneElsesOrOneFromAnotherSite() throws Exception {
        User ola = verified("ola@poczta.pl");
        User other = verified("ktos@poczta.pl");
        Cookie here = new Cookie(AuthController.SESSION_COOKIE, sessions.open(ola, CHROME_ON_WINDOWS).token());
        sessions.open(other, CHROME_ON_WINDOWS);
        long own = idOf(ola, "Chrome, Windows");
        long foreign = idOf(other, "Chrome, Windows");

        endSession(ola, own, here, null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CURRENT_SESSION"));
        endSession(ola, foreign, here, null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SESSION_NOT_FOUND"));
        endSession(ola, Long.MAX_VALUE, here, null).andExpect(status().isNotFound());
        endSession(ola, own, here, "https://evil.example").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ORIGIN_NOT_ALLOWED"));
        mockMvc.perform(delete("/api/auth/sessions/{id}", own).cookie(here)).andExpect(status().isUnauthorized());
        assertEquals(1, sessions.active(ola.getId()));
        assertEquals(1, sessions.active(other.getId()));
    }

    @Test
    void aRefreshAtTheSameMomentDoesNotBringAnEndedSessionBack() throws Exception {
        User ola = verified("ola@poczta.pl");
        String lab = sessions.open(ola, CHROME_ON_WINDOWS).token();
        long labId = idOf(ola, "Chrome, Windows");
        try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var ending = transactions.execute(status -> {
                sessions.use(lab);
                // Asked for while the refresh is still being written: it waits, and has the last word.
                var asked = pool.submit(() -> sessions.end(ola.getId(), labId, null));
                assertThrows(java.util.concurrent.TimeoutException.class,
                        () -> asked.get(400, java.util.concurrent.TimeUnit.MILLISECONDS));
                return asked;
            });
            ending.get(20, java.util.concurrent.TimeUnit.SECONDS);
        }
        assertEquals(0, sessions.active(ola.getId()));

        // The other way round: the refresh waits for the sign-out and finds the session ended.
        String home = sessions.open(ola, null).token();
        try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var refreshing = transactions.execute(status -> {
                sessions.revokeAll(ola.getId());
                var asked = pool.submit(() -> sessions.use(home));
                assertThrows(java.util.concurrent.TimeoutException.class,
                        () -> asked.get(400, java.util.concurrent.TimeUnit.MILLISECONDS));
                return asked;
            });
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> refreshing.get(20, java.util.concurrent.TimeUnit.SECONDS));
        }
        assertEquals(0, sessions.active(ola.getId()));
    }

    private static final String CHROME_ON_WINDOWS = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36";

    @Autowired
    private AuthSessions sessions;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private org.springframework.transaction.support.TransactionTemplate transactions;

    private User verified(String email) {
        User user = new User(email, passwordEncoder.encode("Haslo-1234"));
        user.verifyEmail(Instant.now());
        return users.saveAndFlush(user);
    }

    private String bearer(User user) {
        return "Bearer " + jwtService.generateAccessToken(user);
    }

    private long idOf(User user, String device) {
        return jdbc.queryForObject("SELECT id FROM auth_sessions WHERE user_id = ? AND device = ?",
                Long.class, user.getId(), device);
    }

    private ResultActions endSession(User user, long id, Cookie cookie, String origin) throws Exception {
        var request = delete("/api/auth/sessions/{id}", id).header("Authorization", bearer(user)).cookie(cookie);
        if (origin != null) request.header("Origin", origin);
        return mockMvc.perform(request);
    }

    private ResultActions login(String origin) throws Exception {
        return mockMvc.perform(post("/api/auth/login").header("Origin", origin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"ada@poczta.pl\",\"password\":\"Haslo-1234\"}"));
    }

    private Cookie session() throws Exception {
        return new Cookie(AuthController.SESSION_COOKIE, cookieValue(login("http://localhost:5187").andReturn()));
    }

    private static String cookieValue(MvcResult result) {
        String header = result.getResponse().getHeader("Set-Cookie");
        return header.substring(header.indexOf('=') + 1, header.indexOf(';'));
    }

    private ResultActions refresh(Cookie cookie, String origin) throws Exception {
        var request = post("/api/auth/refresh").cookie(cookie);
        if (origin != null) request.header("Origin", origin);
        return mockMvc.perform(request);
    }
}
