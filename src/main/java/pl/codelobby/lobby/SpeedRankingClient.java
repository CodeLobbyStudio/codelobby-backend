package pl.codelobby.lobby;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import pl.codelobby.common.error.ApiException;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Component
class SpeedRankingClient {
    private final RestClient jobs;
    private final RestClient preparation;
    private final String key;
    private final boolean enabled;

    SpeedRankingClient(@Value("${app.speed-ranking.runner-url:}") String url,
            @Value("${app.runner.internal-key}") String defaultKey,
            @Value("${app.speed-ranking.runner-key:}") String rankingKey) {
        key = rankingKey.isBlank() ? defaultKey : rankingKey;
        enabled = !url.isBlank() && key.length() >= 32;
        jobs = client(url, Duration.ofSeconds(25));
        preparation = client(url, Duration.ofSeconds(80));
    }

    boolean enabled() {
        return enabled;
    }

    /** suites: the tests' data; cpuTimeMs: what the reference took for all of them. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record FrozenTests(Map<String, String> suites, Double cpuTimeMs) {}

    /** Of broken tests the Runner says what is wrong with them, in words for their author. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Refusal(String code, String message) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record CheckedReferences(Double cpuTimeMs) {}

    FrozenTests freeze(RunnerSubmission.Request request) {
        try {
            var frozen = preparation.post().uri("/internal/v1/speed-ranking/freeze").contentType(MediaType.APPLICATION_JSON)
                    .body(request).retrieve().body(FrozenTests.class);
            var suites = frozen == null ? null : frozen.suites();
            Set<String> expected = request.testSuites().stream().map(RunnerSubmission.Suite::suiteId)
                    .collect(Collectors.toSet());
            if (suites == null || !suites.keySet().equals(expected)
                    || suites.values().stream().anyMatch(value -> value == null || value.isEmpty()
                            || value.length() > 5_333_336)) {
                throw invalid();
            }
            return new FrozenTests(Map.copyOf(suites), time(frozen.cpuTimeMs()));
        } catch (RestClientResponseException failure) {
            int status = failure.getStatusCode().value();
            if (status == 413) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "RANKING_TESTS_TOO_LARGE",
                        "The tests hold more data than one suite may have");
            }
            if (status == 422) throw tooSlow();
            if (status == 400) {
                var said = refusal(failure);
                if (said != null && "TESTS_BROKEN".equals(said.code()) && said.message() != null) {
                    throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "RANKING_TESTS_BROKEN", said.message());
                }
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "RANKING_REFERENCE_REJECTED",
                        "The reference solution or isolated tests failed validation");
            }
            throw unavailable();
        } catch (RestClientException failure) {
            throw unavailable();
        }
    }

    SpeedRanking.Job exchange(SpeedRanking.Request request, boolean acknowledged) {
        if (acknowledged) {
            return jobs.get().uri("/internal/v1/speed-ranking/jobs/{id}", request.id())
                    .retrieve().body(SpeedRanking.Job.class);
        }
        if (request.references().isEmpty()) {
            return jobs.post().uri("/internal/v1/speed-ranking/jobs").contentType(MediaType.APPLICATION_JSON)
                    .body(new SpeedRanking.SingleReferenceRequest(request.id(), request.reference(), request.entrants()))
                    .retrieve().body(SpeedRanking.Job.class);
        }
        return jobs.post().uri("/internal/v1/speed-ranking/jobs/with-references").contentType(MediaType.APPLICATION_JSON)
                .body(request).retrieve().body(SpeedRanking.Job.class);
    }

    /** The time of the slowest one. */
    double verifyReferences(SpeedRanking.ReferenceCheck check) {
        try {
            var checked = preparation.post().uri("/internal/v1/speed-ranking/check-references")
                    .contentType(MediaType.APPLICATION_JSON).body(check).retrieve().body(CheckedReferences.class);
            return time(checked == null ? null : checked.cpuTimeMs());
        } catch (RestClientResponseException failure) {
            if (failure.getStatusCode().value() == 422) throw tooSlow();
            if (failure.getStatusCode().is4xxClientError() && failure.getStatusCode().value() != 429) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "RANKING_REFERENCE_REJECTED",
                        "A reference solution failed the frozen tests");
            }
            throw unavailable();
        } catch (RestClientException failure) {
            throw unavailable();
        }
    }

    private static Refusal refusal(RestClientResponseException failure) {
        try {
            return failure.getResponseBodyAs(Refusal.class);
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    private static double time(Double cpuTimeMs) {
        if (cpuTimeMs == null || !Double.isFinite(cpuTimeMs) || cpuTimeMs < 0) throw invalid();
        return cpuTimeMs;
    }

    private static ApiException invalid() {
        return new ApiException(HttpStatus.BAD_GATEWAY, "RANKING_INVALID_RESPONSE", "Invalid frozen test response");
    }

    static ApiException tooSlow() {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "RANKING_REFERENCE_TOO_SLOW",
                "A reference takes too long for participants to have time to spare");
    }

    private RestClient client(String url, Duration timeout) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(timeout);
        return RestClient.builder().baseUrl(url).requestFactory(factory)
                .defaultHeader("X-CodeLobby-Internal-Key", key).build();
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "RANKING_RUNNER_UNAVAILABLE",
                "The ranking Runner could not prepare the tests");
    }
}
