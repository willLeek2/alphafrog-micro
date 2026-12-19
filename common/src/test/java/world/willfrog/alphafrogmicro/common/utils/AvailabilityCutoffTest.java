package world.willfrog.alphafrogmicro.common.utils;

import org.junit.jupiter.api.Test;

import java.time.Instant;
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
        OffsetDateTime decisionEarlier = AvailabilityCutoff.resolve(
                "2026-01-05T11:00:00+08:00",
                "2026-01-05T12:00:00+08:00");
        assertEquals(OffsetDateTime.parse("2026-01-05T11:00:00+08:00"), decisionEarlier);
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
    void fundAnnDate_millisBecomesNextShanghaiMidnight() {
        long millis = OffsetDateTime.of(2024, 1, 3, 0, 0, 0, 0, ZoneOffset.ofHours(8)).toInstant().toEpochMilli();
        OffsetDateTime available = AvailabilityCutoff.fromFundAnnDate(millis);
        assertEquals(OffsetDateTime.of(2024, 1, 4, 0, 0, 0, 0, ZoneOffset.ofHours(8)), available);
    }

    @Test
    void positiveDedicated_omitsNonPositive() {
        assertNull(AvailabilityCutoff.positiveDedicated(null));
        assertNull(AvailabilityCutoff.positiveDedicated(0L));
        assertNull(AvailabilityCutoff.positiveDedicated(-1L));
        assertEquals(Long.valueOf(20200101L), AvailabilityCutoff.positiveDedicated(20200101L));
    }

    @Test
    void formatShanghai_usesFixedOffsetSeconds() {
        LocalDateTime writtenAt = LocalDateTime.of(2026, 1, 5, 15, 0, 0);
        assertEquals("2026-01-05T15:00:00+08:00", AvailabilityCutoff.formatShanghai(writtenAt));
    }

    @Test
    void formatInstant_usesShanghaiOffsetSeconds() {
        Instant createdAt = Instant.parse("2026-01-05T07:00:00Z");
        assertEquals("2026-01-05T15:00:00+08:00", AvailabilityCutoff.formatInstant(createdAt));
        assertEquals("", AvailabilityCutoff.formatInstant(null));
    }
}
