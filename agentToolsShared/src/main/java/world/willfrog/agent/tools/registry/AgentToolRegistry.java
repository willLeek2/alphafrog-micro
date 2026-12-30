package world.willfrog.agent.tools.registry;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import world.willfrog.agent.platform.asynctask.AsyncToolTaskKind;
import world.willfrog.agent.platform.tools.ToolCreditRuleLookup;

/**
 * 平台工具单一声明源（26Q3 Stage1 D05）。
 *
 * <p>可路由工具集、运行时 LC4j 目录、对外 API 目录、压缩/缓存/并行上限等能力白名单，
 * 全部由本注册表计算或经契约测试对照校验；新增工具在此登记一次，漏登记计算面会在
 * 契约测试失败，不再依赖多处手工同步。</p>
 *
 * <p>不变量「声明 ⊆ 可路由」：本注册表出现的每个名字都必须在 {@code ToolRouter}
 * 有可执行分发（能力关闭返回 {@code CAPABILITY_DISABLED} 属已实现语义，允许；
 * 仅因未实现而 {@code UNSUPPORTED_TOOL} 不允许）。{@code spawnSubAgent} /
 * {@code waitForSubAgent} 由执行层的子运行桥提供真实路由，
 * 与声明面同生同灭。</p>
 *
 * <p>本表同时登记限流/防重/重试/计费/并发闸门的成员关系；单价、权重、超时等数值仍从热配置读。
 * 限流拒绝是否计费、匿名缓存隔离等运行时治理口径归 D07，不在本表展开。</p>
 */
public final class AgentToolRegistry {

    /** 工具域。 */
    public enum Domain {
        MARKET_DATA, RAG, WEB_SEARCH, PYTHON_SANDBOX, SQL_SANDBOX, FINANCE, DOCS, DATASET, COMPACTION, META
    }

    /**
     * 能力开关门控。NONE=常开；WEB_SEARCH/CODE_INTERPRETER/SMART_RETRIEVAL/SKILL_WORKSPACE 在目录构建期过滤；
     * ADJ_FACTOR 在执行期校验。SKILL_WORKSPACE 是技能形态文件工具的专属能力开关（不设 NONE）。
     */
    public enum CapabilityGate {
        NONE, WEB_SEARCH, CODE_INTERPRETER, SMART_RETRIEVAL, ADJ_FACTOR, SKILL_WORKSPACE
    }

    /** 压缩（截断/摘要/rawRef）资格。EXEMPT 必须带可审查理由。 */
    public enum Compression {
        ELIGIBLE, EXCLUDED, EXEMPT
    }

    /** 工具结果缓存族（对齐 ToolResultCacheService.resolveMode 的 SEARCH/INFO→REDIS、DATASET→DATASET_REGISTRY）。 */
    public enum CacheFamily {
        NONE, SEARCH, INFO, DATASET
    }

    /** 行情工具内部拆批使用的并行上限说明组。 */
    public enum ParallelGroup {
        SEARCH, DAILY, CALENDAR, ADVANCED
    }

    /** 批量权重计数的参数键族。消费方按族别计数，不再按工具名 switch。 */
    public enum BatchCountKeys {
        NONE, QUERY, TS_CODE, DATES
    }

    /** canonical 规格覆盖来源。NONE=Bean 反射；其余为各 catalog helper 或手工构建。 */
    public enum CanonicalSpec {
        NONE, MARKET_ADVANCED, MANUAL_FINANCE, MANUAL_SUB_AGENT
    }

    /**
     * 工具调用在执行层里的执行方式。
     *
     * <p>{@link #ASYNC_JOB} 是登记外部作业、挂起当前分段、结果以后再接回的工具（沙箱长工具与等待子运行）；
     * {@link #INLINE} 是当前节点线程里当场执行、当场返回的工具。分类只按工具类型固定登记，不按耗时阈值
     * 动态判断，避免同一工具在不同输入下走两条不同的持久化路径。</p>
     */
    public enum ExecutionMode {
        INLINE, ASYNC_JOB
    }

    /**
     * 崩溃重放与自动重试的安全分级。与 langchain 侧 {@code ToolRetrySafety} 同名同值，
     * 本模块不引用 langchain 类；消费方用 {@code valueOf(name())} 转过去。
     * 未声明的新工具默认 {@link #UNSAFE}。
     */
    public enum RetrySafety {
        READ_ONLY, IDEMPOTENT, UNSAFE
    }

    /**
     * 计费规则档。单价仍从配置读取，这里只区分用哪一档。
     * 未声明的新工具默认 {@link #DEFAULT}。
     */
    public enum CreditRule {
        DEFAULT, EXECUTE_PYTHON
    }

    /** 检查依据和实际引用目标；没有检查入口的类别明确保留未知。 */
    public enum Dependency {
        MARKET_STOCK("market.stock.reference", "股票服务引用", "DomesticStockService", "marketDomesticStockService"),
        MARKET_FUND("market.fund.reference", "基金服务引用", "DomesticFundService", "marketDomesticFundService"),
        MARKET_INDEX("market.index.reference", "指数服务引用", "DomesticIndexService", "marketDomesticIndexService"),
        MARKET_LISTED("market.listed.reference", "场内资产服务引用", "DomesticListedAssetService", "marketDomesticListedAssetService"),
        EXTERNAL_INFO("external-info.reference", "外部信息服务引用", "world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService", null),
        SANDBOX_GATEWAY("sandbox.gateway.reference", "沙箱网关服务引用", "world.willfrog.alphafrogmicro.sandbox.idl.PythonSandboxService", null),
        MARKET_TARGET("market.target", "行情查询目标", null, null),
        INDUSTRY_DATABASE("industry.database", "行业数据查询", null, null),
        SEARCH_BACKEND("search.backend", "搜索或检索后端", null, null),
        SANDBOX_EXECUTOR("sandbox.executor", "实际沙箱执行器", null, null),
        DOCUMENT_TARGET("document.target", "文档地址", null, null),
        ADJ_FACTOR_CONFIG("market.adj-factor.config", "ETF复权因子开关", null, null),
        EXECUTION_MODEL("execution.model.config", "执行阶段模型配置", null, null);

