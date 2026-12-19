package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
    void vectorOneCanonicalJsonAndHash() {
        FrozenInput input = new FrozenInput(
                new FrozenInput.FrozenCosts(
                        new BigDecimal("100"),
                        new BigDecimal("100"),
                        Map.of(),
                        Map.of(),
                        new BigDecimal("0"),
                        new BigDecimal("200"),
                        new BigDecimal("1"),
                        new BigDecimal("0"),
                        null,
                        null
                ),
                "",
                "",
                OffsetDateTime.parse("2026-09-28T15:30:00+08:00"),
                new BigDecimal("1000000.00"),
                "",
                "MID_HL",
                new FrozenInput.FrozenRange("2026-01-05", "2026-09-28"),
                List.of(new FrozenInput.FrozenRuleVersion(1, "r1", "v1")),
                "DISCIPLINE",
                List.of(new FrozenInput.FrozenTarget("600036.SH", "stock", new BigDecimal("0.400000"))),
                "Asia/Shanghai"
        );

        String json = FrozenInputCanonicalizer.canonicalize(input);
        assertEquals(VECTOR_1, json);
        assertEquals(542, json.getBytes(StandardCharsets.UTF_8).length);
        assertEquals(VECTOR_1_HASH, FrozenInputCanonicalizer.sha256Hex(json));
    }

    @Test
    void vectorTwoCanonicalJsonAndHash() {
        Map<String, BigDecimal> feeAmount = new LinkedHashMap<>();
        feeAmount.put("600036.SH", new BigDecimal("12.50"));
        Map<String, BigDecimal> feeBySymbol = new LinkedHashMap<>();
        feeBySymbol.put("600900.SH", new BigDecimal("0"));
        feeBySymbol.put("510300.SH", new BigDecimal("0.001"));

        FrozenInput input = new FrozenInput(
                new FrozenInput.FrozenCosts(
                        new BigDecimal("100"),
                        new BigDecimal("100"),
                        feeAmount,
                        feeBySymbol,
                        BigDecimal.ZERO,
                        new BigDecimal("200"),
                        new BigDecimal("1"),
                        BigDecimal.ZERO,
                        null,
                        null
                ),
                "",
                "",
                OffsetDateTime.parse("2026-09-28T15:30:00+08:00"),
                new BigDecimal("1000000"),
                "",
                "MID_HL",
                new FrozenInput.FrozenRange("2026-01-05", "2026-09-28"),
                List.of(
                        new FrozenInput.FrozenRuleVersion(2, "r2", "v3"),
                        new FrozenInput.FrozenRuleVersion(1, "r1", "v1")
                ),
                "DISCIPLINE",
                List.of(
                        new FrozenInput.FrozenTarget("600900.SH", "stock", new BigDecimal("0.35")),
                        new FrozenInput.FrozenTarget("510300.SH", "etf", new BigDecimal("0.25")),
                        new FrozenInput.FrozenTarget("600036.SH", "stock", new BigDecimal("0.40"))
                ),
                "Asia/Shanghai"
        );

        String json = FrozenInputCanonicalizer.canonicalize(input);
        assertEquals(VECTOR_2, json);
        assertEquals(753, json.getBytes(StandardCharsets.UTF_8).length);
        assertEquals(VECTOR_2_HASH, FrozenInputCanonicalizer.sha256Hex(json));
    }
}
