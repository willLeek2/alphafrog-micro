package world.willfrog.agent.platform.capability;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 当前账号生效的业务角色权限。创建运行和追问时写入运行扩展字段快照，目录接口按同一份结果过滤。
 */
public final class UserCapabilities {

    public static final String TOOL_CALL_BUDGET_EXCEEDED = "TOOL_CALL_BUDGET_EXCEEDED";
    public static final String TOOL_PERMISSION_DENIED = "TOOL_PERMISSION_DENIED";
    public static final String TOOL_PERMISSION_CHECK_UNAVAILABLE = "TOOL_PERMISSION_CHECK_UNAVAILABLE";
    public static final int ADMIN_USER_TYPE = 1127;
    public static final String DEFAULT_ROLE_KEY = "general_research";
    public static final String INTERNAL_ADMIN_ROLE_KEY = "internal_admin";
    public static final String INTERNAL_ADMIN_READONLY_ROLE_KEY = "internal_admin_readonly";

    private final String roleKey;
    private final String roleDisplayName;
    private final ObservabilityTier observabilityTier;
    private final int defaultToolCallBudget;
    private final Map<String, Integer> toolCallBudgets;
    private final List<String> allowedModelTiers;
    private final List<String> allowedTools;
    private final List<String> deniedTools;
    private final List<String> allowedSearchSources;
    private final List<String> allowedRetrievalSources;
    private final Integer maxCodeInterpreterCredits;
    private final boolean allowStageConfigOverride;
    private final boolean allowDebugMode;
    private final boolean allowCaptureLlmRequests;
    private final boolean allowPlannerCandidateCount;
    private final boolean allowContextOverride;
    private final boolean allowCustomProvider;
    private final boolean allowAdminDiagnostics;
    private final List<String> adminConsoleSections;
    private final boolean allowAdminWrite;

    private UserCapabilities(Builder builder) {
        this.roleKey = builder.roleKey;
        this.roleDisplayName = builder.roleDisplayName;
        this.observabilityTier = builder.observabilityTier;
        this.defaultToolCallBudget = builder.defaultToolCallBudget;
        this.toolCallBudgets = Map.copyOf(builder.toolCallBudgets);
        this.allowedModelTiers = List.copyOf(builder.allowedModelTiers);
        this.allowedTools = List.copyOf(builder.allowedTools);
        this.deniedTools = List.copyOf(builder.deniedTools);
        this.allowedSearchSources = List.copyOf(builder.allowedSearchSources);
        this.allowedRetrievalSources = List.copyOf(builder.allowedRetrievalSources);
        this.maxCodeInterpreterCredits = builder.maxCodeInterpreterCredits;
        this.allowStageConfigOverride = builder.allowStageConfigOverride;
        this.allowDebugMode = builder.allowDebugMode;
        this.allowCaptureLlmRequests = builder.allowCaptureLlmRequests;
        this.allowPlannerCandidateCount = builder.allowPlannerCandidateCount;
        this.allowContextOverride = builder.allowContextOverride;
        this.allowCustomProvider = builder.allowCustomProvider;
        this.allowAdminDiagnostics = builder.allowAdminDiagnostics;
        this.adminConsoleSections = List.copyOf(builder.adminConsoleSections);
        this.allowAdminWrite = builder.allowAdminWrite;
    }

    public String roleKey() {
        return roleKey;
    }

    public String roleDisplayName() {
        return roleDisplayName;
    }

    public ObservabilityTier observabilityTier() {
        return observabilityTier;
    }

    public int defaultToolCallBudget() {
        return defaultToolCallBudget;
    }

    public Map<String, Integer> toolCallBudgets() {
        return toolCallBudgets;
    }

    public List<String> allowedModelTiers() {
        return allowedModelTiers;
    }

    public List<String> allowedTools() {
        return allowedTools;
    }

    public List<String> deniedTools() {
        return deniedTools;
    }

    public List<String> allowedSearchSources() {
        return allowedSearchSources;
    }

    public List<String> allowedRetrievalSources() {
        return allowedRetrievalSources;
    }

    public Integer maxCodeInterpreterCredits() {
        return maxCodeInterpreterCredits;
    }

    public boolean allowStageConfigOverride() {
        return allowStageConfigOverride;
    }

    public boolean allowDebugMode() {
        return allowDebugMode;
    }

    public boolean allowCaptureLlmRequests() {
        return allowCaptureLlmRequests;
    }

