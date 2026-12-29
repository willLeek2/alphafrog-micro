package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.mapping.SqlCommandType;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 形态锁定（form_experiment）与使用上报相关的 AgentRunMapper SQL 文本与参数绑定断言。
 * 本机不连数据库：解析映射文件得到 BoundSql，只检查 SQL 文本、参数映射与迁移脚本合同。
 */
class AgentRunFormSqlTest {

    private static final String MAPPER_RESOURCE = "mapper/AgentRunMapper.xml";
    private static final String MAPPER_PATH = "agentPlatformShared/src/main/resources/mapper/AgentRunMapper.xml";
    private static final String STATUS_FILTER =
            "status IN ('COMPLETED', 'PARTIAL', 'FAILED', 'CANCELED', 'EXPIRED')";
    private static final String USAGE_STATUS_FILTER =
            "ext -> 'form_experiment' ->> 'usage_status' IN ('PENDING', 'UNCONFIRMED')";
    private static final String ROOT_RUN_FILTER =
            "COALESCE(ext ->> 'child_run', '') <> 'true'";
    private static final String ROOT_RUN_ID_FILTER =
            "(COALESCE(ext ->> 'root_run_id', '') = '' OR ext ->> 'root_run_id' = id::text)";

    private static final String XML = readMapperXml();
    private static final Configuration CONFIGURATION = loadConfiguration();
    private static final String STATEMENT_PREFIX = AgentRunMapper.class.getName() + ".";

    private static final Map<String, Set<String>> EXPECTED_PARAMS = Map.ofEntries(
            Map.entry("updateExt", Set.of("id", "userId", "ext")),
            Map.entry("confirmFormExperiment", Set.of("id", "userId", "bindingJson",
                    "formExperimentJson", "promptBusinessName", "debugOverrideJson", "allowedToolsJson")),
            Map.entry("confirmFormExperimentUsage", Set.of("id", "userId", "usageAttemptId",
                    "formPatchJson", "firstAttemptAt")),
            Map.entry("markUsageFirstAttempt", Set.of("id", "userId", "usageAttemptId", "firstAttemptAt")),
            Map.entry("markUnacceptedCreateFailed", Set.of("id", "userId", "reason")),
            Map.entry("markUnacceptedCreateFailedIfPending", Set.of("id", "userId", "reason")),
            Map.entry("markFormCreateAccepted", Set.of("id", "userId")),
            Map.entry("selectRootsWithPendingFormUsage", Set.of("limit", "usageWindowStart")),
            Map.entry("countExpiredPendingFormUsage", Set.of("usageWindowStart")));

    @Test
    void formStatementsAreRegisteredInNamespaceAndBindAllDeclaredParameters() throws Exception {
        Document document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(new ByteArrayInputStream(XML.getBytes(StandardCharsets.UTF_8)));
        assertThat(document.getDocumentElement().getAttribute("namespace"))
                .isEqualTo(AgentRunMapper.class.getName());

        for (String statement : EXPECTED_PARAMS.keySet()) {
            String fullName = STATEMENT_PREFIX + statement;
            assertThat(CONFIGURATION.hasStatement(fullName))
                    .as("命名空间里缺少语句 " + fullName)
                    .isTrue();

            MappedStatement mapped = CONFIGURATION.getMappedStatement(fullName);
            boolean isQuery = statement.startsWith("select") || statement.startsWith("count");
            assertThat(mapped.getSqlCommandType())
                    .as(statement + " 的语句类型")
                    .isEqualTo(isQuery ? SqlCommandType.SELECT : SqlCommandType.UPDATE);

            assertThat(declaredParamNames(statement))
                    .as(statement + " 方法声明的 @Param 名")
                    .containsExactlyInAnyOrderElementsOf(EXPECTED_PARAMS.get(statement));

            BoundSql bound = mapped.getBoundSql(sampleParams(statement));
            // 同一参数可在多个 SQL 分支复用（例如 updateExt、confirmFormExperiment 的 CASE 分支），
            // 因此按去重后的参数名核对声明，再逐占位符核对绑定数量。
            assertThat(bound.getParameterMappings())
                    .as(statement + " 的 SQL 参数映射（按去重后的参数名）")
                    .extracting(ParameterMapping::getProperty)
                    .containsOnlyElementsOf(EXPECTED_PARAMS.get(statement))
                    .containsAll(EXPECTED_PARAMS.get(statement));
            assertThat(countOccurrences(bound.getSql(), "?"))
                    .as(statement + " 的占位符数量与参数映射数量一致")
                    .isEqualTo(bound.getParameterMappings().size());
        }
    }

