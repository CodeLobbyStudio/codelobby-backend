package pl.codelobby.auth;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import pl.codelobby.common.error.ApiException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A provider's account is known by its own id there; the e-mail address counts only the first time. */
@ActiveProfiles("test")
@Testcontainers
@SpringBootTest(properties = "DB_PASSWORD=unused")
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class UserIdentitiesIntegrationTest {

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
    private AuthService authService;

    @Autowired
    private AccountSettings settings;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        users.deleteAll();
    }

    @Test
    void theProfileSaysWithWhatThePersonSignsIn() throws Exception {
        User ada = verified("ada@poczta.pl");
        profile(ada).andExpect(jsonPath("$.signInMethods.length()").value(1))
                .andExpect(jsonPath("$.signInMethods[0]").value("PASSWORD"));

        // The same verified address: the providers' accounts join the account that is there.
        assertEquals(ada.getId(), signIn(SignInMethod.MICROSOFT, "tid:1", "ada@poczta.pl").getId());
        assertEquals(ada.getId(), signIn(SignInMethod.GOOGLE, "1", "Ada@Poczta.pl").getId());
        profile(ada).andExpect(jsonPath("$.signInMethods.length()").value(3))
                .andExpect(jsonPath("$.signInMethods[0]").value("PASSWORD"))
                .andExpect(jsonPath("$.signInMethods[1]").value("GOOGLE"))
                .andExpect(jsonPath("$.signInMethods[2]").value("MICROSOFT"));

        // A new account from GitHub: the same number means nobody else's account at another provider.
        User ola = signIn(SignInMethod.GITHUB, "1", "ola@poczta.pl");
        assertNotEquals(ada.getId(), ola.getId());
        profile(ola).andExpect(jsonPath("$.hasPassword").value(false))
                .andExpect(jsonPath("$.signInMethods.length()").value(1))
                .andExpect(jsonPath("$.signInMethods[0]").value("GITHUB"));
    }

    @Test
    void theAccountStaysTheSameWhenTheAddressChangesAtTheProviderOrHere() {
        User ada = signIn(SignInMethod.GOOGLE, "g-1", "ada@gmail.com");
        jdbc.update("UPDATE user_identities SET last_used_at = now() - interval '1 day'");

        User moved = signIn(SignInMethod.GOOGLE, "g-1", "ada.nowak@gmail.com");
        assertEquals(ada.getId(), moved.getId());
        assertEquals("ada@gmail.com", moved.getEmail(), "The account keeps the address it has here");
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM user_identities WHERE last_used_at > now() - interval '1 minute'", Integer.class));

        jdbc.update("UPDATE app_users SET email = 'ada@poczta.pl' WHERE id = ?", ada.getId());
        assertEquals(ada.getId(), signIn(SignInMethod.GOOGLE, "g-1", "ada@gmail.com").getId());
        // Even when somebody else has an account with the address the provider gives now.
        verified("ada.nowak@gmail.com");
        assertEquals(ada.getId(), signIn(SignInMethod.GOOGLE, "g-1", "ada.nowak@gmail.com").getId());
        assertEquals(2, users.count());
    }

    @Test
    void anAddressGivenToSomebodyElseAtTheProviderDoesNotOpenTheAccount(CapturedOutput output) {
        User ada = signIn(SignInMethod.GOOGLE, "g-first-owner", "biuro@firma.pl");

        var refused = assertThrows(ApiException.class,
                () -> signIn(SignInMethod.GOOGLE, "g-next-owner", "biuro@firma.pl"));

        assertEquals("SIGN_IN_OTHER_ACCOUNT", refused.getCode());
        assertEquals(1, users.count());
        assertEquals(List.of("g-first-owner"), jdbc.queryForList("SELECT subject FROM user_identities", String.class));
        assertTrue(output.getOut().contains("Refused a sign-in with GOOGLE"));
        for (String personal : List.of("biuro@firma.pl", "g-first-owner", "g-next-owner")) {
            assertFalse(output.getAll().contains(personal), "Nothing about the person in the log");
        }
        // The owner still signs in, and another provider that verified the address may join.
        assertEquals(ada.getId(), signIn(SignInMethod.GOOGLE, "g-first-owner", "biuro@firma.pl").getId());
        assertEquals(ada.getId(), signIn(SignInMethod.GITHUB, "7", "biuro@firma.pl").getId());
    }

    @Test
    void anUnconfirmedAccountStillLosesThePasswordSomebodyElseMayHaveSet() {
        User kasia = users.saveAndFlush(new User("kasia@gmail.com", passwordEncoder.encode("Obcy-haslo-1")));

        User signedIn = signIn(SignInMethod.GOOGLE, "g-1", "kasia@gmail.com");

        assertEquals(kasia.getId(), signedIn.getId());
        assertTrue(signedIn.isEmailVerified());
        assertFalse(signedIn.hasPassword());
        assertEquals(kasia.getId(), signIn(SignInMethod.GOOGLE, "g-1", "kasia.nowa@gmail.com").getId());
    }

    @Test
    void aUniversityAddressAddedAtTheProviderLaterStillCounts() throws Exception {
        signIn(SignInMethod.GITHUB, "42", "ada@gmail.com");
        User ada = authService.signInExternally(SignInMethod.GITHUB, new ExternalIdentity(
                "42", "ada@gmail.com", "Ada", "Nowak", List.of("200200@student.pwr.edu.pl")));
        profile(ada).andExpect(jsonPath("$.studentNumber").value("200200"))
                .andExpect(jsonPath("$.email").value("ada@gmail.com"));
    }

    @Test
    void aDeletedAccountForgetsItsProvidersAndThePersonMayComeBack() throws Exception {
        User ada = signIn(SignInMethod.GOOGLE, "g-1", "ada@gmail.com");
        mockMvc.perform(get("/api/users/me/export")
                        .header("Authorization", "Bearer " + jwtService.generateAccessToken(ada)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.signInProviders.length()").value(1))
                .andExpect(jsonPath("$.signInProviders[0].provider").value("GOOGLE"))
                .andExpect(jsonPath("$.signInProviders[0].subject").value("g-1"));

        settings.deleteAccount(ada.getId(), "ada@gmail.com", null);

        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM user_identities", Integer.class));
        User back = signIn(SignInMethod.GOOGLE, "g-1", "ada@gmail.com");
        assertNotEquals(ada.getId(), back.getId());
        assertTrue(users.findById(ada.getId()).orElseThrow().isDeleted());
        assertFalse(back.isDeleted());
    }

    @Test
    void signingInTwiceAtOnceMakesOneAccountAndOneIdentity() throws Exception {
        // A new person, and one who has an account but signs in with a provider for the first time.
        assertEquals(1, atOnce(() -> signIn(SignInMethod.GOOGLE, "g-1", "nowa@gmail.com")).size());
        User ada = verified("ada@poczta.pl");
        assertEquals(Set.of(ada.getId()), atOnce(() -> signIn(SignInMethod.GOOGLE, "g-2", "ada@poczta.pl")));

        assertEquals(2, users.count());
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM user_identities", Integer.class));
    }

    @Test
    void aSignInWithoutTheProvidersIdIsRefused() {
        for (String subject : new String[] {null, "", "  "}) {
            assertThrows(IllegalStateException.class, () -> signIn(SignInMethod.GITHUB, subject, "ada@gmail.com"));
        }
        assertEquals(0, users.count());
    }

    private Set<Long> atOnce(java.util.concurrent.Callable<User> signIn) throws Exception {
        int tabs = 4;
        var ready = new CountDownLatch(tabs);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(tabs)) {
            List<Future<User>> asked = new ArrayList<>();
            for (int tab = 0; tab < tabs; tab++) {
                asked.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Barrier timed out");
                    return signIn.call();
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            List<Long> ids = new ArrayList<>();
            for (var answer : asked) ids.add(answer.get(20, TimeUnit.SECONDS).getId());
            return ids.stream().collect(Collectors.toSet());
        }
    }

    private User signIn(SignInMethod provider, String subject, String email) {
        return authService.signInExternally(provider, new ExternalIdentity(subject, email, "Ada", "Nowak"));
    }

    private User verified(String email) {
        User user = new User(email, passwordEncoder.encode("Haslo-1234"));
        user.verifyEmail(Instant.now());
        return users.saveAndFlush(user);
    }

    private ResultActions profile(User user) throws Exception {
        return mockMvc.perform(get("/api/users/me")
                        .header("Authorization", "Bearer " + jwtService.generateAccessToken(user)))
                .andExpect(status().isOk());
    }
}
