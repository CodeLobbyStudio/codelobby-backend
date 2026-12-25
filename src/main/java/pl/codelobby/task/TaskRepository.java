package pl.codelobby.task;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** The plain methods also give deleted tasks, which old lobbies still point at. */
public interface TaskRepository extends JpaRepository<Task, Long>, JpaSpecificationExecutor<Task> {

    Page<Task> findByType(
            TaskType type,
            Pageable pageable
    );

    Page<Task> findByTypeAndCatalogNumber(
            TaskType type,
            Integer catalogNumber,
            Pageable pageable
    );

    Page<Task> findByTypeAndTitleContainingIgnoreCase(
            TaskType type,
            String title,
            Pageable pageable
    );

    List<Task> findAllByAuthor_Id(Long authorId);

    /** A task people may open; one its author deleted is as unknown as one that never was. */
    Optional<Task> findByIdAndDeletedAtIsNull(Long id);

    /** The same, to change it: two changes of one task wait for each other, so none is written over. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Task t where t.id = :id and t.deletedAt is null")
    Optional<Task> lockExisting(Long id);

    /** The titles of the author's tasks that are not deleted. */
    @Query("select t.title from Task t where t.author.id = :authorId and t.deletedAt is null")
    Set<String> findTitlesOf(Long authorId);
}