    @Test
    void updateExtProtectsFormLockKeysInBothBranches() {
        String sql = normalizedSql("updateExt", sampleParams("updateExt"));

        assertThat(sql).contains("CASE WHEN ext -> 'experiment_context' IS NOT NULL THEN");
        // 有 experiment_context 分支：四个新增锁定键都从新 ext 剔除。
        assertThat(sql).contains(
                "CAST(? AS jsonb) - 'experiment_context' - 'prompt_selection' - 'prompt_reference_date'"
                        + " - 'prompt_overlay_freeze' - 'form_experiment' - 'prompt_business_name'"
                        + " - 'debug_override' - 'form_create_state')");
        // 无 experiment_context 分支：同样剔除四个新增锁定键。
        assertThat(sql).contains(
                "ELSE (CAST(? AS jsonb) - 'form_experiment'"
                        + " - 'prompt_business_name' - 'debug_override' - 'form_create_state') END)");
        // 既有保护放在 CASE 结束后，对所有分支生效（旧 ext 没有该键时，新 ext 也不能把它写进去）。
        assertThat(sql).contains("END) - 'prompt_set_experiment_id')");
        assertThat(countOccurrences(sql, "- 'prompt_set_experiment_id'"))
                .as("prompt_set_experiment_id 的剔除只出现一次，且作用于 CASE 整体")
                .isEqualTo(1);
        assertThat(countOccurrences(sql,
                "- 'form_experiment' - 'prompt_business_name' - 'debug_override' - 'form_create_state')"))
                .as("有/无 experiment_context 两条分支都要剔除四个锁定键")
                .isEqualTo(2);

        for (String key : List.of("form_experiment", "prompt_business_name", "debug_override",
                "form_create_state")) {
            assertThat(countOccurrences(sql,
                    "CASE WHEN ext -> '" + key + "' IS NOT NULL THEN jsonb_build_object('" + key + "',"
                            + " ext -> '" + key + "') ELSE '{}'::jsonb END"))
                    .as("旧 ext 的 " + key + " 必须原样拼回")
                    .isEqualTo(1);
            assertThat(sql)
                    .as("不得用新 ext 的值覆盖 " + key)
                    .doesNotContain("jsonb_build_object('" + key + "', CAST(");
        }
        assertThat(sql).contains("WHERE id = ? AND user_id = ?");
    }

    @Test
    void confirmFormExperimentRewritesFormExperimentWithGuardedOptionalKeys() {
        String sql = normalizedSql("confirmFormExperiment", sampleParams("confirmFormExperiment"));

        assertThat(sql).contains("UPDATE alphafrog_agent_run SET ext = ( SELECT COALESCE(jsonb_object_agg(k, v),"
                + " '{}'::jsonb) FROM jsonb_each(ext) AS e(k, v) WHERE NOT ( k = 'form_experiment'");
        assertThat(sql).contains("OR (k = 'allowed_tools' AND NULLIF(?, '') IS NOT NULL)");
        assertThat(sql).contains("OR (k = 'debug_override' AND NULLIF(?, '') IS NOT NULL)");
        assertThat(sql).contains("OR (k = 'prompt_business_name' AND NULLIF(?, '') IS NOT NULL)");
        assertThat(sql).contains("|| jsonb_build_object('form_experiment', CAST(? AS jsonb))");
        assertThat(sql).contains("CASE WHEN NULLIF(?, '') IS NOT NULL THEN jsonb_build_object("
                + "'prompt_business_name', to_jsonb(CAST(? AS text))) ELSE '{}'::jsonb END");
        assertThat(sql).contains("CASE WHEN NULLIF(?, '') IS NOT NULL THEN jsonb_build_object("
                + "'debug_override', CAST(? AS jsonb)) ELSE '{}'::jsonb END");
        assertThat(sql).contains("CASE WHEN NULLIF(?, '') IS NOT NULL THEN jsonb_build_object("
                + "'allowed_tools', CAST(? AS jsonb)) ELSE '{}'::jsonb END");

        // 写入守卫：只有仍为 RECEIVED、绑定未变、form_experiment 尚未写或内容相同的运行才会被更新。
        assertThat(sql).contains("WHERE id = ? AND user_id = ? AND status = 'RECEIVED'");
        assertThat(sql).contains("AND ext -> 'experiment_context' = CAST(? AS jsonb)");
        assertThat(sql).contains(
                "AND (ext -> 'form_experiment' IS NULL OR ext -> 'form_experiment' = CAST(? AS jsonb))");
        assertThat(sql).contains("updated_at = CURRENT_TIMESTAMP");

        // 三个可选键都不会出现「写 null」或「无守卫地删旧键」。
        assertThat(sql).doesNotContain("'prompt_business_name': null");
        assertThat(sql).doesNotContain("'prompt_business_name', NULL");
        assertThat(sql).doesNotContain("jsonb_build_object('prompt_business_name', CAST(");
        assertThat(sql).doesNotContain("jsonb_build_object('prompt_business_name', NULL");
        assertThat(sql).doesNotContain("jsonb_build_object('debug_override', NULL");
        assertThat(sql).doesNotContain("jsonb_build_object('allowed_tools', NULL");
        assertThat(sql).doesNotContain("k = 'form_experiment' AND");
        assertThat(sql).doesNotContain("k = 'allowed_tools' OR");
        assertThat(sql).doesNotContain("k = 'debug_override' OR");
        assertThat(sql).doesNotContain("k = 'prompt_business_name' OR");

        String segment = xmlSegment(XML, "<update id=\"confirmFormExperiment\">", "</update>");
        assertThat(segment).doesNotContain("\"prompt_business_name\": null");
    }

