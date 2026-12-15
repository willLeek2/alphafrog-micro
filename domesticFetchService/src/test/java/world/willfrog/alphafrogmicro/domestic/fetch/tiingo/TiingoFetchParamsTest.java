package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class TiingoFetchParamsTest {

    @Test
    void matchesNormalizesShareClassAndSuffix() {
        TiingoFetchParams params = new TiingoFetchParams(null, null, "BRK.A.US");
        assertTrue(params.matches("BRK-A.US"));
        assertTrue(params.matches("BRK.A"));
        assertTrue(params.matches("brk-a.us"));
    }
}
