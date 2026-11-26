
package pl.codelobby.task;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.util.ArrayList;
import java.util.List;

@Entity
@Table(
        name = "task_languages",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_task_languages_task_language",
                columnNames = {"task_id", "language"}
        )
)
public class TaskLanguage {

        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        private Long id;

        @ManyToOne(fetch = FetchType.LAZY, optional = false)
        @JoinColumn(name = "task_id", nullable = false)
        private Task task;

        @Enumerated(EnumType.STRING)
        @Column(nullable = false, length = 20)
        private ProgrammingLanguage language;

        @JdbcTypeCode(SqlTypes.JSON)
        @Column(name = "java_public_tests", columnDefinition = "jsonb")
        private JavaPublicTests javaPublicTests;

        @JdbcTypeCode(SqlTypes.JSON)
        @Column(name = "java_hidden_tests", columnDefinition = "jsonb")
        private JavaPublicTests javaHiddenTests;

        @JdbcTypeCode(SqlTypes.JSON)
        @Column(name = "java_references", columnDefinition = "jsonb")
        private List<JavaReference> javaReferences;

        @OneToMany(
                mappedBy = "taskLanguage",
                cascade = CascadeType.ALL,
                orphanRemoval = true
        )
        private List<TaskFile> files = new ArrayList<>();

        protected TaskLanguage() {
        }

        public TaskLanguage(Task task, ProgrammingLanguage language) {
                this.task = task;
                this.language = language;
        }

        public TaskFile addFile(
                String path,
                TaskFileType type,
                String content
        ) {
                TaskFile file = new TaskFile(
                        this,
                        path,
                        type,
                        content
                );

                files.add(file);

                return file;
        }

        public Long getId() {
                return id;
        }

        public Task getTask() {
                return task;
        }

        public ProgrammingLanguage getLanguage() {
                return language;
        }

        public JavaPublicTests getJavaPublicTests() {
                return javaPublicTests;
        }

        void configureJavaPublicTests(JavaPublicTests tests) {
                javaPublicTests = new JavaPublicTests(tests.mainClass(), List.copyOf(tests.testIds()), tests.method());
        }

        public JavaPublicTests getJavaHiddenTests() {
                return javaHiddenTests;
        }

        void configureJavaHiddenTests(JavaPublicTests tests) {
                javaHiddenTests = new JavaPublicTests(tests.mainClass(), List.copyOf(tests.testIds()), tests.method());
        }

        public List<TaskFile> getFiles() {
                return List.copyOf(files);
        }

        /** The speed-ranking reference solutions, in the author's order; empty when there are none. */
        public List<JavaReference> getJavaReferences() {
                return javaReferences == null ? List.of() : List.copyOf(javaReferences);
        }

        void configureJavaReferences(List<JavaReference> references) {
                javaReferences = references.isEmpty() ? null : List.copyOf(references);
        }
}
