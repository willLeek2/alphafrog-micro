package world.willfrog.alphafrogmicro.common.fetchcatalog;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link FetchCatalogConfigLoader} 参数定义校验测试（负责人 2026-12-19 裁定口径）。
 * <p>
 * 覆盖：<br>
 * - 唯一阻塞项（blocking）：fixed=true 又出现在 requiredParams（精确键 / 分组展开 / 去重三条路径），
 *   严格模式下 load() 抛 {@link FetchCatalogValidationException} 阻止启动、后续文件不再加载；<br>
 * - 其余全部定义问题（subType 重复、outputTaskVariantSubType 悬空、required/optional 交集必填优先、
 *   required/optional 悬空引用、expandParam 为空/悬空、min 大于 max、default / fixed 值约束、
 *   fixed=true 出现在 optionalParams、conflictsWith/dependsOn 引用问题）只记 log.warn、不阻止启动；<br>
 * - 单文件读取失败保持原行为：记 error 日志、继续加载其余文件；<br>
 * - 分组名解析规则：精确键优先、前缀只认 {@code name + "."}（trade_dates 不匹配 trade_dates2）、
 *   没有带点键时原样保留、必填优先并告警、同列表与跨列表去重；<br>
 * - collectBlockingIssues / collectValidationWarnings / collectValidationIssues / validateConfig 的 API 行为。
 * </p>
 * <p>
 * 测试用 {@code @TempDir} 构造临时运行时配置目录，不启动 Spring 上下文；
 * 告警日志用 Logback {@link ListAppender} 挂到 FetchCatalogConfigLoader 的 logger 上断言。
 * </p>
 */
class FetchCatalogConfigLoaderValidationTest {

    private static final ObjectMapper TEST_MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /** 合法多模板目录：包含分组前缀展开（taskVariant + taskSetVariant）、合法 fixed 参数（不在 required/optional 中）、合法引用。 */
    private static final String DEMO_JSON = """
            {
              "dataType": "demo",
              "taskVariants": [
                {
                  "subType": 1,
                  "requiredParams": ["trade_dates"],
                  "optionalParams": ["limit"],
                  "paramDefs": {
                    "trade_dates.start_date": { "type": "string", "format": "yyyyMMdd", "default": null },
                    "trade_dates.end_date": { "type": "string", "format": "yyyyMMdd", "default": null },
                    "limit": { "type": "number", "min": 1, "max": 6000, "choices": [1, 6000], "default": 1 },
                    "mode": { "type": "string", "choices": ["daily", "weekly"], "fixed": true, "fixedValue": "daily" },
                    "a": { "type": "string", "conflictsWith": ["b"], "dependsOn": ["trade_dates.start_date"] },
                    "b": { "type": "string", "conflictsWith": ["a"] }
                  }
                },
                {
                  "subType": 2,
                  "requiredParams": ["ts_code"],
                  "optionalParams": [],
                  "paramDefs": {
                    "ts_code": { "type": "string", "default": null }
                  }
                }
              ],
              "taskSetVariants": [
                {
                  "subType": 1,
                  "expandParam": "date_range",
                  "requiredParams": ["date_range"],
                  "optionalParams": ["limit"],
                  "paramDefs": {
                    "date_range.start_date": { "type": "string", "default": null },
                    "date_range.end_date": { "type": "string", "default": null },
                    "limit": { "type": "number", "default": 100 }
                  },
                  "outputTaskVariantSubType": 1
                },
                {
                  "subType": 9,
                  "expandParam": "offset_range",
                  "requiredParams": ["offset_range"],
                  "optionalParams": [],
                  "paramDefs": {
                    "offset_range.start": { "type": "number", "min": 0, "max": 1000000, "default": 0 },
                    "offset_range.end": { "type": "number", "min": 0, "max": 1000000, "default": 1000 },
                    "offset_range.step": { "type": "number", "min": 1, "max": 10000, "default": 100 }
                  },
                  "outputTaskVariantSubType": 2
                }
              ]
            }
            """;

    /** 只有一个任务模板的数据类型，用于验证纯 dataType 形式 templateKey 解析。 */
    private static final String SOLO_JSON = """
            {
              "dataType": "solo",
              "taskVariants": [
                {
                  "subType": 1,
                  "requiredParams": [],
                  "optionalParams": ["solo_param", "solo_group"],
                  "paramDefs": {
                    "solo_param": { "type": "string", "default": null },
                    "solo_group.start": { "type": "number", "default": 0 },
                    "solo_group.end": { "type": "number", "default": 10 }
                  }
                }
              ]
            }
            """;

    /** 最简无告警配置，用于严格失败时验证后续有效文件不会被加载。 */
    private static final String VALID_AFTER_JSON = """
            {
              "dataType": "valid_after",
              "taskVariants": [
                {
                  "subType": 1,
                  "requiredParams": ["ts_code"],
                  "optionalParams": [],
                  "paramDefs": {
                    "ts_code": { "type": "string", "default": null }
                  }
                }
              ]
            }
            """;

    /** blocking 场景 1：精确键 fixed=true 又在 requiredParams。 */
    private static final String FIXED_REQ_EXACT_JSON = """
            {
              "dataType": "fixed_req",
              "taskVariants": [
                {
                  "subType": 1,
                  "requiredParams": ["ts_code"],
                  "optionalParams": [],
                  "paramDefs": {
                    "ts_code": { "type": "string", "fixed": true, "fixedValue": "000001.SZ", "choices": ["000001.SZ"] }
                  }
                }
              ]
            }
            """;

    /** blocking 场景 2：requiredParams 写分组名 trade_dates，展开后的 trade_dates.start_date 是 fixed。 */
    private static final String FIXED_REQ_GROUP_JSON = """
            {
              "dataType": "fixed_req_group",
              "taskVariants": [
                { "subType": 1, "requiredParams": [], "optionalParams": [], "paramDefs": {} }
              ],
              "taskSetVariants": [
                {
                  "subType": 2,
                  "expandParam": "trade_dates",
                  "requiredParams": ["trade_dates"],
                  "optionalParams": [],
                  "paramDefs": {
                    "trade_dates.start_date": { "type": "string", "fixed": true, "fixedValue": "20200101" },
                    "trade_dates.end_date": { "type": "string", "default": null }
                  },
                  "outputTaskVariantSubType": 1
                }
              ]
            }
            """;

    /** blocking 场景 3：分组名与带点键同时出现在 requiredParams，展开去重后只报一次。 */
    private static final String FIXED_REQ_DEDUP_JSON = """
            {
              "dataType": "fixed_req_dedup",
              "taskVariants": [
                {
                  "subType": 1,
                  "requiredParams": ["trade_dates", "trade_dates.start_date"],
                  "optionalParams": [],
                  "paramDefs": {
                    "trade_dates.start_date": { "type": "string", "fixed": true, "fixedValue": "20200101" },
                    "trade_dates.end_date": { "type": "string", "default": null }
                  }
                }
              ]
            }
            """;

