package world.willfrog.agent.platform.skill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 校验技能目录、目录索引、技能提示词提示词集合与登记表之间保持一致。
 *
 * <p>技能文件一一对应关系：{@code agent_skills} 根下只有 README 与六个领域目录；每个领域入口为 SKILL.md，
 * 方法原文与知识库逐字节一致；目录索引写入基线提示词后得到技能形态的提示词；登记表记录根目录下每个文件的大小与哈希。</p>
 */
class SkillCatalogIndexConsistencyTest {

    private static final String SKILL_ROOT_REL = "agentPlatformShared/src/main/resources/agent_skills";
    private static final String MANIFEST_REL = "agentPlatformShared/src/main/resources/agent_skills_manifest.json";
    private static final String FIXTURE_DIR_REL =
            "agentPlatformShared/src/test/resources/prompt-fixtures/skill-prompt-sets";
    private static final String BASELINE_REL = FIXTURE_DIR_REL + "/agentRunSystemPrompt.baseline.txt";
    private static final String INDEX_REL = FIXTURE_DIR_REL + "/skill-catalog-index.txt";
    private static final String SKILL_PROMPT_REL = FIXTURE_DIR_REL + "/agentRunSystemPrompt.skill.txt";
    private static final String METHODS_SOURCE_REL =
            "agentToolsShared/src/main/resources/finance/method-knowledge/v1";
    private static final String BASELINE_SHA256 =
            "991bb00bc0fe68bb730f7ec20292612995beb7b9a63afdb3ab15a3863d086953";

    private static final String INDEX_TEXT =
            "先读再查 /sandbox/skills/<目录>/SKILL.md：stock-index-market、fund-share-adj、financial-reports、"
                    + "announcement-research-news、finance-methods、data-assets-transfer。"
                    + "业务数据统一用 queryBusinessData（能力名+参数对象+输出文件名）。";

    private static final List<String> SKILL_DIRS = List.of(
            "stock-index-market",
            "fund-share-adj",
            "financial-reports",
            "announcement-research-news",
            "finance-methods",
            "data-assets-transfer");

    private static final List<String> METHOD_FILE_NAMES = List.of(
            "ah_premium.md",
            "annualized_volatility.md",
            "cagr.md",
            "cb_daily_return.md",
            "cb_premium.md",
            "dividend_yield.md",
            "drawdown_sortino_calmar.md",
            "dupont_roe.md",
            "etf_adj_return.md",
            "forward_pe_peg.md",
            "free_float_turnover.md",
            "fund_accum_nav_return.md",
            "index_pe_pb.md",
            "moving_average.md",
            "price_momentum.md",
            "price_to_book.md",
            "rolling_pe.md",
            "sharpe_ratio.md");

    private static final String MARKET_DB_REFUSAL = "管理员专属能力，无权限时返回拒绝";

    @Test
    void skillRoot_shouldContainOnlyReadmeAndSixDomainDirectories() throws Exception {
        Path root = skillRoot();
        assertTrue(Files.isDirectory(root), "技能根目录不存在: " + root);

        List<String> entries;
        try (Stream<Path> stream = Files.list(root)) {
            entries = stream.map(path -> path.getFileName().toString()).sorted().toList();
        }
        for (String entry : entries) {
            assertFalse(entry.startsWith("."),
                    "技能根目录发现隐藏文件或隐藏目录 `" + entry + "`，macOS 的 .DS_Store 等隐藏文件必须删除后再提交");
        }

        List<String> expected = new ArrayList<>();
        expected.add("README.md");
        expected.addAll(SKILL_DIRS);
        expected.sort(String::compareTo);
        assertEquals(expected, entries, "技能根目录只能包含 README.md 与六个领域目录");

        for (String dir : SKILL_DIRS) {
            assertTrue(Files.isDirectory(root.resolve(dir)), dir + " 必须是目录");
        }
        Path readme = root.resolve("README.md");
        assertTrue(Files.isRegularFile(readme), "README.md 必须存在");
        assertTrue(Files.size(readme) > 0, "README.md 不能为空");

        assertTrue(Files.notExists(root.resolve("agent_skills_manifest.json")),
                "manifest 必须放在技能根之外，不能放进 agent_skills 目录");
        assertTrue(Files.isRegularFile(repositoryRoot().resolve(MANIFEST_REL)),
                "缺少技能目录登记表 " + MANIFEST_REL);
    }

