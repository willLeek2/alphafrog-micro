package world.willfrog.agent.platform.capability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.common.pojo.config.ConfigSnapshot;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.common.service.config.ConfigProfileService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 按数据库最新账号字段和配置中心覆盖规则计算权限。不信任登录令牌里缓存的旧角色。
 */
@Slf4j
@Service
public class UserCapabilityResolver {

    public static final String CONFIG_TYPE = "agent-role-capabilities";
    public static final List<String> DEFAULT_RETRIEVAL_SOURCES = List.of("announcement", "research_report");

    private final ObjectMapper objectMapper;
    private final ObjectProvider<ConfigProfileService> configProfileService;
    private final RagFeatureSettings ragFeatureSettings;

    @Autowired
    public UserCapabilityResolver(
            ObjectMapper objectMapper,
            ObjectProvider<ConfigProfileService> configProfileService,
            RagFeatureSettings ragFeatureSettings
    ) {
        this.objectMapper = objectMapper;
        this.configProfileService = configProfileService;
        this.ragFeatureSettings = ragFeatureSettings == null
                ? RagFeatureSettings.fixed(false, "")
                : ragFeatureSettings;
    }

    /** 兼容旧调用与单元测试：固定总开关与白名单，不读取配置中心。 */
    public UserCapabilityResolver(
            ObjectMapper objectMapper,
            ObjectProvider<ConfigProfileService> configProfileService,
            boolean ragFeatureEnabled,
            String ragWhitelistUserIds
    ) {
        this(objectMapper, configProfileService, RagFeatureSettings.fixed(ragFeatureEnabled, ragWhitelistUserIds));
    }

    public UserCapabilities resolve(User user) {
        Catalog catalog = loadCatalog();
        String roleKey = resolveRoleKey(user, catalog);
        RoleCapabilityDefaults.RoleTemplate template = catalog.roles.getOrDefault(
                roleKey, RoleCapabilityDefaults.roles().get(UserCapabilities.DEFAULT_ROLE_KEY));
        PermissionOverrides overrides = PermissionOverrides.parse(
                user == null ? null : user.getPermissionOverridesJson(), objectMapper);

        Map<String, Integer> budgets = new LinkedHashMap<>(catalog.globalToolCallBudgets);
        if (template != null) {
            budgets.putAll(template.toolCallBudgetOverlays());
        }
        budgets.putAll(overrides.toolCallBudgets());

        ObservabilityTier tier = overrides.observabilityTier() != null
                ? overrides.observabilityTier()
                : (template == null ? ObservabilityTier.BASIC : template.observabilityTier());

        boolean debug = template != null && template.allowDebug();
        boolean allowStage = firstNonNull(overrides.allowStageConfigOverride(),
                firstNonNull(template == null ? null : template.allowStageConfigOverride(), debug));
        boolean allowDebugMode = firstNonNull(overrides.allowDebugMode(),
                firstNonNull(template == null ? null : template.allowDebugMode(), debug));
        boolean allowCapture = firstNonNull(overrides.allowCaptureLlmRequests(),
                firstNonNull(template == null ? null : template.allowCaptureLlmRequests(), debug));
        boolean allowPlanner = firstNonNull(overrides.allowPlannerCandidateCount(),
                firstNonNull(template == null ? null : template.allowPlannerCandidateCount(), debug));
        boolean allowContext = firstNonNull(overrides.allowContextOverride(),
                firstNonNull(template == null ? null : template.allowContextOverride(), debug));
        boolean allowProvider = firstNonNull(overrides.allowCustomProvider(),
                firstNonNull(template == null ? null : template.allowCustomProvider(), debug));
        boolean allowAdmin = firstNonNull(overrides.allowAdminDiagnostics(),
                firstNonNull(template == null ? null : template.allowAdminDiagnostics(), debug));

        Set<String> denied = new LinkedHashSet<>();
        if (template != null && template.deniedTools() != null) {
            denied.addAll(template.deniedTools());
        }
        denied.addAll(overrides.deniedTools());
        List<String> allowedTools = new ArrayList<>();
        List<String> deniedTools = new ArrayList<>();
        for (String tool : RoleCapabilityDefaults.PLATFORM_TOOLS) {
            int budget = budgets.getOrDefault(tool, catalog.defaultToolCallBudget);
            boolean hidden = denied.contains(tool) || budget <= 0;
            if (hidden) {
                deniedTools.add(tool);
            } else {
                allowedTools.add(tool);
            }
        }

        boolean ragOpen = ragFeatureSettings.isRagOpenFor(user);
        List<String> templateRetrievalSources = template == null
                ? new ArrayList<>(RoleCapabilityDefaults.DEFAULT_RETRIEVAL_SOURCES)
                : new ArrayList<>(template.allowedRetrievalSources());
        List<String> retrievalSources = ragOpen
                ? (overrides.allowedRetrievalSources() != null
                    ? new ArrayList<>(overrides.allowedRetrievalSources())
                    : templateRetrievalSources)
                : new ArrayList<>();
        List<String> searchSources = overrides.allowedSearchSources() != null
                ? new ArrayList<>(overrides.allowedSearchSources())
                : (template == null
                    ? new ArrayList<>(RoleCapabilityDefaults.DEFAULT_SEARCH_SOURCES)
                    : new ArrayList<>(template.allowedSearchSources()));
        boolean ragToolsAvailable = ragOpen && !retrievalSources.isEmpty();
        if (!ragToolsAvailable) {
            allowedTools.remove("ragSearch");
            allowedTools.remove("loadDocument");
            if (!deniedTools.contains("ragSearch")) {
                deniedTools.add("ragSearch");
            }
            if (!deniedTools.contains("loadDocument")) {
                deniedTools.add("loadDocument");
            }
            budgets.put("ragSearch", 0);
            budgets.put("loadDocument", 0);
        }

        List<String> modelTiers = overrides.allowedModelTiers().isEmpty()
                ? List.copyOf(template == null ? List.of("standard") : template.allowedModelTiers())
                : List.copyOf(overrides.allowedModelTiers());

        String displayName = template == null ? roleKey : template.displayName();
        return UserCapabilities.builder()
                .roleKey(roleKey)
                .roleDisplayName(displayName)
                .observabilityTier(tier)
                .defaultToolCallBudget(catalog.defaultToolCallBudget)
                .toolCallBudgets(budgets)
                .allowedModelTiers(modelTiers)
                .allowedTools(allowedTools)
                .deniedTools(deniedTools)
                .allowedSearchSources(searchSources)
                .allowedRetrievalSources(retrievalSources)
                .allowStageConfigOverride(allowStage)
                .allowDebugMode(allowDebugMode)
                .allowCaptureLlmRequests(allowCapture)
                .allowPlannerCandidateCount(allowPlanner)
                .allowContextOverride(allowContext)
                .allowCustomProvider(allowProvider)
                .allowAdminDiagnostics(allowAdmin)
                .adminConsoleSections(template == null ? List.of() : template.adminConsoleSections())
                .allowAdminWrite(template != null && template.allowAdminWrite())
                .build();
    }

