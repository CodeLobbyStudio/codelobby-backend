package pl.codelobby.auth;

import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.util.UriComponentsBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The account managed by its owner: new address, new password, a copy of the data, deletion. */
@ActiveProfiles("test")
@Testcontainers
@SpringBootTest(properties = {
        "DB_PASSWORD=unused",
        "app.sign-in.origins=http://localhost:5187"
})
@AutoConfigureMockMvc
class AccountSettingsIntegrationTest {

    private static final String APP = "http://localhost:5187";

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

    @MockitoBean
    private AccountMailer mailer;

    @BeforeEach
    void setUp() {
        users.deleteAll();
        clearInvocations(mailer);
        User ada = new User("ada@poczta.pl", passwordEncoder.encode("Haslo-1234"));
        ada.verifyEmail(Instant.now());
        users.saveAndFlush(ada);
    }

    @Test
    void aNewAddressWorksOnceItsLinkIsOpenedAndTheOldOneIsTold() throws Exception {
        String token = accessToken("ada@poczta.pl", "Haslo-1234");

        changeEmail(token, "ada.nowa@poczta.pl", "zle-haslo")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PASSWORD_INCORRECT"));
        changeEmail(token, "ada.nowa@poczta.pl", "Haslo-1234")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.email").value("ada.nowa@poczta.pl"));

        AccountMailer.Mail confirm = lastMail("ada.nowa@poczta.pl");
        assertEquals("Potwierdź nowy adres e-mail w CodeLobby", confirm.subject());
        // Until the link is opened, nothing changes.
        login("ada@poczta.pl", "Haslo-1234").andExpect(status().isOk());

        mockMvc.perform(post("/api/auth/email/verify").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + token(confirm) + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.returnTo").value("/profile"));

        login("ada.nowa@poczta.pl", "Haslo-1234").andExpect(status().isOk());
        login("ada@poczta.pl", "Haslo-1234").andExpect(status().isUnauthorized());
        assertEquals("Adres e-mail konta CodeLobby został zmieniony", lastMail("ada@poczta.pl").subject());
    }

    @Test
    void refusesAnAddressThatIsTakenTheSameOrThrowaway() throws Exception {
        User other = new User("ola@poczta.pl", "hash");
        users.saveAndFlush(other);
        String token = accessToken("ada@poczta.pl", "Haslo-1234");

        changeEmail(token, "OLA@poczta.pl", "Haslo-1234")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EMAIL_ALREADY_EXISTS"));
        changeEmail(token, "ada@poczta.pl", "Haslo-1234")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("EMAIL_UNCHANGED"));
        changeEmail(token, "ada@mailinator.com", "Haslo-1234")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("EMAIL_DISPOSABLE"));
    }

    @Test
    void anAccountFromGoogleHasNoPasswordAndChangesTheAddressWithoutOne() throws Exception {
        User google = authService.signInExternally(SignInMethod.GOOGLE, new ExternalIdentity("g-1", "jan@gmail.com", "Jan", "Nowak"));
        String token = tokenFor(google);

        mockMvc.perform(get("/api/users/me").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.hasPassword").value(false));
        changeEmail(token, "jan@poczta.pl", null).andExpect(status().isAccepted());
        changePassword(token, "cokolwiek", "Nowe-haslo-1")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PASSWORD_NOT_SET"));
    }

    @Test
    void aNewPasswordSignsOutOtherDevicesAndKeepsThisOne() throws Exception {
        MvcResult laptop = login("ada@poczta.pl", "Haslo-1234").andReturn();
        String token = accessToken("ada@poczta.pl", "Haslo-1234");

        changePassword(token, "zle-haslo", "Nowe-haslo-1")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PASSWORD_INCORRECT"));
        MvcResult changed = changePassword(token, "Haslo-1234", "Nowe-haslo-1")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andReturn();

        refresh(cookie(laptop)).andExpect(status().isUnauthorized());
        refresh(cookie(changed)).andExpect(status().isOk());
        login("ada@poczta.pl", "Nowe-haslo-1").andExpect(status().isOk());
        login("ada@poczta.pl", "Haslo-1234").andExpect(status().isUnauthorized());
    }

    @Test
    void aCopyOfTheDataComesAsAJsonFile() throws Exception {
        String token = accessToken("ada@poczta.pl", "Haslo-1234");

        mockMvc.perform(get("/api/users/me/export").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition",
                        org.hamcrest.Matchers.startsWith("attachment; filename=\"codelobby-dane-")))
                .andExpect(jsonPath("$.account.email").value("ada@poczta.pl"))
                .andExpect(jsonPath("$.account.hasPassword").value(true))
                .andExpect(jsonPath("$.sessions.length()").value(1))
                .andExpect(jsonPath("$.lobbies").isArray())
                .andExpect(jsonPath("$.submissions").isArray())
                .andExpect(jsonPath("$.tasks").isArray());
        mockMvc.perform(get("/api/users/me/export")).andExpect(status().isUnauthorized());
    }

    @Test
    void deletingTheAccountRemovesThePersonalDataForGood() throws Exception {
        // An account of its own: sign-in attempts per address are limited per minute.
        User iza = new User("iza@poczta.pl", passwordEncoder.encode("Haslo-1234"));
        iza.verifyEmail(Instant.now());
        users.saveAndFlush(iza);
        MvcResult login = login("iza@poczta.pl", "Haslo-1234").andReturn();
        String token = JsonPath.read(login.getResponse().getContentAsString(), "$.accessToken");
        Long id = users.findByEmail("iza@poczta.pl").orElseThrow().getId();

        delete(token, "ola@poczta.pl", "Haslo-1234")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CONFIRMATION_MISMATCH"));
        delete(token, "iza@poczta.pl", "zle-haslo")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PASSWORD_INCORRECT"));
        delete(token, "IZA@poczta.pl", "Haslo-1234")
                .andExpect(status().isNoContent())
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("Max-Age=0")));

        User deleted = users.findById(id).orElseThrow();
        assertTrue(deleted.isDeleted());
        assertEquals("usuniete-" + id + "@usuniete.invalid", deleted.getEmail());
        assertEquals("Usunięte", deleted.getFirstName());
        assertEquals("konto", deleted.getLastName());
        assertNull(deleted.getAcademicEmail());
        assertFalse(deleted.hasPassword());
        login("iza@poczta.pl", "Haslo-1234").andExpect(status().isUnauthorized());
        refresh(cookie(login)).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/users/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());

        // The address is free again: the person may come back with a new account.
        mockMvc.perform(post("/api/auth/register").header("Origin", APP).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"iza@poczta.pl\",\"password\":\"Haslo-5678\"}"))
                .andExpect(status().isAccepted());
    }

    private ResultActions login(String email, String password) throws Exception {
        return mockMvc.perform(post("/api/auth/login").header("Origin", APP).contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password)));
    }

    private String accessToken(String email, String password) throws Exception {
        return JsonPath.read(login(email, password).andReturn().getResponse().getContentAsString(), "$.accessToken");
    }

    @Autowired
    private JwtService jwtService;

    private String tokenFor(User user) {
        return jwtService.generateAccessToken(user);
    }

    private ResultActions changeEmail(String token, String email, String password) throws Exception {
        String body = password == null
                ? "{\"email\":\"%s\"}".formatted(email)
                : "{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password);
        return mockMvc.perform(post("/api/users/me/email").header("Authorization", "Bearer " + token)
                .header("Origin", APP).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions changePassword(String token, String current, String next) throws Exception {
        return mockMvc.perform(post("/api/auth/password/change").header("Authorization", "Bearer " + token)
                .header("Origin", APP).contentType(MediaType.APPLICATION_JSON)
                .content("{\"currentPassword\":\"%s\",\"newPassword\":\"%s\"}".formatted(current, next)));
    }

    private ResultActions delete(String token, String confirmEmail, String password) throws Exception {
        return mockMvc.perform(post("/api/users/me/delete").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"confirmEmail\":\"%s\",\"password\":\"%s\"}".formatted(confirmEmail, password)));
    }

    private ResultActions refresh(Cookie cookie) throws Exception {
        return mockMvc.perform(post("/api/auth/refresh").cookie(cookie));
    }

    private static Cookie cookie(MvcResult result) {
        String header = result.getResponse().getHeader("Set-Cookie");
        return new Cookie(AuthController.SESSION_COOKIE, header.substring(header.indexOf('=') + 1, header.indexOf(';')));
    }

    private AccountMailer.Mail lastMail(String to) {
        var mail = ArgumentCaptor.forClass(AccountMailer.Mail.class);
        verify(mailer, atLeastOnce()).send(mail.capture());
        return mail.getAllValues().reversed().stream().filter(sent -> sent.to().equals(to)).findFirst().orElseThrow();
    }

    private static String token(AccountMailer.Mail mail) {
        return UriComponentsBuilder.fromUriString(mail.link()).build().getQueryParams().getFirst("token");
    }
}