    @Test
    void eachDomain_shouldHaveNonEmptySkillFileAndExpectedReferences() throws Exception {
        Path root = skillRoot();
        Map<String, List<String>> expectedFiles = expectedSkillFiles();
        for (String dir : SKILL_DIRS) {
            Path skill = root.resolve(dir).resolve("SKILL.md");
            assertTrue(Files.isRegularFile(skill), dir + "/SKILL.md 必须存在");
            String content = Files.readString(skill, StandardCharsets.UTF_8);
            assertFalse(content.isBlank(), dir + "/SKILL.md 不能为空");
            assertTrue(content.contains("queryBusinessData"), dir + "/SKILL.md 必须说明统一入口 queryBusinessData");
            assertTrue(content.contains("## 何时使用"), dir + "/SKILL.md 必须包含「何时使用」小节");
            assertTrue(content.contains("## 调用示例"), dir + "/SKILL.md 必须包含「调用示例」小节");
            assertTrue(content.contains("## 参考片段"), dir + "/SKILL.md 必须包含「参考片段」小节");

            for (String rel : expectedFiles.get(dir)) {
                Path file = root.resolve(rel);
                assertTrue(Files.isRegularFile(file), "缺少参考文件: " + rel);
                assertTrue(Files.size(file) > 0, "参考文件不能为空: " + rel);
            }

            List<String> actualFiles = listRelativeFiles(root).stream()
                    .filter(path -> path.startsWith(dir + "/"))
                    .toList();
            assertEquals(expectedFiles.get(dir), actualFiles,
                    dir + " 下的文件清单与预期不一致，多出或缺少文件都需要同步更新技能目录");
        }
    }

    @Test
    void skillDocuments_shouldRespectLineBudget() throws Exception {
        Path root = skillRoot();
        for (String dir : SKILL_DIRS) {
            long lines = Files.readAllLines(root.resolve(dir).resolve("SKILL.md"), StandardCharsets.UTF_8).size();
            if ("financial-reports".equals(dir)) {
                assertTrue(lines >= 100 && lines <= 150,
                        dir + "/SKILL.md 行数应在 100~150 之间，当前为 " + lines);
            } else {
                assertTrue(lines >= 150 && lines <= 350,
                        dir + "/SKILL.md 行数应在 150~350 之间，当前为 " + lines);
            }
        }
        for (String reference : List.of(
                "stock-index-market/references/advanced_market_data.md",
                "stock-index-market/references/dataset_fields.md",
                "fund-share-adj/references/fund_nav_fields.md",
                "finance-methods/references/troubleshooting.md",
                "data-assets-transfer/references/dataset_manifest.md",
                "data-assets-transfer/references/python_sandbox.md",
                "data-assets-transfer/references/execute_python_tips.md")) {
            long lines = Files.readAllLines(root.resolve(reference), StandardCharsets.UTF_8).size();
            assertTrue(lines >= 150 && lines <= 350,
                    reference + " 行数应在 150~350 之间，当前为 " + lines);
        }
    }

    @Test
    void catalogIndex_shouldMatchExpectedTextAndConstraints() throws Exception {
        Path index = repositoryRoot().resolve(INDEX_REL);
        assertTrue(Files.isRegularFile(index), "缺少目录索引文件: " + INDEX_REL);
        String indexFileText = Files.readString(index, StandardCharsets.UTF_8);
        assertEquals(INDEX_TEXT + "\n", indexFileText,
                "skill-catalog-index.txt 正文必须与预期索引逐字符一致（文件末尾保留一个换行）");

        int length = INDEX_TEXT.length();
        assertTrue(length >= 100 && length <= 200,
                "索引文本长度必须在 Java String.length() 的 100~200 字符范围内，当前为 " + length);
        assertTrue(INDEX_TEXT.contains("/sandbox/skills/<目录>/SKILL.md"),
                "索引需要给出技能入口路径模板 /sandbox/skills/<目录>/SKILL.md");
        String dirList = String.join("、", SKILL_DIRS);
        assertTrue(INDEX_TEXT.contains(dirList),
                "索引需要依次列出六个技能目录，且不能包含多余目录: " + dirList);
        for (String dir : SKILL_DIRS) {
            assertTrue(INDEX_TEXT.contains(dir), "索引缺少技能目录名: " + dir);
        }

        Set<String> referencedPlaceholders = new LinkedHashSet<>();
        Matcher matcher = Pattern.compile("/sandbox/skills/([^/]+)/SKILL\\.md").matcher(INDEX_TEXT);
        while (matcher.find()) {
            referencedPlaceholders.add(matcher.group(1));
        }
        assertEquals(Set.of("<目录>"), referencedPlaceholders,
                "索引只能使用 /sandbox/skills/<目录>/SKILL.md 这一处路径模板，不能写多余目录路径");
        assertTrue(INDEX_TEXT.contains("先读"), "索引需要说明先读技能文档");
        assertTrue(INDEX_TEXT.contains("queryBusinessData（能力名+参数对象+输出文件名）"),
                "索引需要说明业务数据统一调用方式");
    }

