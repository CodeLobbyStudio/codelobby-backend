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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The address first: what comes after it, and the codes that confirm it or sign in with it. */
@ActiveProfiles("test")
@Testcontainers
@SpringBootTest(properties = {
        "DB_PASSWORD=unused",
        "app.sign-in.origins=http://localhost:5187,http://127.0.0.1:5187"
})
@AutoConfigureMockMvc
class EmailCodesIntegrationTest {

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
    void theAddressDecidesWhatComesNext() throws Exception {
        account("jan@poczta.pl", "Haslo-1234");
        authService.signInExternally(SignInMethod.GOOGLE, new ExternalIdentity("g-1", "ola@gmail.com", "Ola", "Nowak"));
        register("nowa@poczta.pl", "Haslo-1234", null).andExpect(status().isAccepted());

        start("  JAN@poczta.pl ").andExpect(status().isOk()).andExpect(jsonPath("$.next").value("PASSWORD"));
        start("ola@gmail.com").andExpect(jsonPath("$.next").value("NO_PASSWORD"));
        start("nikt@poczta.pl").andExpect(jsonPath("$.next").value("SIGN_UP"));
        // Nobody confirmed it: whoever has the mailbox makes the account.
        start("nowa@poczta.pl").andExpect(jsonPath("$.next").value("SIGN_UP"));
    }

