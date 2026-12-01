package pl.codelobby.lobby;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import pl.codelobby.common.error.ApiException;

/**
 * How much grading the server does now, for hosts: the Runner's parallel workers and measured time per
 * grade, plus every grade still waiting or running here. Kept for a few seconds, so the public endpoint
 * never adds load to the Runner.
 */
@Component
class GradingCapacity {

    private static final Duration FRESH = Duration.ofSeconds(5);

    private final RestClient client;
    private final String key;
    private final JdbcTemplate jdbc;
    private final AtomicReference<Cached> cache = new AtomicReference<>();

    GradingCapacity(@Value("${app.runner.base-url}") String baseUrl,
            @Value("${app.runner.internal-key}") String key, JdbcTemplate jdbc) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(3));
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
        this.key = key;
        this.jdbc = jdbc;
    }

    /** What the Runner reports; unknown fields are ignored so both sides can evolve. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record RunnerCapacity(int workers, double secondsPerGrade, long measuredGrades, double interactiveShare) {}

    /**
     * What hosts see. {@code gradingWorkers} are the workers left for grading after „Uruchom” (its share of
     * the last five minutes); grades per minute count only those. Times are rounded to one decimal place.
     */
    record Capacity(int workers, double secondsPerGrade, boolean measured, double gradesPerMinute,
            long queuedGrades, double queueMinutes, double interactiveShare, double gradingWorkers) {}

    Capacity current() {
        var cached = cache.get();
        if (cached != null && cached.at().plus(FRESH).isAfter(Instant.now())) return cached.capacity();
        var fresh = estimate(runner(), queuedGrades());
        cache.set(new Cached(fresh, Instant.now()));
        return fresh;
    }

    static Capacity estimate(RunnerCapacity runner, long queued) {
        if (runner.workers() < 1 || !(runner.secondsPerGrade() > 0)) {
            throw unavailable();
        }
        double share = Math.min(1, Math.max(0, runner.interactiveShare()));
        // Grading always keeps a slot of its own; a single worker alternates with „Uruchom”.
        double floor = runner.workers() > 1 ? 1 : 0.5;
        double grading = Math.max(floor, runner.workers() * (1 - share));
        double perMinute = grading * 60.0 / runner.secondsPerGrade();
        return new Capacity(runner.workers(), round(runner.secondsPerGrade()), runner.measuredGrades() > 0,
                round(perMinute), queued, round(queued / perMinute), Math.round(share * 100) / 100.0, round(grading));
    }

    private RunnerCapacity runner() {
        if (key.length() < 32) throw unavailable();
        try {
            var capacity = client.get().uri("/internal/v1/capacity").header("X-CodeLobby-Internal-Key", key)
                    .accept(MediaType.APPLICATION_JSON).retrieve().body(RunnerCapacity.class);
            if (capacity == null) throw unavailable();
            return capacity;
        } catch (RestClientException exception) {
            throw unavailable();
        }
    }

    /** Grades waiting here or at the Runner: every job not finished yet. */
    private long queuedGrades() {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM submission_grading_jobs
                WHERE NOT terminal AND grading_integrity = 'EXTERNAL_COMPARISON'
                """, Long.class);
        return count == null ? 0 : count;
    }

    private static double round(double value) {
        return Math.round(value * 10) / 10.0;
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "RUNNER_UNAVAILABLE",
                "Grading capacity is not available right now");
    }

    private record Cached(Capacity capacity, Instant at) {}
}