    @Test
    void financeMethodsReferences_shouldBeByteIdenticalToKnowledgeBase() throws Exception {
        Path root = repositoryRoot();
        Path methodsDir = root.resolve(SKILL_ROOT_REL).resolve("finance-methods/references/methods");
        Path sourceDir = root.resolve(METHODS_SOURCE_REL);
        assertTrue(Files.isDirectory(methodsDir), "缺少 finance-methods/references/methods 目录");
        assertTrue(Files.isDirectory(sourceDir), "缺少方法知识库目录: " + METHODS_SOURCE_REL);

        assertEquals(18, METHOD_FILE_NAMES.size());
        List<String> expectedNames = METHOD_FILE_NAMES.stream().sorted().toList();
        assertEquals(expectedNames, listFileNames(methodsDir),
                "finance-methods/references/methods 必须正好包含 18 篇同名方法文档，不能多也不能少");
        List<String> sourceMdNames = listFileNames(sourceDir).stream()
                .filter(name -> name.endsWith(".md"))
                .toList();
        assertEquals(expectedNames, sourceMdNames,
                "方法知识库的 md 文件清单必须与技能目录中的 18 篇方法文档一致");

        for (String name : expectedNames) {
            Path target = methodsDir.resolve(name);
            Path source = sourceDir.resolve(name);
            byte[] targetBytes = Files.readAllBytes(target);
            byte[] sourceBytes = Files.readAllBytes(source);
            assertArrayEquals(sourceBytes, targetBytes, name + " 与知识库原文件不逐字节一致");
            assertEquals(sha256(sourceBytes), sha256(targetBytes), name + " 的 SHA-256 不一致");
        }
    }

    @Test
    void manifest_shouldMatchDiskFilesSizesAndHashes() throws Exception {
        Path root = repositoryRoot();
        Path skillRoot = skillRoot();
        Path manifestPath = root.resolve(MANIFEST_REL);
        assertTrue(Files.isRegularFile(manifestPath), "缺少技能目录登记表: " + MANIFEST_REL);

        JsonNode manifest = new ObjectMapper().readTree(Files.readString(manifestPath, StandardCharsets.UTF_8));
        assertEquals(1, manifest.path("manifest_version").asInt(), "manifest_version 必须为 1");
        assertEquals(SKILL_ROOT_REL, manifest.path("skill_root").asText(), "skill_root 路径不正确");

        JsonNode readme = manifest.path("readme");
        assertTrue(readme.isObject(), "manifest 缺少 readme 记录");
        assertEquals("README.md", readme.path("path").asText(), "README 路径不正确");
        assertFileEntry(skillRoot.resolve("README.md"), readme, "README.md");
        assertFalse(readme.path("summary").asText().isBlank(), "manifest 需要 README 摘要");

        JsonNode skills = manifest.path("skills");
        assertTrue(skills.isArray(), "manifest 的 skills 必须是数组");
        assertEquals(SKILL_DIRS.size(), skills.size(), "manifest 必须正好登记六个技能目录");

        List<String> manifestDirs = new ArrayList<>();
        Map<String, List<String>> manifestFiles = new LinkedHashMap<>();
        for (JsonNode skill : skills) {
            String name = skill.path("name").asText();
            manifestDirs.add(name);
            JsonNode files = skill.path("files");
            assertTrue(files.isArray() && !files.isEmpty(), name + " 的文件列表不能为空");
            List<String> paths = new ArrayList<>();
            for (JsonNode file : files) {
                String rel = file.path("path").asText();
                assertFalse(rel.isBlank(), name + " 存在空白文件路径");
                assertFalse(rel.startsWith("/"), "manifest 文件路径必须是相对技能根目录的相对路径: " + rel);
                assertFalse(rel.contains(".."), "manifest 文件路径不能包含 ..: " + rel);
                assertFalse(paths.contains(rel), "manifest 中文件重复登记: " + rel);
                Path onDisk = skillRoot.resolve(rel);
                assertTrue(Files.isRegularFile(onDisk), "manifest 登记了不存在的文件: " + rel);
                assertFileEntry(onDisk, file, rel);
                paths.add(rel);
            }
            manifestFiles.put(name, paths);
        }
        assertEquals(SKILL_DIRS, manifestDirs, "manifest 技能目录顺序与清单不一致");

        Map<String, List<String>> expectedFiles = expectedSkillFiles();
        for (String dir : SKILL_DIRS) {
            assertEquals(expectedFiles.get(dir), manifestFiles.get(dir),
                    dir + " 在 manifest 中的文件清单与预期不一致");
        }

        List<String> diskFiles = listRelativeFiles(skillRoot).stream()
                .filter(path -> !path.equals("README.md"))
                .sorted()
                .toList();
        List<String> listedFiles = manifestFiles.values().stream()
                .flatMap(List::stream)
                .sorted()
                .toList();
        assertEquals(diskFiles, listedFiles, "manifest 必须覆盖技能根下全部文件且不能多列或漏列");

        JsonNode indexNode = manifest.path("catalog_index");
        assertTrue(indexNode.isObject(), "manifest 缺少 catalog_index 记录");
        assertEquals(INDEX_REL, indexNode.path("path").asText(), "catalog_index 路径不正确");
        assertEquals(INDEX_TEXT, indexNode.path("text").asText(), "manifest 中的索引文本与预期不一致");
        assertEquals(INDEX_TEXT.length(), indexNode.path("chars").asInt(), "manifest 中的索引字符数不正确");
        assertEquals(INDEX_TEXT + "\n", Files.readString(root.resolve(INDEX_REL), StandardCharsets.UTF_8),
                "manifest 记录的索引文本必须与实际索引文件一致");
    }

