package pl.codelobby.lobby;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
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

    Map<String, String> freeze(RunnerSubmission.Request request) {
        try {
            var suites = preparation.post().uri("/internal/v1/speed-ranking/freeze").contentType(MediaType.APPLICATION_JSON)
                    .body(request).retrieve().body(new ParameterizedTypeReference<Map<String, String>>() {});
            Set<String> expected = request.testSuites().stream().map(RunnerSubmission.Suite::suiteId)
                    .collect(Collectors.toSet());
            if (suites == null || !suites.keySet().equals(expected)
                    || suites.values().stream().anyMatch(value -> value == null || value.isEmpty()
                            || value.length() > 5_333_336)) {
                throw new ApiException(HttpStatus.BAD_GATEWAY, "RANKING_INVALID_RESPONSE", "Invalid frozen test response");
            }
            return Map.copyOf(suites);
        } catch (RestClientResponseException failure) {
            int status = failure.getStatusCode().value();
            if (status == 400 || status == 413 || status == 422) {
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
        return jobs.post().uri("/internal/v1/speed-ranking/jobs").contentType(MediaType.APPLICATION_JSON)
                .body(request).retrieve().body(SpeedRanking.Job.class);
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
