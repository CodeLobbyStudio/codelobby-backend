package pl.codelobby.lobby;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import pl.codelobby.auth.User;
import pl.codelobby.common.error.ApiException;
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
import pl.codelobby.task.JavaPublicTests;
import pl.codelobby.task.ProgrammingLanguage;
import pl.codelobby.task.TaskFileType;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class LobbyFlowService {

    private final LobbyRepository lobbyRepository;
    private final LobbyMemberRepository memberRepository;
    private final LobbyJoinCodeNormalizer joinCodeNormalizer;
    private final LobbySubmissionRepository submissions;
    private final LobbyTaskProgressRepository progress;
    private final SubmissionGradeStore grades;
    private final SpeedRankingStore rankings;
    private final SpeedRankingClient rankingRunner;
    private final LobbyDraftStore drafts;

    public LobbyFlowService(
            LobbyRepository lobbyRepository,
            LobbyMemberRepository memberRepository,
            LobbyJoinCodeNormalizer joinCodeNormalizer,
            LobbySubmissionRepository submissions,
            LobbyTaskProgressRepository progress,
            SubmissionGradeStore grades,
            SpeedRankingStore rankings,
            SpeedRankingClient rankingRunner,
            LobbyDraftStore drafts
    ) {
        this.lobbyRepository = lobbyRepository;
        this.memberRepository = memberRepository;
        this.joinCodeNormalizer = joinCodeNormalizer;
        this.submissions = submissions;
        this.progress = progress;
        this.grades = grades;
        this.rankings = rankings;
        this.rankingRunner = rankingRunner;
        this.drafts = drafts;
    }

    /**
     * Joining a lobby that waits or, late, one whose session is running. The end stays the same for
     * everyone, so whoever comes late has less time. The lobby's row lock puts the last free seat,
     * the start and the end of the session in order.
     */
    @Transactional
    public LobbyDetailsResponse join(User user, String rawCode) {
        String code = joinCodeNormalizer.normalize(rawCode);

        if (!code.matches("[A-Z0-9]{8}")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_JOIN_CODE",
                    "Join code must contain eight letters or digits");
        }

        Lobby lobby = lobbyRepository.findForUpdateByJoinCode(code).orElseThrow(this::notFound);
        Instant now = Instant.now();
        var existingMember = memberRepository.findByLobby_IdAndUser_Id(lobby.getId(), user.getId());

        if (existingMember.isPresent()) {
            return toDetails(lobby, existingMember.get().getRole(), user.getId(), now);
        }

        // A session past its end counts as finished, also before the deadline worker closes it.
        if (lobby.effectiveStatus(now) != LobbyStatus.ACTIVE) {
            requireStatus(lobby, LobbyStatus.WAITING, now);
        }

        if (memberRepository.countByLobby_Id(lobby.getId()) >= lobby.getMaxParticipants()) {
            throw new ApiException(HttpStatus.CONFLICT, "LOBBY_FULL", "Lobby is full");
        }

        memberRepository.save(new LobbyMember(lobby, user, LobbyRole.PARTICIPANT));
        return toDetails(lobby, LobbyRole.PARTICIPANT, user.getId(), now);
    }

    @Transactional(readOnly = true)
    public List<LobbySummaryResponse> listForMember(Long userId) {
        Instant now = Instant.now();
        return memberRepository.findAllByUser_Id(userId).stream()
                .map(member -> {
                    Lobby lobby = member.getLobby();
                    return new LobbySummaryResponse(lobby.getId(), lobby.getName(),
                            lobby.effectiveStatus(now), member.getRole(), lobby.resultsPublished());
                })
                .sorted(Comparator.comparing(LobbySummaryResponse::id).reversed())
                .toList();
    }

    @Transactional(readOnly = true)
    public LobbyDetailsResponse details(Long lobbyId, Long userId) {
        Lobby lobby = lobbyRepository.findById(lobbyId).orElseThrow(this::notFound);
        LobbyRole role = memberRole(lobby, userId);
        return toDetails(lobby, role, userId, Instant.now());
    }

    /** The same access rule as {@link #details}: members only, 404 for unknown lobbies. */
    @Transactional(readOnly = true)
    public void requireMember(Long lobbyId, Long userId) {
        Lobby lobby = lobbyRepository.findById(lobbyId).orElseThrow(this::notFound);
        memberRole(lobby, userId);
    }

    @Transactional
    public LobbyDetailsResponse start(Long lobbyId, Long userId) {
        Lobby lobby = lobbyRepository.findForUpdateById(lobbyId).orElseThrow(this::notFound);
        requireHost(lobby, userId);
        Instant now = Instant.now();
        requireStatus(lobby, LobbyStatus.WAITING, now);

        if (lobby.getTasks().isEmpty() || lobby.getAllowedLanguages().isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "LOBBY_NOT_CONFIGURED",
                    "Lobby must have tasks and allowed languages before it can start");
        }

        lobby.start(now);
        return toDetails(lobby, LobbyRole.HOST, userId, now);
    }

    /**
     * More time for everyone in the running session. The deadline worker takes the same row lock and
     * reads the end again under it: either it finds the later end and leaves the session alone, or
     * the session is already over and stays so.
     */
    @Transactional
    public LobbyDetailsResponse extend(Long lobbyId, Long userId, int minutes) {
        Lobby lobby = lobbyRepository.findForUpdateById(lobbyId).orElseThrow(this::notFound);
        requireHost(lobby, userId);
        Instant now = Instant.now();
        requireStatus(lobby, LobbyStatus.ACTIVE, now);
        if (!lobby.extend(minutes)) {
            throw new ApiException(HttpStatus.CONFLICT, "LOBBY_TIME_LIMIT",
                    "A session may last at most " + Lobby.MAX_SESSION_MINUTES + " minutes");
        }
        return toDetails(lobby, LobbyRole.HOST, userId, now);
    }

    @Transactional
    public LobbyDetailsResponse finish(Long lobbyId, Long userId) {
        Lobby lobby = lobbyRepository.findForUpdateById(lobbyId).orElseThrow(this::notFound);
        requireHost(lobby, userId);
        Instant now = Instant.now();

        if (lobby.getStatus() != LobbyStatus.FINISHED) {
            if (lobby.getStatus() != LobbyStatus.ACTIVE) {
                throw new ApiException(HttpStatus.CONFLICT, "LOBBY_NOT_ACTIVE",
                        "Only a started lobby can be finished");
            }
            closeSession(lobby, now);
        }

        return toDetails(lobby, LobbyRole.HOST, userId, now);
    }

    /** Deleting a lobby nobody has started: there is no work in it yet, so nobody's can be lost. */
    @Transactional
    public void delete(Long lobbyId, Long userId) {
        Lobby lobby = lobbyRepository.findForUpdateById(lobbyId).orElseThrow(this::notFound);
        requireHost(lobby, userId);
        requireNotStarted(lobby);
        lobbyRepository.deleteWithContents(lobbyId);
    }

    /**
     * A participant leaves before the start and frees the seat; the code lets them in again. Once the
     * session runs their openings and code belong to it, so they stay a member.
     */
    @Transactional
    public void leave(Long lobbyId, Long userId) {
        Lobby lobby = lobbyRepository.findForUpdateById(lobbyId).orElseThrow(this::notFound);
        LobbyMember member = membership(lobby, userId);
        if (member.getRole() == LobbyRole.HOST) {
            throw new ApiException(HttpStatus.CONFLICT, "LOBBY_HOST_CANNOT_LEAVE",
                    "The host can delete the lobby but not leave it");
        }
        requireNotStarted(lobby);
        memberRepository.delete(member);
    }

    @Transactional
    public void finishExpired(Long lobbyId) {
        lobbyRepository.findForUpdateById(lobbyId).ifPresent(lobby -> {
            Instant now = Instant.now();
            if (lobby.getStatus() == LobbyStatus.ACTIVE && lobby.effectiveStatus(now) == LobbyStatus.FINISHED) {
                closeSession(lobby, now);
            }
        });
    }

    private void closeSession(Lobby lobby, Instant now) {
        lobby.finish(now);
        for (LobbyTask task : lobby.getTasks()) {
            for (var draft : drafts.unsubmitted(task.getId())) {
                recordSubmission(task, draft.userId(), lobby.getEndsAt(), draft.files());
            }
        }
    }

    /**
     * "Uruchom testy" after the session: failed gradings are retried, the speed ranking may
     * start, and rankings that ended without a result are measured again.
     */
    @Transactional
    public LobbyDetailsResponse requestEvaluation(Long lobbyId, Long userId) {
        Lobby lobby = lobbyRepository.findForUpdateById(lobbyId).orElseThrow(this::notFound);
        requireHost(lobby, userId);
        Instant now = Instant.now();
        requireStatus(lobby, LobbyStatus.FINISHED, now);
        if (lobby.getStatus() == LobbyStatus.ACTIVE) {
            throw new ApiException(HttpStatus.CONFLICT, "RESULTS_PENDING", "Final submissions are being collected");
        }
        if (lobby.resultsPublished()) {
            throw new ApiException(HttpStatus.CONFLICT, "RESULTS_ALREADY_PUBLISHED", "The results have already been published");
        }
        lobby.requestEvaluation(now);
        for (Long submissionId : grades.retryableFailures(lobbyId)) {
            if (submissions.findForUpdate(submissionId, lobbyId).isPresent()) {
                grades.retry(submissionId);
            }
        }
        rankings.resetUnavailable(lobbyId);
        return toDetails(lobby, LobbyRole.HOST, userId, now);
    }

    /**
     * "Uruchom testy ponownie": every solution of the lobby is graded again on the tests frozen at
     * its submission, and the speed rankings are measured again once the grades are in. Only after
     * the tests were started, when nothing is still running, and before the results are published.
     */
    @Transactional
    public LobbyDetailsResponse rerunEvaluation(Long lobbyId, Long userId) {
        Lobby lobby = lobbyRepository.findForUpdateById(lobbyId).orElseThrow(this::notFound);
        requireHost(lobby, userId);
        Instant now = Instant.now();
        requireStatus(lobby, LobbyStatus.FINISHED, now);
        if (lobby.getStatus() == LobbyStatus.ACTIVE) {
            throw new ApiException(HttpStatus.CONFLICT, "RESULTS_PENDING", "Final submissions are being collected");
        }
        if (lobby.resultsPublished()) {
            throw new ApiException(HttpStatus.CONFLICT, "RESULTS_ALREADY_PUBLISHED", "The results have already been published");
        }
        if (!lobby.evaluationRequested()) {
            throw new ApiException(HttpStatus.CONFLICT, "EVALUATION_NOT_REQUESTED", "The tests have not been started yet");
        }
        if (grades.hasPending(lobbyId) || rankingPending(lobby)) {
            throw new ApiException(HttpStatus.CONFLICT, "RESULTS_PENDING", "Tests or speed ranking are still running");
        }
        for (Long submissionId : grades.gradedOnce(lobbyId)) {
            if (submissions.findForUpdate(submissionId, lobbyId).isPresent()) {
                grades.retry(submissionId);
            }
        }
        rankings.resetAll(lobbyId);
        return toDetails(lobby, LobbyRole.HOST, userId, now);
    }

    private boolean rankingPending(Lobby lobby) {
        return lobby.getTasks().stream().map(task -> rankings.status(task.getId()))
                .flatMap(java.util.Optional::stream).anyMatch(state -> state.result() == null && !state.blockedGrades());
    }

    @Transactional
    public LobbyDetailsResponse publishResults(Long lobbyId, Long userId) {
        Lobby lobby = lobbyRepository.findForUpdateById(lobbyId).orElseThrow(this::notFound);
        requireHost(lobby, userId);
        Instant now = Instant.now();
        requireStatus(lobby, LobbyStatus.FINISHED, now);
        if (lobby.getStatus() == LobbyStatus.ACTIVE) {
            throw new ApiException(HttpStatus.CONFLICT, "RESULTS_PENDING", "Final submissions are being collected");
        }
        if (!lobby.resultsPublished()) {
            if (grades.hasPending(lobbyId) || rankingPending(lobby)) {
                throw new ApiException(HttpStatus.CONFLICT, "RESULTS_PENDING", "Tests or speed ranking are still running");
            }
            lobby.publishResults(now);
        }
        return toDetails(lobby, LobbyRole.HOST, userId, now);
    }

    @Transactional(readOnly = true)
    public LobbyWorkspaceResponse workspace(Long lobbyId, Long taskId, Long userId,
                                             ProgrammingLanguage language) {
        return workspace(lobbyId, taskId, userId, language, false);
    }

    @Transactional
    public LobbyWorkspaceResponse openWorkspace(Long lobbyId, Long taskId, Long userId,
                                                 ProgrammingLanguage language) {
        return workspace(lobbyId, taskId, userId, language, true);
    }

    private LobbyWorkspaceResponse workspace(Long lobbyId, Long taskId, Long userId,
                                             ProgrammingLanguage language, boolean recordOpen) {
        var lobbyLookup = recordOpen ? lobbyRepository.findForUpdateById(lobbyId) : lobbyRepository.findById(lobbyId);
        Lobby lobby = lobbyLookup.orElseThrow(this::notFound);
        LobbyRole role = memberRole(lobby, userId);
        Instant now = Instant.now();
        LobbyTask task = availableTask(lobby, taskId, userId, language, now);
        boolean canSubmit = role == LobbyRole.PARTICIPANT && language == ProgrammingLanguage.JAVA
                && RunnerSubmission.hasIsolatedTests(task);

        List<LobbyWorkspaceResponse.File> files = languageFiles(task, language).stream()
                .filter(file -> file.getType() == TaskFileType.EDITABLE || file.getType() == TaskFileType.READ_ONLY)
                .map(file -> new LobbyWorkspaceResponse.File(file.getPath(), file.getType(), file.getContent()))
                .toList();

        JavaPublicTests tests = language == ProgrammingLanguage.JAVA ? task.getJavaPublicTests() : null;
        List<LobbyWorkspaceResponse.PublicTest> publicTests = tests == null ? List.of()
                : tests.testIds().stream().map(LobbyWorkspaceResponse.PublicTest::new).toList();

        if (recordOpen && role == LobbyRole.PARTICIPANT) {
            progress.markOpened(task.getId(), userId);
            if (canSubmit) {
                drafts.open(task.getId(), userId, files.stream().filter(file -> file.type() == TaskFileType.EDITABLE)
                        .map(file -> new LobbyRunRequest.File(file.path(), file.content())).toList());
            }
        }
        var draft = canSubmit ? drafts.find(task.getId(), userId).orElse(null) : null;
        if (draft != null) {
            Map<String, String> saved = draft.files().stream().collect(Collectors.toMap(
                    LobbyRunRequest.File::path, LobbyRunRequest.File::content));
            files = files.stream().map(file -> new LobbyWorkspaceResponse.File(
                    file.path(), file.type(), saved.getOrDefault(file.path(), file.content()))).toList();
        }
        return new LobbyWorkspaceResponse(taskId, task.versionId(language), task.getTitle(),
                task.getDescription(), language, files, publicTests, tests != null, canSubmit,
                draft == null ? 0 : draft.revision(), lobby.getEndsAt(), now, rankings.limits(task.getId()).cpuTimeMs());
    }

    @Transactional
    public long saveDraft(Long lobbyId, Long taskId, Long userId, LobbyDraftRequest request) {
        Lobby lobby = lobbyRepository.findForUpdateById(lobbyId).orElseThrow(this::notFound);
        var solution = request.solution();
        LobbyTask task = submissionTask(lobby, taskId, userId, solution, Instant.now());
        if (!drafts.save(task.getId(), userId, request.revision(), solution.files())) {
            throw new ApiException(HttpStatus.CONFLICT, "DRAFT_VERSION_MISMATCH", "Reopen the workspace to sync the saved code");
        }
        return request.revision() + 1;
    }

    @Transactional(readOnly = true)
    public RunnerClient.Run prepareRun(Long lobbyId, Long taskId, Long userId, LobbyRunRequest request) {
        Lobby lobby = lobbyRepository.findById(lobbyId).orElseThrow(this::notFound);
        memberRole(lobby, userId);
        LobbyTask task = availableTask(lobby, taskId, userId, request.language(), Instant.now());
        return publicRun(task, request);
    }

    private RunnerClient.Run publicRun(LobbyTask task, LobbyRunRequest request) {
        List<RunnerClient.SourceFile> officialFiles = languageFiles(task, request.language()).stream()
                .filter(file -> file.getType() != TaskFileType.HIDDEN_TEST)
                .map(file -> new RunnerClient.SourceFile(file.getPath(), file.getType(), file.getContent()))
                .toList();

        return RunnerClient.Run.prepare(task.versionId(request.language()), officialFiles,
                task.getJavaPublicTests(), request).withFrozenSuite(rankings.publicSuite(task.getId()))
                .withLimits(rankings.limits(task.getId()));
    }

    @Transactional
    public LobbySubmissionSummary submit(Long lobbyId, Long taskId, Long userId, LobbyRunRequest request) {
        // Use the same lock as finish so a submission cannot race the end of the session.
        Lobby lobby = lobbyRepository.findForUpdateById(lobbyId).orElseThrow(this::notFound);
        Instant now = Instant.now();
        LobbyTask task = submissionTask(lobby, taskId, userId, request, now);
        Long submissionId = recordSubmission(task, userId, now, request.files());
        return new LobbySubmissionSummary(submissionId, userId, taskId, task.getTitle(), now);
    }

    private LobbyTask submissionTask(Lobby lobby, Long taskId, Long userId, LobbyRunRequest request, Instant now) {
        if (memberRole(lobby, userId) != LobbyRole.PARTICIPANT) {
            throw new ApiException(HttpStatus.FORBIDDEN, "LOBBY_PARTICIPANT_REQUIRED",
                    "Only participants can submit solutions");
        }
        if (request.language() != ProgrammingLanguage.JAVA) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "RUN_LANGUAGE_UNSUPPORTED",
                    "Submissions are currently available for Java only");
        }

        LobbyTask task = availableTask(lobby, taskId, userId, request.language(), now);
        if (!RunnerSubmission.hasIsolatedTests(task)) throw new ApiException(HttpStatus.CONFLICT, "ISOLATED_TESTS_REQUIRED",
                "Migrate this task to isolated tests and create a new lobby before submitting.");
        if (!task.versionId(request.language()).equals(request.taskVersionId())) {
            throw new ApiException(HttpStatus.CONFLICT, "TASK_VERSION_MISMATCH",
                    "Reload the workspace before submitting");
        }

        Set<String> editablePaths = languageFiles(task, request.language()).stream()
                .filter(file -> file.getType() == TaskFileType.EDITABLE)
                .map(LobbyTaskFile::getPath)
                .collect(Collectors.toSet());
        WorkspaceEdits.validate(editablePaths, request.files(), true);
        WorkspaceEdits.validateEffectiveSize(languageFiles(task, request.language()).stream()
                .map(file -> new RunnerClient.SourceFile(file.getPath(), file.getType(), file.getContent())).toList(),
                request.files());
        return task;
    }

    private Long recordSubmission(LobbyTask task, Long userId, Instant now, List<LobbyRunRequest.File> files) {
        var submission = submissions.save(new LobbySubmission(task, userId, now, files));
        grades.enqueue(submission.getId(), task, submission.getFiles());
        drafts.remove(task.getId(), userId);
        return submission.getId();
    }

    @Transactional(readOnly = true)
    public List<LobbySubmissionSummary> listSubmissions(Long lobbyId, Long userId) {
        return requireAfterSession(lobbyId, userId) == LobbyRole.HOST
                ? submissions.summarize(lobbyId) : submissions.summarizeOwn(lobbyId, userId);
    }

    @Transactional(readOnly = true)
    public List<LobbyRunRequest.File> submissionFiles(Long lobbyId, Long submissionId, Long userId) {
        requireReviewAccess(lobbyId, userId);
        return readSubmission(lobbyId, submissionId).getFiles();
    }

    @Transactional(readOnly = true)
    public LobbySubmissionReview submissionReview(Long lobbyId, Long submissionId, Long userId) {
        LobbyRole role = requireAfterSession(lobbyId, userId);
        var submission = readSubmission(lobbyId, submissionId);
        requireOwn(submission, role, userId);
        var task = submission.getLobbyTask();
        // The same files the participant's workspace shows: tests stay on the server.
        var taskFiles = languageFiles(task, ProgrammingLanguage.JAVA).stream()
                .filter(file -> file.getType() == TaskFileType.EDITABLE || file.getType() == TaskFileType.READ_ONLY)
                .map(file -> new LobbyWorkspaceResponse.File(file.getPath(), file.getType(), file.getContent()))
                .toList();
        JavaPublicTests tests = task.getJavaPublicTests();
        return new LobbySubmissionReview(submission.getFiles(), submission.getPublicEvaluation(), tests != null,
                task.getTitle(), task.getDescription(), taskFiles, tests == null ? List.of() : tests.testIds());
    }

    @Transactional(readOnly = true)
    public EvaluationRequest prepareSubmissionEvaluation(Long lobbyId, Long submissionId, Long userId) {
        requireReviewAccess(lobbyId, userId);
        var submission = readSubmission(lobbyId, submissionId);
        if (submission.getPublicEvaluation() != null) {
            return new EvaluationRequest(submission.getPublicEvaluation(), null);
        }
        var task = submission.getLobbyTask();
        var language = ProgrammingLanguage.JAVA;
        var request = new LobbyRunRequest(task.versionId(language), language, submission.getFiles());
        return new EvaluationRequest(null, publicRun(task, request));
    }

    @Transactional
    public LobbySubmissionReview.Evaluation storeSubmissionEvaluation(Long lobbyId, Long submissionId,
                                                                       Long userId, LobbyRunResponse.Result result) {
        requireReviewAccess(lobbyId, userId);
        var submission = submissions.findForUpdate(submissionId, lobbyId).orElseThrow(this::submissionNotFound);
        if (submission.getPublicEvaluation() == null) {
            submission.savePublicEvaluation(new LobbySubmissionReview.Evaluation(result.status(),
                    result.passedTests(), result.totalTests(), result.sandboxCpuTimeMs()));
        }
        return submission.getPublicEvaluation();
    }

    private LobbySubmission readSubmission(Long lobbyId, Long submissionId) {
        return submissions.findByIdAndLobbyTask_Lobby_Id(submissionId, lobbyId).orElseThrow(this::submissionNotFound);
    }

    @Transactional(readOnly = true)
    public SubmissionGrade submissionGrade(Long lobbyId, Long submissionId, Long userId) {
        Lobby lobby = lobbyRepository.findById(lobbyId).orElseThrow(this::notFound);
        LobbyRole role = memberRole(lobby, userId);
        var submission = readSubmission(lobbyId, submissionId);
        requireOwn(submission, role, userId);
        if (role == LobbyRole.PARTICIPANT && !lobby.resultsPublished()) {
            throw new ApiException(HttpStatus.CONFLICT, "RESULTS_NOT_PUBLISHED", "The host has not published the results");
        }
        var grade = grades.find(submissionId).orElse(null);
        return grade == null || role == LobbyRole.HOST ? grade : grade.withoutHiddenTests();
    }

    /** The host's overview: every submission's grade in one request instead of one per submission. */
    @Transactional(readOnly = true)
    public List<LobbySubmissionGrade> lobbyGrades(Long lobbyId, Long userId) {
        requireReviewAccess(lobbyId, userId);
        return grades.forLobby(lobbyId).stream()
                .map(item -> new LobbySubmissionGrade(item.submissionId(),
                        item.grade() == null ? null : item.grade().withoutTests()))
                .toList();
    }

    @Transactional
    public SubmissionGrade startSubmissionGrading(Long lobbyId, Long submissionId, Long userId, boolean retry) {
        Lobby lobby = lobbyRepository.findForUpdateById(lobbyId).orElseThrow(this::notFound);
        requireReviewAccess(lobbyId, userId);
        var submission = submissions.findForUpdate(submissionId, lobbyId).orElseThrow(this::submissionNotFound);
        if (lobby.resultsPublished()) {
            throw new ApiException(HttpStatus.CONFLICT, "RESULTS_ALREADY_PUBLISHED", "The results have already been published");
        }
        grades.enqueue(submissionId, submission.getLobbyTask(), submission.getFiles());
        var grade = grades.find(submissionId).orElseThrow();
        if (retry && grade.state() == SubmissionGrade.State.FAILED && grade.error().retryable()) {
            grades.retry(submissionId);
        }
        return grades.find(submissionId).orElseThrow();
    }

    private ApiException submissionNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "SUBMISSION_NOT_FOUND", "Submission not found in this lobby");
    }

    record EvaluationRequest(LobbySubmissionReview.Evaluation existing, RunnerClient.Run run) {
    }

    private void requireReviewAccess(Long lobbyId, Long userId) {
        requireHost(lobbyRepository.findById(lobbyId).orElseThrow(this::notFound), userId);
        requireAfterSession(lobbyId, userId);
    }

    /** A solution is for the host and for its author. */
    private static void requireOwn(LobbySubmission submission, LobbyRole role, Long userId) {
        if (role != LobbyRole.HOST && !submission.getUserId().equals(userId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SUBMISSION_ACCESS_DENIED", "Submission belongs to another user");
        }
    }

    /** Solutions can be looked at once the session has ended; says as whom. */
    private LobbyRole requireAfterSession(Long lobbyId, Long userId) {
        Lobby lobby = lobbyRepository.findById(lobbyId).orElseThrow(this::notFound);
        LobbyRole role = memberRole(lobby, userId);
        LobbyStatus status = lobby.effectiveStatus(Instant.now());
        if (status != LobbyStatus.FINISHED && status != LobbyStatus.CLOSED) {
            throw new ApiException(HttpStatus.CONFLICT, "LOBBY_NOT_FINISHED",
                    "Submissions are available after the session");
        }
        return role;
    }

    private LobbyTask availableTask(Lobby lobby, Long taskId, Long userId, ProgrammingLanguage language, Instant now) {
        requireStatus(lobby, LobbyStatus.ACTIVE, now);

        if (!lobby.getAllowedLanguages().contains(language)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "LANGUAGE_NOT_ALLOWED", "Language is not allowed in this lobby");
        }

        LobbyTask task = lobby.getTasks().stream().filter(item -> taskId.equals(item.getTaskId())).findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "LOBBY_TASK_NOT_FOUND",
                        "Task was not found in this lobby"));
        if (submissions.existsByLobbyTaskAndUserId(task, userId)) {
            throw new ApiException(HttpStatus.CONFLICT, "TASK_ALREADY_SUBMITTED",
                    "The solution has already been submitted");
        }
        return task;
    }

    private List<LobbyTaskFile> languageFiles(LobbyTask task, ProgrammingLanguage language) {
        return task.getFiles().stream()
                .filter(file -> file.getLanguage() == language)
                .sorted(Comparator.comparing(LobbyTaskFile::getPath))
                .toList();
    }

    private LobbyRole memberRole(Lobby lobby, Long userId) {
        return membership(lobby, userId).getRole();
    }

    private LobbyMember membership(Lobby lobby, Long userId) {
        return memberRepository.findByLobby_IdAndUser_Id(lobby.getId(), userId)
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "LOBBY_ACCESS_DENIED",
                        "Only lobby members can access this lobby"));
    }

    private void requireHost(Lobby lobby, Long userId) {
        if (memberRole(lobby, userId) != LobbyRole.HOST) {
            throw new ApiException(HttpStatus.FORBIDDEN, "LOBBY_HOST_REQUIRED",
                    "Only the lobby host can manage the session");
        }
    }

    private void requireStatus(Lobby lobby, LobbyStatus required, Instant now) {
        if (lobby.effectiveStatus(now) != required) {
            throw new ApiException(HttpStatus.CONFLICT, "LOBBY_NOT_" + required.name(),
                    "Lobby must be " + required.name().toLowerCase(java.util.Locale.ROOT));
        }
    }

    private void requireNotStarted(Lobby lobby) {
        if (lobby.getStatus() != LobbyStatus.WAITING) {
            throw new ApiException(HttpStatus.CONFLICT, "LOBBY_ALREADY_STARTED",
                    "Only possible before the session starts");
        }
    }

    private LobbyDetailsResponse toDetails(Lobby lobby, LobbyRole role, Long userId, Instant now) {
        List<LobbyMember> orderedMembers = memberRepository.findAllByLobby_Id(lobby.getId()).stream()
                .sorted(Comparator.comparing(LobbyMember::getId))
                .toList();
        List<LobbyDetailsResponse.Member> members = orderedMembers.stream()
                .filter(member -> role == LobbyRole.HOST || member.getUser().getId().equals(userId))
                .map(member -> new LobbyDetailsResponse.Member(
                        member.getUser().getId(), member.getRole(), member.getUser().getDisplayName()))
                .toList();

        Map<Long, Long> ownSubmissions = role == LobbyRole.PARTICIPANT
                ? submissions.findOwnSubmissions(lobby.getId(), userId).stream()
                .collect(java.util.stream.Collectors.toMap(
                        LobbySubmissionRepository.OwnSubmission::getTaskId,
                        LobbySubmissionRepository.OwnSubmission::getSubmissionId))
                : Map.of();
        List<LobbyDetailsResponse.Task> tasks = lobby.getTasks().stream()
                .map(task -> {
                    Long submissionId = ownSubmissions.get(task.getTaskId());
                    return new LobbyDetailsResponse.Task(task.getTaskId(), task.getTitle(),
                            task.getPosition(), submissionId != null, submissionId);
                })
                .toList();

        LobbyStatus status = lobby.effectiveStatus(now);
        boolean showRanking = switch (status) {
            case WAITING -> role == LobbyRole.HOST && rankingRunner.enabled()
                    && lobby.getTasks().stream().anyMatch(RunnerSubmission::hasIsolatedTests);
            case FINISHED -> (role == LobbyRole.HOST || lobby.resultsPublished()) && rankings.existsForLobby(lobby.getId());
            default -> false;
        };
        return new LobbyDetailsResponse(lobby.getId(), lobby.getName(), lobby.getJoinCode(), lobby.getJoinUrl(),
                status, role, lobby.getHost().getId(), lobby.getMaxParticipants(),
                lobby.getDurationMinutes(), lobby.getStartedAt(), lobby.getEndsAt(), lobby.getAllowedLanguages(),
                orderedMembers.size(), members, tasks, showRanking, lobby.resultsPublished(),
                lobby.evaluationRequested(),
                role == LobbyRole.HOST ? participantProgress(lobby.getId(), orderedMembers) : null,
                lobby.getVersion());
    }

    private List<LobbyDetailsResponse.ParticipantProgress> participantProgress(Long lobbyId, List<LobbyMember> members) {
        var byUser = progress.findForLobby(lobbyId);
        return members.stream()
                .filter(member -> member.getRole() == LobbyRole.PARTICIPANT)
                .map(member -> {
                    User user = member.getUser();
                    String email = user.getEmail();
                    String emailId = email.substring(0, email.lastIndexOf('@'));
                    return new LobbyDetailsResponse.ParticipantProgress(
                            user.getId(), emailId, user.getStudentNumber(),
                            byUser.getOrDefault(user.getId(), Map.of()));
                })
                .toList();
    }

    private ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "LOBBY_NOT_FOUND", "Lobby not found");
    }
}
