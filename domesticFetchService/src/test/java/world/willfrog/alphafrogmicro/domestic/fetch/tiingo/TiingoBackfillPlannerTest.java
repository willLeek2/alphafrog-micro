package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TiingoBackfillPlannerTest {

    @Test
    void interruptResumeSkipsCompletedSegment() {
        LocalDate start = LocalDate.of(2010, 1, 1);
        LocalDate end = LocalDate.of(2024, 6, 1);
        List<TiingoBackfillPlanner.DateSegment> first =
                TiingoBackfillPlanner.remainingSegments(start, end, null);
        assertEquals(LocalDate.of(2010, 1, 1), first.get(0).start());
        assertEquals(LocalDate.of(2014, 12, 31), first.get(0).end());

        List<TiingoBackfillPlanner.DateSegment> resumed =
                TiingoBackfillPlanner.remainingSegments(start, end, first.get(0).end());
        assertEquals(LocalDate.of(2015, 1, 1), resumed.get(0).start());
        assertEquals(LocalDate.of(2019, 12, 31), resumed.get(0).end());
        assertEquals(0, resumed.stream().filter(s -> s.start().equals(LocalDate.of(2010, 1, 1))).count());
    }

    @Test
    void zipStartBefore2010IsClampedTo2010() {
        LocalDate start = TiingoBackfillPlanner.effectiveHistoryStart(
                LocalDate.of(1980, 12, 12), null);
        assertEquals(LocalDate.of(2010, 1, 1), start);
    }

    @Test
    void overrideBefore2010IsClampedTo2010() {
        LocalDate start = TiingoBackfillPlanner.effectiveHistoryStart(
                LocalDate.of(1980, 12, 12), LocalDate.of(2000, 1, 1));
        assertEquals(LocalDate.of(2010, 1, 1), start);
    }

    @Test
    void overrideStartStillWinsOverZipStartWhenAfterFloor() {
        LocalDate start = TiingoBackfillPlanner.effectiveHistoryStart(
                LocalDate.of(1980, 12, 12), LocalDate.of(2015, 1, 1));
        assertEquals(LocalDate.of(2015, 1, 1), start);
    }

    @Test
    void missingZipStartFallsBackTo2010() {
        assertEquals(LocalDate.of(2010, 1, 1),
                TiingoBackfillPlanner.effectiveHistoryStart(null, null));
    }

    @Test
    void remainingSegmentsClampsPre2010StartAndProgress() {
        List<TiingoBackfillPlanner.DateSegment> noProgress =
                TiingoBackfillPlanner.remainingSegments(LocalDate.of(1980, 1, 2),
                        LocalDate.of(2015, 12, 31), null);
        assertEquals(LocalDate.of(2010, 1, 1), noProgress.get(0).start());
        assertEquals(LocalDate.of(2014, 12, 31), noProgress.get(0).end());

        List<TiingoBackfillPlanner.DateSegment> legacyProgress =
                TiingoBackfillPlanner.remainingSegments(LocalDate.of(2010, 1, 1),
                        LocalDate.of(2015, 12, 31), LocalDate.of(2000, 12, 31));
        assertEquals(LocalDate.of(2010, 1, 1), legacyProgress.get(0).start());
        assertEquals(LocalDate.of(2014, 12, 31), legacyProgress.get(0).end());
        assertEquals(LocalDate.of(2015, 1, 1), legacyProgress.get(1).start());
    }

    @Test
    void remainingSegmentsKeepsPost2010ProgressAndStartsNextDay() {
        List<TiingoBackfillPlanner.DateSegment> resumed =
                TiingoBackfillPlanner.remainingSegments(LocalDate.of(2010, 1, 1),
                        LocalDate.of(2024, 6, 1), LocalDate.of(2015, 6, 30));
        assertEquals(LocalDate.of(2015, 7, 1), resumed.get(0).start());
        assertEquals(LocalDate.of(2020, 6, 30), resumed.get(0).end());
        assertTrue(resumed.stream().noneMatch(segment -> segment.start().isBefore(LocalDate.of(2015, 7, 1))));
    }

    @Test
    void remainingSegmentsEmptyWhenEndBefore2010() {
        assertTrue(TiingoBackfillPlanner.remainingSegments(LocalDate.of(1980, 1, 2),
                LocalDate.of(2009, 12, 31), null).isEmpty());
    }
}