    @Test
    void confirmFormExperimentOptionalParamsAreGuardedByNullIf() {
        String sql = normalizedSql("confirmFormExperiment", sampleParams("confirmFormExperiment"));

        // 剔除旧键的每个可选键分支都必须带 NULLIF(?, '') IS NOT NULL 守卫：
        // 参数为 null 或空串时条件为假，旧键保留在 jsonb_object_agg 结果里。
        Matcher removal = Pattern.compile(
                "OR \\(k = '([a-z_]+)'( AND NULLIF\\(\\?, ''\\) IS NOT NULL)?\\)").matcher(sql);
        List<String> removalKeys = new ArrayList<>();
        while (removal.find()) {
            removalKeys.add(removal.group(1));
            assertThat(removal.group(2))
                    .as("可选键 " + removal.group(1) + " 的剔除必须带 NULLIF 守卫")
                    .isNotNull();
        }
        assertThat(removalKeys).containsExactly("allowed_tools", "debug_override", "prompt_business_name");
        // form_experiment 是无条件替换的锁定结构，不带可选守卫。
        assertThat(sql).contains("WHERE NOT ( k = 'form_experiment' OR (k = 'allowed_tools' AND NULLIF(?, '') IS NOT NULL)");

        // 写入新值的三个 CASE 都以 NULLIF(?, '') IS NOT NULL 为前提，否则拼 '{}'::jsonb 不写空值。
        Matcher writeCases = Pattern.compile(
                "CASE WHEN NULLIF\\(\\?, ''\\) IS NOT NULL THEN jsonb_build_object\\('([a-z_]+)'").matcher(sql);
        List<String> writeKeys = new ArrayList<>();
        while (writeCases.find()) {
            writeKeys.add(writeCases.group(1));
        }
        assertThat(writeKeys).containsExactly("prompt_business_name", "debug_override", "allowed_tools");
        assertThat(countOccurrences(sql, "CASE WHEN NULLIF(?, '') IS NOT NULL")).isEqualTo(3);
        assertThat(countOccurrences(sql, "NULLIF(?, '') IS NOT NULL")).isEqualTo(6);

        // 可选参数为 null 或空串时 SQL 文本不变（守卫全部写在 SQL 里，不依赖 XML 动态标签）。
        String withValues = boundSql("confirmFormExperiment", sampleParams("confirmFormExperiment")).getSql();
        Map<String, Object> nullOptional = params(
                "id", "run-1", "userId", "user-1", "bindingJson", "{}", "formExperimentJson", "{}",
                "promptBusinessName", null, "debugOverrideJson", null, "allowedToolsJson", null);
        Map<String, Object> emptyOptional = params(
                "id", "run-1", "userId", "user-1", "bindingJson", "{}", "formExperimentJson", "{}",
                "promptBusinessName", "", "debugOverrideJson", "", "allowedToolsJson", "");
        assertThat(boundSql("confirmFormExperiment", nullOptional).getSql()).isEqualTo(withValues);
        assertThat(boundSql("confirmFormExperiment", emptyOptional).getSql()).isEqualTo(withValues);

        String segment = xmlSegment(XML, "<update id=\"confirmFormExperiment\">", "</update>");
        assertThat(segment).doesNotContain("<if ").doesNotContain("<trim ").doesNotContain("<choose");
    }

