package pl.codelobby.task;

import jakarta.persistence.*;
import org.hibernate.annotations.CreationTimestamp;
import pl.codelobby.auth.User;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Entity
@Table(name = "tasks")
public class Task {

    static final int MAX_TITLE_LENGTH = 200;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "catalog_number", unique = true)
    private Integer catalogNumber;

    @Column(nullable = false, length = MAX_TITLE_LENGTH)
    private String title;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String description;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private TaskType type;

    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private TaskDifficulty difficulty;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "author_id", nullable = false)
    private User author;

    @ManyToMany(fetch = FetchType.LAZY)
    @JoinTable(
            name = "task_tags",
            joinColumns = @JoinColumn(name = "task_id"),
            inverseJoinColumns = @JoinColumn(name = "tag_id")
    )
    private Set<Tag> tags = new HashSet<>();

    @OneToMany(
            mappedBy = "task",
            cascade = CascadeType.ALL,
            orphanRemoval = true
    )
    private List<TaskLanguage> languages = new ArrayList<>();

    @CreationTimestamp
    @Column(
            name = "created_at",
            nullable = false,
            updatable = false
    )
    private Instant createdAt;

    /**
     * When the author deleted the task; null while it is in use. The row stays only because lobbies
     * made with it point at it, so whatever reads tasks for people has to leave deleted ones out.
     */
    @Column(name = "deleted_at")
    private Instant deletedAt;

    protected Task() {
    }

    public Task(
            Integer catalogNumber,
            String title,
            String description,
            TaskType type,
            TaskDifficulty difficulty,
            User author
    ) {
        this.catalogNumber = catalogNumber;
        this.title = title;
        this.description = description;
        this.type = type;
        this.difficulty = difficulty;
        this.author = author;
    }

    public void addTag(Tag tag) {
        tags.add(tag);
    }

    /** Replaces the author-editable details; lobbies keep their own snapshots. */
    public void updateDetails(String title, String description, TaskDifficulty difficulty) {
        this.title = title;
        this.description = description;
        this.difficulty = difficulty;
    }

    /** Drops every language with its files; orphan removal deletes them on flush. */
    public void clearLanguages() {
        languages.clear();
    }

    public TaskLanguage addLanguage(
            ProgrammingLanguage language
    ) {
        TaskLanguage taskLanguage = new TaskLanguage(
                this,
                language
        );

        languages.add(taskLanguage);

        return taskLanguage;
    }

    public List<TaskLanguage> getLanguages() {
        return List.copyOf(languages);
    }

    public Long getId() {
        return id;
    }

    public Integer getCatalogNumber() {
        return catalogNumber;
    }

    public String getTitle() {
        return title;
    }

    public String getDescription() {
        return description;
    }

    public TaskType getType() {
        return type;
    }

    public TaskDifficulty getDifficulty() {
        return difficulty;
    }

    public User getAuthor() {
        return author;
    }

    public Set<Tag> getTags() {
        return Set.copyOf(tags);
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public boolean isDeleted() {
        return deletedAt != null;
    }

    void delete(Instant at) {
        deletedAt = at;
    }
}
