package world.willfrog.alphafrogmicro.common.utils;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AvailabilityCutoffTest {

    @Test
    void bothEmpty_returnsNullCutoff() {
        assertNull(AvailabilityCutoff.resolve("", ""));
        assertNull(AvailabilityCutoff.resolve(null, "  "));
    }

    @Test
    void onlyDecisionTime_usesDecisionTime() {
        OffsetDateTime cutoff = AvailabilityCutoff.resolve("2026-01-05T15:00:00+08:00", "");
        assertEquals(OffsetDateTime.parse("2026-01-05T15:00:00+08:00"), cutoff);
    }

    @Test
    void bothSet_usesEarlier() {
        OffsetDateTime cutoff = AvailabilityCutoff.resolve(
                "2026-01-05T15:00:00+08:00",
                "2026-01-05T12:00:00+08:00");
        assertEquals(OffsetDateTime.parse("2026-01-05T12:00:00+08:00"), cutoff);
    }

    @Test
    void illegalFormat_throwsFixedMessage() {
        IllegalArgumentException thrown = assertThrows(
                IllegalArgumentException.class,
                () -> AvailabilityCutoff.resolve("2026-01-05xyz", ""));
        assertEquals(AvailabilityCutoff.FORMAT_REJECTED, thrown.getMessage());
    }

    @Test
    void visible_keepsEqualAndMissingAvailableAt() {
        OffsetDateTime cutoff = OffsetDateTime.parse("2026-01-05T15:00:00+08:00");
        assertTrue(AvailabilityCutoff.visible(null, cutoff));
        assertTrue(AvailabilityCutoff.visible(cutoff, null));
        assertTrue(AvailabilityCutoff.visible(cutoff, cutoff));
        assertTrue(AvailabilityCutoff.visible(cutoff, cutoff.minusSeconds(1)));
        assertFalse(AvailabilityCutoff.visible(cutoff, cutoff.plusSeconds(1)));
    }

    @Test
    void fundAnnDate_compactBecomesNextShanghaiMidnight() {
        OffsetDateTime available = AvailabilityCutoff.fromFundAnnDate(20240103L);
        assertEquals(OffsetDateTime.of(2024, 1, 4, 0, 0, 0, 0, ZoneOffset.ofHours(8)), available);
    }

    @Test
    void positiveOrNull_zeroEarliestFallsBackToRow() {
        assertEquals(Long.valueOf(20991231L), AvailabilityCutoff.positiveOrNull(0L, 20991231L));
        assertNull(AvailabilityCutoff.positiveOrNull(0L, 0L));
        assertEquals(Long.valueOf(20200101L), AvailabilityCutoff.positiveOrNull(20200101L, 0L));
    }

    @Test
    void formatShanghai_usesFixedOffsetSeconds() {
        LocalDateTime writtenAt = LocalDateTime.of(2026, 1, 5, 15, 0, 0);
        assertEquals("2026-01-05T15:00:00+08:00", AvailabilityCutoff.formatShanghai(writtenAt));
    }
}