    @Test
    void confirmFormExperimentUsageOnlyFillsFirstAttemptWhenOriginalEmpty() {
        String sql = normalizedSql("confirmFormExperimentUsage", sampleParams("confirmFormExperimentUsage"));

        assertThat(sql).contains("UPDATE alphafrog_agent_run SET ext = jsonb_set(ext, '{form_experiment}',"
                + " (ext -> 'form_experiment') || CAST(? AS jsonb)"
                + " || CASE WHEN NULLIF(ext -> 'form_experiment' ->> 'usage_first_attempt_at', '') IS NULL"
                + " THEN jsonb_build_object('usage_first_attempt_at', CAST(? AS text))"
                + " ELSE '{}'::jsonb END, true), updated_at = CURRENT_TIMESTAMP");
        assertThat(sql).contains("WHERE id = ? AND user_id = ?");
        assertThat(sql).contains("AND ext -> 'form_experiment' IS NOT NULL");
        assertThat(sql).contains("AND ext -> 'form_experiment' ->> 'usage_attempt_id' = ?");
        // 守卫检查的是库里原 ext 的首次尝试时间，而不是合并补丁后的值；
        // 原值非空时走 ELSE '{}'，后续重试不会覆盖 usage_first_attempt_at。
        assertThat(sql).doesNotContain("CAST(? AS jsonb) ->> 'usage_first_attempt_at'");
        assertThat(sql).contains("NULLIF(ext -> 'form_experiment' ->> 'usage_first_attempt_at', '') IS NULL");
        assertThat(sql).contains("ELSE '{}'::jsonb END");
    }

    @Test
    void markUsageFirstAttemptOnlyWritesWhenOriginalEmpty() {
        String sql = normalizedSql("markUsageFirstAttempt", sampleParams("markUsageFirstAttempt"));

        assertThat(sql).contains("UPDATE alphafrog_agent_run SET ext = jsonb_set(ext, '{form_experiment}',"
                + " (ext -> 'form_experiment') || jsonb_build_object('usage_first_attempt_at',"
                + " CAST(? AS text)), true), updated_at = CURRENT_TIMESTAMP");
        assertThat(sql).contains("WHERE id = ? AND user_id = ?");
        assertThat(sql).contains("AND ext -> 'form_experiment' IS NOT NULL");
        assertThat(sql).contains("AND ext -> 'form_experiment' ->> 'usage_attempt_id' = ?");
        assertThat(sql).contains(
                "AND NULLIF(ext -> 'form_experiment' ->> 'usage_first_attempt_at', '') IS NULL");
        assertThat(sql).doesNotContain("CASE WHEN");
    }

    @Test
    void markUnacceptedCreateFailedAlwaysWritesPrefixedReasonAndClearsCreateState() {
        String sql = normalizedSql("markUnacceptedCreateFailed", sampleParams("markUnacceptedCreateFailed"));
        String set = setClause(sql);
        String where = whereClause(sql);

        assertThat(set).contains("status = 'FAILED'");
        // 无条件写入固定前缀：不能包在 COALESCE(last_error, ...) 或 CASE 里，已有非空 last_error 时也要写前缀。
        assertThat(set).contains("last_error = CONCAT('unaccepted_create_closed:', ?)");
        assertThat(set).doesNotContain("COALESCE(last_error");
        assertThat(set).doesNotContain("NULLIF(last_error");
        assertThat(set).doesNotContain("CASE WHEN last_error");
        assertThat(set).doesNotContain("last_error = CASE");
        assertThat(set).contains("ext = ext - 'form_create_state'");
        assertThat(set).contains("updated_at = CURRENT_TIMESTAMP");

        assertThat(where).contains("id = ?");
        assertThat(where).contains("user_id = ?");
        assertThat(where).contains("status = 'RECEIVED'");
        // 通用语句只按状态条件关闭，不要求带 PENDING 标记（供失败路径与外部调用方使用）。
        assertThat(where).doesNotContain("form_create_state");
        assertThat(where).doesNotContain("PENDING");
    }