    public boolean allowPlannerCandidateCount() {
        return allowPlannerCandidateCount;
    }

    public boolean allowContextOverride() {
        return allowContextOverride;
    }

    public boolean allowCustomProvider() {
        return allowCustomProvider;
    }

    public boolean allowAdminDiagnostics() {
        return allowAdminDiagnostics;
    }

    public List<String> adminConsoleSections() {
        return adminConsoleSections;
    }

    public boolean allowAdminWrite() {
        return allowAdminWrite;
    }

    public int budgetFor(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return 0;
        }
        Integer override = toolCallBudgets.get(toolName);
        return override == null ? defaultToolCallBudget : override;
    }

    public boolean allowsTool(String toolName) {
        return allowedTools.contains(toolName) && budgetFor(toolName) > 0;
    }

    /**
     * 模型目录条目的 {@code features} 里若带 {@code standard}/{@code advanced} 档位，
     * 只保留当前角色 {@code allowedModelTiers} 覆盖的条目。没有档位标记的条目保持可见。
     */
    public boolean allowsModelFeatures(List<String> features) {
        if (allowedModelTiers.isEmpty() || features == null || features.isEmpty()) {
            return true;
        }
        boolean catalogHasTier = false;
        for (String feature : features) {
            if ("standard".equals(feature) || "advanced".equals(feature)) {
                catalogHasTier = true;
                if (allowedModelTiers.contains(feature)) {
                    return true;
                }
            }
        }
        return !catalogHasTier;
    }

    /**
     * 写入运行扩展字段的权限快照。子运行继承同一份清单，追问按最新角色刷新。
     */
    public Map<String, Object> toRunExtSnapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("role_key", roleKey);
        snapshot.put("observability_tier", observabilityTier.wireName());
        snapshot.put("allowed_tools", new ArrayList<>(allowedTools));
        snapshot.put("denied_tools", new ArrayList<>(deniedTools));
        snapshot.put("tool_call_budgets", new LinkedHashMap<>(toolCallBudgets));
        snapshot.put("default_tool_call_budget", defaultToolCallBudget);
        snapshot.put("allowed_model_tiers", new ArrayList<>(allowedModelTiers));
        snapshot.put("allowed_search_sources", new ArrayList<>(allowedSearchSources));
        snapshot.put("allowed_retrieval_sources", new ArrayList<>(allowedRetrievalSources));
        snapshot.put("allow_stage_config_override", allowStageConfigOverride);
        snapshot.put("allow_debug_mode", allowDebugMode);
        snapshot.put("allow_capture_llm_requests", allowCaptureLlmRequests);
        snapshot.put("allow_planner_candidate_count", allowPlannerCandidateCount);
        snapshot.put("allow_context_override", allowContextOverride);
        snapshot.put("allow_custom_provider", allowCustomProvider);
        snapshot.put("allow_admin_diagnostics", allowAdminDiagnostics);
        return snapshot;
    }

    /**
     * {@code GET /api/agent/permissions} 与 {@code GET /api/auth/me} 顶层 {@code capabilities} 使用同一结构。
     */
    public Map<String, Object> toPublicMap() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("roleKey", roleKey);
        data.put("roleDisplayName", roleDisplayName);
        data.put("observabilityTier", observabilityTier.wireName());
        data.put("defaultToolCallBudget", defaultToolCallBudget);
        data.put("toolCallBudgets", new LinkedHashMap<>(toolCallBudgets));
        data.put("allowedModelTiers", new ArrayList<>(allowedModelTiers));
        data.put("allowedTools", new ArrayList<>(allowedTools));
        data.put("deniedTools", new ArrayList<>(deniedTools));
        data.put("allowedSearchSources", new ArrayList<>(allowedSearchSources));
        data.put("allowedRetrievalSources", new ArrayList<>(allowedRetrievalSources));
        data.put("maxCodeInterpreterCredits", maxCodeInterpreterCredits);
        data.put("allowStageConfigOverride", allowStageConfigOverride);
        data.put("allowDebugMode", allowDebugMode);
        data.put("allowCaptureLlmRequests", allowCaptureLlmRequests);
        data.put("allowPlannerCandidateCount", allowPlannerCandidateCount);
        data.put("allowContextOverride", allowContextOverride);
        data.put("allowCustomProvider", allowCustomProvider);
        data.put("allowAdminDiagnostics", allowAdminDiagnostics);
        data.put("adminConsoleSections", new ArrayList<>(adminConsoleSections));
        data.put("allowAdminWrite", allowAdminWrite);
        return data;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String roleKey = DEFAULT_ROLE_KEY;
        private String roleDisplayName = "综合投研";
        private ObservabilityTier observabilityTier = ObservabilityTier.BASIC;
        private int defaultToolCallBudget = 50;
        private Map<String, Integer> toolCallBudgets = new LinkedHashMap<>();
        private List<String> allowedModelTiers = List.of("standard");
        private List<String> allowedTools = List.of();
        private List<String> deniedTools = List.of();
        private List<String> allowedSearchSources = List.of("external_info");
        private List<String> allowedRetrievalSources = List.of();
        private Integer maxCodeInterpreterCredits;
        private boolean allowStageConfigOverride;
        private boolean allowDebugMode;
        private boolean allowCaptureLlmRequests;
        private boolean allowPlannerCandidateCount;
        private boolean allowContextOverride;
        private boolean allowCustomProvider;
        private boolean allowAdminDiagnostics;
        private List<String> adminConsoleSections = List.of();
        private boolean allowAdminWrite;

        public Builder roleKey(String roleKey) {
            this.roleKey = Objects.requireNonNull(roleKey);
            return this;
        }

        public Builder roleDisplayName(String roleDisplayName) {
            this.roleDisplayName = Objects.requireNonNull(roleDisplayName);
            return this;
        }

        public Builder observabilityTier(ObservabilityTier observabilityTier) {
            this.observabilityTier = Objects.requireNonNull(observabilityTier);
            return this;
        }

        public Builder defaultToolCallBudget(int defaultToolCallBudget) {
            this.defaultToolCallBudget = defaultToolCallBudget;
            return this;
        }

        public Builder toolCallBudgets(Map<String, Integer> toolCallBudgets) {
            this.toolCallBudgets = new LinkedHashMap<>(toolCallBudgets);
            return this;
        }

        public Builder allowedModelTiers(List<String> allowedModelTiers) {
            this.allowedModelTiers = new ArrayList<>(allowedModelTiers);
            return this;
        }

        public Builder allowedTools(List<String> allowedTools) {
            this.allowedTools = new ArrayList<>(allowedTools);
            return this;
        }

        public Builder deniedTools(List<String> deniedTools) {
            this.deniedTools = new ArrayList<>(deniedTools);
            return this;
        }

        public Builder allowedSearchSources(List<String> allowedSearchSources) {
            this.allowedSearchSources = new ArrayList<>(allowedSearchSources);
            return this;
        }

        public Builder allowedRetrievalSources(List<String> allowedRetrievalSources) {
            this.allowedRetrievalSources = new ArrayList<>(allowedRetrievalSources);
            return this;
        }

        public Builder maxCodeInterpreterCredits(Integer maxCodeInterpreterCredits) {
            this.maxCodeInterpreterCredits = maxCodeInterpreterCredits;
            return this;
        }

        public Builder allowStageConfigOverride(boolean allowStageConfigOverride) {
            this.allowStageConfigOverride = allowStageConfigOverride;
            return this;
        }

        public Builder allowDebugMode(boolean allowDebugMode) {
            this.allowDebugMode = allowDebugMode;
            return this;
        }

        public Builder allowCaptureLlmRequests(boolean allowCaptureLlmRequests) {
            this.allowCaptureLlmRequests = allowCaptureLlmRequests;
            return this;
        }

        public Builder allowPlannerCandidateCount(boolean allowPlannerCandidateCount) {
            this.allowPlannerCandidateCount = allowPlannerCandidateCount;
            return this;
        }

        public Builder allowContextOverride(boolean allowContextOverride) {
            this.allowContextOverride = allowContextOverride;
            return this;
        }

        public Builder allowCustomProvider(boolean allowCustomProvider) {
            this.allowCustomProvider = allowCustomProvider;
            return this;
        }

        public Builder allowAdminDiagnostics(boolean allowAdminDiagnostics) {
            this.allowAdminDiagnostics = allowAdminDiagnostics;
            return this;
        }

        public Builder adminConsoleSections(List<String> adminConsoleSections) {
            this.adminConsoleSections = adminConsoleSections == null
                    ? new ArrayList<>()
                    : new ArrayList<>(adminConsoleSections);
            return this;
        }

        public Builder allowAdminWrite(boolean allowAdminWrite) {
            this.allowAdminWrite = allowAdminWrite;
            return this;
        }

        public UserCapabilities build() {
            return new UserCapabilities(this);
        }
    }
}