        private final String id;
        private final String label;
        private final String interfaceName;
        private final String referenceBeanName;

        Dependency(String id, String label, String interfaceName, String referenceBeanName) {
            this.id = id;
            this.label = label;
            this.interfaceName = interfaceName != null && !interfaceName.contains(".")
                    ? "world.willfrog.alphafrogmicro.domestic.idl." + interfaceName : interfaceName;
            this.referenceBeanName = referenceBeanName;
        }

        public String id() { return id; }
        public String label() { return label; }
        public String interfaceName() { return interfaceName; }
        public String referenceBeanName() { return referenceBeanName; }
    }

    /**
     * 单条工具声明。{@code compressionExemptionReason} 仅当 compression=EXEMPT 时必填，
     * 其余取值必须为 null，防止「静默缺席」与「理由泛滥」两种漂移。
     *
     * <p>{@code displayName} 是给用户看的中文短名，可为 null（扩展工具未配置时）；
         * 内置 33 个工具全部非空，契约测试逐一冻结。</p>
     */
    public record ToolDeclaration(
            String name,
            Domain domain,
            CapabilityGate capabilityGate,
            Compression compression,
            String compressionExemptionReason,
            CacheFamily cacheFamily,
            Set<ParallelGroup> parallelGroups,
            BatchCountKeys batchCountKeys,
            CanonicalSpec canonicalSpec,
            String beanClassName,
            Set<Dependency> dependencies,
            ExecutionMode executionMode,
            AsyncToolTaskKind jobKind,
            boolean concurrencyThrottled,
            boolean repeatGuarded,
            RetrySafety retrySafety,
            CreditRule creditRule,
            boolean weightLimitExempt,
            boolean creditExempt,
            String displayName) {

        public ToolDeclaration {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("tool name must not be blank");
            }
            if (compression == Compression.EXEMPT
                    && (compressionExemptionReason == null || compressionExemptionReason.isBlank())) {
                throw new IllegalArgumentException("compression EXEMPT requires a reviewable reason: " + name);
            }
            if (compression != Compression.EXEMPT && compressionExemptionReason != null) {
                throw new IllegalArgumentException("compressionExemptionReason only allowed for EXEMPT: " + name);
            }
            if (executionMode == null) {
                throw new IllegalArgumentException("tool execution mode must not be null: " + name);
            }
            if (executionMode == ExecutionMode.ASYNC_JOB && jobKind == null) {
                throw new IllegalArgumentException(
                        "async job tool must declare a task kind: " + name);
            }
            if (executionMode != ExecutionMode.ASYNC_JOB && jobKind != null) {
                throw new IllegalArgumentException(
                        "task kind is only allowed for async job tools: " + name);
            }
            parallelGroups = parallelGroups == null ? Set.of() : Set.copyOf(parallelGroups);
            dependencies = dependencies == null ? Set.of()
                    : Collections.unmodifiableSet(new LinkedHashSet<>(dependencies));
            retrySafety = retrySafety == null ? RetrySafety.UNSAFE : retrySafety;
            creditRule = creditRule == null ? CreditRule.DEFAULT : creditRule;
            // 中文短名去掉首尾空白；纯空白按未配置（null）处理。
            if (displayName != null) {
                String normalized = displayName.strip();
                displayName = normalized.isBlank() ? null : normalized;
            }
        }

        /** 未声明执行方式的登记一律按当场返回的普通工具处理。 */
        public ToolDeclaration(String name, Domain domain, CapabilityGate capabilityGate,
                               Compression compression, String compressionExemptionReason,
                               CacheFamily cacheFamily, Set<ParallelGroup> parallelGroups,
                               BatchCountKeys batchCountKeys, CanonicalSpec canonicalSpec,
                               String beanClassName, Set<Dependency> dependencies) {
            this(name, domain, capabilityGate, compression, compressionExemptionReason,
                    cacheFamily, parallelGroups, batchCountKeys, canonicalSpec, beanClassName,
                    dependencies, ExecutionMode.INLINE);
        }

        /** 兼容只声明执行方式、不声明任务种类与端口键的旧调用；异步作业必须补两个新字段。 */
        public ToolDeclaration(String name, Domain domain, CapabilityGate capabilityGate,
                               Compression compression, String compressionExemptionReason,
                               CacheFamily cacheFamily, Set<ParallelGroup> parallelGroups,
                               BatchCountKeys batchCountKeys, CanonicalSpec canonicalSpec,
                               String beanClassName, Set<Dependency> dependencies,
                               ExecutionMode executionMode) {
            this(name, domain, capabilityGate, compression, compressionExemptionReason,
                    cacheFamily, parallelGroups, batchCountKeys, canonicalSpec, beanClassName,
                    dependencies, executionMode, (AsyncToolTaskKind) null);
        }

        /**
         * 兼容已声明执行方式与任务种类、未声明治理成员的旧调用。
         * 并发闸门、防重、计费档、权重豁免、计费豁免均关闭；重试分级为 UNSAFE。
         */
        public ToolDeclaration(String name, Domain domain, CapabilityGate capabilityGate,
                               Compression compression, String compressionExemptionReason,
                               CacheFamily cacheFamily, Set<ParallelGroup> parallelGroups,
                               BatchCountKeys batchCountKeys, CanonicalSpec canonicalSpec,
                               String beanClassName, Set<Dependency> dependencies,
                               ExecutionMode executionMode, AsyncToolTaskKind jobKind) {
            this(name, domain, capabilityGate, compression, compressionExemptionReason,
                    cacheFamily, parallelGroups, batchCountKeys, canonicalSpec, beanClassName,
                    dependencies, executionMode, jobKind,
                    false, false, RetrySafety.UNSAFE, CreditRule.DEFAULT, false, false, null);
        }

