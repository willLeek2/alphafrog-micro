package world.willfrog.alphafrogmicro.frontend.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResultSnapshotIntegrityTest {
    private static final String CANONICAL = "{\"meta\":{\"dataCutoffAt\":\"2026-12-26\"},\"netValue\":\"1.00\"}";

    @Test
    void hashesUtf8BytesAndParsesOnlyAfterMatch() {
        String sha = ResultSnapshotIntegrity.sha256Hex(CANONICAL);
        assertTrue(ResultSnapshotIntegrity.matches(CANONICAL, sha));
        JsonNode node = ResultSnapshotIntegrity.parseAfterHashCheck(CANONICAL, sha);
        assertEquals("2026-12-26", node.path("meta").path("dataCutoffAt").asText());
    }

    @Test
    void refusesParseWhenHashDiffers() {
        assertFalse(ResultSnapshotIntegrity.matches(CANONICAL, "0".repeat(64)));
        assertThrows(IllegalStateException.class,
                () -> ResultSnapshotIntegrity.parseAfterHashCheck(CANONICAL, "0".repeat(64)));
    }

    @Test
    void reSerializedJsonDoesNotReplaceOriginalHash() throws Exception {
        String sha = ResultSnapshotIntegrity.sha256Hex(CANONICAL);
        JsonNode node = ResultSnapshotIntegrity.parseAfterHashCheck(CANONICAL, sha);
        String pretty = node.toPrettyString();
        assertFalse(ResultSnapshotIntegrity.matches(pretty, sha));
    }
}
