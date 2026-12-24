package world.willfrog.alphafrogmicro.common.utils;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TsCodeListParserTest {

    @Test
    void normalizeShouldTrimUppercaseAndDeduplicateInFirstSeenOrder() {
        List<String> result = TsCodeListParser.normalize(" 000009.sh,000010.SH,000009.SH ");

        assertEquals(List.of("000009.SH", "000010.SH"), result);
    }

    @Test
    void normalizeShouldTreatMissingAndWholeBlankStringAsNotProvided() {
        assertNull(TsCodeListParser.normalize(null));
        assertNull(TsCodeListParser.normalize("  \n\t"));
    }

    @Test
    void normalizeShouldSupportStringCollectionWithTheSameRules() {
        assertEquals(List.of("000009.SH", "000010.SH"),
                TsCodeListParser.normalize(List.of(" 000009.sh ", "000010.SH", "000009.SH")));
    }

    @Test
    void normalizeShouldRejectBlankElementsAndEmptyCollection() {
        assertThrows(IllegalArgumentException.class,
                () -> TsCodeListParser.normalize("000009.SH,,000010.SH"));
        assertThrows(IllegalArgumentException.class,
                () -> TsCodeListParser.normalize("000009.SH, "));
        assertThrows(IllegalArgumentException.class,
                () -> TsCodeListParser.normalize(List.of()));
    }

    @Test
    void normalizeShouldRejectNonStringElementsAndUnsupportedInputTypes() {
        assertThrows(IllegalArgumentException.class,
                () -> TsCodeListParser.normalize(List.of(9)));
        assertThrows(IllegalArgumentException.class,
                () -> TsCodeListParser.normalize(Map.of("code", "000009.SH")));
        assertThrows(IllegalArgumentException.class,
                () -> TsCodeListParser.normalize(9));
    }
}
