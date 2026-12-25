package pl.codelobby.lobby;

import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Valid;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;
import pl.codelobby.auth.TestAccounts;
import pl.codelobby.auth.User;
import pl.codelobby.auth.UserRepository;
import pl.codelobby.lobby.dto.LobbyDraftRequest;
import pl.codelobby.lobby.dto.LobbyRunRequest;
import pl.codelobby.task.ProgrammingLanguage;
import pl.codelobby.task.TaskRepository;
import pl.codelobby.task.TaskService;
import pl.codelobby.task.dto.CreateTaskRequest;
import tools.jackson.databind.json.JsonMapper;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Tasks and finished sessions put on the test accounts by whoever runs the server, so that a lecturer
 * trying CodeLobby out finds something to look at. Goes through the same services as the page does, as
 * the accounts of the reserved domain only ({@link TestAccounts}), so nobody signs in for it. Run once
 * and exit, beside the running server, which then grades and measures by itself:
 *
 * <pre>
 * java -jar codelobby-backend.jar --spring.main.web-application-type=none --app.workers.enabled=false \
 *     --app.show-lobby=/plan.json
 * </pre>
 *
 * A task or a lobby of the same name already there is left as it is.
 */
@Component
public class ShowLobby implements ApplicationRunner {

    /** What the file holds: the host's tasks and the sessions played with them. */
    public record Plan(
            @NotNull @Size(max = 50) List<@NotNull @Valid CreateTaskRequest> tasks,
            @NotNull @Size(max = 10) List<@NotNull @Valid Session> sessions) {
    }

    /** tasks: positions in the plan's list. */
    public record Session(
            @NotBlank @Size(max = 120) String name,
            @Min(5) @Max(120) int minutes,
            @NotNull @Size(min = 1, max = 5) List<@NotNull Integer> tasks,
            @NotNull @Size(min = 1, max = 100) List<@NotNull @Valid Solution> solutions) {
    }

    /** participant: 1 for uczestnik01. unfinished: left in the editor, so the end of the session hands it in. */
    public record Solution(
            @Min(1) @Max(19) int participant,
            int task,
            @NotNull @Size(max = 50) List<LobbyRunRequest.@NotNull @Valid File> files,
            boolean unfinished) {
    }

    private final UserRepository users;
    private final TaskService tasks;
    private final TaskRepository taskRepository;
    private final LobbyJoinCodeService lobbies;
    private final LobbyFlowService flow;
    private final SpeedRankingService rankings;
    private final Validator validator;
    private final JsonMapper json;
    private final ConfigurableApplicationContext context;
    private final String file;

    public ShowLobby(UserRepository users, TaskService tasks, TaskRepository taskRepository,
                     LobbyJoinCodeService lobbies, LobbyFlowService flow, SpeedRankingService rankings,
                     Validator validator, JsonMapper json, ConfigurableApplicationContext context,
                     @Value("${app.show-lobby:}") String file) {
        this.users = users;
        this.tasks = tasks;
        this.taskRepository = taskRepository;
        this.lobbies = lobbies;
        this.flow = flow;
        this.rankings = rankings;
        this.validator = validator;
        this.json = json;
        this.context = context;
        this.file = file;
    }

    @Override
    public void run(ApplicationArguments arguments) throws Exception {
        if (file.isBlank()) return;
        play(json.readValue(Files.readString(Path.of(file)), Plan.class), System.out);
        System.exit(SpringApplication.exit(context, () -> 0));
    }

    public void play(Plan plan, PrintStream out) {
        var problems = validator.validate(plan);
        if (!problems.isEmpty()) throw new ConstraintViolationException(problems);
        User host = account(TestAccounts.HOST);
        var ids = new ArrayList<Long>();
        for (var task : plan.tasks()) ids.add(task(host, task, out));
        Set<String> played = flow.listForMember(host.getId()).stream()
                .map(lobby -> lobby.name()).collect(java.util.stream.Collectors.toSet());
        for (var session : plan.sessions()) {
            if (played.contains(session.name())) out.println("Lobby już jest: " + session.name());
            else play(host, session, session.tasks().stream().map(ids::get).toList(), ids, out);
        }
    }

    private Long task(User host, CreateTaskRequest request, PrintStream out) {
        for (var task : taskRepository.findAllByAuthor_Id(host.getId())) {
            if (task.getTitle().equals(request.title())
                    && taskRepository.findByIdAndDeletedAtIsNull(task.getId()).isPresent()) {
                out.println("Zadanie już jest: " + request.title());
                return task.getId();
            }
        }
        out.println("Nowe zadanie: " + request.title());
        return tasks.createTask(host.getId(), request);
    }

    private void play(User host, Session session, List<Long> taskIds, List<Long> ids, PrintStream out) {
        int participants = session.solutions().stream().mapToInt(Solution::participant).max().orElseThrow();
        Lobby lobby = lobbies.createLobby(session.name(), host, taskIds, Set.of(ProgrammingLanguage.JAVA),
                participants + 1, session.minutes());
        long id = lobby.getId();
        var members = new ArrayList<User>();
        for (int number = 1; number <= participants; number++) {
            User member = account(TestAccounts.participant(number));
            members.add(member);
            flow.join(member, lobby.getJoinCode());
        }
        // As the host's page does: the references saved with a task are checked before the session starts.
        for (var ranking : rankings.list(id, host.getId())) {
            if (ranking.editor() == null || ranking.editor().savedReferences().isEmpty()) continue;
            var references = new java.util.HashMap<>(ranking.editor().savedReferences());
            var anchor = references.remove(ranking.slots().stream()
                    .filter(SpeedRanking.Slot::anchor).findFirst().orElseThrow().key());
            rankings.prepare(id, ranking.taskId(), host.getId(), new SpeedRanking.Preparation(
                    ranking.taskVersionId(), ProgrammingLanguage.JAVA, anchor, references));
        }
        flow.start(id, host.getId());
        for (var solution : session.solutions()) {
            long member = members.get(solution.participant() - 1).getId();
            long task = ids.get(solution.task());
            var room = flow.openWorkspace(id, task, member, ProgrammingLanguage.JAVA);
            var code = new LobbyRunRequest(room.taskVersionId(), ProgrammingLanguage.JAVA, solution.files());
            if (solution.unfinished()) flow.saveDraft(id, task, member, new LobbyDraftRequest(room.draftRevision(), code));
            else flow.submit(id, task, member, code);
        }
        flow.finish(id, host.getId());
        flow.requestEvaluation(id, host.getId());
        out.println("Nowe lobby: " + session.name() + " (" + participants + " uczestników, "
                + session.solutions().size() + " rozwiązań)");
    }

    private User account(String email) {
        return users.findByEmail(email).orElseThrow(() -> new IllegalStateException("Nie ma konta " + email));
    }
}
