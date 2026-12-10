package pl.codelobby.auth;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * "Nie pamiętasz hasła?" against misuse: the server keeps the minute between links to one address
 * whatever the page does, the same with or without an account, also for requests at one moment.
 */
@ActiveProfiles("test")
@Testcontainers
@SpringBootTest(properties = {
        "DB_PASSWORD=unused",
        "app.sign-in.origins=http://localhost:5187,http://127.0.0.1:5187"
})
@AutoConfigureMockMvc
class PasswordResetLimitsIntegrationTest {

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
    void oneAddressWaitsAMinuteAndTheAnswerIsTheSameWithOrWithoutAnAccount() throws Exception {
        account("jan@poczta.pl");

        MvcResult first = forgot("JAN@poczta.pl", "10.0.0.1");
        MvcResult again = forgot("jan@poczta.pl", "10.0.0.2");
        MvcResult nobody = forgot("nikt@poczta.pl", "10.0.0.3");
        MvcResult nobodyAgain = forgot("nikt@poczta.pl", "10.0.0.4");

        assertEquals(202, first.getResponse().getStatus());
        assertEquals(202, nobody.getResponse().getStatus());
        assertEquals(first.getResponse().getContentAsString(), nobody.getResponse().getContentAsString());
        // Asked again within the minute: refused by the server, with how long to wait.
        for (MvcResult refused : List.of(again, nobodyAgain)) {
            assertEquals(429, refused.getResponse().getStatus());
            assertTrue(refused.getResponse().getContentAsString().contains("\"EMAIL_SENT_RECENTLY\""));
            long wait = Long.parseLong(refused.getResponse().getHeader("Retry-After"));
            assertTrue(wait >= 1 && wait <= 60, "Retry-After " + wait);
        }
        // One mail, to the address with an account.
        verify(mailer, times(1)).send(any());
    }

    @Test
    void anotherAddressIsNotHeldBack() throws Exception {
        account("jan@poczta.pl");
        account("ola@poczta.pl");

        assertEquals(202, forgot("jan@poczta.pl", "10.0.1.1").getResponse().getStatus());
        assertEquals(202, forgot("ola@poczta.pl", "10.0.1.1").getResponse().getStatus());
        // Back to the first address: still its own minute.
        assertEquals(429, forgot("jan@poczta.pl", "10.0.1.1").getResponse().getStatus());
        verify(mailer, times(2)).send(any());
    }

    @Test
    void afterTheMinuteAnotherLinkGoes() throws Exception {
        account("jan@poczta.pl");
        assertEquals(202, forgot("jan@poczta.pl", "10.0.2.1").getResponse().getStatus());

        aMinuteLater();

        assertEquals(202, forgot("jan@poczta.pl", "10.0.2.1").getResponse().getStatus());
        verify(mailer, times(2)).send(any());
    }

    @Test
    void requestsAtTheSameMomentSendOneLink() throws Exception {
        account("jan@poczta.pl");
        int parallel = 12;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(parallel);
        try {
            List<Future<Integer>> answers = new ArrayList<>();
            for (int i = 0; i < parallel; i++) {
                // Each from its own network address: only the address's own limit can stop them.
                String network = "10.0.3." + (i + 1);
                Callable<Integer> request = () -> {
                    start.await();
                    return forgot("jan@poczta.pl", network).getResponse().getStatus();
                };
                answers.add(pool.submit(request));
            }
            start.countDown();
            int accepted = 0;
            int refused = 0;
            for (Future<Integer> answer : answers) {
                int status = answer.get();
                if (status == 202) accepted++;
                else if (status == 429) refused++;
            }
            assertEquals(1, accepted);
            assertEquals(parallel - 1, refused);
        } finally {
            pool.shutdownNow();
        }
        verify(mailer, times(1)).send(any());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM email_tokens", Integer.class));
    }

    @Test
    void oneNetworkAddressCannotMailEveryone() throws Exception {
        for (int i = 0; i < 30; i++) {
            assertEquals(202, forgot("osoba" + i + "@poczta.pl", "10.0.4.1").getResponse().getStatus());
        }
        MvcResult refused = forgot("osoba30@poczta.pl", "10.0.4.1");
        assertEquals(429, refused.getResponse().getStatus());
        assertTrue(refused.getResponse().getContentAsString().contains("\"RATE_LIMIT_EXCEEDED\""));
        long wait = Long.parseLong(refused.getResponse().getHeader("Retry-After"));
        assertTrue(wait > 60 && wait <= 3600, "Retry-After " + wait);
        // Another network address may still ask.
        assertEquals(202, forgot("osoba30@poczta.pl", "10.0.4.2").getResponse().getStatus());
    }

    @Test
    void oneAddressGetsAtMostTenADay() throws Exception {
        account("jan@poczta.pl");
        for (int i = 0; i < 10; i++) {
            assertEquals(202, forgot("jan@poczta.pl", "10.0.5." + (i + 1)).getResponse().getStatus());
            aMinuteLater();
        }
        MvcResult refused = forgot("jan@poczta.pl", "10.0.5.20");
        assertEquals(429, refused.getResponse().getStatus());
        assertTrue(refused.getResponse().getContentAsString().contains("\"EMAIL_DAILY_LIMIT\""));
        long wait = Long.parseLong(refused.getResponse().getHeader("Retry-After"));
        assertTrue(wait > 60, "Retry-After " + wait);
        verify(mailer, times(10)).send(any());
    }

    @Test
    void noAddressIsKeptInTheLimits() throws Exception {
        forgot("ukryty@poczta.pl", "10.0.6.1");
        List<String> keys = jdbc.queryForList("SELECT key_hash FROM send_limits", String.class);
        assertEquals(2, keys.size());
        for (String key : keys) {
            assertTrue(key.matches("[0-9a-f]{64}"), key);
            assertFalse(key.contains("ukryty"));
        }
        verify(mailer, never()).send(any());
    }

    private void account(String email) {
        User user = new User(email, passwordEncoder.encode("Haslo-1234"));
        user.verifyEmail(Instant.now());
        users.saveAndFlush(user);
    }

    /** As if a minute passed: the limits' and the e-mail links' times move back. */
    private void aMinuteLater() {
        jdbc.update("UPDATE send_limits SET last_at = last_at - interval '61 seconds'");
        jdbc.update("UPDATE email_tokens SET created_at = created_at - interval '61 seconds'");
    }

    private MvcResult forgot(String email, String network) throws Exception {
        return mockMvc.perform(post("/api/auth/password/forgot").header("Origin", APP)
                        .with(request -> {
                            request.setRemoteAddr(network);
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"" + email + "\"}"))
                .andReturn();
    }
}