    @Test
    void markUnacceptedCreateFailedIfPendingRequiresPendingMarker() {
        String sql = normalizedSql(
                "markUnacceptedCreateFailedIfPending", sampleParams("markUnacceptedCreateFailedIfPending"));
        String set = setClause(sql);
        String where = whereClause(sql);

        // SET 子句与通用关闭语句完全一致。
        String generalSet = setClause(
                normalizedSql("markUnacceptedCreateFailed", sampleParams("markUnacceptedCreateFailed")));
        assertThat(set).isEqualTo(generalSet);
        assertThat(set).contains("last_error = CONCAT('unaccepted_create_closed:', ?)");
        assertThat(set).contains("ext = ext - 'form_create_state'");

        assertThat(where).contains("id = ?");
        assertThat(where).contains("user_id = ?");
        assertThat(where).contains("status = 'RECEIVED'");
        assertThat(where).contains("ext ->> 'form_create_state' = 'PENDING'");
    }

    @Test
    void markFormCreateAcceptedClearsMarkerOnlyForReceivedPending() {
        String sql = normalizedSql("markFormCreateAccepted", sampleParams("markFormCreateAccepted"));

        assertThat(sql).contains("UPDATE alphafrog_agent_run SET ext = ext - 'form_create_state',"
                + " updated_at = CURRENT_TIMESTAMP WHERE id = ? AND user_id = ?"
                + " AND status = 'RECEIVED' AND ext ->> 'form_create_state' = 'PENDING'");
        assertThat(sql).doesNotContain("last_error");
        assertThat(sql).doesNotContain("status = 'FAILED'");
    }

    @Test
    void selectRootsWithPendingFormUsageFiltersRootTerminalStatusAndTimeWindow() {
        Map<String, Object> sample = sampleParams("selectRootsWithPendingFormUsage");
        String sql = normalizedSql("selectRootsWithPendingFormUsage", sample);

        assertThat(sql).startsWith(
                "SELECT id, user_id, ext, updated_at FROM alphafrog_agent_run WHERE ");
        assertThat(sql).contains(STATUS_FILTER);
        assertThat(sql).contains("AND ext -> 'form_experiment' IS NOT NULL");
        assertThat(sql).contains("AND " + USAGE_STATUS_FILTER);
        assertThat(sql).contains("AND " + ROOT_RUN_FILTER);
        assertThat(sql).contains("AND " + ROOT_RUN_ID_FILTER);
        assertThat(sql).contains("AND (NULLIF(ext -> 'form_experiment' ->> 'usage_first_attempt_at', '') IS NULL"
                + " OR CAST(ext -> 'form_experiment' ->> 'usage_first_attempt_at' AS timestamptz)"
                + " >= CAST(? AS timestamptz))");
        assertThat(sql).contains("ORDER BY updated_at ASC LIMIT ?");

        BoundSql bound = boundSql("selectRootsWithPendingFormUsage", sample);
        assertThat(bound.getParameterMappings())
                .extracting(ParameterMapping::getProperty)
                .containsExactly("usageWindowStart", "limit");
        MappedStatement mapped = CONFIGURATION.getMappedStatement(
                STATEMENT_PREFIX + "selectRootsWithPendingFormUsage");
        assertThat(mapped.getResultMaps()).isNotEmpty();
        assertThat(mapped.getResultMaps().get(0).getId()).endsWith("AgentRunResultMap");
    }

    @Test
    void countExpiredPendingFormUsageCountsOnlyFixedExpiredRoots() {
        Map<String, Object> sample = sampleParams("countExpiredPendingFormUsage");
        String sql = normalizedSql("countExpiredPendingFormUsage", sample);

        assertThat(sql).startsWith("SELECT COUNT(*) FROM alphafrog_agent_run WHERE " + STATUS_FILTER);
        assertThat(sql).contains("AND ext -> 'form_experiment' IS NOT NULL");
        assertThat(sql).contains("AND " + USAGE_STATUS_FILTER);
        assertThat(sql).contains("AND " + ROOT_RUN_FILTER);
        assertThat(sql).contains("AND " + ROOT_RUN_ID_FILTER);
        assertThat(sql).contains(
                "AND NULLIF(ext -> 'form_experiment' ->> 'usage_first_attempt_at', '') IS NOT NULL");
        assertThat(sql).contains(
                "AND CAST(ext -> 'form_experiment' ->> 'usage_first_attempt_at' AS timestamptz)"
                        + " < CAST(? AS timestamptz)");
        assertThat(sql).doesNotContain("LIMIT");
        assertThat(sql).doesNotContain("ORDER BY");

        BoundSql bound = boundSql("countExpiredPendingFormUsage", sample);
        assertThat(bound.getParameterMappings())
                .extracting(ParameterMapping::getProperty)
                .containsExactly("usageWindowStart");
        MappedStatement mapped = CONFIGURATION.getMappedStatement(
                STATEMENT_PREFIX + "countExpiredPendingFormUsage");
        assertThat(mapped.getResultMaps().get(0).getType()).isEqualTo(Integer.class);
    }