    @Test
    void anAddressNoAccountCanHaveIsRefusedRightAway() throws Exception {
        start("ada@example.com").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("EMAIL_NOT_DELIVERABLE"));
        start("ada@mailinator.com").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("EMAIL_DISPOSABLE"));
        start("ada").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        // Test accounts live on such an address: the one that exists asks for its password.
        account("uczestnik01@lobby.test", "Haslo-1234");
        start("uczestnik01@lobby.test").andExpect(jsonPath("$.next").value("PASSWORD"));
    }

    @Test
    void oneNetworkCannotTryOutAListOfAddresses() throws Exception {
        start("nikt@poczta.pl").andExpect(status().isOk());
        jdbc.update("UPDATE send_limits SET count_in_window = ?", SendLimits.START_NETWORK.max());

        start("jan@poczta.pl").andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));
    }

    @Test
    void theCodeFinishesSigningUpAndGoesBackWhereThePersonWasGoing() throws Exception {
        String ticket = ticket(register("Ada@Poczta.pl", "Haslo-1234", "/lobbies/join?code=ABCD1234")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.email").value("ada@poczta.pl"))
                .andExpect(jsonPath("$.resendAfterSeconds").value(60)));
        String code = code("ada@poczta.pl");
        assertTrue(code.matches("\\d{6}"));
        login("ada@poczta.pl", "Haslo-1234").andExpect(status().isForbidden());

        String session = JsonPath.read(enter(ticket, code)
                .andExpect(status().isOk())
                .andExpect(cookie().exists(AuthController.SESSION_COOKIE))
                .andExpect(jsonPath("$.returnTo").value("/lobbies/join?code=ABCD1234"))
                .andReturn().getResponse().getContentAsString(), "$.accessToken");

        mockMvc.perform(get("/api/users/me").header("Authorization", "Bearer " + session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("ada@poczta.pl"));
        login("ada@poczta.pl", "Haslo-1234").andExpect(status().isOk());
        enter(ticket, code).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("EMAIL_CODE_ENDED"));
    }

    @Test
    void theWayBackIsOnlyAPathOfTheApp() throws Exception {
        String ticket = ticket(register("ola@poczta.pl", "Haslo-1234", "//evil.example/x"));

        String body = enter(ticket, code("ola@poczta.pl")).andReturn().getResponse().getContentAsString();

        assertNull(JsonPath.read(body, "$.returnTo"));
    }

    @Test
    void aConfirmedUniversityAddressGivesTheUniversityAndNumber() throws Exception {
        String ticket = ticket(register("200200@student.pwr.edu.pl", "Haslo-1234", null));
        String session = JsonPath.read(enter(ticket, code("200200@student.pwr.edu.pl"))
                .andReturn().getResponse().getContentAsString(), "$.accessToken");

        mockMvc.perform(get("/api/users/me").header("Authorization", "Bearer " + session))
                .andExpect(jsonPath("$.studentNumber").value("200200"))
                .andExpect(jsonPath("$.academic.institution").value("Politechnika Wrocławska"));
    }

    @Test
    void someoneElsesTryOnTheAddressNeverSetsTheirPassword() throws Exception {
        // Someone registers another person's address with their own password; the owner then registers too.
        String strangersTicket = ticket(register("ewa@poczta.pl", "Obcy-haslo-1", null));
        String strangersCode = code("ewa@poczta.pl");
        olderMails();
        String ticket = ticket(register("ewa@poczta.pl", "Moje-haslo-1", null).andExpect(status().isAccepted()));

        // The code from the first e-mail does nothing on the owner's page.
        if (!strangersCode.equals(code("ewa@poczta.pl"))) {
            enter(ticket, strangersCode).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("EMAIL_CODE_WRONG"));
        }
        enter(ticket, code("ewa@poczta.pl")).andExpect(status().isOk());

        login("ewa@poczta.pl", "Moje-haslo-1").andExpect(status().isOk());
        login("ewa@poczta.pl", "Obcy-haslo-1").andExpect(status().isUnauthorized());
        // The stranger's page ended with it, whatever it learns later.
        enter(strangersTicket, strangersCode).andExpect(status().isBadRequest());
        login("ewa@poczta.pl", "Moje-haslo-1").andExpect(status().isOk());
    }

    @Test
    void anAccountCanBeMadeWithoutAPassword() throws Exception {
        // Someone tried the address with a password first; the owner makes the account without one.
        register("iga@poczta.pl", "Obcy-haslo-1", null).andExpect(status().isAccepted());
        olderMails();
        String ticket = ticket(send("/api/auth/register", "{\"email\":\"iga@poczta.pl\",\"acceptTerms\":true}")
                .andExpect(status().isAccepted()));

        enter(ticket, code("iga@poczta.pl")).andExpect(status().isOk());

        User iga = users.findByEmail("iga@poczta.pl").orElseThrow();
        assertTrue(iga.isEmailVerified());
        assertFalse(iga.hasPassword());
        assertNotNull(iga.getTermsVersion());
        start("iga@poczta.pl").andExpect(jsonPath("$.next").value("NO_PASSWORD"));
        login("iga@poczta.pl", "Obcy-haslo-1").andExpect(status().isUnauthorized());
        olderMails();
        String again = ticket(sendCode("iga@poczta.pl").andExpect(status().isAccepted()));
        enter(again, code("iga@poczta.pl")).andExpect(status().isOk());
    }

    @Test
    void aPasswordSomeoneSetsWhileTheOwnerReadsTheirMailNeverWorks() throws Exception {
        // The owner signs up without a password; before they type the code a stranger registers the address.
        String ticket = ticket(send("/api/auth/register", "{\"email\":\"ewa@poczta.pl\"}")
                .andExpect(status().isAccepted()));
        String code = code("ewa@poczta.pl");
        olderMails();
        String strangers = ticket(register("ewa@poczta.pl", "Obcy-haslo-1", null).andExpect(status().isAccepted()));

        enter(ticket, code).andExpect(status().isOk());

        login("ewa@poczta.pl", "Obcy-haslo-1").andExpect(status().isUnauthorized());
        assertFalse(users.findByEmail("ewa@poczta.pl").orElseThrow().hasPassword());
        olderMails();
        again(strangers).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("EMAIL_CODE_ENDED"));
    }

    @Test
    void theSameWithTheCodeSentAgain() throws Exception {
        String first = ticket(send("/api/auth/register", "{\"email\":\"ewa@poczta.pl\"}")
                .andExpect(status().isAccepted()));
        olderMails();
        register("ewa@poczta.pl", "Obcy-haslo-1", null).andExpect(status().isAccepted());
        olderMails();
        String second = ticket(again(first).andExpect(status().isAccepted()));

        enter(second, code("ewa@poczta.pl")).andExpect(status().isOk());

        login("ewa@poczta.pl", "Obcy-haslo-1").andExpect(status().isUnauthorized());
    }

    @Test
    void anAccountWithoutAPasswordTakesNone() throws Exception {
        account("ola@poczta.pl", "Haslo-1234");
        jdbc.update("UPDATE app_users SET password_set = false");

        login("ola@poczta.pl", "Haslo-1234").andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
    }

    @Test
    void oneNetworkCannotUseUpTheOwnersCodes() throws Exception {
        account("jan@poczta.pl", "Haslo-1234");
        for (int sent = 0; sent < SendLimits.CODE_ADDRESS_NETWORK.max(); sent++) {
            minuteLater();
            sendCodeFrom("203.0.113.7", "jan@poczta.pl").andExpect(status().isAccepted());
        }
        minuteLater();
        sendCodeFrom("203.0.113.7", "jan@poczta.pl").andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("EMAIL_DAILY_LIMIT"));

        // The owner, somewhere else, signs in; and a new password can always be asked for.
        String ticket = ticket(sendCodeFrom("198.51.100.4", "jan@poczta.pl").andExpect(status().isAccepted()));
        enter(ticket, code("jan@poczta.pl")).andExpect(status().isOk());
    }

    @Test
    void codesToAnAddressEndForTheDayButANewPasswordDoesNot() throws Exception {
        account("jan@poczta.pl", "Haslo-1234");
        for (int sent = 0; sent < SendLimits.CODE_ADDRESS.max(); sent++) {
            minuteLater();
            sendCodeFrom("203.0.113." + sent, "jan@poczta.pl").andExpect(status().isAccepted());
        }
        minuteLater();
        sendCodeFrom("198.51.100.4", "jan@poczta.pl").andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("EMAIL_DAILY_LIMIT"));
        clearInvocations(mailer);

        send("/api/auth/password/forgot", "{\"email\":\"jan@poczta.pl\"}").andExpect(status().isAccepted());

        assertTrue(code("jan@poczta.pl").contains("/reset-password?token="));
    }

    @Test
    void aNewPasswordCanBeAskedForRightAfterACodeAndGoesBackWhereThePersonWasGoing() throws Exception {
        account("jan@poczta.pl", "Haslo-1234");
        sendCode("jan@poczta.pl").andExpect(status().isAccepted());
        clearInvocations(mailer);

        send("/api/auth/password/forgot",
                "{\"email\":\"jan@poczta.pl\",\"returnTo\":\"/lobbies/join?code=ABCD1234\"}")
                .andExpect(status().isAccepted());

        String link = code("jan@poczta.pl");
        assertTrue(link.contains("/reset-password?token="));
        assertFalse(link.contains("ABCD1234"));
        send("/api/auth/password/reset", "{\"token\":\"%s\",\"password\":\"Nowe-haslo-1\"}"
                .formatted(link.substring(link.indexOf('=') + 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.returnTo").value("/lobbies/join?code=ABCD1234"));
    }

    @Test
    void codesAskedForAtOnceSendOneEmail() throws Exception {
        account("jan@poczta.pl", "Haslo-1234");
        String ticket = ticket(sendCode("jan@poczta.pl"));
        minuteLater();
        clearInvocations(mailer);
        List<Callable<Integer>> asks = new ArrayList<>();
        for (int ask = 0; ask < 8; ask++) {
            asks.add(() -> again(ticket).andReturn().getResponse().getStatus());
        }
        List<Integer> answers = new ArrayList<>();
        try (var together = Executors.newFixedThreadPool(8)) {
            for (var answer : together.invokeAll(asks)) answers.add(answer.get());
        }

        assertEquals(1, answers.stream().filter(status -> status == 202).count(), answers.toString());
        assertEquals(7, answers.stream().filter(status -> status == 429).count(), answers.toString());
        verify(mailer).send(any());
    }

    @Test
    void signingInWithACodeKeepsAChangeOfAddressWaiting() throws Exception {
        account("jan@poczta.pl", "Haslo-1234");
        User jan = users.findByEmail("jan@poczta.pl").orElseThrow();
        jdbc.update("""
                INSERT INTO email_tokens (user_id, purpose, token_hash, new_email, created_at, expires_at)
                VALUES (?, 'CHANGE', ?, 'jan.nowy@poczta.pl', now(), now() + interval '1 day')
                """, jan.getId(), AccountEmails.hash("link-do-nowego-adresu"));
        String older = ticket(sendCode("jan@poczta.pl").andExpect(status().isAccepted()));
        String olderCode = code("jan@poczta.pl");
        minuteLater();
        String ticket = ticket(sendCode("jan@poczta.pl").andExpect(status().isAccepted()));

        enter(ticket, code("jan@poczta.pl")).andExpect(status().isOk());

        enter(older, olderCode).andExpect(jsonPath("$.code").value("EMAIL_CODE_ENDED"));
        send("/api/auth/email/verify", "{\"token\":\"link-do-nowego-adresu\"}").andExpect(status().isOk());
        assertTrue(users.findByEmail("jan.nowy@poczta.pl").isPresent());
    }

    @Test
    void allAddressesOfOneIpv6NetworkAreOneNetwork() {
        assertEquals(SendLimits.network("2001:db8:1:2::1"), SendLimits.network("2001:db8:1:2:ffff:abcd:0:9"));
        assertNotEquals(SendLimits.network("2001:db8:1:2::1"), SendLimits.network("2001:db8:1:3::1"));
        assertEquals("203.0.113.7", SendLimits.network("203.0.113.7"));
    }

    @Test
    void aBlankPasswordIsNotNoPassword() throws Exception {
        for (String password : List.of("", "        ", "krotkie")) {
            register("iga@poczta.pl", password, null).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
        assertEquals(0, users.count());
    }

    @Test
    void anotherCodeNeedsOnlyTheTicket() throws Exception {
        String first = ticket(register("iga@poczta.pl", "Moje-haslo-1", "/lobbies/join")
                .andExpect(status().isAccepted()));
        String old = code("iga@poczta.pl");
        again(first).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("EMAIL_SENT_RECENTLY"))
                .andExpect(header().exists("Retry-After"));
        olderMails();
        // The first code ended while the person was looking for the e-mail.
        jdbc.update("UPDATE email_tokens SET expires_at = now() - interval '1 second'");

        String second = ticket(again(first).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.resendAfterSeconds").value(60)));

        enter(first, old).andExpect(jsonPath("$.code").value("EMAIL_CODE_ENDED"));
        enter(second, code("iga@poczta.pl")).andExpect(status().isOk())
                .andExpect(jsonPath("$.returnTo").value("/lobbies/join"));
        login("iga@poczta.pl", "Moje-haslo-1").andExpect(status().isOk());

        // Used, or never given: nothing goes out.
        olderMails();
        again(second).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("EMAIL_CODE_ENDED"));
        again("nieznany").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("EMAIL_CODE_ENDED"));
    }

    @Test
    void aTicketIsNotALink() throws Exception {
        String ticket = ticket(register("ada@poczta.pl", "Haslo-1234", null));

        for (String path : List.of("/api/auth/email/verify", "/api/auth/password/reset")) {
            mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"token\":\"" + ticket + "\",\"password\":\"Inne-haslo-1\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("EMAIL_LINK_INVALID"));
        }
        assertFalse(users.findByEmail("ada@poczta.pl").orElseThrow().isEmailVerified());
    }

    @Test
    void aCodeSignsInWithoutThePassword() throws Exception {
        account("jan@poczta.pl", "Haslo-1234");

        String ticket = ticket(sendCode("JAN@poczta.pl").andExpect(status().isAccepted())
                .andExpect(jsonPath("$.resendAfterSeconds").value(60)));

        enter(ticket, code("jan@poczta.pl")).andExpect(status().isOk())
                .andExpect(cookie().exists(AuthController.SESSION_COOKIE))
                .andExpect(jsonPath("$.accessToken").isNotEmpty());
        login("jan@poczta.pl", "Haslo-1234").andExpect(status().isOk());
    }

    @Test
    void aCodeSignsInToAnAccountMadeWithGoogle() throws Exception {
        authService.signInExternally(SignInMethod.GOOGLE, new ExternalIdentity("g-1", "ola@gmail.com", "Ola", "Nowak"));

        String ticket = ticket(sendCode("ola@gmail.com").andExpect(status().isAccepted()));

        enter(ticket, code("ola@gmail.com")).andExpect(status().isOk());
        assertFalse(users.findByEmail("ola@gmail.com").orElseThrow().hasPassword());
    }

    @Test
    void anAddressWithoutAnAccountGetsTheSameAnswerAndNoEmail() throws Exception {
        String ticket = ticket(sendCode("nikt@poczta.pl").andExpect(status().isAccepted())
                .andExpect(jsonPath("$.resendAfterSeconds").value(60)));

        assertEquals(43, ticket.length());
        verify(mailer, never()).send(any());
        enter(ticket, "123456").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("EMAIL_CODE_ENDED"));
        sendCode("nikt@poczta.pl").andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("EMAIL_SENT_RECENTLY"));
    }

    @Test
    void afterFiveWrongTriesTheRightCodeNoLongerWorks() throws Exception {
        account("jan@poczta.pl", "Haslo-1234");
        String ticket = ticket(sendCode("jan@poczta.pl"));
        String code = code("jan@poczta.pl");

        for (int attempt = 0; attempt < AccountEmails.CODE_TRIES; attempt++) {
            enter(ticket, other(code)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("EMAIL_CODE_WRONG"));
        }

        enter(ticket, code).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("EMAIL_CODE_ENDED"));
    }

    @Test
    void guessesSentAtOnceAreCountedOneByOne() throws Exception {
        account("jan@poczta.pl", "Haslo-1234");
        String ticket = ticket(sendCode("jan@poczta.pl"));
        String wrong = other(code("jan@poczta.pl"));
        List<Callable<String>> guesses = new ArrayList<>();
        for (int guess = 0; guess < 8; guess++) {
            guesses.add(() -> JsonPath.read(
                    enter(ticket, wrong).andReturn().getResponse().getContentAsString(), "$.code"));
        }
        List<String> answers = new ArrayList<>();
        try (var together = Executors.newFixedThreadPool(8)) {
            for (var answer : together.invokeAll(guesses)) answers.add(answer.get());
        }

        assertEquals(AccountEmails.CODE_TRIES,
                answers.stream().filter("EMAIL_CODE_WRONG"::equals).count(), answers.toString());
    }

    @Test
    void aCodeEndsAfterTenMinutes() throws Exception {
        account("jan@poczta.pl", "Haslo-1234");
        String ticket = ticket(sendCode("jan@poczta.pl"));
        jdbc.update("UPDATE email_tokens SET expires_at = expires_at - interval '10 minutes'");

        enter(ticket, code("jan@poczta.pl")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("EMAIL_CODE_ENDED"));
    }

    @Test
    void neitherTheCodeNorTheTicketIsStored() throws Exception {
        account("jan@poczta.pl", "Haslo-1234");
        String ticket = ticket(sendCode("jan@poczta.pl"));

        var row = jdbc.queryForMap("SELECT token_hash, code_hash FROM email_tokens");

        assertEquals(AccountEmails.hash(ticket), row.get("token_hash"));
        assertNotEquals(AccountEmails.hash(code("jan@poczta.pl")), row.get("code_hash"));
    }

    private void account(String email, String password) {
        User user = new User(email, passwordEncoder.encode(password));
        user.verifyEmail(Instant.now());
        users.saveAndFlush(user);
    }

    private ResultActions start(String email) throws Exception {
        return send("/api/auth/email/start", "{\"email\":\"%s\"}".formatted(email));
    }

    private ResultActions sendCode(String email) throws Exception {
        return send("/api/auth/email/code", "{\"email\":\"%s\"}".formatted(email));
    }

    private ResultActions sendCodeFrom(String network, String email) throws Exception {
        return mockMvc.perform(post("/api/auth/email/code").contentType(MediaType.APPLICATION_JSON)
                .with(request -> {
                    request.setRemoteAddr(network);
                    return request;
                })
                .content("{\"email\":\"%s\"}".formatted(email)));
    }

    private ResultActions again(String ticket) throws Exception {
        return send("/api/auth/email/code/resend", "{\"ticket\":\"%s\"}".formatted(ticket));
    }

    private ResultActions enter(String ticket, String code) throws Exception {
        return send("/api/auth/email/code/verify", "{\"ticket\":\"%s\",\"code\":\"%s\"}".formatted(ticket, code));
    }

    private ResultActions login(String email, String password) throws Exception {
        return send("/api/auth/login", "{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password));
    }

    private ResultActions register(String email, String password, String returnTo) throws Exception {
        return send("/api/auth/register", returnTo == null
                ? "{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password)
                : "{\"email\":\"%s\",\"password\":\"%s\",\"returnTo\":\"%s\"}".formatted(email, password, returnTo));
    }

    private ResultActions send(String path, String json) throws Exception {
        return mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private static String ticket(ResultActions asked) throws Exception {
        return JsonPath.read(asked.andReturn().getResponse().getContentAsString(), "$.ticket");
    }

    private static String other(String code) {
        return code.equals("000000") ? "000001" : "000000";
    }

    /** The code in the newest e-mail to the address. */
    private String code(String email) {
        var mail = ArgumentCaptor.forClass(AccountMailer.Mail.class);
        verify(mailer, atLeastOnce()).send(mail.capture());
        return mail.getAllValues().reversed().stream()
                .filter(sent -> sent.to().equals(email))
                .findFirst().orElseThrow().link();
    }

    /** As if the last code was asked for over a minute ago, on every count of it. */
    private void minuteLater() {
        olderMails();
        jdbc.update("UPDATE send_limits SET last_at = last_at - interval '2 minutes'");
    }

    /** As if the e-mails so far went out over a minute ago (the wait between two). */
    private void olderMails() {
        jdbc.update("UPDATE email_tokens SET created_at = created_at - interval '2 minutes'");
    }
}