    /**
     * 当前生效目录里的业务角色编码，含配置中心新增的角色。管理员分配角色时对照这份名单。
     */
    public Set<String> knownRoleKeys() {
        return Set.copyOf(loadCatalog().roles.keySet());
    }

    public boolean isKnownRoleKey(String roleKey) {
        return roleKey != null && loadCatalog().roles.containsKey(roleKey);
    }

    public boolean isTestCaptureUser(String userId, String laneId) {
        Catalog catalog = loadCatalog();
        if (userId != null && catalog.testCaptureLlmUserIds.contains(userId)) {
            return true;
        }
        return laneId != null && catalog.testCaptureLlmLaneIds.contains(laneId);
    }

    /**
     * 管理员身份仍以 {@code user_type == 1127} 为准。缺 {@code role_key}、未知角色或历史默认
     * {@code general_research} 一律按 {@code internal_admin} 解析，避免落到普通投研角色。
     * 库里的 {@code internal_admin} / {@code internal_admin_readonly} 用于能力细分。
     */
    private String resolveRoleKey(User user, Catalog catalog) {
        if (user != null && user.getUserType() != null && user.getUserType() == UserCapabilities.ADMIN_USER_TYPE) {
            String stored = user.getRoleKey();
            if (UserCapabilities.INTERNAL_ADMIN_READONLY_ROLE_KEY.equals(stored)
                    || UserCapabilities.INTERNAL_ADMIN_ROLE_KEY.equals(stored)) {
                if (catalog.roles.containsKey(stored)) {
                    return stored;
                }
            }
            return UserCapabilities.INTERNAL_ADMIN_ROLE_KEY;
        }
        String roleKey = user == null ? null : user.getRoleKey();
        if (roleKey == null || roleKey.isBlank()) {
            return UserCapabilities.DEFAULT_ROLE_KEY;
        }
        if (!catalog.roles.containsKey(roleKey)) {
            return UserCapabilities.DEFAULT_ROLE_KEY;
        }
        return roleKey;
    }

