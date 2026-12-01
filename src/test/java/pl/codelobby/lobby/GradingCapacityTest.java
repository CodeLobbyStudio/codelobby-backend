package pl.codelobby.lobby;

import org.junit.jupiter.api.Test;
import pl.codelobby.common.error.ApiException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GradingCapacityTest {

    @Test
    void turnsWorkersAndMeasuredGradeTimeIntoGradesPerMinuteAndQueueTime() {
        var capacity = GradingCapacity.estimate(new GradingCapacity.RunnerCapacity(6, 9.0, 40, 0.0), 57);
        assertEquals(6, capacity.workers());
        assertEquals(40.0, capacity.gradesPerMinute());
        assertTrue(capacity.measured());
        assertEquals(57, capacity.queuedGrades());
        assertEquals(1.4, capacity.queueMinutes());
    }

    @Test
    void aDefaultGradeTimeIsMarkedAsNotMeasured() {
        var capacity = GradingCapacity.estimate(new GradingCapacity.RunnerCapacity(1, 12.0, 0, 0.0), 0);
        assertFalse(capacity.measured());
        assertEquals(5.0, capacity.gradesPerMinute());
        assertEquals(0.0, capacity.queueMinutes());
    }

    @Test
    void workersBusyWithUruchomDoNotCountForGrading() {
        var capacity = GradingCapacity.estimate(new GradingCapacity.RunnerCapacity(6, 9.0, 40, 0.5), 30);
        assertEquals(3.0, capacity.gradingWorkers());
        assertEquals(20.0, capacity.gradesPerMinute());
        assertEquals(1.5, capacity.queueMinutes());
        // Grading always keeps one slot, even when „Uruchom” fills the rest.
        var busy = GradingCapacity.estimate(new GradingCapacity.RunnerCapacity(6, 12.0, 40, 1.0), 0);
        assertEquals(1.0, busy.gradingWorkers());
        assertEquals(5.0, busy.gradesPerMinute());
    }

    @Test
    void aRunnerWithoutWorkersHasNoCapacity() {
        var failure = assertThrows(ApiException.class,
                () -> GradingCapacity.estimate(new GradingCapacity.RunnerCapacity(0, 9.0, 3, 0.0), 1));
        assertEquals("RUNNER_UNAVAILABLE", failure.getCode());
    }
}
