package pl.codelobby.lobby;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import pl.codelobby.auth.User;
import pl.codelobby.auth.UserRepository;
import pl.codelobby.common.error.ApiException;
import pl.codelobby.lobby.dto.CreateLobbyRequest;
import pl.codelobby.lobby.dto.CreateLobbyResponse;
import pl.codelobby.lobby.dto.ExtendLobbyRequest;
import pl.codelobby.lobby.dto.JoinLobbyRequest;
import pl.codelobby.lobby.dto.LobbyDetailsResponse;
import pl.codelobby.lobby.dto.LobbyDraftRequest;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import pl.codelobby.lobby.dto.LobbyRunResponse;
import pl.codelobby.lobby.dto.LobbySubmissionReview;
import pl.codelobby.lobby.dto.LobbySubmissionGrade;
import pl.codelobby.lobby.dto.LobbySubmissionSummary;
import pl.codelobby.lobby.dto.LobbySummaryResponse;
import pl.codelobby.lobby.dto.LobbyWorkspaceResponse;
import pl.codelobby.lobby.dto.SubmissionGrade;
import pl.codelobby.task.ProgrammingLanguage;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/lobbies")
public class LobbyController {

    private final LobbyJoinCodeService lobbyJoinCodeService;
    private final UserRepository userRepository;
    private final LobbyFlowService lobbyFlowService;
    private final RunnerClient runnerClient;
    private final LobbyEvents lobbyEvents;

    public LobbyController(
            LobbyJoinCodeService lobbyJoinCodeService,
            UserRepository userRepository,
            LobbyFlowService lobbyFlowService,
            RunnerClient runnerClient,
            LobbyEvents lobbyEvents
    ) {
        this.lobbyJoinCodeService = lobbyJoinCodeService;
        this.userRepository = userRepository;
        this.lobbyFlowService = lobbyFlowService;
        this.runnerClient = runnerClient;
        this.lobbyEvents = lobbyEvents;
    }