    /** 多种规则同时命中的配置：2 个 blocking + 5 个 warning，检查不短路与顺序。 */
    private static final String MULTI_ISSUE_JSON = """
            {
              "dataType": "multi_issue",
              "taskVariants": [
                {
                  "subType": 1,
                  "requiredParams": ["both", "dangling_req", "fixed_req", "fixed_req2", "trade_dates"],
                  "optionalParams": ["both", "trade_dates.end_date"],
                  "paramDefs": {
                    "both": { "type": "number", "min": 10, "max": 1, "default": null },
                    "fixed_req": { "type": "string", "fixed": true, "fixedValue": "x", "conflictsWith": ["missing_ref"] },
                    "fixed_req2": { "type": "string", "fixed": true, "default": "y" },
                    "trade_dates.start_date": { "type": "string", "default": null },
                    "trade_dates.end_date": { "type": "string", "default": null }
                  }
                }
              ]
            }
            """;

    /** conflictsWith / dependsOn 各种违规（7 条 warning）。 */
    private static final String REF_RULES_JSON = """
            {
              "dataType": "ref_rules",
              "taskVariants": [
                {
                  "subType": 1,
                  "requiredParams": [],
                  "optionalParams": [],
                  "paramDefs": {
                    "ok_a": { "type": "string", "dependsOn": ["ok_b"] },
                    "ok_b": { "type": "string", "conflictsWith": ["ok_a"] },
                    "self_conflict": { "type": "string", "conflictsWith": ["self_conflict"] },
                    "dangling_conflict": { "type": "string", "conflictsWith": ["ghost"] },
                    "blank_dep": { "type": "string", "dependsOn": ["  "] },
                    "ambiguous_conflict": { "type": "string", "conflictsWith": ["group"] },
                    "group.a": { "type": "string", "default": null },
                    "group.b": { "type": "string", "default": null },
                    "dangling_dep": { "type": "string", "dependsOn": ["missing_dep"] },
                    "self_dep": { "type": "string", "dependsOn": ["self_dep"] },
                    "group_dep": { "type": "string", "dependsOn": ["group"] }
                  }
                }
              ]
            }
            """;

    private Logger loaderLogger;
    private ListAppender<ILoggingEvent> logAppender;

    @BeforeEach
    void attachLogCapture() {
        loaderLogger = (Logger) LoggerFactory.getLogger(FetchCatalogConfigLoader.class);
        logAppender = new ListAppender<>();
        logAppender.start();
        loaderLogger.addAppender(logAppender);
    }

    @AfterEach
    void detachLogCapture() {
        if (loaderLogger != null && logAppender != null) {
            loaderLogger.detachAppender(logAppender);
            logAppender.stop();
        }
    }

    // ==================== 合法目录与基础加载 ====================

    @Test
    void load_validCatalogWithGroupPrefixes_succeedsWithoutWarnings(@TempDir Path tempDir) throws Exception {
        writeDemoAndSoloCatalog(tempDir);
        logAppender.list.clear();
        FetchCatalogConfigLoader loader = new FetchCatalogConfigLoader(tempDir);

        assertDoesNotThrow(loader::load);
        assertEquals(List.of("demo", "solo"), loader.listAllDataTypes());
        assertNotNull(loader.findConfig("demo"));
        assertNotNull(loader.findTaskVariant("demo", 1));
        assertNotNull(loader.findTaskSetVariant("demo", 1));
        assertNotNull(loader.findTaskSetVariant("demo", 9));
        assertEquals(2, loader.findTaskSetVariant("demo", 9).getOutputTaskVariantSubType());
        assertNull(loader.findTaskVariant("demo", 9));
        assertNull(loader.findTaskSetVariant("demo", 2));
        assertEquals(List.of("demo", "solo"), new ArrayList<>(loader.getAllConfigs().keySet()));
        assertThrows(UnsupportedOperationException.class, () -> loader.getAllConfigs().clear());
        assertTrue(logMessagesAt(Level.WARN).isEmpty(), "合法目录不应输出任何 warn 日志");

        FetchCatalogConfigLoader inspector = new FetchCatalogConfigLoader();
        assertTrue(inspector.collectBlockingIssues("demo", parseConfig(DEMO_JSON)).isEmpty());
        assertTrue(inspector.collectValidationWarnings("demo", parseConfig(DEMO_JSON)).isEmpty());
        assertTrue(inspector.collectValidationIssues("demo", parseConfig(DEMO_JSON)).isEmpty());
        assertTrue(inspector.collectBlockingIssues("solo", parseConfig(SOLO_JSON)).isEmpty());
        assertTrue(inspector.collectValidationWarnings("solo", parseConfig(SOLO_JSON)).isEmpty());
    }

    @Test
    void load_clearsPreviousConfigsOnReload(@TempDir Path tempDir) throws Exception {
        writeDemoAndSoloCatalog(tempDir);
        FetchCatalogConfigLoader loader = new FetchCatalogConfigLoader(tempDir);
        loader.load();
        assertEquals(2, loader.getAllConfigs().size());

        Map<String, String> onlySolo = new LinkedHashMap<>();
        onlySolo.put("solo", SOLO_JSON);
        writeCatalog(tempDir, onlySolo);
        loader.load();
        assertEquals(List.of("solo"), loader.listAllDataTypes());
        assertNull(loader.findConfig("demo"));
    }

    @Test
    void load_singleFileReadFailure_logsErrorAndContinues(@TempDir Path tempDir) throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("missing_type", null); // 故意不写出该文件，模拟文件缺失
        entries.put("good_type", VALID_AFTER_JSON);
        writeCatalog(tempDir, entries);

        logAppender.list.clear();
        FetchCatalogConfigLoader loader = new FetchCatalogConfigLoader(tempDir);
        assertDoesNotThrow(loader::load, "单文件读取失败不应阻止启动");
        assertNull(loader.findConfig("missing_type"));
        assertNotNull(loader.findConfig("good_type"));

