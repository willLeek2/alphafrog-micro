package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
    void zipStartBefore2010IsKeptWhenOverrideMissing() {
        LocalDate start = TiingoBackfillPlanner.effectiveHistoryStart(
                LocalDate.of(1980, 12, 12), null);
        assertEquals(LocalDate.of(1980, 12, 12), start);
    }

    @Test
    void overrideStartStillWinsOverZipStart() {
        LocalDate start = TiingoBackfillPlanner.effectiveHistoryStart(
                LocalDate.of(1980, 12, 12), LocalDate.of(2015, 1, 1));
        assertEquals(LocalDate.of(2015, 1, 1), start);
    }

    @Test
    void missingZipStartFallsBackTo2010() {
        assertEquals(LocalDate.of(2010, 1, 1),
                TiingoBackfillPlanner.effectiveHistoryStart(null, null));
    }
}