    @Test
    void skillPromptFixture_shouldEqualBaselinePlusDoubleNewlinePlusCatalogIndex() throws Exception {
        Path root = repositoryRoot();
        Path baselinePath = root.resolve(BASELINE_REL);
        Path indexPath = root.resolve(INDEX_REL);
        Path skillPromptPath = root.resolve(SKILL_PROMPT_REL);
        assertTrue(Files.isRegularFile(baselinePath), "缺少基线提示词文件: " + BASELINE_REL);
        assertTrue(Files.isRegularFile(indexPath), "缺少目录索引文件: " + INDEX_REL);
        assertTrue(Files.isRegularFile(skillPromptPath), "缺少技能形态提示词文件: " + SKILL_PROMPT_REL);

        byte[] baselineBytes = Files.readAllBytes(baselinePath);
        assertEquals(BASELINE_SHA256, sha256(baselineBytes), "基线提示词文件正文被修改过，禁止改动基线文件");

        String baseline = new String(baselineBytes, StandardCharsets.UTF_8);
        String indexFileText = Files.readString(indexPath, StandardCharsets.UTF_8);
        String skillPrompt = Files.readString(skillPromptPath, StandardCharsets.UTF_8);
        assertEquals(baseline + "\n\n" + indexFileText, skillPrompt,
                "agentRunSystemPrompt.skill.txt 必须严格等于基线正文 + 两个换行 + skill-catalog-index.txt 整体内容");
        assertTrue(skillPrompt.startsWith(baseline), "技能形态提示词必须以基线正文开头");
        assertEquals(baseline.length() + 2 + indexFileText.length(), skillPrompt.length(),
                "技能形态提示词长度必须等于基线 + 分隔换行 + 索引长度");
    }

    @Test
    void legacyPromptDirectories_shouldContainNoAddedRegularFiles() throws Exception {
        Path root = repositoryRoot();
        for (String rel : List.of(
                "agentPlatformShared/src/main/resources/prompts",
                "agentLangchainService/config/prompts")) {
            Path dir = root.resolve(rel);
            if (Files.notExists(dir)) {
                continue;
            }
            List<Path> regularFiles = new ArrayList<>();
            try (Stream<Path> stream = Files.walk(dir)) {
                stream.filter(Files::isRegularFile).sorted().forEach(regularFiles::add);
            }
            assertEquals(List.of(), regularFiles, rel + " 下不允许新增提示词文件");
        }
    }

