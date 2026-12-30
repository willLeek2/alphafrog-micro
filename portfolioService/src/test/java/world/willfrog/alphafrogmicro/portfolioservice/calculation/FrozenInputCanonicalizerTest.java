package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FrozenInputCanonicalizerTest {

    private static final String VECTOR_1 =
            "{\"costs\":{\"ashareLotSize\":\"100\",\"ashareLotStep\":\"100\",\"feeAmountBySymbol\":{},\"feeBySymbol\":{},\"slippage\":\"0\",\"starLotSize\":\"200\",\"starLotStep\":\"1\",\"taxRate\":\"0\"},\"dataCutoffDate\":\"\",\"dataSnapshotId\":\"\",\"decisionTime\":\"2026-09-28T15:30:00+08:00\",\"initialCash\":\"1000000\",\"ledgerCutoff\":\"\",\"priceChoice\":\"MID_HL\",\"range\":{\"fromDate\":\"2026-01-05\",\"toDate\":\"2026-09-28\"},\"ruleVersions\":[{\"rank\":1,\"ruleId\":\"r1\",\"version\":\"v1\"}],\"silo\":\"DISCIPLINE\",\"targets\":[{\"symbol\":\"600036.SH\",\"symbolType\":\"stock\",\"weight\":\"0.40\"}],\"timezone\":\"Asia/Shanghai\"}";
    private static final String VECTOR_1_HASH =
            "0773cac3f30a8d646c9fbacc9dea3a3a902e9488566c393e9a4f649254637d99";
    private static final String VECTOR_2 =
            "{\"costs\":{\"ashareLotSize\":\"100\",\"ashareLotStep\":\"100\",\"feeAmountBySymbol\":{\"600036.SH\":\"12.5\"},\"feeBySymbol\":{\"510300.SH\":\"0.001\",\"600900.SH\":\"0\"},\"slippage\":\"0\",\"starLotSize\":\"200\",\"starLotStep\":\"1\",\"taxRate\":\"0\"},\"dataCutoffDate\":\"\",\"dataSnapshotId\":\"\",\"decisionTime\":\"2026-09-28T15:30:00+08:00\",\"initialCash\":\"1000000\",\"ledgerCutoff\":\"\",\"priceChoice\":\"MID_HL\",\"range\":{\"fromDate\":\"2026-01-05\",\"toDate\":\"2026-09-28\"},\"ruleVersions\":[{\"rank\":1,\"ruleId\":\"r1\",\"version\":\"v1\"},{\"rank\":2,\"ruleId\":\"r2\",\"version\":\"v3\"}],\"silo\":\"DISCIPLINE\",\"targets\":[{\"symbol\":\"510300.SH\",\"symbolType\":\"etf\",\"weight\":\"0.25\"},{\"symbol\":\"600036.SH\",\"symbolType\":\"stock\",\"weight\":\"0.40\"},{\"symbol\":\"600900.SH\",\"symbolType\":\"stock\",\"weight\":\"0.35\"}],\"timezone\":\"Asia/Shanghai\"}";
    private static final String VECTOR_2_HASH =
            "341093ca4ae609e8c72368a4f9da8192633276f92db5d70d0f206ba21a5e3c75";

    @Test
    void vectorOneHashMatchesKnownSha256() {
        assertEquals(542, VECTOR_1.getBytes(StandardCharsets.UTF_8).length);
        assertEquals(VECTOR_1_HASH, FrozenInputCanonicalizer.sha256Hex(VECTOR_1));
    }

    @Test
    void vectorTwoHashMatchesKnownSha256() {
        assertEquals(753, VECTOR_2.getBytes(StandardCharsets.UTF_8).length);
        assertEquals(VECTOR_2_HASH, FrozenInputCanonicalizer.sha256Hex(VECTOR_2));
    }

    @Test
    void writeEncodedObjectKeepsCodePointKeyOrder() {
        TreeMap<String, String> fields = new TreeMap<>(FrozenInputCanonicalizer.CODE_POINT_ORDER);
        fields.put("silo", FrozenInputCanonicalizer.quoted("DISCIPLINE"));
        fields.put("currency", FrozenInputCanonicalizer.quoted("CNY"));
        assertEquals("{\"currency\":\"CNY\",\"silo\":\"DISCIPLINE\"}",
                FrozenInputCanonicalizer.writeEncodedObject(fields));
    }
}