    @Test
    void formUsageScanStatementsEscapeComparisonOperatorsInXml() {
        String selectSegment = xmlSegment(
                XML, "<select id=\"selectRootsWithPendingFormUsage\"", "</select>");
        String countSegment = xmlSegment(
                XML, "<select id=\"countExpiredPendingFormUsage\"", "</select>");

        // 源码里 <>、>=、< 必须写成 XML 实体，否则映射文件不是合法 XML。
        assertThat(selectSegment)
                .contains("COALESCE(ext -&gt;&gt; 'child_run', '') &lt;&gt; 'true'")
                .contains("&gt;= CAST(#{usageWindowStart} AS timestamptz)")
                .doesNotContain(" <> ")
                .doesNotContain(" >= ")
                .doesNotContain(" < CAST");
        assertThat(countSegment)
                .contains("COALESCE(ext -&gt;&gt; 'child_run', '') &lt;&gt; 'true'")
                .contains("&lt; CAST(#{usageWindowStart} AS timestamptz)")
                .doesNotContain(" <> ")
                .doesNotContain(" >= ")
                .doesNotContain(" < CAST");

        // 解析后的 BoundSql 里是比较运算符本身，不残留 XML 实体。
        String selectSql = boundSql("selectRootsWithPendingFormUsage",
                sampleParams("selectRootsWithPendingFormUsage")).getSql();
        assertThat(selectSql)
                .doesNotContain("&lt;")
                .doesNotContain("&gt;")
                .doesNotContain("&amp;")
                .contains("<> 'true'")
                .contains(">= CAST(? AS timestamptz)");
        String countSql = boundSql("countExpiredPendingFormUsage",
                sampleParams("countExpiredPendingFormUsage")).getSql();
        assertThat(countSql)
                .doesNotContain("&lt;")
                .doesNotContain("&gt;")
                .doesNotContain("&amp;")
                .contains("<> 'true'")
                .contains("< CAST(? AS timestamptz)");
    }

    @Test
    void formUsageIndexMigrationPredicateMatchesScanSqlAndRollbackDropsIndex() throws Exception {
        Path root = findRepositoryRoot();
        Path upgradePath = root.resolve(
                "migrate/migrations/upgrades/v1.8/010_agent_run_form_experiment_usage_index.sql");
        Path rollbackPath = root.resolve(
                "migrate/rollbacks/v1.8/010_agent_run_form_experiment_usage_index_down.sql");
        assertThat(Files.isRegularFile(upgradePath)).as("缺少迁移 010 升级脚本").isTrue();
        assertThat(Files.isRegularFile(rollbackPath)).as("缺少迁移 010 回滚脚本").isTrue();
        String upgradeRaw = Files.readString(upgradePath);
        String rollbackRaw = Files.readString(rollbackPath);
        String upgrade = normalize(upgradeRaw);

        assertThat(upgrade).contains(
                "CREATE INDEX IF NOT EXISTS idx_agent_run_form_usage_pending ON alphafrog_agent_run"
                        + " ((ext -> 'form_experiment' ->> 'usage_status')) WHERE "
                        + STATUS_FILTER);
        // 时间过滤涉及文本转时间（非不可变表达式），按脚本注释说明不能进入索引谓词，
        // 必须由扫描/统计 SQL 的 WHERE 条件承担。
        assertThat(upgradeRaw).contains("时间过滤无法进入索引谓词");
        assertThat(upgradeRaw).doesNotContain("usage_first_attempt_at");

        List<String> predicateClauses = List.of(
                STATUS_FILTER,
                "ext -> 'form_experiment' IS NOT NULL",
                USAGE_STATUS_FILTER,
                ROOT_RUN_FILTER,
                ROOT_RUN_ID_FILTER);
        String scan = normalizedSql("selectRootsWithPendingFormUsage",
                sampleParams("selectRootsWithPendingFormUsage"));
        String count = normalizedSql("countExpiredPendingFormUsage",
                sampleParams("countExpiredPendingFormUsage"));
        for (String clause : predicateClauses) {
            assertThat(upgrade).as("迁移 010 索引谓词缺少：" + clause).contains(clause);
            assertThat(scan).as("扫描 SQL 缺少：" + clause).contains(clause);
            assertThat(count).as("超期统计 SQL 缺少：" + clause).contains(clause);
        }
        assertThat(scan).contains("usage_first_attempt_at");
        assertThat(count).contains("usage_first_attempt_at");

        // 正反向脚本操作同一个索引名，回滚脚本可重复执行且不误删其他对象。
        assertThat(extractFirst(upgradeRaw, "CREATE INDEX IF NOT EXISTS ([a-z_]+)"))
                .isEqualTo("idx_agent_run_form_usage_pending");
        assertThat(extractFirst(rollbackRaw, "DROP INDEX IF EXISTS ([a-z_]+)"))
                .isEqualTo("idx_agent_run_form_usage_pending");
        assertThat(rollbackRaw)
                .contains("-- 必须带 ON_ERROR_STOP=1")
                .contains("BEGIN;")
                .contains("DROP INDEX IF EXISTS idx_agent_run_form_usage_pending;")
                .contains("COMMIT;")
                .doesNotContain("DROP TABLE")
                .doesNotContain("CREATE INDEX");
    }