    @Test
    void stockSkill_marketDbSection_shouldOnlyContainRefusalStatement() throws Exception {
        Path stockSkill = skillRoot().resolve("stock-index-market/SKILL.md");
        String content = Files.readString(stockSkill, StandardCharsets.UTF_8);
        assertTrue(content.contains(MARKET_DB_REFUSAL), "stock-index-market/SKILL.md 缺少行情库能力的拒绝说明");

        int headingIndex = content.indexOf("### market_db_query");
        assertTrue(headingIndex >= 0, "缺少 ### market_db_query 小节");
        int bodyStart = content.indexOf('\n', headingIndex);
        assertTrue(bodyStart >= 0, "market_db_query 小节格式不正确");
        bodyStart++;
        int nextHeading = content.indexOf("\n#", bodyStart);
        String sectionBody = (nextHeading < 0 ? content.substring(bodyStart) : content.substring(bodyStart, nextHeading + 1))
                .strip();
        assertEquals(MARKET_DB_REFUSAL, sectionBody,
                "market_db_query 小节只能写「" + MARKET_DB_REFUSAL + "」，不能写表名、列名、字段语义或查询步骤");

        String lower = sectionBody.toLowerCase(java.util.Locale.ROOT);
        for (String forbidden : List.of(
                "sql", "product_tier", "trade_date", "amount", "information_schema",
                "select", "where", "表名", "列名", "字段", "table", "column", "database", "|")) {
            assertFalse(lower.contains(forbidden),
                    "market_db_query 小节不能出现行情库实现细节: " + forbidden);
        }
        long marketDbMentions = content.lines().filter(line -> line.contains("market_db_query")).count();
        assertTrue(marketDbMentions >= 2, "stock-index-market/SKILL.md 应在能力表与详情中说明 market_db_query");
    }

    private static Path skillRoot() {
        return repositoryRoot().resolve(SKILL_ROOT_REL);
    }

    private static Map<String, List<String>> expectedSkillFiles() {
        Map<String, List<String>> expected = new LinkedHashMap<>();
        expected.put("stock-index-market", sorted(
                "stock-index-market/SKILL.md",
                "stock-index-market/references/advanced_market_data.md",
                "stock-index-market/references/dataset_fields.md"));
        expected.put("fund-share-adj", sorted(
                "fund-share-adj/SKILL.md",
                "fund-share-adj/references/fund_nav_fields.md"));
        expected.put("financial-reports", sorted(
                "financial-reports/SKILL.md"));
        expected.put("announcement-research-news", sorted(
                "announcement-research-news/SKILL.md"));

        List<String> financeMethods = new ArrayList<>();
        financeMethods.add("finance-methods/SKILL.md");
        for (String method : METHOD_FILE_NAMES) {
            financeMethods.add("finance-methods/references/methods/" + method);
        }
        financeMethods.add("finance-methods/references/troubleshooting.md");
        expected.put("finance-methods", sorted(financeMethods.toArray(String[]::new)));

        expected.put("data-assets-transfer", sorted(
                "data-assets-transfer/SKILL.md",
                "data-assets-transfer/references/dataset_manifest.md",
                "data-assets-transfer/references/python_sandbox.md",
                "data-assets-transfer/references/execute_python_tips.md"));
        return expected;
    }

    private static List<String> sorted(String... values) {
        return Stream.of(values).sorted().toList();
    }

    private static List<String> listFileNames(Path dir) throws Exception {
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.filter(Files::isRegularFile)
                    .map(path -> path.getFileName().toString())
                    .sorted()
                    .toList();
        }
    }

    private static List<String> listRelativeFiles(Path root) throws Exception {
        try (Stream<Path> stream = Files.walk(root)) {
            return stream.filter(Files::isRegularFile)
                    .map(path -> root.relativize(path).toString().replace('\\', '/'))
                    .sorted()
                    .toList();
        }
    }

    private static void assertFileEntry(Path diskFile, JsonNode entry, String label) throws Exception {
        assertTrue(Files.isRegularFile(diskFile), "登记的文件不存在: " + label);
        byte[] bytes = Files.readAllBytes(diskFile);
        assertEquals(bytes.length, entry.path("size").asLong(), label + " 的大小与磁盘不一致");
        String expectedHash = entry.path("sha256").asText();
        assertTrue(expectedHash.matches("[0-9a-f]{64}"), label + " 的 sha256 必须是 64 位小写十六进制");
        assertEquals(sha256(bytes), expectedHash, label + " 的 SHA-256 与磁盘内容不一致");
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("当前运行环境不支持 SHA-256", e);
        }
    }

    private static Path repositoryRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isDirectory(current.resolve("agentPlatformShared"))
                    && Files.isDirectory(current.resolve("agentLangchainService"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("找不到仓库根目录");
    }
}
