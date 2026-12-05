package pl.codelobby.auth;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Accepting the terms (Regulamin) when making the account: which version, and when. */
@ActiveProfiles("test")
@Testcontainers
@SpringBootTest(properties = {"DB_PASSWORD=unused", "app.terms.version=2026-12-17"})
@AutoConfigureMockMvc
class TermsAcceptanceIntegrationTest {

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
    private JwtService jwtService;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoBean
    private AccountMailer mailer;

    @BeforeEach
    void setUp() {
        users.deleteAll();
    }

    @Test
    void registeringRecordsTheVersionAndTime() throws Exception {
        mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"ada@poczta.pl\",\"password\":\"Haslo-1234\",\"acceptTerms\":true}"))
                .andExpect(status().isAccepted());

        User ada = users.findByEmail("ada@poczta.pl").orElseThrow();
        assertEquals("2026-12-17", ada.getTermsVersion());
        assertNotNull(ada.getTermsAcceptedAt());
    }

    @Test
    void signingUpWithGoogleFromThePageWithTheNoteRecordsTheVersion() {
        User ola = authService.signInExternally(SignInMethod.GOOGLE,
                new ExternalIdentity("g-2", "ola@gmail.com", "Ola", "Nowak"), true);

        assertEquals("2026-12-17", users.findById(ola.getId()).orElseThrow().getTermsVersion());
    }

    @Test
    void signingInAgainKeepsTheVersionTheAccountAccepted() {
        User ola = authService.signInExternally(SignInMethod.GOOGLE,
                new ExternalIdentity("g-3", "ola@gmail.com", "Ola", "Nowak"), true);
        jdbc.update("UPDATE app_users SET terms_version = '2026-01-01' WHERE id = ?", ola.getId());

        User again = authService.signInExternally(SignInMethod.GOOGLE,
                new ExternalIdentity("g-3", "ola@gmail.com", "Ola", "Nowak"), true);

        assertEquals("2026-01-01", users.findById(again.getId()).orElseThrow().getTermsVersion());
    }

    @Test
    void theExportShowsWhichVersionWasAcceptedAndWhen() throws Exception {
        User ola = authService.signInExternally(SignInMethod.GOOGLE,
                new ExternalIdentity("g-4", "ola@gmail.com", "Ola", "Nowak"), true);

        mockMvc.perform(get("/api/users/me/export")
                        .header("Authorization", "Bearer " + jwtService.generateAccessToken(ola)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.account.termsVersion").value("2026-12-17"))
                .andExpect(jsonPath("$.account.termsAcceptedAt").isNotEmpty());
    }
}
