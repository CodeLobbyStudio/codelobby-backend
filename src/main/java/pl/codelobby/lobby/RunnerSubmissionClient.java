package pl.codelobby.lobby;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import pl.codelobby.lobby.dto.SubmissionGrade;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

@Component
class RunnerSubmissionClient {
    private final RestClient client;
    private final String key;

    RunnerSubmissionClient(@Value("${app.runner.base-url}") String baseUrl,
                           @Value("${app.runner.internal-key}") String key) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(Duration.ofSeconds(5));
        client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
        this.key = key;
    }

    SubmissionGrade exchange(RunnerSubmission.Request request, boolean acknowledged) {
        return exchange(request, acknowledged, Map.of());
    }

    SubmissionGrade exchange(RunnerSubmission.Request request, boolean acknowledged, Map<String, String> suites) {
        if (key.length() < 32) throw new Failure("RUNNER_CONFIGURATION_ERROR", false, 5);
        try {
            var call = acknowledged ? client.get().uri("/internal/v1/evaluation-jobs/{id}", request.submissionId())
                    : client.post().uri(suites.isEmpty() ? "/internal/v1/evaluation-jobs"
                            : "/internal/v1/frozen-evaluation-jobs").contentType(MediaType.APPLICATION_JSON)
                            .body(suites.isEmpty() ? request : new SpeedRanking.Frozen(request, suites));
            var job = call.header("X-CodeLobby-Internal-Key", key).accept(MediaType.APPLICATION_JSON)
                    .retrieve().body(RunnerSubmission.Job.class);
            if (job == null) throw new IllegalArgumentException("Empty Runner job");
            return job.sanitized(request);
        } catch (RestClientResponseException exception) {
            int status = exception.getStatusCode().value();
            if (status == 429 || status == 503) {
                // Backpressure, not a failure: the lease is released and the job asked again later.
                throw new Failure(status == 429 ? "RUNNER_BUSY" : "RUNNER_UNAVAILABLE", true,
                        retryAfter(exception, 10, 30));
            }
            if (status >= 500) throw new Failure("RUNNER_UNAVAILABLE", true, 5);
            throw new Failure(switch (status) {
                case 401, 403 -> "RUNNER_CONFIGURATION_ERROR";
                case 404 -> "RUNNER_JOB_LOST";
                case 409 -> "RUNNER_SUBMISSION_CONFLICT";
                default -> "RUNNER_INPUT_REJECTED";
            }, false, 5);
        } catch (ResourceAccessException exception) {
            // A timed-out POST may have registered the job. Retry the same frozen ID and payload.
            throw new Failure("RUNNER_UNAVAILABLE", true, 5);
        } catch (RestClientException | IllegalArgumentException exception) {
            throw new Failure("RUNNER_INVALID_RESPONSE", false, 5);
        }
    }

    /** Retry-After in seconds (the Runner sends whole seconds), else the default, clamped. */
    static int retryAfter(RestClientResponseException exception, int fallback, int maximum) {
        int delay = fallback;
        try {
            var headers = exception.getResponseHeaders();
            if (headers != null && headers.getFirst("Retry-After") != null) {
                delay = Integer.parseInt(headers.getFirst("Retry-After").trim());
            }
        } catch (RuntimeException ignored) { /* Default backoff also handles an HTTP-date or garbage. */ }
        return Math.clamp(delay, 1, maximum);
    }

    static final class Failure extends RuntimeException {
        final String code;
        final boolean retryable;
        final int retrySeconds;

        Failure(String code, boolean retryable, int retrySeconds) {
            super(code);
            this.code = code;
            this.retryable = retryable;
            this.retrySeconds = retrySeconds;
        }
    }
}
