package world.willfrog.alphafrogmicro.common.fetchcatalog;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实 classpath 目录（common/src/main/resources/fetch-catalog）的校验试跑报告测试。
 * <p>
 * 按负责人 2026-12-19 裁定口径，对 41 个数据文件逐个调用
 * {@link FetchCatalogConfigLoader#collectBlockingIssues(String, FetchDataTypeConfig)} 与
 * {@link FetchCatalogConfigLoader#collectValidationWarnings(String, FetchDataTypeConfig)}，
 * 统计并打印：跑过的数据文件数、检查的模板总数（taskVariant + taskSetVariant）、
 * 被判为坏定义（blocking）的模板数、warning 总数与逐条明细（按 dataType 打印）。
 * </p>
 * <p>
 * 断言：文件数为 41、blocking 坏定义模板数为 0；<b>不断言 warnings 为空</b>
 * （当前真实目录已知有悬空 expandParam 等只告警问题）。本测试只读资源目录，不修改任何 fetch-catalog JSON，
 * 也不启动 Spring 上下文。
 * </p>
 */
class FetchCatalogValidationReportTest {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    @Test
    void report_blockingAndWarningsAcrossRealCatalog() throws Exception {
        FetchCatalogIndex index;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("fetch-catalog/catalog-index.json")) {
            assertNotNull(in, "classpath 下应存在 fetch-catalog/catalog-index.json");
            index = MAPPER.readValue(in, FetchCatalogIndex.class);
        }
        assertNotNull(index, "catalog-index.json 应能解析");
        assertNotNull(index.getDataTypes(), "catalog-index.json 应包含 dataTypes 列表");

        FetchCatalogConfigLoader inspector = new FetchCatalogConfigLoader();
        int loadedCount = 0;
        int totalTemplates = 0;
        int totalWarnings = 0;
        int totalBlockingIssues = 0;
        Set<String> blockedTemplateKeys = new LinkedHashSet<>();
        List<String> detailLines = new ArrayList<>();

        for (FetchCatalogIndex.DataTypeEntry entry : index.getDataTypes()) {
            String name = entry.getName();
            String file = entry.getFile();
            FetchDataTypeConfig config;
            try (InputStream in = getClass().getClassLoader().getResourceAsStream(file)) {
                assertNotNull(in, "classpath 下应存在目录文件: " + file);
                config = MAPPER.readValue(in, FetchDataTypeConfig.class);
            }
            assertNotNull(config, "目录文件应能解析为配置对象: " + file);
            loadedCount++;

            int taskVariantCount = config.getTaskVariants() == null ? 0 : config.getTaskVariants().size();
            int taskSetVariantCount = config.getTaskSetVariants() == null ? 0 : config.getTaskSetVariants().size();
            int templateCount = taskVariantCount + taskSetVariantCount;
            totalTemplates += templateCount;

            List<String> blocking = inspector.collectBlockingIssues(name, config);
            List<String> warnings = inspector.collectValidationWarnings(name, config);
            totalBlockingIssues += blocking.size();
            totalWarnings += warnings.size();

            // blocking 消息形如 "[dataType=xxx taskVariant subType=N] ..."，
            // 用前缀区分被判定为坏定义的模板（同一模板可能有多个 blocking 参数，只计一个模板）。
            Set<String> blockedInConfig = new LinkedHashSet<>();
            for (String issue : blocking) {
                int end = issue.indexOf(']');
                String prefix = end >= 0 ? issue.substring(0, end + 1) : issue;
                blockedTemplateKeys.add(name + "|" + prefix);
                blockedInConfig.add(prefix);
            }

            detailLines.add("[catalog-validation-report] dataType=" + name
                    + " file=" + file
                    + " templates=" + templateCount
                    + " blockingTemplates=" + blockedInConfig.size()
                    + " warnings=" + warnings.size());
            for (String issue : blocking) {
                detailLines.add("  [blocking] " + issue);
            }
            for (String warning : warnings) {
                detailLines.add("  [warn] " + warning);
            }
        }

        for (String line : detailLines) {
            System.out.println(line);
        }
        System.out.println("[catalog-validation-report] dataFiles=" + loadedCount
                + " templates=" + totalTemplates
                + " blockingTemplates=" + blockedTemplateKeys.size()
                + " blockingIssues=" + totalBlockingIssues
                + " warnings=" + totalWarnings);

        // 真实目录断言：文件数 41（原 38 个加上分红、涨跌停、曾用名），blocking 坏定义模板数必须为 0；
        // 不断言 warnings 为空，只输出统计数字与逐条明细。
        assertEquals(41, loadedCount, "真实目录应加载 41 个数据文件");
        assertEquals(41, index.getDataTypes().size(), "catalog-index.json 应声明 41 个数据类型");
        assertEquals(0, blockedTemplateKeys.size(),
                "真实目录不应有 blocking（fixed 又出现在 requiredParams）坏定义模板，实际: " + blockedTemplateKeys);
        assertEquals(0, totalBlockingIssues, "真实目录不应有 blocking 问题");
        assertTrue(totalTemplates > 0, "检查的模板总数应大于 0");
    }
}
