package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class TiingoCursorAdvanceTest {

    @Test
    void rowsPresentNeverSkipPastObservedMax() {
        LocalDate next = TiingoUsMarketFetchJob.checkedCursorAdvance(
                null,
                LocalDate.of(2010, 1, 1),
                LocalDate.of(2014, 12, 31),
                LocalDate.of(2014, 6, 30),
                LocalDate.of(2024, 7, 3));
        assertEquals(LocalDate.of(2014, 6, 30), next);
    }

    @Test
    void todayPartialRowsStayOnObservedMax() {
        LocalDate next = TiingoUsMarketFetchJob.checkedCursorAdvance(
                LocalDate.of(2023, 12, 31),
                LocalDate.of(2024, 1, 1),
                LocalDate.of(2024, 7, 3),
                LocalDate.of(2024, 7, 1),
                LocalDate.of(2024, 7, 3));
        assertEquals(LocalDate.of(2024, 7, 1), next);
    }

    @Test
    void emptyTailThatTouchesCutoffDoesNotSkip() {
        assertNull(TiingoUsMarketFetchJob.checkedCursorAdvance(
                LocalDate.of(2024, 7, 1),
                LocalDate.of(2024, 7, 2),
                LocalDate.of(2024, 7, 3),
                null,
                LocalDate.of(2024, 7, 3)));
    }

    @Test
    void emptyFullyHistoricalSegmentMaySkipToEnd() {
        assertEquals(LocalDate.of(2014, 12, 31), TiingoUsMarketFetchJob.checkedCursorAdvance(
                null,
                LocalDate.of(2010, 1, 1),
                LocalDate.of(2014, 12, 31),
                null,
                LocalDate.of(2024, 7, 3)));
    }

    @Test
    void fundCutoffYesterdayDoesNotSkipUnpublishedYesterday() {
        LocalDate yesterday = LocalDate.of(2024, 7, 3);
        assertNull(TiingoUsMarketFetchJob.checkedCursorAdvance(
                LocalDate.of(2019, 12, 31),
                LocalDate.of(2020, 1, 1),
                yesterday,
                null,
                yesterday));
    }
}