    @PostMapping
    public ResponseEntity<CreateLobbyResponse> createLobby(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody CreateLobbyRequest request
    ) {
        User host = getAuthenticatedUser(jwt);

        Lobby lobby = lobbyJoinCodeService.createLobby(
                request.name().strip(),
                host,
                request.taskIds(),
                request.allowedLanguages(),
                request.maxParticipants(),
                request.durationMinutes()
        );

        CreateLobbyResponse response = new CreateLobbyResponse(
                lobby.getId(),
                lobby.getName(),
                lobby.getJoinCode(),
                lobby.getJoinUrl(),
                lobby.getStatus(),
                lobby.getMaxParticipants(),
                lobby.getDurationMinutes()
        );

        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @PostMapping("/join")
    public LobbyDetailsResponse joinLobby(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody JoinLobbyRequest request
    ) {
        return lobbyFlowService.join(getAuthenticatedUser(jwt), request.code());
    }

    @GetMapping
    public List<LobbySummaryResponse> listLobbies(@AuthenticationPrincipal Jwt jwt) {
        return lobbyFlowService.listForMember(getAuthenticatedUser(jwt).getId());
    }

    @GetMapping("/{lobbyId}")
    public LobbyDetailsResponse getLobby(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long lobbyId
    ) {
        return lobbyFlowService.details(lobbyId, getAuthenticatedUser(jwt).getId());
    }

    /** Only before the session starts; the members' open pages hear of it and then get 404. */
    @DeleteMapping("/{lobbyId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteLobby(@AuthenticationPrincipal Jwt jwt, @PathVariable Long lobbyId) {
        lobbyFlowService.delete(lobbyId, getUserId(jwt));
    }

    /** A participant leaves before the session starts; the host's page hears of it. */
    @DeleteMapping("/{lobbyId}/members/me")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void leaveLobby(@AuthenticationPrincipal Jwt jwt, @PathVariable Long lobbyId) {
        lobbyFlowService.leave(lobbyId, getUserId(jwt));
    }

    /**
     * Server-sent events: "retry: 3000" and the current version first, then one "lobby" event
     * (id = version) per change and a ": ping" comment every 20 seconds. Members only, like
     * GET /{lobbyId}. The event says that something changed; the client reloads what it shows.
     * When the lobby is deleted, one more event comes and the stream ends.
     */
    @GetMapping(path = "/{lobbyId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> lobbyEvents(@AuthenticationPrincipal Jwt jwt, @PathVariable Long lobbyId) {
        lobbyFlowService.requireMember(lobbyId, getUserId(jwt));
        // Reverse proxies (nginx) must pass every event on at once instead of buffering the stream.
        return ResponseEntity.ok().header("X-Accel-Buffering", "no").body(lobbyEvents.subscribe(lobbyId));
    }

    @PostMapping("/{lobbyId}/start")
    public LobbyDetailsResponse startLobby(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long lobbyId
    ) {
        return lobbyFlowService.start(lobbyId, getAuthenticatedUser(jwt).getId());
    }

    /** More time for everyone in the running session. */
    @PostMapping("/{lobbyId}/extend")
    public LobbyDetailsResponse extendLobby(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long lobbyId,
            @Valid @RequestBody ExtendLobbyRequest request
    ) {
        return lobbyFlowService.extend(lobbyId, getUserId(jwt), request.minutes());
    }

    @PostMapping("/{lobbyId}/finish")
    public LobbyDetailsResponse finishLobby(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long lobbyId
    ) {
        return lobbyFlowService.finish(lobbyId, getAuthenticatedUser(jwt).getId());
    }

    @GetMapping("/{lobbyId}/tasks/{taskId}/workspace")
    public LobbyWorkspaceResponse getWorkspace(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long lobbyId,
            @PathVariable Long taskId,
            @RequestParam(defaultValue = "JAVA") ProgrammingLanguage language
    ) {
        return lobbyFlowService.workspace(lobbyId, taskId, getAuthenticatedUser(jwt).getId(), language);
    }

    @PostMapping("/{lobbyId}/tasks/{taskId}/workspace")
    public LobbyWorkspaceResponse openWorkspace(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long lobbyId,
            @PathVariable Long taskId,
            @RequestParam(defaultValue = "JAVA") ProgrammingLanguage language
    ) {
        return lobbyFlowService.openWorkspace(lobbyId, taskId, getAuthenticatedUser(jwt).getId(), language);
    }

    @PostMapping("/{lobbyId}/tasks/{taskId}/run")
    public LobbyRunResponse run(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long lobbyId,
            @PathVariable Long taskId,
            @Valid @RequestBody LobbyRunRequest request
    ) {
        var run = lobbyFlowService.prepareRun(lobbyId, taskId, getAuthenticatedUser(jwt).getId(), request);
        return runnerClient.run(run);
    }

    @PostMapping("/{lobbyId}/tasks/{taskId}/submission")
    public ResponseEntity<LobbySubmissionSummary> submit(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long lobbyId,
            @PathVariable Long taskId,
            @Valid @RequestBody LobbyRunRequest request
    ) {
        var solution = lobbyFlowService.submit(lobbyId, taskId, getAuthenticatedUser(jwt).getId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(solution);
    }

    @GetMapping("/{lobbyId}/submissions")
    public List<LobbySubmissionSummary> listSubmissions(@AuthenticationPrincipal Jwt jwt, @PathVariable Long lobbyId) {
        return lobbyFlowService.listSubmissions(lobbyId, getAuthenticatedUser(jwt).getId());
    }

    @PutMapping("/{lobbyId}/tasks/{taskId}/draft")
    public Map<String, Long> saveDraft(@AuthenticationPrincipal Jwt jwt, @PathVariable Long lobbyId,
                                       @PathVariable Long taskId, @Valid @RequestBody LobbyDraftRequest request) {
        return Map.of("revision", lobbyFlowService.saveDraft(lobbyId, taskId, getUserId(jwt), request));
    }

    @PostMapping("/{lobbyId}/evaluate")
    public LobbyDetailsResponse requestEvaluation(@AuthenticationPrincipal Jwt jwt, @PathVariable Long lobbyId) {
        return lobbyFlowService.requestEvaluation(lobbyId, getUserId(jwt));
    }

    /** "Uruchom testy ponownie": every solution graded again and the speed ranking measured again. */
    @PostMapping("/{lobbyId}/evaluate/again")
    public LobbyDetailsResponse rerunEvaluation(@AuthenticationPrincipal Jwt jwt, @PathVariable Long lobbyId) {
        return lobbyFlowService.rerunEvaluation(lobbyId, getUserId(jwt));
    }

    @PostMapping("/{lobbyId}/results/publish")
    public LobbyDetailsResponse publishResults(@AuthenticationPrincipal Jwt jwt, @PathVariable Long lobbyId) {
        return lobbyFlowService.publishResults(lobbyId, getUserId(jwt));
    }

    @GetMapping("/{lobbyId}/submissions/{submissionId}")
    public List<LobbyRunRequest.File> submissionFiles(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long lobbyId,
            @PathVariable Long submissionId
    ) {
        return lobbyFlowService.submissionFiles(lobbyId, submissionId, getAuthenticatedUser(jwt).getId());
    }

    @GetMapping("/{lobbyId}/submissions/{submissionId}/review")
    public LobbySubmissionReview submissionReview(@AuthenticationPrincipal Jwt jwt, @PathVariable Long lobbyId,
                                                   @PathVariable Long submissionId) {
        return lobbyFlowService.submissionReview(lobbyId, submissionId, getAuthenticatedUser(jwt).getId());
    }

    @PostMapping("/{lobbyId}/submissions/{submissionId}/evaluation")
    public LobbySubmissionReview.Evaluation evaluateSubmission(@AuthenticationPrincipal Jwt jwt,
                                                                @PathVariable Long lobbyId,
                                                                @PathVariable Long submissionId) {
        Long userId = getAuthenticatedUser(jwt).getId();
        var evaluation = lobbyFlowService.prepareSubmissionEvaluation(lobbyId, submissionId, userId);
        if (evaluation.existing() != null) {
            return evaluation.existing();
        }
        var result = runnerClient.run(evaluation.run()).result();
        return lobbyFlowService.storeSubmissionEvaluation(lobbyId, submissionId, userId, result);
    }

    private User getAuthenticatedUser(Jwt jwt) {
        return userRepository.findById(getUserId(jwt)).orElseThrow(this::invalidToken);
    }

    @GetMapping("/{lobbyId}/submissions/{submissionId}/grading")
    public SubmissionGrade submissionGrade(@AuthenticationPrincipal Jwt jwt, @PathVariable Long lobbyId,
                                            @PathVariable Long submissionId) {
        return lobbyFlowService.submissionGrade(lobbyId, submissionId, getAuthenticatedUser(jwt).getId());
    }

    @GetMapping("/{lobbyId}/grades")
    public List<LobbySubmissionGrade> lobbyGrades(@AuthenticationPrincipal Jwt jwt, @PathVariable Long lobbyId) {
        return lobbyFlowService.lobbyGrades(lobbyId, getUserId(jwt));
    }

    @PostMapping("/{lobbyId}/submissions/{submissionId}/grading")
    public ResponseEntity<SubmissionGrade> startSubmissionGrading(@AuthenticationPrincipal Jwt jwt,
            @PathVariable Long lobbyId, @PathVariable Long submissionId) {
        return ResponseEntity.accepted().body(lobbyFlowService.startSubmissionGrading(
                lobbyId, submissionId, getAuthenticatedUser(jwt).getId(), false));
    }

    @PostMapping("/{lobbyId}/submissions/{submissionId}/grading/retry")
    public ResponseEntity<SubmissionGrade> retrySubmissionGrading(@AuthenticationPrincipal Jwt jwt,
            @PathVariable Long lobbyId, @PathVariable Long submissionId) {
        return ResponseEntity.accepted().body(lobbyFlowService.startSubmissionGrading(
                lobbyId, submissionId, getAuthenticatedUser(jwt).getId(), true));
    }

    private Long getUserId(Jwt jwt) {
        if (jwt == null) {
            throw invalidToken();
        }

        try {
            return Long.valueOf(jwt.getSubject());
        } catch (NumberFormatException exception) {
            throw invalidToken();
        }
    }

    private ApiException invalidToken() {
        return new ApiException(
                HttpStatus.UNAUTHORIZED,
                "INVALID_TOKEN",
                "Invalid access token"
        );
    }
}