        /** 兼容只声明基础字段、但需要带中文短名的调用；执行方式按普通工具处理。 */
        public ToolDeclaration(String name, Domain domain, CapabilityGate capabilityGate,
                               Compression compression, String compressionExemptionReason,
                               CacheFamily cacheFamily, Set<ParallelGroup> parallelGroups,
                               BatchCountKeys batchCountKeys, CanonicalSpec canonicalSpec,
                               String beanClassName, Set<Dependency> dependencies,
                               String displayName) {
            this(name, domain, capabilityGate, compression, compressionExemptionReason,
                    cacheFamily, parallelGroups, batchCountKeys, canonicalSpec, beanClassName,
                    dependencies, ExecutionMode.INLINE, null, displayName);
        }

        /** 兼容声明执行方式并带中文短名的调用；异步作业仍需另补任务种类。 */
        public ToolDeclaration(String name, Domain domain, CapabilityGate capabilityGate,
                               Compression compression, String compressionExemptionReason,
                               CacheFamily cacheFamily, Set<ParallelGroup> parallelGroups,
                               BatchCountKeys batchCountKeys, CanonicalSpec canonicalSpec,
                               String beanClassName, Set<Dependency> dependencies,
                               ExecutionMode executionMode, String displayName) {
            this(name, domain, capabilityGate, compression, compressionExemptionReason,
                    cacheFamily, parallelGroups, batchCountKeys, canonicalSpec, beanClassName,
                    dependencies, executionMode, null, displayName);
        }

        /** 兼容声明执行方式与任务种类、并带中文短名的调用；治理成员默认关闭。 */
        public ToolDeclaration(String name, Domain domain, CapabilityGate capabilityGate,
                               Compression compression, String compressionExemptionReason,
                               CacheFamily cacheFamily, Set<ParallelGroup> parallelGroups,
                               BatchCountKeys batchCountKeys, CanonicalSpec canonicalSpec,
                               String beanClassName, Set<Dependency> dependencies,
                               ExecutionMode executionMode, AsyncToolTaskKind jobKind,
                               String displayName) {
            this(name, domain, capabilityGate, compression, compressionExemptionReason,
                    cacheFamily, parallelGroups, batchCountKeys, canonicalSpec, beanClassName,
                    dependencies, executionMode, jobKind,
                    false, false, RetrySafety.UNSAFE, CreditRule.DEFAULT, false, false, displayName);
        }

        /** 保留已有登记和消费者的十参数构造；未声明依赖不表示检查通过。 */
        public ToolDeclaration(String name, Domain domain, CapabilityGate capabilityGate,
                               Compression compression, String compressionExemptionReason,
                               CacheFamily cacheFamily, Set<ParallelGroup> parallelGroups,
                               BatchCountKeys batchCountKeys, CanonicalSpec canonicalSpec,
                               String beanClassName) {
            this(name, domain, capabilityGate, compression, compressionExemptionReason,
                    cacheFamily, parallelGroups, batchCountKeys, canonicalSpec, beanClassName, Set.of(),
                    ExecutionMode.INLINE);
        }

        /** 十参数为基础字段并带中文短名的调用：未声明依赖，执行方式按内联处理。 */
        public ToolDeclaration(String name, Domain domain, CapabilityGate capabilityGate,
                               Compression compression, String compressionExemptionReason,
                               CacheFamily cacheFamily, Set<ParallelGroup> parallelGroups,
                               BatchCountKeys batchCountKeys, CanonicalSpec canonicalSpec,
                               String beanClassName, String displayName) {
            this(name, domain, capabilityGate, compression, compressionExemptionReason,
                    cacheFamily, parallelGroups, batchCountKeys, canonicalSpec, beanClassName,
                    Set.of(), displayName);
        }

        public ToolDeclaration withConcurrencyThrottled(boolean concurrencyThrottled) {
            return new ToolDeclaration(
                    name, domain, capabilityGate, compression, compressionExemptionReason,
                    cacheFamily, parallelGroups, batchCountKeys, canonicalSpec, beanClassName,
                    dependencies, executionMode, jobKind,
                    concurrencyThrottled, repeatGuarded, retrySafety, creditRule, weightLimitExempt, creditExempt, displayName);
        }

        public ToolDeclaration withRepeatGuarded(boolean repeatGuarded) {
            return new ToolDeclaration(
                    name, domain, capabilityGate, compression, compressionExemptionReason,
                    cacheFamily, parallelGroups, batchCountKeys, canonicalSpec, beanClassName,
                    dependencies, executionMode, jobKind,
                    concurrencyThrottled, repeatGuarded, retrySafety, creditRule, weightLimitExempt, creditExempt, displayName);
        }

        public ToolDeclaration withRetrySafety(RetrySafety retrySafety) {
            return new ToolDeclaration(
                    name, domain, capabilityGate, compression, compressionExemptionReason,
                    cacheFamily, parallelGroups, batchCountKeys, canonicalSpec, beanClassName,
                    dependencies, executionMode, jobKind,
                    concurrencyThrottled, repeatGuarded, retrySafety, creditRule, weightLimitExempt, creditExempt, displayName);
        }

        public ToolDeclaration withCreditRule(CreditRule creditRule) {
            return new ToolDeclaration(
                    name, domain, capabilityGate, compression, compressionExemptionReason,
                    cacheFamily, parallelGroups, batchCountKeys, canonicalSpec, beanClassName,
                    dependencies, executionMode, jobKind,
                    concurrencyThrottled, repeatGuarded, retrySafety, creditRule, weightLimitExempt, creditExempt, displayName);
        }

        public ToolDeclaration withWeightLimitExempt(boolean weightLimitExempt) {
            return new ToolDeclaration(
                    name, domain, capabilityGate, compression, compressionExemptionReason,
                    cacheFamily, parallelGroups, batchCountKeys, canonicalSpec, beanClassName,
                    dependencies, executionMode, jobKind,
                    concurrencyThrottled, repeatGuarded, retrySafety, creditRule, weightLimitExempt, creditExempt, displayName);
        }

        public ToolDeclaration withCreditExempt(boolean creditExempt) {
            return new ToolDeclaration(
                    name, domain, capabilityGate, compression, compressionExemptionReason,
                    cacheFamily, parallelGroups, batchCountKeys, canonicalSpec, beanClassName,
                    dependencies, executionMode, jobKind,
                    concurrencyThrottled, repeatGuarded, retrySafety, creditRule, weightLimitExempt, creditExempt, displayName);
        }