    /** 当前账号是否命中知识库开放条件（总开关或白名单），供网关与校验器复用同一判断。 */
    public boolean isRagOpenFor(User user) {
        return ragFeatureSettings.isRagOpenFor(user);
    }

    private Catalog loadCatalog() {
        Catalog defaults = Catalog.defaults();
        ConfigProfileService service = configProfileService == null ? null : configProfileService.getIfAvailable();
        if (service == null) {
            return defaults;
        }
        try {
            Map<String, Object> active = service.getActiveWithReplicas(CONFIG_TYPE);
            Object snapshotObj = active.get("activeSnapshot");
            if (!(snapshotObj instanceof ConfigSnapshot snapshot) || snapshot.getContentJson() == null) {
                return defaults;
            }
            return Catalog.merge(defaults, objectMapper.readTree(snapshot.getContentJson()));
        } catch (Exception e) {
            log.debug("业务角色配置未激活，使用内置默认值: {}", e.getMessage());
            return defaults;
        }
    }

    private static boolean firstNonNull(Boolean override, boolean fallback) {
        return override == null ? fallback : override;
    }

    private record Catalog(
            int defaultToolCallBudget,
            Map<String, Integer> globalToolCallBudgets,
            Map<String, RoleCapabilityDefaults.RoleTemplate> roles,
            Set<String> testCaptureLlmUserIds,
            Set<String> testCaptureLlmLaneIds
    ) {
        static Catalog defaults() {
            return new Catalog(
                    RoleCapabilityDefaults.DEFAULT_TOOL_CALL_BUDGET,
                    RoleCapabilityDefaults.globalToolCallBudgets(),
                    RoleCapabilityDefaults.roles(),
                    Set.of(),
                    Set.of()
            );
        }

        static Catalog merge(Catalog defaults, JsonNode root) {
            if (root == null || !root.isObject()) {
                return defaults;
            }
            int defaultBudget = root.has("defaultToolCallBudget")
                    ? Math.max(0, root.get("defaultToolCallBudget").asInt())
                    : defaults.defaultToolCallBudget;
            Map<String, Integer> budgets = new LinkedHashMap<>(defaults.globalToolCallBudgets);
            JsonNode globalNode = root.get("globalToolCallBudgets");
            if (globalNode != null && globalNode.isObject()) {
                globalNode.fields().forEachRemaining(entry -> {
                    if (entry.getValue().isNumber()) {
                        budgets.put(entry.getKey(), Math.max(0, entry.getValue().asInt()));
                    }
                });
            }
            Map<String, RoleCapabilityDefaults.RoleTemplate> roles = new LinkedHashMap<>(defaults.roles);
            JsonNode rolesNode = root.get("roles");
            if (rolesNode != null && rolesNode.isObject()) {
                rolesNode.fields().forEachRemaining(entry -> {
                    RoleCapabilityDefaults.RoleTemplate existing = roles.get(entry.getKey());
                    roles.put(entry.getKey(), mergeRole(entry.getKey(), existing, entry.getValue()));
                });
            }
            Set<String> userIds = readStringSet(root.get("testCaptureLlmUserIds"));
            Set<String> laneIds = readStringSet(root.get("testCaptureLlmLaneIds"));
            return new Catalog(defaultBudget, budgets, roles, userIds, laneIds);
        }

        private static RoleCapabilityDefaults.RoleTemplate mergeRole(
                String roleKey,
                RoleCapabilityDefaults.RoleTemplate existing,
                JsonNode node
        ) {
            String displayName = node.path("displayName").asText(
                    existing == null ? roleKey : existing.displayName());
            ObservabilityTier tier = node.has("observabilityTier")
                    ? ObservabilityTier.fromWire(node.get("observabilityTier").asText())
                    : (existing == null ? ObservabilityTier.BASIC : existing.observabilityTier());
            Map<String, Integer> overlays = existing == null
                    ? new LinkedHashMap<>()
                    : new LinkedHashMap<>(existing.toolCallBudgetOverlays());
            JsonNode budgetNode = node.get("toolCallBudgets");
            if (budgetNode != null && budgetNode.isObject()) {
                budgetNode.fields().forEachRemaining(entry -> {
                    if (entry.getValue().isNumber()) {
                        overlays.put(entry.getKey(), Math.max(0, entry.getValue().asInt()));
                    }
                });
            }
            List<String> modelTiers = existing == null ? List.of("standard") : existing.allowedModelTiers();
            JsonNode tiersNode = node.get("allowedModelTiers");
            if (tiersNode != null && tiersNode.isArray() && !tiersNode.isEmpty()) {
                List<String> parsed = new ArrayList<>();
                for (JsonNode item : tiersNode) {
                    parsed.add(item.asText());
                }
                modelTiers = parsed;
            }
            List<String> deniedTools = existing == null || existing.deniedTools() == null
                    ? new ArrayList<>()
                    : new ArrayList<>(existing.deniedTools());
            JsonNode deniedNode = node.get("deniedTools");
            if (deniedNode != null && deniedNode.isArray()) {
                deniedTools = new ArrayList<>();
                for (JsonNode item : deniedNode) {
                    if (item.isTextual() && !item.asText().isBlank()) {
                        deniedTools.add(item.asText());
                    }
                }
            }
            boolean fallbackDebug = existing != null && existing.allowDebug();
            Boolean allowDebugMode = readBooleanOrDefault(node, "allowDebugMode",
                    existing == null ? fallbackDebug : existing.allowDebugMode());
            List<String> allowedSearchSources = readOptionalStringList(node, "allowedSearchSources");
            if (allowedSearchSources == null) {
                allowedSearchSources = existing == null
                        ? RoleCapabilityDefaults.DEFAULT_SEARCH_SOURCES
                        : existing.allowedSearchSources();
            }
            List<String> allowedRetrievalSources = readOptionalStringList(node, "allowedRetrievalSources");
            if (allowedRetrievalSources == null) {
                allowedRetrievalSources = existing == null
                        ? RoleCapabilityDefaults.DEFAULT_RETRIEVAL_SOURCES
                        : existing.allowedRetrievalSources();
            }
            List<String> adminConsoleSections = readOptionalStringList(node, "adminConsoleSections");
            if (adminConsoleSections == null) {
                adminConsoleSections = existing == null ? List.of() : existing.adminConsoleSections();
            }
            boolean allowAdminWrite = Boolean.TRUE.equals(readBooleanOrDefault(node, "allowAdminWrite",
                    existing == null ? Boolean.FALSE : existing.allowAdminWrite()));
            return new RoleCapabilityDefaults.RoleTemplate(
                    displayName,
                    tier,
                    overlays,
                    modelTiers,
                    deniedTools,
                    readBooleanOrDefault(node, "allowStageConfigOverride",
                            existing == null ? fallbackDebug : existing.allowStageConfigOverride()),
                    allowDebugMode,
                    readBooleanOrDefault(node, "allowCaptureLlmRequests",
                            existing == null ? fallbackDebug : existing.allowCaptureLlmRequests()),
                    readBooleanOrDefault(node, "allowPlannerCandidateCount",
                            existing == null ? fallbackDebug : existing.allowPlannerCandidateCount()),
                    readBooleanOrDefault(node, "allowContextOverride",
                            existing == null ? fallbackDebug : existing.allowContextOverride()),
                    readBooleanOrDefault(node, "allowCustomProvider",
                            existing == null ? fallbackDebug : existing.allowCustomProvider()),
                    readBooleanOrDefault(node, "allowAdminDiagnostics",
                            existing == null ? fallbackDebug : existing.allowAdminDiagnostics()),
                    allowedSearchSources,
                    allowedRetrievalSources,
                    adminConsoleSections,
                    allowAdminWrite
            );
        }

        private static List<String> readOptionalStringList(JsonNode node, String field) {
            if (node == null || !node.has(field) || node.get(field).isNull() || !node.get(field).isArray()) {
                return null;
            }
            List<String> values = new ArrayList<>();
            for (JsonNode item : node.get(field)) {
                if (item != null && item.isTextual() && !item.asText().isBlank()) {
                    values.add(item.asText());
                }
            }
            return values;
        }

        private static Boolean readBooleanOrDefault(JsonNode node, String field, Boolean fallback) {
            if (node != null && node.has(field) && !node.get(field).isNull()) {
                return node.get(field).asBoolean();
            }
            return fallback;
        }

        private static Set<String> readStringSet(JsonNode node) {
            Set<String> values = new LinkedHashSet<>();
            if (node == null || !node.isArray()) {
                return values;
            }
            for (JsonNode item : node) {
                if (item.isTextual() && !item.asText().isBlank()) {
                    values.add(item.asText());
                }
            }
            return values;
        }
    }
}