        List<String> errors = logMessagesAt(Level.ERROR);
        assertTrue(errors.stream().anyMatch(e -> e.contains("missing_type")),
                "应记录包含 missing_type 的 error 日志，实际: " + errors);
        assertTrue(logMessagesAt(Level.WARN).isEmpty(), "单文件读取失败记录 error 日志，不应产生校验告警");
    }

    // ==================== 唯一阻塞项：fixed=true 又出现在 requiredParams ====================

    @Test
    void load_fixedRequiredExactKey_throwsBlockingValidationException(@TempDir Path tempDir) throws Exception {
        FetchCatalogConfigLoader inspector = new FetchCatalogConfigLoader();
        FetchDataTypeConfig config = parseConfig(FIXED_REQ_EXACT_JSON);
        List<String> blocking = inspector.collectBlockingIssues("fixed_req", config);
        assertEquals(1, blocking.size());
        assertEquals("[dataType=fixed_req taskVariant subType=1] 参数 ts_code 定义矛盾：fixed 与 requiredParams 同时出现",
                blocking.get(0));
        assertTrue(inspector.collectValidationWarnings("fixed_req", config).isEmpty());
        assertEquals(blocking, inspector.collectValidationIssues("fixed_req", config));

        FetchCatalogValidationException ex = loadExpectingBlocking(tempDir, "fixed_req", FIXED_REQ_EXACT_JSON);
        assertEquals(blocking.get(0), ex.getMessage());
        assertTrue(ex.getMessage().contains("dataType=fixed_req"));
        assertTrue(ex.getMessage().contains("taskVariant subType=1"));
        assertTrue(ex.getMessage().contains("ts_code"));
        assertTrue(ex.getMessage().contains("fixed 与 requiredParams 同时出现"));
        assertTrue(ex instanceof IllegalStateException);
    }

    @Test
    void load_fixedRequiredViaGroupExpansion_throwsBlockingValidationException(@TempDir Path tempDir) throws Exception {
        FetchCatalogConfigLoader inspector = new FetchCatalogConfigLoader();
        FetchDataTypeConfig config = parseConfig(FIXED_REQ_GROUP_JSON);
        List<String> blocking = inspector.collectBlockingIssues("fixed_req_group", config);
        assertEquals(1, blocking.size());
        String expected = "[dataType=fixed_req_group taskSetVariant subType=2] "
                + "参数 trade_dates.start_date（由 requiredParams 中的 trade_dates 展开）定义矛盾：fixed 与 requiredParams 同时出现";
        assertEquals(expected, blocking.get(0));
        assertTrue(inspector.collectValidationWarnings("fixed_req_group", config).isEmpty());

        FetchCatalogValidationException ex = loadExpectingBlocking(tempDir, "fixed_req_group", FIXED_REQ_GROUP_JSON);
        assertEquals(expected, ex.getMessage());
        assertTrue(ex.getMessage().contains("dataType=fixed_req_group"));
        assertTrue(ex.getMessage().contains("taskSetVariant subType=2"));
        assertTrue(ex.getMessage().contains("trade_dates.start_date"));
        assertTrue(ex.getMessage().contains("trade_dates"));
        assertTrue(ex.getMessage().contains("fixed 与 requiredParams 同时出现"));
    }

    @Test
    void blocking_fixedRequiredViaGroupAndDottedSameList_reportsOnce(@TempDir Path tempDir) throws Exception {
        FetchCatalogConfigLoader inspector = new FetchCatalogConfigLoader();
        FetchDataTypeConfig config = parseConfig(FIXED_REQ_DEDUP_JSON);
        List<String> blocking = inspector.collectBlockingIssues("fixed_req_dedup", config);
        assertEquals(1, blocking.size(), "同一固定参数经分组名与带点键重复出现，应去重只报一次");
        String message = blocking.get(0);
        assertTrue(message.contains("trade_dates.start_date"), message);
        assertTrue(message.contains("由 requiredParams 中的 trade_dates, trade_dates.start_date 展开"), message);
        assertTrue(message.contains("fixed 与 requiredParams 同时出现"), message);
        assertTrue(inspector.collectValidationWarnings("fixed_req_dedup", config).isEmpty());

        FetchCatalogValidationException ex = loadExpectingBlocking(tempDir, "fixed_req_dedup", FIXED_REQ_DEDUP_JSON);
        assertEquals(message, ex.getMessage());
    }

    @Test
    void load_blockingFailure_blocksStartupAndDoesNotLoadLaterValidFiles(@TempDir Path tempDir) throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("fixed_req", FIXED_REQ_EXACT_JSON);
        entries.put("valid_after", VALID_AFTER_JSON);
        writeCatalog(tempDir, entries);

        FetchCatalogConfigLoader loader = new FetchCatalogConfigLoader(tempDir);
        FetchCatalogValidationException ex = assertThrows(FetchCatalogValidationException.class, loader::load);
        assertTrue(ex.getMessage().contains("fixed_req"));
        assertTrue(ex.getMessage().contains("fixed 与 requiredParams 同时出现"));
        assertTrue(loader.getAllConfigs().isEmpty(), "blocking 失败后不应留下部分配置或继续加载后续文件");
        assertNull(loader.findConfig("valid_after"));
        assertTrue(loader.listAllDataTypes().isEmpty());
    }

    // ==================== 其余问题：只告警、不阻止启动 ====================

    @Test
    void duplicateTaskVariantSubType_isWarningOnly(@TempDir Path tempDir) throws Exception {
        String json = """
                {
                  "dataType": "dup_task",
                  "taskVariants": [
                    { "subType": 1, "requiredParams": [], "optionalParams": ["limit"], "paramDefs": { "limit": { "type": "number", "default": 10 } } },
                    { "subType": 1, "requiredParams": [], "optionalParams": [], "paramDefs": {} }
                  ]
                }
                """;
        assertLoadSucceedsWithWarning(tempDir, "dup_task", json,
                "dataType=dup_task taskVariant subType=1",
                "taskVariant 的 subType=1 重复定义（subType 重复）");
    }

    @Test
    void duplicateTaskSetVariantSubType_isWarningOnly(@TempDir Path tempDir) throws Exception {
        String json = """
                {
                  "dataType": "dup_set",
                  "taskVariants": [
                    { "subType": 1, "requiredParams": [], "optionalParams": [], "paramDefs": {} }
                  ],
                  "taskSetVariants": [
                    { "subType": 4, "expandParam": "range_a", "requiredParams": ["range_a"], "optionalParams": [], "paramDefs": { "range_a.start": { "type": "number", "default": 0 }, "range_a.end": { "type": "number", "default": 10 } }, "outputTaskVariantSubType": 1 },
                    { "subType": 4, "expandParam": "range_b", "requiredParams": ["range_b"], "optionalParams": [], "paramDefs": { "range_b.start": { "type": "number", "default": 0 }, "range_b.end": { "type": "number", "default": 10 } }, "outputTaskVariantSubType": 1 }
                  ]
                }
                """;
        assertLoadSucceedsWithWarning(tempDir, "dup_set", json,
                "dataType=dup_set taskSetVariant subType=4",
                "taskSetVariant 的 subType=4 重复定义（subType 重复）");
    }

    @Test
    void danglingOutputTaskVariantSubType_isWarningOnly(@TempDir Path tempDir) throws Exception {
        String json = """
                {
                  "dataType": "bad_output",
                  "taskVariants": [
                    { "subType": 1, "requiredParams": [], "optionalParams": [], "paramDefs": {} }
                  ],
                  "taskSetVariants": [
                    { "subType": 2, "expandParam": "offset_a", "requiredParams": ["offset_a"], "optionalParams": [], "paramDefs": { "offset_a.start": { "type": "number", "default": 0 }, "offset_a.end": { "type": "number", "default": 1 } }, "outputTaskVariantSubType": 99 },
                    { "subType": 3, "expandParam": "offset_b", "requiredParams": ["offset_b"], "optionalParams": [], "paramDefs": { "offset_b.start": { "type": "number", "default": 0 }, "offset_b.end": { "type": "number", "default": 1 } }, "outputTaskVariantSubType": 0 }
                  ]
                }
                """;
        assertLoadSucceedsWithWarning(tempDir, "bad_output", json,
                "dataType=bad_output taskSetVariant subType=2",
                "outputTaskVariantSubType=99 未指向本文件内存在的 taskVariant",
                "dataType=bad_output taskSetVariant subType=3",
                "outputTaskVariantSubType=0 未指向本文件内存在的 taskVariant");
    }

    @Test
    void requiredOptionalOverlap_requiredWinsAndWarningOnly(@TempDir Path tempDir) throws Exception {
        String json = """
                {
                  "dataType": "overlap_required_wins",
                  "taskVariants": [
                    {
                      "subType": 1,
                      "requiredParams": ["trade_dates", "trade_dates.start_date"],
                      "optionalParams": ["trade_dates.end_date", "limit"],
                      "paramDefs": {
                        "trade_dates.start_date": { "type": "string", "default": null },
                        "trade_dates.end_date": { "type": "string", "default": null },
                        "limit": { "type": "number", "default": 100 }
                      }
                    }
                  ]
                }
                """;
        FetchCatalogConfigLoader inspector = new FetchCatalogConfigLoader();
        FetchDataTypeConfig config = parseConfig(json);
        FetchCatalogConfigLoader.ResolvedParamLists lists = inspector.resolveRequiredOptional(
                config.getTaskVariants().get(0).getParamDefs(),
                List.of("trade_dates", "trade_dates.start_date"),
                List.of("trade_dates.end_date", "limit"));
        assertEquals(List.of("trade_dates.start_date", "trade_dates.end_date"), lists.getRequired());
        assertEquals(List.of("limit"), lists.getOptional(), "展开后与必填重叠的 trade_dates.end_date 应从选填移除");
        assertEquals(List.of("trade_dates.end_date"), lists.getRemovedFromOptional());
        assertEquals(List.of("trade_dates.end_date"), lists.getRemovedFromOptionalNotCovered());

        assertLoadSucceedsWithWarning(tempDir, "overlap_required_wins", json,
                "dataType=overlap_required_wins taskVariant subType=1",
                "参数 trade_dates.end_date 定义矛盾：requiredParams 与 optionalParams 交集（requiredParams 优先，已从 optionalParams 移除）");
    }

    @Test
    void requiredOptionalRawIntersection_warnsOnceAndIsWarningOnly(@TempDir Path tempDir) throws Exception {
        String json = """
                {
                  "dataType": "raw_overlap",
                  "taskVariants": [
                    {
                      "subType": 1,
                      "requiredParams": ["limit"],
                      "optionalParams": ["limit"],
                      "paramDefs": {
                        "limit": { "type": "number", "default": 100 }
                      }
                    }
                  ]
                }
                """;
        assertLoadSucceedsWithWarning(tempDir, "raw_overlap", json,
                "[dataType=raw_overlap taskVariant subType=1] 参数 limit 定义矛盾：requiredParams 与 optionalParams 同时出现（requiredParams 优先）");
        assertEquals(1,
                new FetchCatalogConfigLoader().collectValidationWarnings("raw_overlap", parseConfig(json)).size(),
                "原始交集展开后的同一个键不应重复产生第二条「已从 optionalParams 移除」告警");
    }

    @Test
    void danglingRequiredOptionalReferences_areWarningOnly(@TempDir Path tempDir) throws Exception {
        String json = """
                {
                  "dataType": "dangling_refs",
                  "taskVariants": [
                    {
                      "subType": 1,
                      "requiredParams": ["missing_req"],
                      "optionalParams": ["missing_opt"],
                      "paramDefs": {
                        "present": { "type": "string", "default": null }
                      }
                    }
                  ]
                }
                """;
        assertLoadSucceedsWithWarning(tempDir, "dangling_refs", json,
                "requiredParams 引用参数 missing_req 不存在（既非 paramDefs 精确键，也无 missing_req.* 前缀匹配，悬空引用）",
                "optionalParams 引用参数 missing_opt 不存在（既非 paramDefs 精确键，也无 missing_opt.* 前缀匹配，悬空引用）");
    }

    @Test
    void expandParamBlankOrDangling_isWarningOnly(@TempDir Path tempDir) throws Exception {
        String json = """
                {
                  "dataType": "expand_bad",
                  "taskVariants": [
                    { "subType": 1, "requiredParams": [], "optionalParams": [], "paramDefs": {} }
                  ],
                  "taskSetVariants": [
                    { "subType": 1, "expandParam": "   ", "requiredParams": [], "optionalParams": [], "paramDefs": {}, "outputTaskVariantSubType": 1 },
                    { "subType": 2, "expandParam": "no_such_group", "requiredParams": [], "optionalParams": [], "paramDefs": {}, "outputTaskVariantSubType": 1 }
                  ]
                }
                """;
        assertLoadSucceedsWithWarning(tempDir, "expand_bad", json,
                "dataType=expand_bad taskSetVariant subType=1] expandParam 为空（悬空展开项）",
                "dataType=expand_bad taskSetVariant subType=2] expandParam 引用参数 no_such_group 不存在（既非 paramDefs 精确键，也无 no_such_group.* 前缀匹配，悬空展开项）");
    }

    @Test
    void minGreaterThanMax_isWarningOnly(@TempDir Path tempDir) throws Exception {
        String json = """
                {
                  "dataType": "range_bad",
                  "taskVariants": [
                    {
                      "subType": 1,
                      "requiredParams": [],
                      "optionalParams": ["limit"],
                      "paramDefs": {
                        "limit": { "type": "number", "min": 100, "max": 10, "default": null }
                      }
                    }
                  ]
                }
                """;
        assertLoadSucceedsWithWarning(tempDir, "range_bad", json,
                "[dataType=range_bad taskVariant subType=1] 参数 limit 定义矛盾：min=100.0 大于 max=10.0");
    }

    @Test
    void defaultValueConstraints_areWarningOnly(@TempDir Path tempDir) throws Exception {
        String json = """
                {
                  "dataType": "default_bad",
                  "taskVariants": [
                    {
                      "subType": 1,
                      "requiredParams": [],
                      "optionalParams": ["bad_choices", "bad_type", "below", "above"],
                      "paramDefs": {
                        "bad_choices": { "type": "string", "choices": ["daily", "weekly"], "default": "monthly" },
                        "bad_type": { "type": "string", "min": 0, "max": 10, "default": "ten" },
                        "below": { "type": "number", "min": 0, "max": 10, "default": -5 },
                        "above": { "type": "number", "min": 0, "max": 10, "default": 20 }
                      }
                    }
                  ]
                }
                """;
        assertLoadSucceedsWithWarning(tempDir, "default_bad", json,
                "参数 bad_choices 定义矛盾：choices 不包含 default=monthly",
                "参数 bad_type 定义矛盾：default=ten 不是数字，无法与 min/max 比较",
                "参数 below 定义矛盾：default=-5 小于 min=0.0（不满足 min/max 范围）",
                "参数 above 定义矛盾：default=20 大于 max=10.0（不满足 min/max 范围）");
    }

    @Test
    void fixedValueConstraints_areWarningOnly(@TempDir Path tempDir) throws Exception {
        String json = """
                {
                  "dataType": "fixed_bad",
                  "taskVariants": [
                    {
                      "subType": 1,
                      "requiredParams": [],
                      "optionalParams": [],
                      "paramDefs": {
                        "fixed_empty": { "type": "string", "fixed": true },
                        "fixed_choices": { "type": "string", "fixed": true, "fixedValue": "hourly", "choices": ["daily", "weekly"] },
                        "fixed_default_choices": { "type": "string", "fixed": true, "default": "monthly", "choices": ["daily"] },
                        "fixed_type": { "type": "string", "fixed": true, "fixedValue": "high", "min": 0, "max": 10 },
                        "fixed_range": { "type": "number", "fixed": true, "fixedValue": 99, "min": 0, "max": 10 },
                        "fixed_below": { "type": "number", "fixed": true, "fixedValue": -1, "min": 0, "max": 10 }
                      }
                    }
                  ]
                }
                """;
        assertLoadSucceedsWithWarning(tempDir, "fixed_bad", json,
                "参数 fixed_empty 定义矛盾：fixed 为 true 但 fixedValue 与 default 均为空",
                "参数 fixed_choices 定义矛盾：fixed 固定值 hourly 不在 choices 中",
                "参数 fixed_default_choices 定义矛盾：fixed 固定值 monthly 不在 choices 中",
                "参数 fixed_type 定义矛盾：fixed 固定值 high 不是数字，无法与 min/max 比较",
                "参数 fixed_range 定义矛盾：fixed 固定值 99 大于 max=10.0（不满足 min/max 范围）",
                "参数 fixed_below 定义矛盾：fixed 固定值 -1 小于 min=0.0（不满足 min/max 范围）");
    }

    @Test
    void fixedParamInOptionalParams_isWarningOnly(@TempDir Path tempDir) throws Exception {
        String json = """
                {
                  "dataType": "fixed_optional",
                  "taskVariants": [
                    {
                      "subType": 1,
                      "requiredParams": [],
                      "optionalParams": ["mode"],
                      "paramDefs": {
                        "mode": { "type": "string", "fixed": true, "fixedValue": "daily", "choices": ["daily", "weekly"] }
                      }
                    }
                  ]
                }
                """;
        assertLoadSucceedsWithWarning(tempDir, "fixed_optional", json,
                "[dataType=fixed_optional taskVariant subType=1] 参数 mode 定义矛盾：fixed 与 optionalParams 同时出现");
    }

    @Test
    void validFixedParams_produceNoBlockingOrWarnings(@TempDir Path tempDir) throws Exception {
        String json = """
                {
                  "dataType": "fixed_valid",
                  "taskVariants": [
                    {
                      "subType": 1,
                      "requiredParams": [],
                      "optionalParams": ["limit"],
                      "paramDefs": {
                        "mode": { "type": "string", "fixed": true, "fixedValue": "daily", "choices": ["daily", "weekly"] },
                        "level": { "type": "number", "fixed": true, "default": 5, "min": 1, "max": 10 },
                        "ratio": { "type": "number", "fixed": true, "fixedValue": 2.0, "choices": [1, 2], "min": 0, "max": 3 },
                        "limit": { "type": "number", "min": 1, "max": 6000, "choices": [1, 6000], "default": 1.0 }
                      }
                    }
                  ]
                }
                """;
        FetchCatalogConfigLoader inspector = new FetchCatalogConfigLoader();
        FetchDataTypeConfig config = parseConfig(json);
        assertTrue(inspector.collectBlockingIssues("fixed_valid", config).isEmpty());
        List<String> warnings = inspector.collectValidationWarnings("fixed_valid", config);
        assertTrue(warnings.isEmpty(), "合法 fixed 值不应产生告警，实际: " + warnings);

        writeSingleCatalog(tempDir, "fixed_valid", json);
        logAppender.list.clear();
        FetchCatalogConfigLoader loader = new FetchCatalogConfigLoader(tempDir);
        assertDoesNotThrow(loader::load);
        assertNotNull(loader.findConfig("fixed_valid"));
        assertTrue(logMessagesAt(Level.WARN).isEmpty());
    }

    @Test
    void referenceRuleViolations_areWarningsOnly(@TempDir Path tempDir) throws Exception {
        FetchCatalogConfigLoader inspector = new FetchCatalogConfigLoader();
        FetchDataTypeConfig config = parseConfig(REF_RULES_JSON);
        assertTrue(inspector.collectBlockingIssues("ref_rules", config).isEmpty());
        List<String> warnings = inspector.collectValidationWarnings("ref_rules", config);
        assertEquals(7, warnings.size(), "实际告警: " + warnings);
        assertEquals(List.of(
                "[dataType=ref_rules taskVariant subType=1] 参数 self_conflict 定义矛盾：conflictsWith 引用自身 self_conflict",
                "[dataType=ref_rules taskVariant subType=1] 参数 dangling_conflict 定义矛盾：conflictsWith 引用 ghost 不存在",
                "[dataType=ref_rules taskVariant subType=1] 参数 blank_dep 定义矛盾：dependsOn 引用 " + "  " + " 不存在（空引用）",
                "[dataType=ref_rules taskVariant subType=1] 参数 ambiguous_conflict 定义矛盾：conflictsWith 引用 group 有歧义（前缀匹配到多个参数：group.a, group.b）",
                "[dataType=ref_rules taskVariant subType=1] 参数 dangling_dep 定义矛盾：dependsOn 引用 missing_dep 不存在",
                "[dataType=ref_rules taskVariant subType=1] 参数 self_dep 定义矛盾：dependsOn 引用自身 self_dep",
                "[dataType=ref_rules taskVariant subType=1] 参数 group_dep 定义矛盾：dependsOn 引用 group 有歧义（前缀匹配到多个参数：group.a, group.b）"
        ), warnings);
        assertTrue(warnings.stream().noneMatch(w -> w.contains("ok_a") || w.contains("ok_b")));

        assertLoadSucceedsWithWarning(tempDir, "ref_rules", REF_RULES_JSON,
                "self_conflict", "引用自身 self_conflict",
                "dangling_conflict", "conflictsWith 引用 ghost 不存在",
                "blank_dep", "空引用",
                "ambiguous_conflict", "有歧义（前缀匹配到多个参数：group.a, group.b）",
                "dangling_dep", "dependsOn 引用 missing_dep 不存在",
                "self_dep", "dependsOn 引用自身 self_dep",
                "group_dep");
    }

    // ==================== 多问题收集、不短路、API 分离与顺序 ====================

    @Test
    void collectIssues_mixedBlockingAndWarnings_allCollectedInCheckOrder() throws Exception {
        FetchCatalogConfigLoader loader = new FetchCatalogConfigLoader();
        FetchDataTypeConfig config = parseConfig(MULTI_ISSUE_JSON);

        List<String> blocking = loader.collectBlockingIssues("multi_issue", config);
        assertEquals(List.of(
                "[dataType=multi_issue taskVariant subType=1] 参数 fixed_req 定义矛盾：fixed 与 requiredParams 同时出现",
                "[dataType=multi_issue taskVariant subType=1] 参数 fixed_req2 定义矛盾：fixed 与 requiredParams 同时出现"
        ), blocking, "应收集全部 blocking（不短路）");

        List<String> warnings = loader.collectValidationWarnings("multi_issue", config);
        assertEquals(5, warnings.size(), "实际告警: " + warnings);
        assertEquals(List.of(
                "[dataType=multi_issue taskVariant subType=1] 参数 both 定义矛盾：requiredParams 与 optionalParams 同时出现（requiredParams 优先）",
                "[dataType=multi_issue taskVariant subType=1] 参数 trade_dates.end_date 定义矛盾：requiredParams 与 optionalParams 交集（requiredParams 优先，已从 optionalParams 移除）",
                "[dataType=multi_issue taskVariant subType=1] 参数 both 定义矛盾：min=10.0 大于 max=1.0",
                "[dataType=multi_issue taskVariant subType=1] 参数 fixed_req 定义矛盾：conflictsWith 引用 missing_ref 不存在",
                "[dataType=multi_issue taskVariant subType=1] requiredParams 引用参数 dangling_req 不存在（既非 paramDefs 精确键，也无 dangling_req.* 前缀匹配，悬空引用）"
        ), warnings);

        List<String> all = loader.collectValidationIssues("multi_issue", config);
        assertEquals(7, all.size(), "blocking 与 warnings 合并应保留全部消息");
        assertEquals(warnings.get(0), all.get(0));
        assertEquals(warnings.get(1), all.get(1));
        assertEquals(blocking.get(0), all.get(2));
        assertEquals(blocking.get(1), all.get(3));
        assertEquals(warnings.get(2), all.get(4));
        assertEquals(warnings.get(3), all.get(5));
        assertEquals(warnings.get(4), all.get(6));
    }

    @Test
    void load_blockingFromMultiIssue_throwsWithAllBlockingMessagesAfterLoggingWarnings(@TempDir Path tempDir) throws Exception {
        writeSingleCatalog(tempDir, "multi_issue", MULTI_ISSUE_JSON);
        logAppender.list.clear();
        FetchCatalogConfigLoader loader = new FetchCatalogConfigLoader(tempDir);
        FetchCatalogValidationException ex = assertThrows(FetchCatalogValidationException.class, loader::load);

        String message = ex.getMessage();
        assertTrue(message.contains("dataType=multi_issue"));
        assertTrue(message.contains("参数 fixed_req 定义矛盾：fixed 与 requiredParams 同时出现"));
        assertTrue(message.contains("参数 fixed_req2 定义矛盾：fixed 与 requiredParams 同时出现"));
        assertTrue(message.contains("; "), "多个 blocking 应使用分号拼接");
        assertTrue(loader.getAllConfigs().isEmpty());

        List<String> loggedWarnings = logMessagesAt(Level.WARN);
        assertTrue(loggedWarnings.stream().anyMatch(w -> w.contains("min=10.0 大于 max=1.0")),
                "抛出 blocking 前也应输出已收集的 warning 日志，实际: " + loggedWarnings);
        assertTrue(loggedWarnings.stream().anyMatch(w -> w.contains("dangling_req")));
    }

    @Test
    void validateConfig_warningOnlyConfig_logsWarnWithoutThrowing() throws Exception {
        String json = """
                {
                  "dataType": "direct_warn",
                  "taskVariants": [
                    {
                      "subType": 1,
                      "requiredParams": [],
                      "optionalParams": ["limit"],
                      "paramDefs": {
                        "limit": { "type": "number", "min": 10, "max": 1 }
                      }
                    }
                  ]
                }
                """;
        FetchCatalogConfigLoader loader = new FetchCatalogConfigLoader();
        logAppender.list.clear();
        assertDoesNotThrow(() -> loader.validateConfig("direct_warn", parseConfig(json)));
        assertTrue(logMessagesAt(Level.WARN).stream().anyMatch(w -> w.contains("min=10.0 大于 max=1.0")));
    }

    @Test
    void collectIssues_nullConfig_returnsEmptyLists() {
        FetchCatalogConfigLoader loader = new FetchCatalogConfigLoader();
        assertTrue(loader.collectBlockingIssues("x", null).isEmpty());
        assertTrue(loader.collectValidationWarnings("x", null).isEmpty());
        assertTrue(loader.collectValidationIssues("x", null).isEmpty());
    }

    // ==================== 分组名解析规则（a / b / c 边界） ====================

    @Test
    void resolveRequiredOptional_sameListGroupAndDotted_mergedAndDeduped() {
        FetchCatalogConfigLoader loader = new FetchCatalogConfigLoader();
        FetchCatalogConfigLoader.ResolvedParamLists lists = loader.resolveRequiredOptional(
                groupParamDefs(),
                List.of("trade_dates", "trade_dates.start_date"),
                List.of("trade_dates.end_date"));
        assertEquals(List.of("trade_dates.start_date", "trade_dates.end_date"), lists.getRequired());
        assertTrue(lists.getOptional().isEmpty(), "trade_dates.end_date 已在必填中，应从选填移除");
        assertEquals(List.of("trade_dates.end_date"), lists.getRemovedFromOptional());
        assertEquals(List.of("trade_dates.end_date"), lists.getRemovedFromOptionalNotCovered());
        assertTrue(lists.getRawIntersection().isEmpty(), "原始列表没有同名交集，交集来自展开后");
        assertEquals(List.of("trade_dates", "trade_dates.start_date"),
                lists.getRequiredOrigins().get("trade_dates.start_date"));
        assertEquals(List.of("trade_dates"), lists.getRequiredOrigins().get("trade_dates.end_date"));
    }

    @Test
    void resolveRequiredOptional_crossList_requiredWinsAndOptionalRemoved() {
        FetchCatalogConfigLoader loader = new FetchCatalogConfigLoader();
        FetchCatalogConfigLoader.ResolvedParamLists lists = loader.resolveRequiredOptional(
                groupParamDefs(),
                List.of("trade_dates"),
                List.of("trade_dates.start_date", "limit"));
        assertEquals(List.of("trade_dates.start_date", "trade_dates.end_date"), lists.getRequired());
        assertEquals(List.of("limit"), lists.getOptional(), "重叠的 trade_dates.start_date 必须从 optional 移除，limit 保留");
        assertEquals(List.of("trade_dates.start_date"), lists.getRemovedFromOptional());
        assertEquals(List.of("trade_dates.start_date"), lists.getRemovedFromOptionalNotCovered());
        assertTrue(lists.getRawIntersection().isEmpty());
    }

    @Test
    void resolveRequiredOptional_rawIntersection_isNotDoubleReported() {
        FetchCatalogConfigLoader loader = new FetchCatalogConfigLoader();
        FetchCatalogConfigLoader.ResolvedParamLists lists = loader.resolveRequiredOptional(
                groupParamDefs(), List.of("limit"), List.of("limit"));
        assertEquals(List.of("limit"), lists.getRawIntersection());
        assertEquals(List.of("limit"), lists.getRequired());
        assertTrue(lists.getOptional().isEmpty());
        assertEquals(List.of("limit"), lists.getRemovedFromOptional());
        assertTrue(lists.getRemovedFromOptionalNotCovered().isEmpty(),
                "原始交集覆盖的键不应再重复报展开后交集");
    }

    @Test
    void resolveRequiredOptional_groupWithoutDottedKeys_staysRawAndWarnsOnly() throws Exception {
        FetchCatalogConfigLoader loader = new FetchCatalogConfigLoader();
        Map<String, ParamDef> defs = new LinkedHashMap<>();
        defs.put("trade_dates2.start_date", new ParamDef());
        defs.put("trade_dates2.end_date", new ParamDef());
        FetchCatalogConfigLoader.ResolvedParamLists lists = loader.resolveRequiredOptional(
                defs, List.of("trade_dates"), List.of("ghost"));
        assertEquals(List.of("trade_dates"), lists.getRequired(),
                "trade_dates 只匹配 trade_dates.*，不能匹配 trade_dates2.*；没有匹配键时原样保留");
        assertEquals(List.of("ghost"), lists.getOptional());

        String json = """
                {
                  "dataType": "group_missing_dots",
                  "taskVariants": [
                    {
                      "subType": 1,
                      "requiredParams": ["trade_dates"],
                      "optionalParams": ["ghost"],
                      "paramDefs": {
                        "trade_dates2.start_date": { "type": "string", "default": null },
                        "trade_dates2.end_date": { "type": "string", "default": null },
                        "limit": { "type": "number", "default": 100 }
                      }
                    }
                  ]
                }
                """;
        FetchDataTypeConfig config = parseConfig(json);
        assertTrue(loader.collectBlockingIssues("group_missing_dots", config).isEmpty());
        List<String> warnings = loader.collectValidationWarnings("group_missing_dots", config);
        assertEquals(2, warnings.size(), "实际告警: " + warnings);
        assertTrue(warnings.get(0).contains("requiredParams 引用参数 trade_dates 不存在"), warnings.get(0));
        assertTrue(warnings.get(1).contains("optionalParams 引用参数 ghost 不存在"), warnings.get(1));
    }

    @Test
    void resolveRequiredOptional_tradeDatesDoesNotMatchTradeDates2_andExactKeyWins() {
        FetchCatalogConfigLoader loader = new FetchCatalogConfigLoader();

        // c) 前缀只认 name + "."：groupParamDefs 中含有 trade_dates2.*，但 trade_dates 只展开 trade_dates.*
        FetchCatalogConfigLoader.ResolvedParamLists prefixLists = loader.resolveRequiredOptional(
                groupParamDefs(), List.of("trade_dates"), List.of());
        assertEquals(List.of("trade_dates.start_date", "trade_dates.end_date"), prefixLists.getRequired());

        // 精确键优先：paramDefs 同时存在 trade_dates 精确键和 trade_dates.* 带点键时，只取精确键，不展开带点键
        Map<String, ParamDef> withExact = new LinkedHashMap<>();
        withExact.put("trade_dates", new ParamDef());
        withExact.put("trade_dates.start_date", new ParamDef());
        withExact.put("trade_dates.end_date", new ParamDef());
        FetchCatalogConfigLoader.ResolvedParamLists exactLists = loader.resolveRequiredOptional(
                withExact, List.of("trade_dates"), List.of());
        assertEquals(List.of("trade_dates"), exactLists.getRequired());
        assertEquals(List.of("trade_dates"), loader.resolveParamNames(withExact, List.of("trade_dates")));

        // 精确键在 optional 时同样不展开，避免与 required 中 trade_dates.start_date 误判交集
        FetchCatalogConfigLoader.ResolvedParamLists exactOptionalLists = loader.resolveRequiredOptional(
                withExact, List.of("trade_dates.start_date"), List.of("trade_dates"));
        assertEquals(List.of("trade_dates.start_date"), exactOptionalLists.getRequired());
        assertEquals(List.of("trade_dates"), exactOptionalLists.getOptional());
        assertTrue(exactOptionalLists.getRemovedFromOptional().isEmpty());
    }

    // ==================== resolveParamNames 的 templateKey 与单名规则 ====================

    @Test
    void resolveParamNames_stringTemplateKey_supportsDocumentedFormats(@TempDir Path tempDir) throws Exception {
        writeDemoAndSoloCatalog(tempDir);
        FetchCatalogConfigLoader loader = new FetchCatalogConfigLoader(tempDir);
        loader.load();

        List<String> fromHashSet = loader.resolveParamNames("demo#set:1", List.of("date_range", "limit", "unknown"));
        assertEquals(List.of("date_range.start_date", "date_range.end_date", "limit", "unknown"), fromHashSet);

        List<String> fromColonSet = loader.resolveParamNames("demo:set:1", List.of("date_range"));
        assertEquals(List.of("date_range.start_date", "date_range.end_date"), fromColonSet);

        List<String> fromHashTask = loader.resolveParamNames("demo#task:1", List.of("trade_dates", "limit"));
        assertEquals(List.of("trade_dates.start_date", "trade_dates.end_date", "limit"), fromHashTask);

        List<String> fromColonTask = loader.resolveParamNames("demo:task:1", List.of("trade_dates"));
        assertEquals(List.of("trade_dates.start_date", "trade_dates.end_date"), fromColonTask);

        // 不带 task/set：先查 taskVariant（subType=2 命中 taskVariant 2）
        assertEquals(List.of("ts_code"), loader.resolveParamNames("demo#2", List.of("ts_code")));
        assertEquals(List.of("ts_code"), loader.resolveParamNames("demo:2", List.of("ts_code")));
        // subType=9 在 taskVariant 中不存在，回退命中 taskSetVariant 9
        assertEquals(List.of("offset_range.start", "offset_range.end", "offset_range.step", "limit"),
                loader.resolveParamNames("demo#9", List.of("offset_range", "limit")));

        // 纯 dataType：solo 恰好只有一个变体，可以确定 paramDefs；demo 有多个变体，无法确定，原样返回
        assertEquals(List.of("solo_group.start", "solo_group.end", "solo_param"),
                loader.resolveParamNames("solo", List.of("solo_group", "solo_param")));
        assertEquals(List.of("trade_dates"), loader.resolveParamNames("demo", List.of("trade_dates")));

        // 找不到 / 格式不认识 / 空 / 空白：原样返回；names 为 null 返回空列表
        assertEquals(List.of("trade_dates"), loader.resolveParamNames("demo#set:404", List.of("trade_dates")));
        assertEquals(List.of("trade_dates"), loader.resolveParamNames("missing#task:1", List.of("trade_dates")));
        assertEquals(List.of("trade_dates"), loader.resolveParamNames("demo#bogus", List.of("trade_dates")));
        assertEquals(List.of("trade_dates"), loader.resolveParamNames("   ", List.of("trade_dates")));
        assertEquals(List.of("trade_dates"), loader.resolveParamNames((String) null, List.of("trade_dates")));
        assertEquals(List.of(), loader.resolveParamNames("demo#task:1", null));
    }

    @Test
    void resolveParamNames_mapOverload_supportsExactPrefixUnknownAndOrder() {
        FetchCatalogConfigLoader loader = new FetchCatalogConfigLoader();
        Map<String, ParamDef> defs = new LinkedHashMap<>();
        defs.put("trade_dates.start_date", new ParamDef());
        defs.put("trade_dates.end_date", new ParamDef());
        defs.put("trade_dates2.start_date", new ParamDef());
        defs.put("limit", new ParamDef());
        defs.put("trade_dates", new ParamDef());

        List<String> resolved = loader.resolveParamNames(defs,
                Arrays.asList("trade_dates", "trade_dates.start_date", "missing", "limit", "trade_dates2"));
        assertEquals(List.of("trade_dates", "trade_dates.start_date", "missing", "limit", "trade_dates2.start_date"),
                resolved);
        assertEquals(List.of(), loader.resolveParamNames(defs, null));
        assertEquals(List.of("limit"), loader.resolveParamNames((Map<String, ParamDef>) null, List.of("limit")));
    }

    // ==================== 测试辅助方法 ====================

    /**
     * 校验一个「只有告警、不阻止启动」的场景：
     * collectBlockingIssues 为空、collectValidationWarnings 与 collectValidationIssues 包含期望片段、
     * load() 不抛异常且配置加载成功、log.warn 输出包含期望片段。
     */
    private void assertLoadSucceedsWithWarning(Path tempDir,
                                               String dataType,
                                               String configJson,
                                               String... expectedSnippets) throws Exception {
        FetchCatalogConfigLoader inspector = new FetchCatalogConfigLoader();
        FetchDataTypeConfig config = parseConfig(configJson);
        List<String> blocking = inspector.collectBlockingIssues(dataType, config);
        assertTrue(blocking.isEmpty(), "该场景不应产生 blocking 问题，实际: " + blocking);
        List<String> warnings = inspector.collectValidationWarnings(dataType, config);
        assertFalse(warnings.isEmpty(), "collectValidationWarnings 应返回告警");
        List<String> allIssues = inspector.collectValidationIssues(dataType, config);
        assertFalse(allIssues.isEmpty(), "collectValidationIssues 应返回合并后的告警");
        for (String snippet : expectedSnippets) {
            assertTrue(warnings.stream().anyMatch(w -> w.contains(snippet)),
                    "collectValidationWarnings 缺少片段 [" + snippet + "]，实际: " + warnings);
            assertTrue(allIssues.stream().anyMatch(w -> w.contains(snippet)),
                    "collectValidationIssues 缺少片段 [" + snippet + "]，实际: " + allIssues);
        }

        writeSingleCatalog(tempDir, dataType, configJson);
        logAppender.list.clear();
        FetchCatalogConfigLoader loader = new FetchCatalogConfigLoader(tempDir);
        assertDoesNotThrow(loader::load, "告警场景不应阻止服务启动");
        assertNotNull(loader.findConfig(dataType), "存在告警时目录仍应加载成功");
        List<String> loggedWarnings = logMessagesAt(Level.WARN);
        for (String snippet : expectedSnippets) {
            assertTrue(loggedWarnings.stream().anyMatch(w -> w.contains(snippet)),
                    "log.warn 输出缺少片段 [" + snippet + "]，实际: " + loggedWarnings);
        }
    }

    /**
     * 写入单数据类型目录并调用 load()，断言抛出 FetchCatalogValidationException 且配置映射为空。
     */
    private FetchCatalogValidationException loadExpectingBlocking(Path tempDir,
                                                                  String dataType,
                                                                  String configJson) throws Exception {
        writeSingleCatalog(tempDir, dataType, configJson);
        FetchCatalogConfigLoader loader = new FetchCatalogConfigLoader(tempDir);
        FetchCatalogValidationException ex = assertThrows(FetchCatalogValidationException.class, loader::load);
        assertTrue(loader.getAllConfigs().isEmpty(), "blocking 校验异常应阻止启动（不应留下已加载配置）");
        assertNull(loader.findConfig(dataType));
        return ex;
    }

    private List<String> logMessagesAt(Level level) {
        List<String> messages = new ArrayList<>();
        for (ILoggingEvent event : logAppender.list) {
            if (level.equals(event.getLevel())) {
                messages.add(event.getFormattedMessage());
            }
        }
        return messages;
    }

    private static void writeDemoAndSoloCatalog(Path tempDir) throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("demo", DEMO_JSON);
        entries.put("solo", SOLO_JSON);
        writeCatalog(tempDir, entries);
    }

    private static void writeSingleCatalog(Path tempDir, String dataType, String configJson) throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put(dataType, configJson);
        writeCatalog(tempDir, entries);
    }

    /**
     * 在 tempDir/fetch-catalog 下写入 catalog-index.json 与各 dataType 的 JSON 文件；
     * value 为 null 时故意不写该文件（用于模拟单文件读取失败）。
     */
    private static void writeCatalog(Path tempDir, Map<String, String> dataTypeToJson) throws Exception {
        Path catalogDir = tempDir.resolve("fetch-catalog");
        Files.createDirectories(catalogDir);
        List<String> entries = new ArrayList<>();
        for (Map.Entry<String, String> entry : dataTypeToJson.entrySet()) {
            String dataType = entry.getKey();
            String fileName = dataType + ".json";
            entries.add("{\"name\": \"" + dataType + "\", \"file\": \"fetch-catalog/" + fileName + "\"}");
            if (entry.getValue() != null) {
                Files.writeString(catalogDir.resolve(fileName), entry.getValue());
            }
        }
        Files.writeString(catalogDir.resolve("catalog-index.json"),
                "{\"version\": \"1.0-test\", \"dataTypes\": [" + String.join(", ", entries) + "]}");
    }

    private static FetchDataTypeConfig parseConfig(String json) throws IOException {
        return TEST_MAPPER.readValue(json, FetchDataTypeConfig.class);
    }

    /**
     * 分组测试用 paramDefs：含 trade_dates.*、trade_dates2.*（验证不误匹配）与 limit。
     */
    private static Map<String, ParamDef> groupParamDefs() {
        Map<String, ParamDef> defs = new LinkedHashMap<>();
        defs.put("trade_dates.start_date", new ParamDef());
        defs.put("trade_dates.end_date", new ParamDef());
        defs.put("trade_dates2.start_date", new ParamDef());
        defs.put("trade_dates2.end_date", new ParamDef());
        defs.put("limit", new ParamDef());
        return defs;
    }
}
