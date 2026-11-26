package pl.codelobby.lobby;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpeedRankingResultTest {
    @Test
    void acceptsAdaptiveStoppingAndAnExtendedAttemptBudget() {
        var entry = new SpeedRanking.Entry(1, 1, 1, 100, 1.0, 0.9, 1.1);
        assertTrue(new SpeedRanking.Result(24, 30, 1.05, List.of(entry), null).valid(Set.of(1L)));
        // The Runner may stop at an interim look (8, 12 or 16 rounds).
        assertTrue(new SpeedRanking.Result(8, 0, 1.05, List.of(entry), null).valid(Set.of(1L)));
        assertFalse(new SpeedRanking.Result(0, 0, 1.05, List.of(entry), null).valid(Set.of(1L)));
        assertFalse(new SpeedRanking.Result(25, 30, 1.05, List.of(entry), null).valid(Set.of(1L)));
        assertFalse(new SpeedRanking.Result(24, 49, 1.05, List.of(entry), null).valid(Set.of(1L)));
    }

    @Test
    void acceptsOnlyKnownRelationsAndAnEquivalentAnchor() {
        var faster = new SpeedRanking.Entry(1, 1, 1, 100, 0.8, 0.7, 0.9, "FASTER");
        var anchor = new SpeedRanking.Reference("MEDIUM", 120, 1, 1, 1, "EQUIVALENT");
        var slow = new SpeedRanking.Reference("SLOW", 200, 1.6, 1.5, 1.7, "SLOWER");
        assertTrue(new SpeedRanking.Result(16, 0, 1.05, List.of(faster), null, List.of(anchor, slow), 7L)
                .valid(Set.of(1L), Set.of("SLOW")));
        var unknown = new SpeedRanking.Entry(1, 1, 1, 100, 0.8, 0.7, 0.9, "MUCH_FASTER");
        assertFalse(new SpeedRanking.Result(16, 0, 1.05, List.of(unknown), null).valid(Set.of(1L)));
        var slowerAnchor = new SpeedRanking.Reference("MEDIUM", 120, 1, 1, 1, "SLOWER");
        assertFalse(new SpeedRanking.Result(16, 0, 1.05, List.of(faster), null, List.of(slowerAnchor, slow), null)
                .valid(Set.of(1L), Set.of("SLOW")));
    }

    @Test
    void readsResultsStoredBeforeRelationsAndSeedsAndWritesTheNewFields() {
        var json = JsonMapper.builder().build();
        var old = json.readValue("""
                {"rounds":24,"discardedRounds":0,"minimumRatio":1.05,"reason":null,
                 "entries":[{"submissionId":3,"bestRank":1,"worstRank":1,"cpuMs":10.0,
                             "relativeTime":0.9,"lower":0.8,"upper":1.0}],
                 "references":[{"level":"MEDIUM","cpuMs":11.0,"relativeTime":1,"lower":1,"upper":1}]}
                """, SpeedRanking.Result.class);
        assertNull(old.seed());
        assertNull(old.entries().getFirst().relation());
        assertNull(old.references().getFirst().relation());
        assertTrue(old.valid(Set.of(3L)));

        var current = json.readValue("""
                {"rounds":12,"discardedRounds":1,"minimumRatio":1.05,"reason":null,"seed":-9001,
                 "entries":[{"submissionId":3,"bestRank":1,"worstRank":1,"cpuMs":10.0,
                             "relativeTime":0.9,"lower":0.8,"upper":1.0,"relation":"UNDECIDED"}],
                 "references":[]}
                """, SpeedRanking.Result.class);
        assertEquals(-9001L, current.seed());
        assertEquals("UNDECIDED", current.entries().getFirst().relation());
        assertEquals(current, json.readValue(json.writeValueAsString(current), SpeedRanking.Result.class));
    }
}
