package world.willfrog.alphafrogmicro.common.component;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 文档 ID 编码规则测试。
 */
class MeiliSearchDataSyncServiceIdTest {

    @Test
    void encodesDotCodeWithAssetPrefix() {
        assertEquals("stock_000001__DOT__SZ", MeiliSearchDataSyncService.toMeiliId("stock", "000001.SZ"));
        assertEquals("fund_VFIAX__DOT__US", MeiliSearchDataSyncService.toMeiliId("fund", "VFIAX.US"));
    }

    @Test
    void encodesUnderscoreWithoutLosingCharacters() {
        assertEquals("stock_AB_CD__DOT__EF", MeiliSearchDataSyncService.toMeiliId("stock", "AB_CD.EF"));
        assertEquals("stock_000001_SZ", MeiliSearchDataSyncService.toMeiliId("stock", "000001_SZ"));
    }

    @Test
    void encodesHyphenWithoutLosingCharacters() {
        assertEquals("stock_BRK-A__DOT__US", MeiliSearchDataSyncService.toMeiliId("stock", "BRK-A.US"));
    }

    @Test
    void usIndexIdsOmitAssetPrefix() {
        assertEquals("BRK-A__DOT__US", MeiliSearchDataSyncService.toMeiliDotId("BRK-A.US"));
        assertEquals("VFIAX__DOT__US", MeiliSearchDataSyncService.toMeiliDotId("VFIAX.US"));
    }

    @Test
    void encodedIdsOnlyContainMeiliSafeCharacters() {
        String[] codes = {"000001.SZ", "AB_CD.EF", "BRK-A.US", "000001_SZ"};
        for (String code : codes) {
            String id = MeiliSearchDataSyncService.toMeiliId("stock", code);
            assertTrue(id.matches("[A-Za-z0-9_-]+"), "编码结果含非法字符: " + id);
            assertFalse(id.contains("."), "编码结果仍含点号: " + id);
            // 去掉前缀和 __DOT__ 后，原始字符应全部保留
            String encodedCode = id.substring("stock_".length());
            assertEquals(code.replace(".", "__DOT__"), encodedCode);
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    void legacySingleArgumentHelpersRemainAvailable() {
        String legacyId = MeiliSearchDataSyncService.toMeiliId("000001.SZ");
        assertEquals("000001_SZ", legacyId);
        assertEquals("000001.SZ", MeiliSearchDataSyncService.fromMeiliId(legacyId));
    }
}