        /** 复制声明并替换中文短名，其余字段原样保留；便于链式构造。 */
        public ToolDeclaration withDisplayName(String displayName) {
            return new ToolDeclaration(
                    name, domain, capabilityGate, compression, compressionExemptionReason,
                    cacheFamily, parallelGroups, batchCountKeys, canonicalSpec, beanClassName,
                    dependencies, executionMode, jobKind,
                    concurrencyThrottled, repeatGuarded, retrySafety, creditRule, weightLimitExempt, creditExempt, displayName);
        }
    }

    private static final List<ToolDeclaration> DECLARATIONS = List.of(
            guardedReadOnly(new ToolDeclaration("getStockInfo", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.ELIGIBLE, null, CacheFamily.INFO,
                    Set.of(ParallelGroup.SEARCH), BatchCountKeys.NONE, CanonicalSpec.NONE, "MarketDataTools", Set.of(Dependency.MARKET_STOCK), "股票基本信息")),
            guardedReadOnly(new ToolDeclaration("getStockDaily", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.ELIGIBLE, null, CacheFamily.DATASET,
                    Set.of(ParallelGroup.DAILY), BatchCountKeys.TS_CODE, CanonicalSpec.NONE, "MarketDataTools", Set.of(Dependency.MARKET_STOCK), "股票历史日线")),
            readOnly(new ToolDeclaration("getStockSwIndustryInfo", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.EXEMPT, "已路由但历史未纳入压缩白名单（S3A-005 漂移样本）；D05 登记现状、行为不变，压缩资格评估留待后续",
                    CacheFamily.NONE, Set.of(ParallelGroup.SEARCH), BatchCountKeys.NONE, CanonicalSpec.NONE, "MarketDataTools", Set.of(Dependency.INDUSTRY_DATABASE), "申万行业归属")),
            guardedReadOnly(new ToolDeclaration("searchStock", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.ELIGIBLE, null, CacheFamily.SEARCH,
                    Set.of(ParallelGroup.SEARCH), BatchCountKeys.QUERY, CanonicalSpec.NONE, "MarketDataTools", Set.of(Dependency.MARKET_STOCK), "股票代码检索")),
            guardedReadOnly(new ToolDeclaration("searchFund", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.ELIGIBLE, null, CacheFamily.SEARCH,
                    Set.of(ParallelGroup.SEARCH), BatchCountKeys.QUERY, CanonicalSpec.NONE, "MarketDataTools", Set.of(Dependency.MARKET_FUND), "基金代码检索")),
            guardedReadOnly(new ToolDeclaration("getIndexInfo", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.ELIGIBLE, null, CacheFamily.INFO,
                    Set.of(ParallelGroup.SEARCH), BatchCountKeys.NONE, CanonicalSpec.NONE, "MarketDataTools", Set.of(Dependency.MARKET_INDEX), "指数基本信息")),
            guardedReadOnly(new ToolDeclaration("getIndexDaily", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.ELIGIBLE, null, CacheFamily.DATASET,
                    Set.of(ParallelGroup.DAILY), BatchCountKeys.TS_CODE, CanonicalSpec.NONE, "MarketDataTools", Set.of(Dependency.MARKET_INDEX), "指数历史日线")),
            guardedReadOnly(new ToolDeclaration("searchIndex", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.ELIGIBLE, null, CacheFamily.SEARCH,
                    Set.of(ParallelGroup.SEARCH, ParallelGroup.ADVANCED), BatchCountKeys.QUERY,
                    CanonicalSpec.MARKET_ADVANCED, "MarketDataTools", Set.of(Dependency.MARKET_INDEX, Dependency.MARKET_TARGET), "指数代码检索")),
            guardedReadOnly(new ToolDeclaration("searchAssetInfo", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.ELIGIBLE, null, CacheFamily.SEARCH,
                    Set.of(ParallelGroup.SEARCH, ParallelGroup.ADVANCED), BatchCountKeys.QUERY,
                    CanonicalSpec.MARKET_ADVANCED, "MarketDataTools", Set.of(Dependency.MARKET_TARGET), "资产代码检索")),
            guardedReadOnly(new ToolDeclaration("getTradingDaysSummary", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.ELIGIBLE, null, CacheFamily.NONE,
                    Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "MarketDataTools", Set.of(Dependency.MARKET_INDEX), "交易日概览")),
            guardedReadOnly(new ToolDeclaration("isTradingDay", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.ELIGIBLE, null, CacheFamily.NONE,
                    Set.of(ParallelGroup.CALENDAR), BatchCountKeys.DATES, CanonicalSpec.NONE, "MarketDataTools", Set.of(Dependency.MARKET_INDEX), "交易日判断")),
            guardedReadOnly(new ToolDeclaration("getExchangeAssetDaily", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.ELIGIBLE, null, CacheFamily.DATASET,
                    Set.of(ParallelGroup.DAILY, ParallelGroup.ADVANCED), BatchCountKeys.TS_CODE,
                    CanonicalSpec.MARKET_ADVANCED, "MarketDataTools", Set.of(Dependency.MARKET_TARGET), "场内资产日线")),
            guardedReadOnly(new ToolDeclaration("getOffExchangeAssetDaily", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.ELIGIBLE, null, CacheFamily.DATASET,
                    Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "MarketDataTools", Set.of(Dependency.MARKET_FUND), "场外基金净值")),
            guardedReadOnly(new ToolDeclaration("getEtfAdj", Domain.MARKET_DATA, CapabilityGate.ADJ_FACTOR,
                    Compression.ELIGIBLE, null, CacheFamily.DATASET,
                    Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "MarketDataTools", Set.of(Dependency.MARKET_LISTED, Dependency.ADJ_FACTOR_CONFIG), "ETF 复权因子")),
            guardedReadOnly(new ToolDeclaration("getListedAssetShareSize", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.ELIGIBLE, null, CacheFamily.DATASET,
                    Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "MarketDataTools", Set.of(Dependency.MARKET_FUND), "上市资产份额")),
            guardedReadOnly(new ToolDeclaration("getFinancialReport", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.ELIGIBLE, null, CacheFamily.NONE,
                    Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "MarketDataTools", Set.of(Dependency.MARKET_STOCK), "查询财务报表")),
            readOnly(new ToolDeclaration("getSpecialAssetDaily", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.ELIGIBLE, null, CacheFamily.DATASET,
                    Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "MarketDataTools", Set.of(Dependency.MARKET_STOCK), "特殊资产日线")),
            readOnly(new ToolDeclaration("ragSearch", Domain.RAG, CapabilityGate.SMART_RETRIEVAL,
                    Compression.ELIGIBLE, null, CacheFamily.NONE,
                    Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "RagTools", Set.of(Dependency.EXTERNAL_INFO, Dependency.SEARCH_BACKEND), "知识库检索")),
            readOnly(new ToolDeclaration("loadDocument", Domain.RAG, CapabilityGate.SMART_RETRIEVAL,
                    Compression.ELIGIBLE, null, CacheFamily.NONE,
                    Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "RagTools", Set.of(Dependency.DOCUMENT_TARGET), "读取文档原文")),
            weightExemptReadOnly(new ToolDeclaration("searchWeb", Domain.WEB_SEARCH, CapabilityGate.WEB_SEARCH,
                    Compression.EXCLUDED, null, CacheFamily.NONE,
                    Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "SearchTools", Set.of(Dependency.EXTERNAL_INFO, Dependency.SEARCH_BACKEND), "网页搜索")),
            guardedReadOnly(new ToolDeclaration("getUsMarketNews", Domain.WEB_SEARCH, CapabilityGate.NONE,
                    Compression.ELIGIBLE, null, CacheFamily.SEARCH,
                    Set.of(ParallelGroup.SEARCH), BatchCountKeys.NONE, CanonicalSpec.NONE, "SearchTools",
                    Set.of(Dependency.EXTERNAL_INFO), "美股英文新闻")),
            pythonSandbox(new ToolDeclaration("executePython", Domain.PYTHON_SANDBOX, CapabilityGate.CODE_INTERPRETER,
                    Compression.EXCLUDED, null, CacheFamily.NONE,
                    Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "PythonSandboxTools", Set.of(Dependency.SANDBOX_GATEWAY, Dependency.SANDBOX_EXECUTOR),
                    ExecutionMode.ASYNC_JOB, AsyncToolTaskKind.SANDBOX_TOOL, "Python 计算与绘图")),
            // queryDataset 是进程内 DuckDB 的数据集统计工具：SQL 取数不是代码执行，
            // 不跟随代码解释器开关（NONE 常开）；输出随档位可达千行，同 executePython 不参与压缩。
            // 同步执行（INLINE），不再走沙箱异步作业。同参重复查询纳入防重。
            guardedIdempotent(new ToolDeclaration("queryDataset", Domain.SQL_SANDBOX, CapabilityGate.NONE,
                    Compression.EXCLUDED, null, CacheFamily.NONE,
                    Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "DatasetQueryTools", Set.of(),
                    ExecutionMode.INLINE, "数据集 SQL 统计")),
            // queryMarketDb 是管理员行情库只读统计工具：同步执行，语句能做什么以
            // 数据库只读账号自身的权限为准；非管理员运行在目录构建期被隐藏。同参重复查询纳入防重。
            guardedIdempotent(new ToolDeclaration("queryMarketDb", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.EXCLUDED, null, CacheFamily.NONE,
                    Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "MarketDbQueryTools", Set.of(),
                    ExecutionMode.INLINE, "行情库只读查表")),
            readOnly(new ToolDeclaration("resolveFinanceMethods", Domain.FINANCE, CapabilityGate.NONE,
                    Compression.EXEMPT, "返回方法建议卡/结构化清单，体量小；现状未纳入压缩白名单",
                    CacheFamily.NONE, Set.of(), BatchCountKeys.NONE, CanonicalSpec.MANUAL_FINANCE, "FinanceMethodTools", "金融方法匹配")),
            readOnly(new ToolDeclaration("loadToolGuide", Domain.DOCS, CapabilityGate.NONE,
                    Compression.EXEMPT, "指南正文按需加载；现状未纳入压缩白名单（D05 登记，资格评估留后续）",
                    CacheFamily.NONE, Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "LoadToolGuideTool", "加载工具指南")),
            readOnly(new ToolDeclaration("rereadToolResult", Domain.COMPACTION, CapabilityGate.NONE,
                    Compression.EXEMPT, "压缩机制的原始结果回读端，自身输出不应再被压缩（语义豁免）",
                    CacheFamily.NONE, Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "RereadToolHandler", "重读工具结果")),
            readOnly(new ToolDeclaration("listMyData", Domain.DATASET, CapabilityGate.NONE,
                    Compression.EXEMPT, "run 级数据集/清单注册查询，响应体量小；现状未纳入压缩白名单",
                    CacheFamily.NONE, Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "ListMyDataTool", "查看我的数据")),
                    // 本次改造改为内联：工具侧先按当前用户与名称查平台对象，命中就返回已有卡片，
                    // 未命中才登记；登记接口本身不幂等，这个先查步骤负责吸收分段重跑与重复调用。
                    // 重试分级保持 UNSAFE：登记接口本身不幂等。
                    new ToolDeclaration("promoteDatasetToPlatform", Domain.DATASET, CapabilityGate.NONE,
                            Compression.EXEMPT, "登记成功应答很小；登记失败的报文要原样留给模型，不进压缩（与 listMyData 同档）",
                            CacheFamily.NONE, Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "PromoteDatasetTool",
                            Set.of(), ExecutionMode.INLINE, "数据集转存平台"),
            guardedReadOnly(new ToolDeclaration("exportMarketHistory", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.EXCLUDED, null, CacheFamily.DATASET,
                    Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "MarketHistoryExportTools", Set.of(),
                    "批量导出行情历史")),
            guardedReadOnly(new ToolDeclaration("getPortfolioSiloSnapshot", Domain.MARKET_DATA, CapabilityGate.NONE,
                    Compression.EXEMPT, "分仓快照应答很小，不进压缩白名单",
                    CacheFamily.NONE, Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "PortfolioSiloSnapshotTools",
                    Set.of(), "读取分仓估值快照")),
            // 子运行内联改造：子运行在父节点的模型回合事务里直接创建，当场返回 ACCEPTED，不再挂等待成员，
            // 所以登记为内联工具。等待子运行仍然要等外部结果，保持异步作业。
            // spawnSubAgent 重试分级保持 UNSAFE：重复调用可能重复消耗资源。
            new ToolDeclaration("spawnSubAgent", Domain.META, CapabilityGate.NONE,
                    Compression.EXCLUDED, null, CacheFamily.NONE,
                    Set.of(), BatchCountKeys.NONE, CanonicalSpec.MANUAL_SUB_AGENT, "PersistentSubAgentToolBridge",
                    Set.of(), ExecutionMode.INLINE, "派发子任务"),
            readOnly(new ToolDeclaration("waitForSubAgent", Domain.META, CapabilityGate.NONE,
                    Compression.EXCLUDED, null, CacheFamily.NONE,
                    Set.of(), BatchCountKeys.NONE, CanonicalSpec.MANUAL_SUB_AGENT, "PersistentSubAgentToolBridge",
                    Set.of(), ExecutionMode.ASYNC_JOB, AsyncToolTaskKind.CHILD_RUN_WAIT, "等待子任务")),
            // ===== 技能形态文件工具（V1.8 平台 01 子项 A 独立段落，避免与同批其他改动冲突）=====
            // 六项文件工具绑定专属能力开关 SKILL_WORKSPACE（不设 NONE）：只在根运行锁定形态为技能形态、
            // 且根运行允许工具清单包含它们时进入模型目录；旧形态与历史运行不可见。领域归 PYTHON_SANDBOX
            // （持久沙箱工作区的文件操作）。输出自身按协议分页与截断（列举默认 200 条、读取 200 行且最多
            // 20 万字符、检索 100 条且每行截 500 字符），故压缩资格登记为 EXEMPT；读类只读安全、不防重，
            // 写/改/删类重试安全为 UNSAFE 并开启同参防重。
            readOnly(new ToolDeclaration("listFiles", Domain.PYTHON_SANDBOX, CapabilityGate.SKILL_WORKSPACE,
                    Compression.EXEMPT, "文件列举输出按协议上限 200 条（最多 2000）分页，工具层已控制体量，不参与压缩",
                    CacheFamily.NONE, Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "SandboxFileTools",
                    Set.of(Dependency.SANDBOX_GATEWAY), "列出文件")),
            readOnly(new ToolDeclaration("readFile", Domain.PYTHON_SANDBOX, CapabilityGate.SKILL_WORKSPACE,
                    Compression.EXEMPT, "文件读取按行分页并限制单次最多 20 万字符，续读靠 next_offset，不参与压缩",
                    CacheFamily.NONE, Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "SandboxFileTools",
                    Set.of(Dependency.SANDBOX_GATEWAY), "读取文件")),
            new ToolDeclaration("writeFile", Domain.PYTHON_SANDBOX, CapabilityGate.SKILL_WORKSPACE,
                    Compression.EXEMPT, "写文件只返回路径、大小与是否新建，应答体量小且无需压缩",
                    CacheFamily.NONE, Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "SandboxFileTools",
                    Set.of(Dependency.SANDBOX_GATEWAY), ExecutionMode.INLINE, "写入文件")
                    .withRepeatGuarded(true),
            new ToolDeclaration("editFile", Domain.PYTHON_SANDBOX, CapabilityGate.SKILL_WORKSPACE,
                    Compression.EXEMPT, "精确替换只返回替换次数与新大小，应答体量小且无需压缩",
                    CacheFamily.NONE, Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "SandboxFileTools",
                    Set.of(Dependency.SANDBOX_GATEWAY), ExecutionMode.INLINE, "替换文件文本")
                    .withRepeatGuarded(true),
            new ToolDeclaration("deleteFile", Domain.PYTHON_SANDBOX, CapabilityGate.SKILL_WORKSPACE,
                    Compression.EXEMPT, "删除文件只返回是否删除与路径，应答体量小且无需压缩",
                    CacheFamily.NONE, Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "SandboxFileTools",
                    Set.of(Dependency.SANDBOX_GATEWAY), ExecutionMode.INLINE, "删除文件")
                    .withRepeatGuarded(true),
            readOnly(new ToolDeclaration("grepFiles", Domain.PYTHON_SANDBOX, CapabilityGate.SKILL_WORKSPACE,
                    Compression.EXEMPT, "文本检索最多 100 条命中（上限 500）且每行截到 500 字符，工具层已控制体量，不参与压缩",
                    CacheFamily.NONE, Set.of(), BatchCountKeys.NONE, CanonicalSpec.NONE, "SandboxFileTools",
                    Set.of(Dependency.SANDBOX_GATEWAY), "检索文件内容")),
            // ===== 统一业务数据入口（技能形态专属，独立段落）=====
            // 只在技能形态下进入模型目录；结果写入工作区文件，返回信封只含路径、列名与前几行预览（≤8KB），
            // 故压缩资格登记为 EXEMPT。有写文件副作用且计入能力配额，重试安全为 UNSAFE 并开启同参防重。
            // 并行组取被封装能力所属组的并集，按最严处理；批量参数是不透明对象，不做批量计数。
            new ToolDeclaration("queryBusinessData", Domain.META, CapabilityGate.SKILL_WORKSPACE,
                    Compression.EXEMPT, "结果已写入工作区文件，返回信封只含路径、列名与前几行预览（≤8KB），无需压缩",
                    CacheFamily.NONE,
                    Set.of(ParallelGroup.SEARCH, ParallelGroup.DAILY, ParallelGroup.CALENDAR, ParallelGroup.ADVANCED),
                    BatchCountKeys.NONE, CanonicalSpec.NONE, "BusinessDataEntryTool",
                    Set.of(Dependency.SANDBOX_GATEWAY), ExecutionMode.INLINE, "业务数据入口")
                    .withRepeatGuarded(true)
                    .withRetrySafety(RetrySafety.UNSAFE)
    );

    private static final Map<String, ToolDeclaration> BY_NAME;

    /** 工具名到中文短名的只读索引；未配置中文短名的扩展工具不进入本表。 */
    private static final Map<String, String> DISPLAY_NAMES;

    /**
     * 仅测试线程可见的追加声明。生产底稿 {@link #DECLARATIONS} 仍是不可变 List，
     * 启动路径不会往这份名单写入。
     */
    private static final ThreadLocal<ToolDeclaration> TEST_OVERLAY = new ThreadLocal<>();

    static {
        Map<String, ToolDeclaration> byName = new LinkedHashMap<>();
        for (ToolDeclaration declaration : DECLARATIONS) {
            if (byName.put(declaration.name(), declaration) != null) {
                throw new IllegalStateException("duplicate tool declaration: " + declaration.name());
            }
        }
        BY_NAME = Collections.unmodifiableMap(byName);
        Map<String, String> displayNames = new LinkedHashMap<>();
        for (ToolDeclaration declaration : DECLARATIONS) {
            if (declaration.displayName() != null) {
                displayNames.put(declaration.name(), declaration.displayName());
            }
        }
        DISPLAY_NAMES = Collections.unmodifiableMap(displayNames);
        ToolCreditRuleLookup.bind(name -> find(name)
                .map(declaration -> declaration.creditRule().name())
                .orElse(ToolCreditRuleLookup.DEFAULT));
        ToolCreditRuleLookup.bindExempt(name -> find(name)
                .map(ToolDeclaration::creditExempt)
                .orElse(false));
    }

    /**
     * 这个方法只给测试使用。它在当前线程把一条声明追加进 {@link #find(String)} 和 {@link #all()} 能查到的名单，
     * {@code runnable} 结束后还原。生产启动路径不要调用。
     */
    public static void withTestDeclaration(ToolDeclaration declaration, Runnable runnable) {
        if (declaration == null) {
            throw new IllegalArgumentException("test declaration must not be null");
        }
        if (runnable == null) {
            throw new IllegalArgumentException("test runnable must not be null");
        }
        ToolDeclaration previous = TEST_OVERLAY.get();
        TEST_OVERLAY.set(declaration);
        try {
            runnable.run();
        } finally {
            if (previous == null) {
                TEST_OVERLAY.remove();
            } else {
                TEST_OVERLAY.set(previous);
            }
        }
    }

    private static ToolDeclaration readOnly(ToolDeclaration declaration) {
        return declaration.withRetrySafety(RetrySafety.READ_ONLY);
    }

    private static ToolDeclaration guardedReadOnly(ToolDeclaration declaration) {
        return declaration.withRepeatGuarded(true).withRetrySafety(RetrySafety.READ_ONLY);
    }

    private static ToolDeclaration weightExemptReadOnly(ToolDeclaration declaration) {
        return declaration.withWeightLimitExempt(true).withRetrySafety(RetrySafety.READ_ONLY);
    }

    private static ToolDeclaration pythonSandbox(ToolDeclaration declaration) {
        return declaration.withConcurrencyThrottled(true)
                .withRetrySafety(RetrySafety.IDEMPOTENT)
                .withCreditRule(CreditRule.EXECUTE_PYTHON);
    }

    private static ToolDeclaration guardedIdempotent(ToolDeclaration declaration) {
        return declaration.withRepeatGuarded(true).withRetrySafety(RetrySafety.IDEMPOTENT);
    }

    private AgentToolRegistry() {
    }

    /** 全部声明（登记顺序）。当前线程若有测试追加项，一并返回。 */
    public static Collection<ToolDeclaration> all() {
        ToolDeclaration overlay = TEST_OVERLAY.get();
        if (overlay == null) {
            return DECLARATIONS;
        }
        List<ToolDeclaration> combined = new ArrayList<>(DECLARATIONS.size() + 1);
        boolean replaced = false;
        for (ToolDeclaration declaration : DECLARATIONS) {
            if (declaration.name().equals(overlay.name())) {
                combined.add(overlay);
                replaced = true;
            } else {
                combined.add(declaration);
            }
        }
        if (!replaced) {
            combined.add(overlay);
        }
        return Collections.unmodifiableList(combined);
    }

    /** 生产声明面工具名集合（登记顺序的不可变副本）。当前线程若有测试追加项，一并计入。 */
    public static Set<String> declaredToolNames() {
        LinkedHashSet<String> names = new LinkedHashSet<>(BY_NAME.keySet());
        ToolDeclaration overlay = TEST_OVERLAY.get();
        if (overlay != null) {
            names.add(overlay.name());
        }
        return Collections.unmodifiableSet(names);
    }

    /** 按名查声明；未登记返回 empty。当前线程的测试追加项优先。 */
    public static Optional<ToolDeclaration> find(String name) {
        ToolDeclaration overlay = TEST_OVERLAY.get();
        if (overlay != null && overlay.name().equals(name)) {
            return Optional.of(overlay);
        }
        return Optional.ofNullable(BY_NAME.get(name));
    }

    /** 按名取声明；未登记直接失败（出问题就拒绝继续）。 */
    public static ToolDeclaration require(String name) {
        return find(name).orElseThrow(() ->
                new IllegalArgumentException("tool not declared in AgentToolRegistry: " + name));
    }

    /** 按工具名取中文短名；未登记、参数为空或扩展工具未配置时返回 null。 */
    public static String displayName(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return null;
        }
        return DISPLAY_NAMES.get(toolName);
    }

    /** 按工具名取中文短名；未登记、参数为空或扩展工具未配置时返回 empty。 */
    public static Optional<String> findDisplayName(String toolName) {
        return Optional.ofNullable(displayName(toolName));
    }

    /** 指定压缩资格的工具名集合。 */
    public static Set<String> namesWithCompression(Compression compression) {
        Set<String> names = new LinkedHashSet<>();
        for (ToolDeclaration declaration : DECLARATIONS) {
            if (declaration.compression() == compression) {
                names.add(declaration.name());
            }
        }
        return Collections.unmodifiableSet(names);
    }

    /** 指定缓存族的工具名集合。 */
    public static Set<String> namesInCacheFamily(CacheFamily family) {
        Set<String> names = new LinkedHashSet<>();
        for (ToolDeclaration declaration : DECLARATIONS) {
            if (declaration.cacheFamily() == family) {
                names.add(declaration.name());
            }
        }
        return Collections.unmodifiableSet(names);
    }

    /** 指定并行说明组的工具名集合。 */
    public static Set<String> namesInParallelGroup(ParallelGroup group) {
        Set<String> names = new LinkedHashSet<>();
        for (ToolDeclaration declaration : DECLARATIONS) {
            if (declaration.parallelGroups().contains(group)) {
                names.add(declaration.name());
            }
        }
        return Collections.unmodifiableSet(names);
    }

    /** 指定批量计数键族的工具名集合。 */
    public static Set<String> namesWithBatchCountKeys(BatchCountKeys keys) {
        Set<String> names = new LinkedHashSet<>();
        for (ToolDeclaration declaration : DECLARATIONS) {
            if (declaration.batchCountKeys() == keys) {
                names.add(declaration.name());
            }
        }
        return Collections.unmodifiableSet(names);
    }

    /** 指定 canonical 覆盖来源的工具名集合。 */
    public static Set<String> namesWithCanonicalSpec(CanonicalSpec canonicalSpec) {
        Set<String> names = new LinkedHashSet<>();
        for (ToolDeclaration declaration : DECLARATIONS) {
            if (declaration.canonicalSpec() == canonicalSpec) {
                names.add(declaration.name());
            }
        }
        return Collections.unmodifiableSet(names);
    }

    /** 指定能力门控的工具名集合。 */
    public static Set<String> namesWithCapabilityGate(CapabilityGate gate) {
        Set<String> names = new LinkedHashSet<>();
        for (ToolDeclaration declaration : DECLARATIONS) {
            if (declaration.capabilityGate() == gate) {
                names.add(declaration.name());
            }
        }
        return Collections.unmodifiableSet(names);
    }

    /**
     * 工具的执行方式。
     *
     * <p>未登记的工具按普通工具返回：执行层随后会按「不认识的工具」把它当一次失败结果交给模型，
     * 不会把它当成异步作业去登记成员行。挂起与内联的分岔以这份声明为准；派发器里按子代理工具名
     * 分岔的三处判断与 {@code WaitGroupMapper.xml} 的 CASE 映射目前各自保留，翻转工具的执行方式时
     * 要一并修改。</p>
     */
    public static ExecutionMode executionMode(String name) {
        ToolDeclaration declaration = find(name).orElse(null);
        return declaration == null ? ExecutionMode.INLINE : declaration.executionMode();
    }

    /**
     * 工具写异步任务行时的种类；内联工具没有种类，返回 null。
     *
     * <p>等待组挂起语句与任务表查询只读这一份声明，不在 SQL 或 Java 里再写工具名分支。</p>
     */
    public static AsyncToolTaskKind jobKind(String name) {
        ToolDeclaration declaration = find(name).orElse(null);
        return declaration == null ? null : declaration.jobKind();
    }

    /** 指定执行方式的工具名集合。 */
    public static Set<String> namesWithExecutionMode(ExecutionMode mode) {
        Set<String> names = new LinkedHashSet<>();
        for (ToolDeclaration declaration : DECLARATIONS) {
            if (declaration.executionMode() == mode) {
                names.add(declaration.name());
            }
        }
        return Collections.unmodifiableSet(names);
    }

    /** 纳入工具前台并发闸门的工具名集合。 */
    public static Set<String> namesConcurrencyThrottled() {
        Set<String> names = new LinkedHashSet<>();
        for (ToolDeclaration declaration : DECLARATIONS) {
            if (declaration.concurrencyThrottled()) {
                names.add(declaration.name());
            }
        }
        return Collections.unmodifiableSet(names);
    }

    /** 纳入同参重复拦截的工具名集合。 */
    public static Set<String> namesRepeatGuarded() {
        Set<String> names = new LinkedHashSet<>();
        for (ToolDeclaration declaration : DECLARATIONS) {
            if (declaration.repeatGuarded()) {
                names.add(declaration.name());
            }
        }
        return Collections.unmodifiableSet(names);
    }

    /** 指定重试安全分级的工具名集合。 */
    public static Set<String> namesWithRetrySafety(RetrySafety safety) {
        Set<String> names = new LinkedHashSet<>();
        for (ToolDeclaration declaration : DECLARATIONS) {
            if (declaration.retrySafety() == safety) {
                names.add(declaration.name());
            }
        }
        return Collections.unmodifiableSet(names);
    }

    /** 指定计费规则档的工具名集合。 */
    public static Set<String> namesWithCreditRule(CreditRule creditRule) {
        Set<String> names = new LinkedHashSet<>();
        for (ToolDeclaration declaration : DECLARATIONS) {
            if (declaration.creditRule() == creditRule) {
                names.add(declaration.name());
            }
        }
        return Collections.unmodifiableSet(names);
    }

    /** 权重限流豁免的工具名集合。 */
    public static Set<String> namesWeightLimitExempt() {
        Set<String> names = new LinkedHashSet<>();
        for (ToolDeclaration declaration : DECLARATIONS) {
            if (declaration.weightLimitExempt()) {
                names.add(declaration.name());
            }
        }
        return Collections.unmodifiableSet(names);
    }

    /** 免按次工具执行计费的工具名集合。 */
    public static Set<String> namesCreditExempt() {
        Set<String> names = new LinkedHashSet<>();
        for (ToolDeclaration declaration : DECLARATIONS) {
            if (declaration.creditExempt()) {
                names.add(declaration.name());
            }
        }
        return Collections.unmodifiableSet(names);
    }
}
