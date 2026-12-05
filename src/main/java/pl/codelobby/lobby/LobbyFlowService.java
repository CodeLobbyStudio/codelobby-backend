package pl.codelobby.lobby;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import pl.codelobby.auth.User;
import pl.codelobby.common.error.ApiException;
import pl.codelobby.lobby.dto.LobbyDetailsResponse;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import pl.codelobby.lobby.dto.LobbyRunResponse;
import pl.codelobby.lobby.dto.LobbySubmissionReview;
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

    public LobbyFlowService(
            LobbyRepository lobbyRepository,
            LobbyMemberRepository memberRepository,
            LobbyJoinCodeNormalizer joinCodeNormalizer,
            LobbySubmissionRepository submissions,
            LobbyTaskProgressRepository progress,
            SubmissionGradeStore grades,
            SpeedRankingStore rankings,
            SpeedRankingClient rankingRunner
    ) {
        this.lobbyRepository = lobbyRepository;
        this.memberRepository = memberRepository;
        this.joinCodeNormalizer = joinCodeNormalizer;
        this.submissions = submissions;
        this.progress = progress;
        this.grades = grades;
        this.rankings = rankings;
        this.rankingRunner = rankingRunner;
    }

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

        requireStatus(lobby, LobbyStatus.WAITING, now);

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
                            lobby.effectiveStatus(now), member.getRole());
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
            lobby.finish(now);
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
        LobbyTask task = availableTask(lobby, taskId, userId, language, Instant.now());

        List<LobbyWorkspaceResponse.File> files = languageFiles(task, language).stream()
                .filter(file -> file.getType() == TaskFileType.EDITABLE || file.getType() == TaskFileType.READ_ONLY)
                .map(file -> new LobbyWorkspaceResponse.File(file.getPath(), file.getType(), file.getContent()))
                .toList();

        JavaPublicTests tests = language == ProgrammingLanguage.JAVA ? task.getJavaPublicTests() : null;
        List<LobbyWorkspaceResponse.PublicTest> publicTests = tests == null ? List.of()
                : tests.testIds().stream().map(LobbyWorkspaceResponse.PublicTest::new).toList();

        if (recordOpen && role == LobbyRole.PARTICIPANT) {
            progress.markOpened(task.getId(), userId);
        }
        return new LobbyWorkspaceResponse(taskId, task.versionId(language), task.getTitle(),
                task.getDescription(), language, files, publicTests,
                role == LobbyRole.PARTICIPANT && language == ProgrammingLanguage.JAVA && isolated(task));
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
                task.getJavaPublicTests(), request).withFrozenSuite(rankings.publicSuite(task.getId()));
    }

    @Transactional
    public LobbySubmissionSummary submit(Long lobbyId, Long taskId, Long userId, LobbyRunRequest request) {
        // Use the same lock as finish so a submission cannot race the end of the session.
        Lobby lobby = lobbyRepository.findForUpdateById(lobbyId).orElseThrow(this::notFound);
        if (memberRole(lobby, userId) != LobbyRole.PARTICIPANT) {
            throw new ApiException(HttpStatus.FORBIDDEN, "LOBBY_PARTICIPANT_REQUIRED",
                    "Only participants can submit solutions");
        }
        if (request.language() != ProgrammingLanguage.JAVA) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "RUN_LANGUAGE_UNSUPPORTED",
                    "Submissions are currently available for Java only");
        }

        Instant now = Instant.now();
        LobbyTask task = availableTask(lobby, taskId, userId, request.language(), now);
        if (!isolated(task)) throw new ApiException(HttpStatus.CONFLICT, "ISOLATED_TESTS_REQUIRED",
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
        var submission = submissions.save(new LobbySubmission(task, userId, now, request.files()));
        grades.enqueue(submission.getId(), task, submission.getFiles());
        return new LobbySubmissionSummary(submission.getId(), userId, taskId, task.getTitle(), now);
    }

    @Transactional(readOnly = true)
    public List<LobbySubmissionSummary> listSubmissions(Long lobbyId, Long userId) {
        requireReviewAccess(lobbyId, userId);
        return submissions.summarize(lobbyId);
    }

    @Transactional(readOnly = true)
    public List<LobbyRunRequest.File> submissionFiles(Long lobbyId, Long submissionId, Long userId) {
        requireReviewAccess(lobbyId, userId);
        return readSubmission(lobbyId, submissionId).getFiles();
    }

    @Transactional(readOnly = true)
    public LobbySubmissionReview submissionReview(Long lobbyId, Long submissionId, Long userId) {
        requireReviewAccess(lobbyId, userId);
        var submission = readSubmission(lobbyId, submissionId);
        return new LobbySubmissionReview(submission.getFiles(), submission.getPublicEvaluation());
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
        if (role != LobbyRole.HOST && !submission.getUserId().equals(userId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SUBMISSION_ACCESS_DENIED", "Submission belongs to another user");
        }
        return grades.find(submissionId).orElse(null);
    }

    @Transactional
    public SubmissionGrade startSubmissionGrading(Long lobbyId, Long submissionId, Long userId, boolean retry) {
        requireReviewAccess(lobbyId, userId);
        var submission = submissions.findForUpdate(submissionId, lobbyId).orElseThrow(this::submissionNotFound);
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

    private static boolean isolated(LobbyTask task) {
        return task.getJavaPublicTests()!=null && task.getJavaPublicTests().method()!=null
                && (task.getJavaHiddenTests()==null || task.getJavaHiddenTests().method()!=null);
    }

    record EvaluationRequest(LobbySubmissionReview.Evaluation existing, RunnerClient.Run run) {
    }

    private void requireReviewAccess(Long lobbyId, Long userId) {
        Lobby lobby = lobbyRepository.findById(lobbyId).orElseThrow(this::notFound);
        requireHost(lobby, userId);
        LobbyStatus status = lobby.effectiveStatus(Instant.now());
        if (status != LobbyStatus.FINISHED && status != LobbyStatus.CLOSED) {
            throw new ApiException(HttpStatus.CONFLICT, "LOBBY_NOT_FINISHED",
                    "Submissions are available to the host after the session");
        }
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
        return memberRepository.findByLobby_IdAndUser_Id(lobby.getId(), userId)
                .map(LobbyMember::getRole)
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

    private LobbyDetailsResponse toDetails(Lobby lobby, LobbyRole role, Long userId, Instant now) {
        List<LobbyMember> orderedMembers = memberRepository.findAllByLobby_Id(lobby.getId()).stream()
                .sorted(Comparator.comparing(LobbyMember::getId))
                .toList();
        List<LobbyDetailsResponse.Member> members = orderedMembers.stream()
                .map(member -> new LobbyDetailsResponse.Member(member.getUser().getId(), member.getRole()))
                .toList();

        Set<Long> submitted = role == LobbyRole.PARTICIPANT
                ? submissions.findSubmittedTaskIds(lobby.getId(), userId) : Set.of();
        List<LobbyDetailsResponse.Task> tasks = lobby.getTasks().stream()
                .map(task -> new LobbyDetailsResponse.Task(task.getTaskId(), task.getTitle(), task.getPosition(),
                        submitted.contains(task.getTaskId())))
                .toList();

        LobbyStatus status = lobby.effectiveStatus(now);
        boolean showRanking = switch (status) {
            case WAITING -> role == LobbyRole.HOST && rankingRunner.enabled()
                    && lobby.getTasks().stream().anyMatch(LobbyFlowService::isolated);
            case FINISHED -> rankings.existsForLobby(lobby.getId());
            default -> false;
        };
        return new LobbyDetailsResponse(lobby.getId(), lobby.getName(), lobby.getJoinCode(), lobby.getJoinUrl(),
                status, role, lobby.getHost().getId(), lobby.getMaxParticipants(),
                lobby.getDurationMinutes(), lobby.getStartedAt(), lobby.getEndsAt(), lobby.getAllowedLanguages(), members,
                tasks, showRanking, role == LobbyRole.HOST ? participantProgress(lobby.getId(), orderedMembers) : null);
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
                            user.getId(), emailId, byUser.getOrDefault(user.getId(), Map.of()));
                })
                .toList();
    }

    private ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "LOBBY_NOT_FOUND", "Lobby not found");
    }
}
