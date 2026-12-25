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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The university and student number come only from an address Google or GitHub verified. */
@ActiveProfiles("test")
@Testcontainers
@SpringBootTest(properties = "DB_PASSWORD=unused")
@AutoConfigureMockMvc
class AcademicSignInIntegrationTest {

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
    private JwtService jwtService;

    @Autowired
    private AuthService authService;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        userRepository.deleteAll();
    }

    @Test
    void aVerifiedStudentAddressGivesTheUniversityAndTheNumber() throws Exception {
        User user = authService.signInExternally(SignInMethod.GOOGLE,
                new ExternalIdentity("sub-1", "200200@Student.PWR.edu.pl", "Ada", "Nowak"));

        profile(user)
                .andExpect(jsonPath("$.studentNumber").value("200200"))
                .andExpect(jsonPath("$.academic.email").value("200200@student.pwr.edu.pl"))
                .andExpect(jsonPath("$.academic.institution").value("Politechnika Wrocławska"))
                .andExpect(jsonPath("$.academic.student").value(true))
                .andExpect(jsonPath("$.academic.verifiedAt").isNotEmpty());
    }

    @Test
    void aUniversityAddressGitHubVerifiedBesideThePrimaryOneCountsToo() throws Exception {
        User user = authService.signInExternally(SignInMethod.GOOGLE, new ExternalIdentity(
                "sub-1", "ada@gmail.com", "Ada", "Nowak",
                List.of("ada@example.com", "ada.nowak@pwr.edu.pl", "200200@student.pwr.edu.pl")));

        // The account keeps its primary address; the student one (with the number) is preferred.
        profile(user)
                .andExpect(jsonPath("$.email").value("ada@gmail.com"))
                .andExpect(jsonPath("$.studentNumber").value("200200"))
                .andExpect(jsonPath("$.academic.email").value("200200@student.pwr.edu.pl"));
    }

    @Test
    void anOrdinaryAddressLeavesBothEmpty() throws Exception {
        User user = authService.signInExternally(SignInMethod.GOOGLE, new ExternalIdentity("sub-1", "ada@gmail.com", "Ada", "Nowak"));

        profile(user)
                .andExpect(jsonPath("$.studentNumber").isEmpty())
                .andExpect(jsonPath("$.academic").isEmpty());
    }

    @Test
    void theNumberCannotBeTypedInAndAnOldTypedOneIsNotShown() throws Exception {
        User user = userRepository.saveAndFlush(new User("ada@example.com", "hash"));
        jdbc.update("UPDATE app_users SET student_number = '999999' WHERE id = ?", user.getId());
        String authorization = "Bearer " + jwtService.generateAccessToken(user);

        mockMvc.perform(post("/api/users/me").header("Authorization", authorization)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"firstName\":\"Ada\",\"lastName\":\"Nowak\",\"studentNumber\":\"123456\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.studentNumber").isEmpty());
        profile(user).andExpect(jsonPath("$.studentNumber").isEmpty());

        // Signing in with Google on the same e-mail later does not invent a university.
        authService.signInExternally(SignInMethod.GOOGLE, new ExternalIdentity("sub-1", "ada@example.com", "Ada", "Nowak"));
        profile(user).andExpect(jsonPath("$.academic").isEmpty());
    }

    @Test
    void anExistingAccountGetsTheUniversityWhenItSignsInWithItsUniversityAddress() throws Exception {
        User user = userRepository.saveAndFlush(new User("200200@student.pwr.edu.pl", "hash"));
        profile(user).andExpect(jsonPath("$.academic").isEmpty());

        authService.signInExternally(SignInMethod.GOOGLE, new ExternalIdentity("sub-1", "200200@student.pwr.edu.pl", "Ada", "Nowak"));

        profile(user)
                .andExpect(jsonPath("$.studentNumber").value("200200"))
                .andExpect(jsonPath("$.academic.institution").value("Politechnika Wrocławska"));
    }

    @Test
    void oneUniversityAddressBelongsToOneAccount() throws Exception {
        authService.signInExternally(SignInMethod.GOOGLE, new ExternalIdentity("sub-1", "200200@student.pwr.edu.pl", "Ada", "Nowak"));
        User other = authService.signInExternally(SignInMethod.GOOGLE, new ExternalIdentity(
                "sub-2", "ola@gmail.com", "Ola", "Nowak", List.of("200200@student.pwr.edu.pl")));

        profile(other)
                .andExpect(jsonPath("$.studentNumber").isEmpty())
                .andExpect(jsonPath("$.academic").isEmpty());
    }

    private ResultActions profile(User user) throws Exception {
        return mockMvc.perform(get("/api/users/me")
                        .header("Authorization", "Bearer " + jwtService.generateAccessToken(user)))
                .andExpect(status().isOk());
    }
}