    @Test
    void sandboxFileHolderMigrationAndRollbackStayConsistent() throws Exception {
        Path root = findRepositoryRoot();
        Path upgradePath = root.resolve(
                "migrate/migrations/upgrades/v1.8/011_sandbox_file_holder.sql");
        Path rollbackPath = root.resolve(
                "migrate/rollbacks/v1.8/011_sandbox_file_holder_down.sql");
        assertThat(Files.isRegularFile(upgradePath)).as("缺少迁移 011 升级脚本").isTrue();
        assertThat(Files.isRegularFile(rollbackPath)).as("缺少迁移 011 回滚脚本").isTrue();
        String upgradeRaw = Files.readString(upgradePath);
        String rollbackRaw = Files.readString(rollbackPath);

        assertThat(upgradeRaw)
                .contains("CREATE TABLE IF NOT EXISTS alphafrog_sandbox_file_holder")
                .contains("holder_id uuid PRIMARY KEY")
                .contains("workspace_id uuid NOT NULL")
                .contains("expires_at timestamptz NOT NULL")
                .contains("created_at timestamptz NOT NULL DEFAULT now()")
                .contains("CREATE INDEX IF NOT EXISTS idx_sandbox_file_holder_workspace")
                .contains("ON alphafrog_sandbox_file_holder (workspace_id)");
        assertThat(rollbackRaw)
                .contains("-- 必须带 ON_ERROR_STOP=1")
                .contains("BEGIN;")
                .contains("DROP TABLE IF EXISTS alphafrog_sandbox_file_holder;")
                .contains("COMMIT;")
                .doesNotContain("CREATE TABLE");

        // 升级创建的表与回滚删除的表同名。
        assertThat(extractFirst(upgradeRaw, "CREATE TABLE IF NOT EXISTS ([a-z_]+)"))
                .isEqualTo(extractFirst(rollbackRaw, "DROP TABLE IF EXISTS ([a-z_]+)"));
    }

    private static Configuration loadConfiguration() {
        Configuration configuration = new Configuration();
        configuration.addMapper(AgentRunMapper.class);
        try (InputStream input = Resources.getResourceAsStream(MAPPER_RESOURCE)) {
            new XMLMapperBuilder(input, configuration, MAPPER_RESOURCE,
                    configuration.getSqlFragments()).parse();
        } catch (IOException e) {
            throw new IllegalStateException("解析 " + MAPPER_RESOURCE + " 失败", e);
        }
        return configuration;
    }

    private static String readMapperXml() {
        try (InputStream input = AgentRunFormSqlTest.class.getClassLoader()
                .getResourceAsStream(MAPPER_RESOURCE)) {
            assertThat(input).as("找不到 " + MAPPER_RESOURCE + "（期望路径 " + MAPPER_PATH + "）").isNotNull();
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取 " + MAPPER_RESOURCE + " 失败", e);
        }
    }

    private static BoundSql boundSql(String statement, Map<String, Object> params) {
        return CONFIGURATION.getMappedStatement(STATEMENT_PREFIX + statement).getBoundSql(params);
    }

