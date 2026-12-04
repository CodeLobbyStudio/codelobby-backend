package pl.codelobby.auth;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.util.UriComponentsBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.ArgumentMatchers.any;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Links by e-mail: a new password; and accounts nobody confirmed, test accounts. */
@ActiveProfiles("test")
@Testcontainers
@SpringBootTest(properties = {
        "DB_PASSWORD=unused",
        "app.sign-in.origins=http://localhost:5187,http://127.0.0.1:5187"
})
@AutoConfigureMockMvc
class EmailLinksIntegrationTest {

    private static final String APP = "http://127.0.0.1:5187";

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
    private AuthService authService;

    @Autowired
    private TestAccounts testAccounts;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoBean
    private AccountMailer mailer;

    @BeforeEach
    void setUp() {
        users.deleteAll();
        jdbc.update("DELETE FROM send_limits");
        clearInvocations(mailer);
    }

    @Test
    void addressesNoMailboxCanHaveAreRefused() throws Exception {
        for (String email : List.of("prowadzacy@lobby.test", "ada@example.com", "ada@uczelnia.invalid")) {
            register(email, "Haslo-1234", null, APP)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("EMAIL_NOT_DELIVERABLE"));
        }
        assertEquals(0, users.count());
        verify(mailer, never()).send(any());
    }

    @Test
    void throwawayMailboxesAreRefused() throws Exception {
        for (String email : List.of("ada@mailinator.com", "ada@10minutemail.com", "ada@x.yopmail.com")) {
            register(email, "Haslo-1234", null, APP)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("EMAIL_DISPOSABLE"));
        }
        assertEquals(0, users.count());
    }

    @Test
    void atMostTwentyCodesADayGoToAnAddress() throws Exception {
        register("ela@poczta.pl", "Haslo-1234", null, APP).andExpect(status().isAccepted());
        for (int sent = 1; sent < AccountEmails.DAILY_CODES; sent++) {
            olderMails();
            // As if from another network each time: one alone has fewer (EmailCodesIntegrationTest).
            jdbc.update("DELETE FROM send_limits");
            register("ela@poczta.pl", "Haslo-1234", null, APP).andExpect(status().isAccepted());
        }
        olderMails();
        jdbc.update("DELETE FROM send_limits");

        register("ela@poczta.pl", "Haslo-1234", null, APP)
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("EMAIL_DAILY_LIMIT"));
    }

    @Test
    void aNewPasswordByEmailSignsInAndTheOldOneStopsWorking() throws Exception {
        users.saveAndFlush(verified(new User("jan@poczta.pl", passwordEncoder.encode("Stare-haslo-1"))));

        forgot("unknown@poczta.pl").andExpect(status().isAccepted());
        verify(mailer, never()).send(any());
        forgot("JAN@poczta.pl")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.resendAfterSeconds").value(60));
        AccountMailer.Mail mail = lastMail("jan@poczta.pl");
        assertEquals("Ustaw nowe hasło do CodeLobby", mail.subject());
        assertTrue(mail.link().startsWith(APP + "/reset-password?token="));

        mockMvc.perform(post("/api/auth/password/reset").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + token(mail) + "\",\"password\":\"Nowe-haslo-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty());

        login("jan@poczta.pl", "Nowe-haslo-1").andExpect(status().isOk());
        login("jan@poczta.pl", "Stare-haslo-1").andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/auth/password/reset").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + token(mail) + "\",\"password\":\"Inne-haslo-1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("EMAIL_LINK_INVALID"));
    }

    @Test
    void aNewPasswordByEmailAlsoConfirmsTheAddress() throws Exception {
        String ticket = ticket(register("iza@poczta.pl", "Haslo-1234", null, APP).andExpect(status().isAccepted()));
        String code = lastMail("iza@poczta.pl").link();
        olderMails();
        forgot("iza@poczta.pl").andExpect(status().isAccepted());

        mockMvc.perform(post("/api/auth/password/reset").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + token(lastMail("iza@poczta.pl")) + "\",\"password\":\"Nowe-haslo-1\"}"))
                .andExpect(status().isOk());

        login("iza@poczta.pl", "Nowe-haslo-1").andExpect(status().isOk());
        // The code sent earlier no longer changes anything.
        enter(ticket, code).andExpect(status().isBadRequest());
    }

    @Test
    void googleOnAnUnconfirmedAccountTakesItFromWhoeverRegisteredIt() throws Exception {
        String ticket = ticket(register("kasia@gmail.com", "Obcy-haslo-1", null, APP).andExpect(status().isAccepted()));
        String code = lastMail("kasia@gmail.com").link();

        authService.signInExternally(SignInMethod.GOOGLE, new ExternalIdentity("google-1", "kasia@gmail.com", "Kasia", "Nowak"));

        assertTrue(users.findByEmail("kasia@gmail.com").orElseThrow().isEmailVerified());
        login("kasia@gmail.com", "Obcy-haslo-1").andExpect(status().isUnauthorized());
        enter(ticket, code).andExpect(status().isBadRequest());
    }

    @Test
    void testAccountsAreConfirmedAndCanBeDisabled() throws Exception {
        var accounts = testAccounts.create(2);

        assertEquals(List.of("prowadzacy@lobby.test", "uczestnik01@lobby.test", "uczestnik02@lobby.test"),
                accounts.stream().map(TestAccounts.Account::email).toList());
        assertEquals("Uczestnik 01", accounts.get(1).name());
        for (var account : accounts) login(account.email(), account.password()).andExpect(status().isOk());

        // Again: new passwords, the same accounts.
        var again = testAccounts.create(2);
        assertEquals(3, users.count());
        login(again.getFirst().email(), again.getFirst().password()).andExpect(status().isOk());
        login(accounts.getFirst().email(), accounts.getFirst().password()).andExpect(status().isUnauthorized());

        // More of them: numbered on, and nobody else's password changes.
        var more = testAccounts.add(2);
        assertEquals(List.of("uczestnik03@lobby.test", "uczestnik04@lobby.test"),
                more.stream().map(TestAccounts.Account::email).toList());
        login(more.get(1).email(), more.get(1).password()).andExpect(status().isOk());
        login(again.get(2).email(), again.get(2).password()).andExpect(status().isOk());

        assertEquals(5, testAccounts.disable());
        login(again.get(2).email(), again.get(2).password()).andExpect(status().isUnauthorized());
    }

    private ResultActions register(String email, String password, String returnTo, String origin) throws Exception {
        String json = returnTo == null
                ? "{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password)
                : "{\"email\":\"%s\",\"password\":\"%s\",\"returnTo\":\"%s\"}".formatted(email, password, returnTo);
        return mockMvc.perform(post("/api/auth/register").header("Origin", origin)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions login(String email, String password) throws Exception {
        return mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password)));
    }

    private ResultActions forgot(String email) throws Exception {
        return mockMvc.perform(post("/api/auth/password/forgot").header("Origin", APP)
                .contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"" + email + "\"}"));
    }

    private ResultActions enter(String ticket, String code) throws Exception {
        return mockMvc.perform(post("/api/auth/email/code/verify").contentType(MediaType.APPLICATION_JSON)
                .content("{\"ticket\":\"%s\",\"code\":\"%s\"}".formatted(ticket, code)));
    }

    private static String ticket(ResultActions registered) throws Exception {
        return JsonPath.read(registered.andReturn().getResponse().getContentAsString(), "$.ticket");
    }

    private AccountMailer.Mail lastMail(String email) {
        var mail = ArgumentCaptor.forClass(AccountMailer.Mail.class);
        verify(mailer, atLeastOnce()).send(mail.capture());
        return mail.getAllValues().reversed().stream()
                .filter(sent -> sent.to().equals(email))
                .findFirst().orElseThrow();
    }

    private static String token(AccountMailer.Mail mail) {
        return UriComponentsBuilder.fromUriString(mail.link()).build().getQueryParams().getFirst("token");
    }

    /** As if the e-mails so far went out over a minute ago (the wait between two). */
    private void olderMails() {
        jdbc.update("UPDATE email_tokens SET created_at = created_at - interval '2 minutes'");
    }

    private static User verified(User user) {
        user.verifyEmail(Instant.now());
        return user;
    }
}
