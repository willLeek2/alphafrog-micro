package world.willfrog.alphafrogmicro.frontend.config;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 统一入口热配置读取入口，对应 Nacos {@code admin-console.json}。
 *
 * <p>每次 {@link #current()} 都从 {@link NacosMemoryConfigs} 取最新字节；字节没变则复用缓存。
 * 改完配置中心内容后无需重启服务。</p>
 */
@Slf4j
@Component
public class AdminConsoleConfig {

    public static final String DATA_ID = "admin-console.json";

    private final NacosMemoryConfigs nacosMemoryConfigs;
    private final ObjectMapper objectMapper;

    private boolean initialized;
    private boolean lastMissing;
    private byte[] lastRaw;
    private AdminConsoleSettings cached = AdminConsoleSettings.DEFAULT;
    private boolean missingWarned;

    public AdminConsoleConfig(NacosMemoryConfigs nacosMemoryConfigs) {
        this.nacosMemoryConfigs = nacosMemoryConfigs;
        this.objectMapper = new ObjectMapper()
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    public synchronized AdminConsoleSettings current() {
        Optional<byte[]> payload = nacosMemoryConfigs.get(DATA_ID);
        if (payload.isEmpty()) {
            return handleMissingConfig();
        }
        byte[] raw = payload.get();
        if (initialized && !lastMissing && lastRaw != null && Arrays.equals(lastRaw, raw)) {
            return cached;
        }
        initialized = true;
        lastMissing = false;
        missingWarned = false;
        lastRaw = Arrays.copyOf(raw, raw.length);
        cached = parse(raw);
        return cached;
    }

    private AdminConsoleSettings handleMissingConfig() {
        if (!initialized || !lastMissing) {
            initialized = true;
            lastMissing = true;
            lastRaw = null;
            cached = AdminConsoleSettings.DEFAULT;
            missingWarned = false;
        }
        if (!missingWarned) {
            missingWarned = true;
            log.warn("未找到统一入口配置 {}，当前使用默认值：保留 {} 天、导出目录 {}、下载有效 {} 小时",
                    DATA_ID,
                    AdminConsoleSettings.DEFAULT_AUDIT_RETENTION_DAYS,
                    AdminConsoleSettings.DEFAULT_AUDIT_EXPORT_STORAGE_DIR,
                    AdminConsoleSettings.DEFAULT_AUDIT_EXPORT_FILE_RETENTION_HOURS);
        }
        return cached;
    }

    AdminConsoleSettings parse(byte[] raw) {
        if (raw == null) {
            return AdminConsoleSettings.DEFAULT;
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(raw);
        } catch (Exception e) {
            log.warn("统一入口配置 {} 不是合法 JSON，全部回退默认值：{}", DATA_ID, e.getMessage());
            return AdminConsoleSettings.DEFAULT;
        }
        if (root == null || !root.isObject()) {
            log.warn("统一入口配置 {} 顶层必须是 JSON 对象，全部回退默认值", DATA_ID);
            return AdminConsoleSettings.DEFAULT;
        }
        int retentionDays = readPositiveInt(root, "audit_retention_days",
                AdminConsoleSettings.DEFAULT_AUDIT_RETENTION_DAYS);
        List<String> approvers = readUsernameList(root.get("audit_export_approver_usernames"));
        String storageDir = readNonBlankString(root, "audit_export_storage_dir",
                AdminConsoleSettings.DEFAULT_AUDIT_EXPORT_STORAGE_DIR);
        int fileHours = readPositiveInt(root, "audit_export_file_retention_hours",
                AdminConsoleSettings.DEFAULT_AUDIT_EXPORT_FILE_RETENTION_HOURS);
        return new AdminConsoleSettings(retentionDays, approvers, storageDir, fileHours);
    }

    private int readPositiveInt(JsonNode root, String key, int defaultValue) {
        if (!root.has(key) || root.get(key).isNull()) {
            return defaultValue;
        }
        JsonNode node = root.get(key);
        if (!node.isIntegralNumber()) {
            log.warn("统一入口配置 {} 字段 {} 不是整数，回退默认值 {}", DATA_ID, key, defaultValue);
            return defaultValue;
        }
        int value = node.asInt();
        if (value <= 0) {
            log.warn("统一入口配置 {} 字段 {}={} 必须大于 0，回退默认值 {}", DATA_ID, key, value, defaultValue);
            return defaultValue;
        }
        return value;
    }

    private String readNonBlankString(JsonNode root, String key, String defaultValue) {
        if (!root.has(key) || root.get(key).isNull()) {
            return defaultValue;
        }
        String value = root.get(key).asText("");
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return value.trim();
    }

    private List<String> readUsernameList(JsonNode node) {
        Set<String> values = new LinkedHashSet<>();
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (node.isTextual()) {
            for (String part : node.asText("").split(",")) {
                if (part != null && !part.isBlank()) {
                    values.add(part.trim());
                }
            }
            return new ArrayList<>(values);
        }
        if (node.isArray()) {
            for (JsonNode item : node) {
                if (item != null && item.isTextual() && !item.asText().isBlank()) {
                    values.add(item.asText().trim());
                }
            }
        }
        return new ArrayList<>(values);
    }

    public static String asUtf8(byte[] raw) {
        return raw == null ? "" : new String(raw, StandardCharsets.UTF_8);
    }
}