    private static String normalizedSql(String statement, Map<String, Object> params) {
        return normalize(boundSql(statement, params).getSql());
    }

    private static String normalize(String sql) {
        return sql.replaceAll("\\s+", " ").trim();
    }

    private static List<String> declaredParamNames(String statement) {
        Method method = Arrays.stream(AgentRunMapper.class.getDeclaredMethods())
                .filter(candidate -> candidate.getName().equals(statement))
                .findFirst()
                .orElseThrow(() -> new AssertionError("AgentRunMapper 缺少方法：" + statement));
        List<String> names = new ArrayList<>();
        for (Parameter parameter : method.getParameters()) {
            Param param = parameter.getAnnotation(Param.class);
            assertThat(param)
                    .as(statement + " 的参数 " + parameter.getName() + " 缺少 @Param")
                    .isNotNull();
            names.add(param.value());
        }
        return names;
    }

    private static Map<String, Object> sampleParams(String statement) {
        return switch (statement) {
            case "updateExt" -> params("id", "run-1", "userId", "user-1", "ext", "{}");
            case "confirmFormExperiment" -> params(
                    "id", "run-1", "userId", "user-1", "bindingJson", "{\"experiment_id\":\"exp-1\"}",
                    "formExperimentJson", "{\"usage_status\":\"PENDING\"}",
                    "promptBusinessName", "alphafrog.agent.skill",
                    "debugOverrideJson", "true",
                    "allowedToolsJson", "[\"readFile\"]");
            case "confirmFormExperimentUsage" -> params(
                    "id", "run-1", "userId", "user-1", "usageAttemptId", "attempt-1",
                    "formPatchJson", "{\"usage_status\":\"RECORDED\"}",
                    "firstAttemptAt", "2026-01-01T00:00:00Z");
            case "markUsageFirstAttempt" -> params(
                    "id", "run-1", "userId", "user-1", "usageAttemptId", "attempt-1",
                    "firstAttemptAt", "2026-01-01T00:00:00Z");
            case "markUnacceptedCreateFailed" -> params(
                    "id", "run-1", "userId", "user-1", "reason", "enqueue-failed");
            case "markUnacceptedCreateFailedIfPending" -> params(
                    "id", "run-1", "userId", "user-1", "reason", "readback-closed");
            case "markFormCreateAccepted" -> params("id", "run-1", "userId", "user-1");
            case "selectRootsWithPendingFormUsage" -> params(
                    "limit", 20, "usageWindowStart", "2026-01-01T00:00:00Z");
            case "countExpiredPendingFormUsage" -> params(
                    "usageWindowStart", "2026-01-01T00:00:00Z");
            default -> throw new IllegalArgumentException("未知语句：" + statement);
        };
    }

    private static Map<String, Object> params(Object... pairs) {
        Map<String, Object> map = new HashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            map.put((String) pairs[index], pairs[index + 1]);
        }
        return map;
    }

    private static String setClause(String sql) {
        int set = sql.indexOf(" SET ");
        int where = sql.indexOf(" WHERE ");
        assertThat(set).as("SQL 没有 SET 子句：" + sql).isGreaterThanOrEqualTo(0);
        assertThat(where).as("SQL 没有 WHERE 子句：" + sql).isGreaterThan(set);
        return sql.substring(set + " SET ".length(), where);
    }

    private static String whereClause(String sql) {
        int where = sql.indexOf(" WHERE ");
        assertThat(where).as("SQL 没有 WHERE 子句：" + sql).isGreaterThanOrEqualTo(0);
        return sql.substring(where + " WHERE ".length());
    }

    private static String xmlSegment(String xml, String startMarker, String endMarker) {
        int start = xml.indexOf(startMarker);
        assertThat(start).as("XML 里找不到 " + startMarker).isGreaterThanOrEqualTo(0);
        int end = xml.indexOf(endMarker, start);
        assertThat(end).as("XML 里找不到结束标记 " + endMarker).isGreaterThan(start);
        return xml.substring(start, end + endMarker.length());
    }

    private static String extractFirst(String text, String regex) {
        Matcher matcher = Pattern.compile(regex).matcher(text);
        assertThat(matcher.find()).as("正则没有匹配：" + regex).isTrue();
        return matcher.group(1);
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }

    private static Path findRepositoryRoot() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("pom.xml"))
                    && Files.isDirectory(current.resolve("migrate"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("找不到仓库根目录");
    }
}
