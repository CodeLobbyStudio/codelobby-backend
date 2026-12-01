package pl.codelobby.lobby;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import pl.codelobby.common.error.ApiException;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The capacity is public: hosts read it on the home page and while planning a lobby. */
@SpringBootTest(properties = {"DB_PASSWORD=unused", "spring.jpa.open-in-view=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class CapacityApiIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
    @Autowired MockMvc mvc;
    @MockitoBean GradingCapacity capacity;

    @Test
    void anyoneCanReadHowMuchGradingTheServerDoes() throws Exception {
        when(capacity.current()).thenReturn(new GradingCapacity.Capacity(6, 9.0, true, 40.0, 57, 1.4, 0.0, 6.0));
        mvc.perform(get("/api/capacity"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workers").value(6))
                .andExpect(jsonPath("$.gradesPerMinute").value(40.0))
                .andExpect(jsonPath("$.measured").value(true))
                .andExpect(jsonPath("$.queuedGrades").value(57))
                .andExpect(jsonPath("$.queueMinutes").value(1.4));
    }

    @Test
    void anUnreachableRunnerIsReportedAsUnavailable() throws Exception {
        when(capacity.current()).thenThrow(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "RUNNER_UNAVAILABLE",
                "Grading capacity is not available right now"));
        mvc.perform(get("/api/capacity"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("RUNNER_UNAVAILABLE"));
    }
}
