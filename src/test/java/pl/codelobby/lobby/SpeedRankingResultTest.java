package pl.codelobby.lobby;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpeedRankingResultTest {
    @Test
    void acceptsAnExtendedAttemptBudgetWithoutChangingTheRequiredSampleSize() {
        var entry = new SpeedRanking.Entry(1, 1, 1, 100, 1.0, 0.9, 1.1);
        assertTrue(new SpeedRanking.Result(24, 30, 1.05, List.of(entry), null).valid(Set.of(1L)));
        assertFalse(new SpeedRanking.Result(23, 30, 1.05, List.of(entry), null).valid(Set.of(1L)));
        assertFalse(new SpeedRanking.Result(24, 49, 1.05, List.of(entry), null).valid(Set.of(1L)));
    }
}
