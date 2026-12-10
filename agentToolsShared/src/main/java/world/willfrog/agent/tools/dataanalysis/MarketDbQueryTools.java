package world.willfrog.agent.tools.dataanalysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.tools.prompt.ProducerPromptTexts;
import world.willfrog.alphafrogmicro.common.datasource.MarketDbQuerySourceSelector;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * LangChain4j 工具 queryMarketDb：管理员对行情库执行只读统计。
 *
 * <p>三步流程都走这一个工具：先查系统目录有哪些表，再查某张表有哪些列，
 * 最后执行统计语句。语句能做什么以数据库只读账号自身的权限为准——
 * 只读事务、双重超时（数据库语句超时 + JDBC 查询超时）与行数上限
 * 收在 {@link MarketDbQueryExecutor} 里，使用者不用管；连接选择
 * 由 common 装配层的 {@link MarketDbQuerySourceSelector} 决定，
 * 只用专用只读连接。行情只读库未启用或专用连接缺席时返回不可用，
 * 拒绝回落到 agent 主库。</p>
 */
@Component
@Slf4j
public class MarketDbQueryTools {

    /** 产品档位的语句超时与返回行数上限（与普通用户统计工具保持同一组档位取值）。 */
    record ProductTier(int statementTimeoutSeconds, int rowCap) {}

    static final Map<String, ProductTier> PRODUCT_TIERS = Map.of(
            "INTERACTIVE", new ProductTier(30, 100),
            "BACKGROUND", new ProductTier(120, 1000));

    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private AgentRunMapper agentRunMapper;

    /** 连接选择器；单测环境可以缺席，缺席时工具返回不可用。 */
    @Autowired(required = false)
    private MarketDbQuerySourceSelector marketDbQuerySourceSelector;

    @Autowired(required = false)
    private ProducerPromptTexts promptTexts;

    private final MarketDbQueryExecutor marketDbQueryExecutor = new MarketDbQueryExecutor();

    public MarketDbQueryTools(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** 写给模型的完整说明只维护在 classpath 权威文件里，目录构建时覆盖成权威正文。 */
    public static String loadToolDescription() {
        return world.willfrog.agent.platform.service.ToolDescriptionTexts.require("queryMarketDb");
    }

    /**
     * LangChain4j 暴露给模型的入口：SQL 文本与产品档位。
     * 方法名即工具名；说明正文在目录构建时覆盖成权威文件。
     */
    @Tool
    public String queryMarketDb(String sql, String product_tier) {
        return queryMarketDbPrompt(sql, product_tier).text();
    }

    public PromptText queryMarketDbPrompt(String sql, String productTier) {
        return execute(sql, productTier);
    }

    private PromptText execute(String sql, String productTier) {
        String tier = productTier == null || productTier.isBlank()
                ? "INTERACTIVE"
                : productTier.trim().toUpperCase(Locale.ROOT);
        ProductTier tierLimits = PRODUCT_TIERS.get(tier);
        if (tierLimits == null) {
            return fail("UNKNOWN_TIER", policy("sqlUnknownTierAdvice"),
                    Map.of("legal_tiers", List.of("INTERACTIVE", "BACKGROUND"), "retryable", true));
        }
        if (sql == null || sql.isBlank()) {
            return fail("MISSING_SQL", "sql is required", Map.of("retryable", true));
        }
        PromptText denied = rejectUnlessAdmin();
        if (denied != null) {
            return denied;
        }
        if (marketDbQuerySourceSelector == null || !marketDbQuerySourceSelector.available()) {
            return fail("MARKET_DB_UNAVAILABLE",
                    "行情库查询连接没有装配",
                    Map.of("retryable", false));
        }
        MarketDbQuerySourceSelector.ActiveSource source;
        try {
            source = marketDbQuerySourceSelector.activeSource();
        } catch (IllegalStateException wiringFailure) {
            return fail("MARKET_DB_UNAVAILABLE", wiringFailure.getMessage(), Map.of("retryable", false));
        }
        try {
            MarketDbQueryExecutor.Rows result = marketDbQueryExecutor.execute(
                    source.dataSource(), sql, tierLimits.statementTimeoutSeconds(), tierLimits.rowCap());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", true);
            body.put("product_tier", tier);
            body.put("columns", result.columns());
            body.put("rows", result.rows());
            body.put("row_count", result.rows().size());
            body.put("row_cap", tierLimits.rowCap());
            body.put("truncated", result.truncated());
            return PromptText.runtimeData(objectMapper.writeValueAsString(body));
        } catch (com.fasterxml.jackson.core.JsonProcessingException serializeFailure) {
            return fail("TOOL_ERROR", "查询结果序列化失败",
                    Map.of("retryable", false));
        } catch (MarketDbQueryExecutor.MarketDbTimeoutException timeout) {
            return fail("STATEMENT_TIMEOUT",
                    "语句超过本档位时限，没有返回部分结果",
                    Map.of("retryable", true,
                            "statement_timeout_seconds", tierLimits.statementTimeoutSeconds()));
        } catch (RuntimeException failure) {
            String message = failure.getMessage() == null ? "行情库查询失败" : failure.getMessage();
            return fail("SQL_FAILED", message, Map.of("retryable", true));
        }
    }

    /** 没有管理员标记时返回拒绝；可以继续时返回 null。这里不打开行情库连接。 */
    private PromptText rejectUnlessAdmin() {
        String runId = AgentContext.getRunId();
        if (runId == null || runId.isBlank() || agentRunMapper == null) {
            return fail("MARKET_DB_UNAVAILABLE",
                    "行情库查询需要当前运行",
                    Map.of("retryable", false));
        }
        AgentRun run = agentRunMapper.findById(runId);
        if (run == null || !MarketDbRunAccess.isAdminSnapshot(run.getExt(), objectMapper)) {
            return fail("NOT_ADMIN",
                    "这次运行创建时没有管理员标记，不能查询行情库",
                    Map.of("retryable", false));
        }
        return null;
    }

    private PromptText fail(String code, Object message, Map<String, Object> details) {
        return ProducerPromptTexts.failure(objectMapper, "queryMarketDb", code, message, details, Map.of(), null);
    }

    private PromptText policy(String fragment) {
        if (promptTexts == null) throw new world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException(
                world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked.PROMPT_SOURCE_MISSING, "producer-policy");
        return promptTexts.policy(fragment);
    }
}
