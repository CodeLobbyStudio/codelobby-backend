package pl.codelobby.task;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import pl.codelobby.task.dto.TaskSummaryResponse;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import static org.assertj.core.api.Assertions.assertThat;

class TaskCatalogServiceIntegrationTest extends TaskIntegrationTestSupport {
    @Autowired TaskCatalogService catalog;
    private static final PageRequest BY_NUMBER = PageRequest.of(0, 10, Sort.by("catalogNumber"));

    @BeforeEach
    void seedCatalog() {
        var author = author();
        tasks.save(official(author, 42, "Binary Search"));
        tasks.save(official(author, 7, "binary tree"));
        tasks.save(official(author, 142, "Graph traversal"));
        tasks.save(custom(author, "Private binary 42"));
        tasks.save(custom(author(), "Binary Search"));
        tasks.flush();
        entityManager.clear();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "   ", "\t\n"})
    void shouldListOnlyOfficialTasksForEmptyQuery(String query) {
        Page<TaskSummaryResponse> result = catalog.search(query, BY_NUMBER);
        assertThat(result.getTotalElements()).isEqualTo(3);
        assertThat(result.getContent()).extracting(TaskSummaryResponse::catalogNumber).containsExactly(7, 42, 142);
        assertOfficial(result);
    }

    @ParameterizedTest
    @ValueSource(strings = {"42", " 42 ", "00042", "\t42\n"})
    void shouldSearchExactCatalogNumberRatherThanTitleOrNumberSubstring(String query) {
        Page<TaskSummaryResponse> result = catalog.search(query, BY_NUMBER);
        assertThat(result.getContent()).extracting(TaskSummaryResponse::catalogNumber).containsExactly(42);
        assertOfficial(result);
    }

    @ParameterizedTest
    @ValueSource(strings = {"binary", "BiNaRy", "  BINARY  ", "inary"})
    void shouldSearchTitleFragmentIgnoringCaseAndOuterWhitespace(String query) {
        Page<TaskSummaryResponse> result = catalog.search(query, BY_NUMBER);
        assertThat(result.getContent()).extracting(TaskSummaryResponse::catalogNumber).containsExactly(7, 42);
        assertOfficial(result);
    }

    @ParameterizedTest
    @ValueSource(strings = {"999", "missing title", "2147483648", "99999999999999999999999999999999999999999"})
    void shouldReturnEmptyPageForMissingQueryOrNumberOutsideIntegerRange(String query) {
        PageRequest pageable = PageRequest.of(2, 2, Sort.by("title"));
        Page<TaskSummaryResponse> result = catalog.search(query, pageable);
        assertThat(result.getContent()).isEmpty();
        assertThat(result.getTotalElements()).isZero();
        assertThat(result.getNumber()).isEqualTo(pageable.getPageNumber());
        assertThat(result.getSize()).isEqualTo(pageable.getPageSize());
    }

    @Test
    void shouldUseStableCatalogOrderRegardlessOfRequestedSort() {
        Sort sort = Sort.by(Sort.Direction.DESC, "catalogNumber");
        Page<TaskSummaryResponse> first = catalog.search(null, PageRequest.of(0, 2, sort));
        Page<TaskSummaryResponse> second = catalog.search(null, PageRequest.of(1, 2, sort));
        assertThat(first.getContent()).extracting(TaskSummaryResponse::catalogNumber).containsExactly(7, 42);
        assertThat(second.getContent()).extracting(TaskSummaryResponse::catalogNumber).containsExactly(142);
        assertThat(first.getTotalElements()).isEqualTo(3);
        assertThat(first.getTotalPages()).isEqualTo(2);
        assertThat(first.hasNext()).isTrue();
        assertThat(second.hasNext()).isFalse();
        assertThat(catalog.search(null, PageRequest.of(2, 2, sort)).getContent()).isEmpty();
        assertOfficial(first);
        assertOfficial(second);
    }

    @Test
    void shouldPaginateRankedTextSearchRegardlessOfRequestedSort() {
        Sort sort = Sort.by(Sort.Direction.DESC, "catalogNumber");
        Page<TaskSummaryResponse> first = catalog.search("binary", PageRequest.of(0, 1, sort));
        Page<TaskSummaryResponse> second = catalog.search("binary", PageRequest.of(1, 1, sort));
        assertThat(first.getContent()).extracting(TaskSummaryResponse::catalogNumber).containsExactly(7);
        assertThat(second.getContent()).extracting(TaskSummaryResponse::catalogNumber).containsExactly(42);
        assertThat(first.getTotalElements()).isEqualTo(2);
        assertThat(first.getTotalPages()).isEqualTo(2);
        assertOfficial(first);
        assertOfficial(second);
    }

    private void assertOfficial(Page<TaskSummaryResponse> result) {
        assertThat(result.getContent()).allSatisfy(summary ->
                assertThat(tasks.findById(summary.id()).orElseThrow().getType()).isEqualTo(TaskType.OFFICIAL));
    }
}
