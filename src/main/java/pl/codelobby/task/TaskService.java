package pl.codelobby.task;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import pl.codelobby.auth.User;
import pl.codelobby.auth.UserRepository;
import pl.codelobby.common.error.ApiException;
import pl.codelobby.task.dto.*;
import pl.codelobby.task.validation.TaskFileValidator;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class TaskService {

    private final TaskRepository taskRepository;
    private final UserRepository userRepository;
    private final TaskFileValidator taskFileValidator;

    public TaskService(TaskRepository taskRepository, UserRepository userRepository, TaskFileValidator taskFileValidator) {
        this.taskRepository = taskRepository;
        this.userRepository = userRepository;
        this.taskFileValidator = taskFileValidator;
    }

    @Transactional
    public Long createTask(Long authorId, CreateTaskRequest request) {

        User author = getAuthor(authorId);

        Task task = buildTask(request, author);

        validateLanguages(task);

        Task savedTask = taskRepository.save(task);

        return savedTask.getId();
    }

    /**
     * Replaces the title, description and every language of the author's task.
     * Existing lobbies are unaffected: they keep snapshots taken when they were created.
     * Any validation failure rolls the whole replacement back.
     */
    @Transactional
    public void updateTask(Long taskId, Long userId, CreateTaskRequest request) {
        Task task = ownedBy(userId, taskRepository.lockExisting(taskId));

        task.updateDetails(request.title(), request.description(), request.difficulty());
        task.clearLanguages();
        // Delete the old rows first so new languages and paths do not collide with them.
        taskRepository.flush();
        addLanguages(task, request);

        validateLanguages(task);
    }

    /**
     * A copy of the author's task, with everything in it, to change without touching the original. A
     * copy of an official task is the author's own. The original is locked, so of two copies asked
     * for at once the second sees the first one's title.
     */
    @Transactional
    public Long duplicateTask(Long taskId, Long userId) {
        Task original = ownedBy(userId, taskRepository.lockExisting(taskId));

        Task copy = new Task(
                null,
                copyTitle(original.getTitle(), taskRepository.findTitlesOf(userId)),
                original.getDescription(),
                TaskType.CUSTOM,
                original.getDifficulty(),
                original.getAuthor()
        );
        original.getTags().forEach(copy::addTag);
        for (TaskLanguage language : original.getLanguages()) {
            TaskLanguage copied = copy.addLanguage(language.getLanguage());
            for (TaskFile file : language.getFiles()) {
                copied.addFile(file.getPath(), file.getType(), file.getContent());
            }
            if (language.getJavaPublicTests() != null) copied.configureJavaPublicTests(language.getJavaPublicTests());
            if (language.getJavaHiddenTests() != null) copied.configureJavaHiddenTests(language.getJavaHiddenTests());
            copied.configureJavaReferences(language.getJavaReferences());
        }

        return taskRepository.save(copy).getId();
    }

    /** "Title (kopia)", then "Title (kopia 2)" and so on; a long title is cut to leave room for it. */
    static String copyTitle(String title, Set<String> taken) {
        for (int number = 1; ; number++) {
            String suffix = number == 1 ? " (kopia)" : " (kopia " + number + ")";
            int end = Math.min(title.length(), Task.MAX_TITLE_LENGTH - suffix.length());
            // Never between the two halves of one character (an emoji).
            if (end < title.length() && Character.isHighSurrogate(title.charAt(end - 1))) end--;
            String candidate = title.substring(0, end).stripTrailing() + suffix;
            if (!taken.contains(candidate)) return candidate;
        }
    }

    /**
     * The author deletes the task: from now on it is nowhere to be found, as if it never was. Lobbies
     * made with it keep their snapshots, which is why the row itself stays.
     */
    @Transactional
    public void deleteTask(Long taskId, Long userId) {
        ownedBy(userId, taskRepository.lockExisting(taskId)).delete(Instant.now());
    }

    @Transactional(readOnly = true)
    public TaskEditResponse getTaskForEdit(Long taskId, Long userId) {
        Task task = ownedBy(userId, taskRepository.findByIdAndDeletedAtIsNull(taskId));

        return new TaskEditResponse(
                task.getId(),
                task.getTitle(),
                task.getDescription(),
                task.getDifficulty(),
                task.getLanguages().stream()
                        .map(this::toLanguageResponse)
                        .toList()
        );
    }

    public User getAuthor(Long authorId) {
        return userRepository.findById(authorId)
                .orElseThrow(() -> new ApiException(
                        HttpStatus.UNAUTHORIZED,
                        "INVALID_TOKEN",
                        "Invalid access token"
                ));
    }

    /** What was found, for its author only: 404 when there is no such task, 403 for anyone else. */
    private Task ownedBy(Long userId, Optional<Task> found) {
        User currentUser = getAuthor(userId);

        Task task = found
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND,
                        "TASK_NOT_FOUND",
                        "Task not found"
                ));

        if (!task.getAuthor().getId().equals(currentUser.getId())) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "TASK_ACCESS_DENIED",
                    "Only the task author can access this task for editing"
            );
        }

        return task;
    }

    private void validateLanguages(Task task) {
        try {
            taskFileValidator.validateTaskLanguages(task.getLanguages());
        } catch (IllegalArgumentException exception) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_TASK_FILES",
                    exception.getMessage()
            );
        }
    }

    private Task buildTask(CreateTaskRequest request, User author) {

        Task task = new Task(
                null,
                request.title(),
                request.description(),
                TaskType.CUSTOM,
                request.difficulty(),
                author
        );

        addLanguages(task, request);

        return task;
    }

    private void addLanguages(Task task, CreateTaskRequest request) {
        for (TaskLanguageRequest languageRequest : request.languages()) {

            TaskLanguage taskLanguage = task.addLanguage(
                    languageRequest.language()
            );

            for (TaskFileRequest fileRequest : languageRequest.files()) {

                taskLanguage.addFile(
                        fileRequest.path(),
                        fileRequest.type(),
                        fileRequest.content()
                );
            }
            if (languageRequest.javaPublicTests() != null) {
                configurePublicTests(taskLanguage, languageRequest.javaPublicTests());
            }
            if (languageRequest.javaHiddenTests() != null) {
                configureHiddenTests(taskLanguage, languageRequest.javaHiddenTests());
            }
            if (languageRequest.javaReferences() != null && !languageRequest.javaReferences().isEmpty()) {
                configureReferences(taskLanguage, languageRequest.javaReferences());
            }
        }
    }

    /**
     * Reference solutions replace the participant's editable files only, at most five of them,
     * each with a label, and exactly one is the anchor the ranking measures every time against.
     */
    private void configureReferences(TaskLanguage language, List<JavaReference> references) {
        Set<String> editable = language.getFiles().stream()
                .filter(file -> file.getType() == TaskFileType.EDITABLE)
                .map(TaskFile::getPath)
                .collect(Collectors.toSet());
        boolean valid = language.getLanguage() == ProgrammingLanguage.JAVA
                && !editable.isEmpty()
                && references.size() <= JavaReference.MAX_PER_TASK
                && references.stream().filter(JavaReference::anchor).count() == 1;
        for (JavaReference reference : references) {
            var paths = reference.files().stream().map(JavaReference.File::path).toList();
            valid &= !reference.label().isBlank() && !paths.isEmpty()
                    && editable.containsAll(paths) && new HashSet<>(paths).size() == paths.size();
        }
        if (!valid) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_JAVA_REFERENCES",
                    "Java references need one anchor, at most five labels and only editable files");
        }
        language.configureJavaReferences(references.stream()
                .map(reference -> new JavaReference(reference.label().strip(), reference.anchor(),
                        List.copyOf(reference.files())))
                .toList());
    }

    private void configurePublicTests(TaskLanguage language, JavaPublicTests tests) {
        boolean hasPublicSource = language.getFiles().stream()
                .anyMatch(file -> file.getType() == TaskFileType.VISIBLE_TEST);
        boolean javaSources = language.getFiles().stream()
                .filter(file -> file.getType() != TaskFileType.HIDDEN_TEST)
                .allMatch(file -> file.getPath().endsWith(".java"));

        if (language.getLanguage() != ProgrammingLanguage.JAVA || !hasPublicSource || !javaSources
                || new HashSet<>(tests.testIds()).size() != tests.testIds().size()) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_JAVA_PUBLIC_TESTS",
                    "Java Run needs Java source files, a public test file, and unique case IDs"
            );
        }

        language.configureJavaPublicTests(tests);
    }

    private TaskLanguageResponse toLanguageResponse(TaskLanguage taskLanguage) {
        return new TaskLanguageResponse(
                taskLanguage.getLanguage(),
                taskLanguage.getFiles().stream()
                        .map(this::toFileResponse)
                        .toList(),
                taskLanguage.getJavaPublicTests(),
                taskLanguage.getJavaHiddenTests(),
                taskLanguage.getJavaReferences()
        );
    }

    private void configureHiddenTests(TaskLanguage language, JavaPublicTests tests) {
        var publicTests = language.getJavaPublicTests();
        var allIds = new HashSet<String>(tests.testIds());
        boolean unique = allIds.size() == tests.testIds().size();
        if (publicTests != null) {
            unique &= publicTests.testIds().stream().allMatch(allIds::add);
        }
        boolean hasHiddenSource = language.getFiles().stream()
                .anyMatch(file -> file.getType() == TaskFileType.HIDDEN_TEST);
        boolean javaSources = language.getFiles().stream().allMatch(file -> file.getPath().endsWith(".java"));
        boolean missingPublicManifest = publicTests == null && language.getFiles().stream()
                .anyMatch(file -> file.getType() == TaskFileType.VISIBLE_TEST);
        if (language.getLanguage() != ProgrammingLanguage.JAVA
                || missingPublicManifest || (publicTests == null && tests.method() == null)
                || !hasHiddenSource || !javaSources || !unique || allIds.size() > 200) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_JAVA_HIDDEN_TESTS",
                    "Java Submit needs hidden test sources and at most 200 unique case IDs");
        }
        language.configureJavaHiddenTests(tests);
    }

    private TaskFileResponse toFileResponse(TaskFile taskFile) {
        return new TaskFileResponse(
                taskFile.getPath(),
                taskFile.getType(),
                taskFile.getContent()
        );
    }
}
