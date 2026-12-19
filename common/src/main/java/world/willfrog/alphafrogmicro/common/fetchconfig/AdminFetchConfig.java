package world.willfrog.alphafrogmicro.common.fetchconfig;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.Optional;

/**
 * 抓取任务控制面的热配置读取入口，对应 Nacos 配置 {@code admin-fetch.json}
 * （DataId 即 {@link #DATA_ID}）。配置项的默认值、配置键和允许范围以 {@code impl.md}
 * 第四节配置表为准，再加上负责人 2026-12-19 补充裁定的 4 个配置键
 * （{@code request_timeout_seconds}、{@code upstream_error_max_chars}、
 * {@code error_summary_max_chars}、{@code request_params_summary_max_chars}），一共 28 项，全部是整数。
 *
 * <p><b>怎么做到热更新：</b>每次调用 {@link #current()} 都去 {@link NacosMemoryConfigs}
 * 读取该 DataId 的最新原始字节，不需要 {@code @RefreshScope}，也不需要重启服务。
 * 为了避免重复解析和重复打告警，会按字节内容缓存上一次的解析结果：只要字节内容和
 * 上次完全一样（{@link Arrays#equals(byte[], byte[])}），就直接返回缓存结果；
 * 只有字节内容变了（包括从「没有配置」变成「有配置」、从「有配置」变成「没有配置」）
 * 才会重新解析。</p>
 *
 * <p><b>出错时的处理：</b>
 * <ul>
 *   <li>没有找到该配置（{@link NacosMemoryConfigs#get(String)} 返回空）：全部用默认值，
 *       并打一条 warn 日志；同一段「缺失」状态只提醒一次，配置出现过之后再消失可以再提醒一次。</li>
 *   <li>内容不是合法 JSON、或者 JSON 根节点不是对象：全部用默认值，并打 warn 日志；
 *       同一份坏字节只提醒一次。</li>
 *   <li>某个字段缺失：该字段安静地使用默认值，不告警。</li>
 *   <li>某个字段存在但非法（不是整数、超出 int 范围、或者超出允许范围）：只有该字段
 *       回退默认值并打 warn 日志（日志里写明字段名、实际值和允许范围），其他合法字段照常生效；
 *       同一份字节只在第一次解析时告警一次。</li>
 *   <li>未知字段直接忽略，不告警。</li>
 * </ul>
 * </p>
 *
 * <p><b>租约续期与有效期的特殊约束：</b>配置表要求
 * {@code lease_renew_interval_seconds} 必须小于 {@code lease_ttl_seconds}（否则租约可能在
 * 续期之前就过期）。如果两个字段各自合法、但生效值满足「续期间隔 &gt;= 租约有效期」，
 * 则先把续期间隔回退为默认值 15 秒并告警；如果回退成 15 秒后仍然不小于租约有效期
 * （例如租约有效期被配成 10 到 15 秒，且没有提供合法的、更小的续期间隔），再把续期间隔
 * 收紧为 {@code Math.max(1, 租约有效期 - 1)} 并再告警一次，保证续期间隔一定小于租约有效期。
 * 如果用户显式配置的是合法且小于租约有效期的值（例如租约有效期 10 秒、续期间隔 5 秒），
 * 则原样保留用户的值。</p>
 *
 * <p>线程安全：{@link #current()} 用 {@code synchronized} 保护缓存字段，多个线程同时调用
 * 不会互相干扰。</p>
 */
@Slf4j
@Component
public class AdminFetchConfig {

    /** Nacos 配置中心的配置名（DataId）。 */
    public static final String DATA_ID = "admin-fetch.json";

    /** 单个非法值在告警日志里最多展示的字符数，避免超长内容把日志刷爆。 */
    private static final int MAX_LOGGED_VALUE_LENGTH = 120;

    /** 解析异常原因在告警日志里最多展示的字符数。 */
    private static final int MAX_LOGGED_REASON_LENGTH = 200;

    private final NacosMemoryConfigs nacosMemoryConfigs;

    /** 只用来把配置字节解析成 JsonNode；构造完成后不再修改配置，线程安全。 */
    private final ObjectMapper objectMapper;

    // 以下缓存字段只在 current() 的 synchronized 块里读写。

    /** 是否已经处理过至少一次（用来区分「从未读取过」和「上次读到的就是缺失」）。 */
    private boolean initialized;

    /** 上次读取时配置是否为「缺失」（NacosMemoryConfigs.get 返回空）。 */
    private boolean lastMissing;

    /** 上次解析的原始字节；缺失时为 null。 */
    private byte[] lastRaw;

    /** 上次解析得到的生效配置；缺失或解析失败时为默认值。 */
    private AdminFetchSettings cached = AdminFetchSettings.DEFAULT;

    /** 本轮「缺失」状态是否已经告警过；配置出现后会重置，配置再消失时可以重新告警一次。 */
    private boolean missingWarned;

    public AdminFetchConfig(NacosMemoryConfigs nacosMemoryConfigs) {
        this.nacosMemoryConfigs = nacosMemoryConfigs;
        // 打开 FAIL_ON_TRAILING_TOKENS：根对象后面如果还有多余的垃圾内容，也按「不是合法 JSON」处理。
        this.objectMapper = new ObjectMapper()
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    /**
     * 读取当前生效的抓取控制面配置。
     *
     * <p>每次调用都会向 {@link NacosMemoryConfigs} 取一次最新字节；字节没变时直接返回缓存，
     * 字节变了才重新解析。配置缺失、解析失败或个别字段非法时按类注释里的规则回退默认值并告警。</p>
     *
     * @return 当前生效的配置快照，永不为 null
     */
    public synchronized AdminFetchSettings current() {
        Optional<byte[]> payload = nacosMemoryConfigs.get(DATA_ID);
        if (payload.isEmpty()) {
            return handleMissingConfig();
        }

        byte[] raw = payload.get();
        if (initialized && !lastMissing && lastRaw != null && Arrays.equals(lastRaw, raw)) {
            // 字节内容与上次处理的完全一样：直接复用上次的解析结果，不重复解析，也不重复告警。
            return cached;
        }

        // 字节内容发生了变化（含从无到有、从有到无）：重新解析。
        initialized = true;
        lastMissing = false;
        missingWarned = false;
        lastRaw = Arrays.copyOf(raw, raw.length);
        cached = parse(raw);
        return cached;
    }

    /**
     * 处理「配置缺失」状态：返回默认值，并保证同一段缺失状态只告警一次。
     */
    private AdminFetchSettings handleMissingConfig() {
        if (!initialized || !lastMissing) {
            // 第一次读取就是缺失，或者配置从「有」变成了「无」：重置缺失状态，允许重新告警一次。
            initialized = true;
            lastMissing = true;
            lastRaw = null;
            cached = AdminFetchSettings.DEFAULT;
            missingWarned = false;
        }
        if (!missingWarned) {
            missingWarned = true;
            log.warn("未找到抓取控制配置 {}（配置中心内存快照里没有这份配置），当前全部使用默认值；请确认该配置已订阅并推送", DATA_ID);
        }
        return cached;
    }

    /**
     * 解析一份配置原始字节并逐个字段校验。
     *
     * <p>包级可见（没有 {@code public}），方便同包单元测试直接调用；生产代码统一通过
     * {@link #current()} 使用（{@link #current()} 负责按字节缓存，保证同一份字节只解析告警一次）。
     * 本方法本身不做缓存，每次调用都会按内容重新解析和告警。</p>
     *
     * @param raw 配置文件的原始字节
     * @return 解析并校验后的配置；整份内容不合法时返回默认配置
     */
    AdminFetchSettings parse(byte[] raw) {
        if (raw == null) {
            log.warn("抓取控制配置 {} 的原始内容是 null，全部回退默认值", DATA_ID);
            return AdminFetchSettings.DEFAULT;
        }

        JsonNode root;
        try {
            root = objectMapper.readTree(raw);
        } catch (Exception e) {
            log.warn("抓取控制配置 {} 不是合法的 JSON（原因：{}），全部回退默认值",
                    DATA_ID, abbreviate(e.getMessage(), MAX_LOGGED_REASON_LENGTH));
            return AdminFetchSettings.DEFAULT;
        }

        if (root == null || root.isMissingNode()) {
            log.warn("抓取控制配置 {} 内容为空（或只有空白字符），全部回退默认值", DATA_ID);
            return AdminFetchSettings.DEFAULT;
        }
        if (!root.isObject()) {
            log.warn("抓取控制配置 {} 的顶层必须是 JSON 对象（实际为：{}），全部回退默认值",
                    DATA_ID, describeNode(root));
            return AdminFetchSettings.DEFAULT;
        }

        EnumMap<Setting, Integer> values = new EnumMap<>(Setting.class);
        for (Setting setting : Setting.values()) {
            values.put(setting, resolveInt(root, setting));
        }

        applyLeaseIntervalRule(values);

        return new AdminFetchSettings(
                values.get(Setting.WORKER_THREADS),
                values.get(Setting.TASK_INTERVAL_MS),
                values.get(Setting.MAX_LEAF_TASKS),
                values.get(Setting.MAX_RUNTIME_SECONDS),
                values.get(Setting.MAX_PAGES),
                values.get(Setting.MAX_ITEMS),
                values.get(Setting.MAX_CONCURRENT_REQUESTS),
                values.get(Setting.MAX_RESPONSE_BYTES),
                values.get(Setting.LOG_MAX_CHARS),
                values.get(Setting.RETRY_MAX_ATTEMPTS),
                values.get(Setting.RETRY_INITIAL_DELAY_SECONDS),
                values.get(Setting.CONSECUTIVE_FAILURE_THRESHOLD),
                values.get(Setting.TOTAL_FAILURE_THRESHOLD),
                values.get(Setting.USER_RUNNING_JOB_LIMIT),
                values.get(Setting.DEBUG_REQUEST_TTL_HOURS),
                values.get(Setting.DEBUG_REQUEST_MAX_ENTRIES),
                values.get(Setting.DEBUG_REQUEST_MAX_BYTES),
                values.get(Setting.PREVIEW_LIMIT),
                values.get(Setting.LEASE_TTL_SECONDS),
                values.get(Setting.LEASE_RENEW_INTERVAL_SECONDS),
                values.get(Setting.HEARTBEAT_WRITEBACK_INTERVAL_SECONDS),
                values.get(Setting.LEASE_SCAN_INTERVAL_SECONDS),
                values.get(Setting.PENDING_SCAN_INTERVAL_SECONDS),
                values.get(Setting.RETRY_SCAN_INTERVAL_SECONDS),
                values.get(Setting.REQUEST_TIMEOUT_SECONDS),
                values.get(Setting.UPSTREAM_ERROR_MAX_CHARS),
                values.get(Setting.ERROR_SUMMARY_MAX_CHARS),
                values.get(Setting.REQUEST_PARAMS_SUMMARY_MAX_CHARS)
        );
    }

    /**
     * 读取一个整数字段：字段缺失用默认值且不告警；存在但不是整数（字符串、小数、布尔、null、
     * 数组、对象、超出 int 范围的整数都算非法）或超出允许范围时回退默认值并告警。
     */
    private int resolveInt(JsonNode root, Setting setting) {
        JsonNode node = root.get(setting.key);
        if (node == null || node.isMissingNode()) {
            // 字段缺失：安静地使用默认值，不告警。
            return setting.defaultValue;
        }
        // 只接受 JSON 整数节点（例如 8）；"8"、4.5、4.0、true、null、[]、{} 以及超过 int 的整数都算非法。
        if (!node.isIntegralNumber() || !node.canConvertToInt()) {
            log.warn("抓取控制配置 {} 的字段 {} 取值非法（实际值：{}，要求为 {} 到 {} 之间的整数），该字段回退默认值 {}",
                    DATA_ID, setting.key, describeNode(node), setting.min, setting.max, setting.defaultValue);
            return setting.defaultValue;
        }
        int value = node.intValue();
        if (value < setting.min || value > setting.max) {
            log.warn("抓取控制配置 {} 的字段 {} 超出允许范围（实际值：{}，允许范围：{} 到 {} 含边界），该字段回退默认值 {}",
                    DATA_ID, setting.key, value, setting.min, setting.max, setting.defaultValue);
            return setting.defaultValue;
        }
        return value;
    }

    /**
     * 执行「续期间隔必须小于租约有效期」的约束（见类注释）。
     *
     * <p>这里比较的是两个字段各自完成单字段校验之后的「生效值」：如果某个字段本身非法，
     * 它已经先回退成默认值（租约有效期默认 60 秒、续期间隔默认 15 秒），再参与本规则。</p>
     */
    private void applyLeaseIntervalRule(EnumMap<Setting, Integer> values) {
        int leaseTtlSeconds = values.get(Setting.LEASE_TTL_SECONDS);
        int leaseRenewSeconds = values.get(Setting.LEASE_RENEW_INTERVAL_SECONDS);
        if (leaseRenewSeconds < leaseTtlSeconds) {
            return;
        }

        // 第一步：续期间隔不小于租约有效期时，先把续期间隔回退为默认值 15 秒。
        log.warn("抓取控制配置 {} 要求 lease_renew_interval_seconds 必须小于 lease_ttl_seconds，"
                        + "但当前生效值为 {} 秒 >= {} 秒；先将 lease_renew_interval_seconds 回退为默认值 {} 秒",
                DATA_ID, leaseRenewSeconds, leaseTtlSeconds,
                AdminFetchSettings.DEFAULT_LEASE_RENEW_INTERVAL_SECONDS);
        leaseRenewSeconds = AdminFetchSettings.DEFAULT_LEASE_RENEW_INTERVAL_SECONDS;

        // 第二步：如果回退成默认值 15 秒后仍然 >= 租约有效期（例如租约有效期只有 10 到 15 秒），
        // 为了保证「续期间隔一定小于租约有效期」这个不变量，再收紧为 max(1, ttl - 1)。
        if (leaseRenewSeconds >= leaseTtlSeconds) {
            int tightened = Math.max(1, leaseTtlSeconds - 1);
            log.warn("抓取控制配置 {} 把 lease_renew_interval_seconds 回退为默认值 {} 秒后仍不小于 "
                            + "lease_ttl_seconds（{} 秒）；为保证续期间隔必须小于租约有效期，"
                            + "已将 lease_renew_interval_seconds 收紧为 {} 秒",
                    DATA_ID, leaseRenewSeconds, leaseTtlSeconds, tightened);
            leaseRenewSeconds = tightened;
        }
        values.put(Setting.LEASE_RENEW_INTERVAL_SECONDS, leaseRenewSeconds);
    }

    /** 把 JsonNode 转成适合放进告警日志的短文本，超长时截断。 */
    private static String describeNode(JsonNode node) {
        if (node == null) {
            return "null";
        }
        return abbreviate(node.toString(), MAX_LOGGED_VALUE_LENGTH);
    }

    /** 截断过长的文本，避免告警日志被超长配置值或异常信息刷爆。 */
    private static String abbreviate(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        if (text.length() <= maxLength) {
            return text;
        }
        return text.substring(0, maxLength) + "...";
    }

    /**
     * 28 个配置键的元数据：下划线配置键名、默认值、允许的最小值和最大值（都含边界）。
     *
     * <p>枚举的声明顺序和 {@link AdminFetchSettings} record 的组件顺序一致，但构造结果时
     * 按枚举常量取值（不靠序号），避免以后调整顺序时错位。</p>
     */
    private enum Setting {
        WORKER_THREADS("worker_threads",
                AdminFetchSettings.DEFAULT_WORKER_THREADS, 1, 20),
        TASK_INTERVAL_MS("task_interval_ms",
                AdminFetchSettings.DEFAULT_TASK_INTERVAL_MS, 0, 5000),
        MAX_LEAF_TASKS("max_leaf_tasks",
                AdminFetchSettings.DEFAULT_MAX_LEAF_TASKS, 1, 5000),
        MAX_RUNTIME_SECONDS("max_runtime_seconds",
                AdminFetchSettings.DEFAULT_MAX_RUNTIME_SECONDS, 60, 86400),
        MAX_PAGES("max_pages",
                AdminFetchSettings.DEFAULT_MAX_PAGES, 1, 10000),
        MAX_ITEMS("max_items",
                AdminFetchSettings.DEFAULT_MAX_ITEMS, 1, 1000000),
        MAX_CONCURRENT_REQUESTS("max_concurrent_requests",
                AdminFetchSettings.DEFAULT_MAX_CONCURRENT_REQUESTS, 1, 8),
        MAX_RESPONSE_BYTES("max_response_bytes",
                AdminFetchSettings.DEFAULT_MAX_RESPONSE_BYTES, 1024, 52428800),
        LOG_MAX_CHARS("log_max_chars",
                AdminFetchSettings.DEFAULT_LOG_MAX_CHARS, 1000, 100000),
        RETRY_MAX_ATTEMPTS("retry_max_attempts",
                AdminFetchSettings.DEFAULT_RETRY_MAX_ATTEMPTS, 0, 5),
        RETRY_INITIAL_DELAY_SECONDS("retry_initial_delay_seconds",
                AdminFetchSettings.DEFAULT_RETRY_INITIAL_DELAY_SECONDS, 1, 300),
        CONSECUTIVE_FAILURE_THRESHOLD("consecutive_failure_threshold",
                AdminFetchSettings.DEFAULT_CONSECUTIVE_FAILURE_THRESHOLD, 1, 100),
        TOTAL_FAILURE_THRESHOLD("total_failure_threshold",
                AdminFetchSettings.DEFAULT_TOTAL_FAILURE_THRESHOLD, 1, 1000),
        USER_RUNNING_JOB_LIMIT("user_running_job_limit",
                AdminFetchSettings.DEFAULT_USER_RUNNING_JOB_LIMIT, 1, 50),
        DEBUG_REQUEST_TTL_HOURS("debug_request_ttl_hours",
                AdminFetchSettings.DEFAULT_DEBUG_REQUEST_TTL_HOURS, 1, 168),
        DEBUG_REQUEST_MAX_ENTRIES("debug_request_max_entries",
                AdminFetchSettings.DEFAULT_DEBUG_REQUEST_MAX_ENTRIES, 1, 10000),
        DEBUG_REQUEST_MAX_BYTES("debug_request_max_bytes",
                AdminFetchSettings.DEFAULT_DEBUG_REQUEST_MAX_BYTES, 1024, 10485760),
        PREVIEW_LIMIT("preview_limit",
                AdminFetchSettings.DEFAULT_PREVIEW_LIMIT, 1, 100),
        LEASE_TTL_SECONDS("lease_ttl_seconds",
                AdminFetchSettings.DEFAULT_LEASE_TTL_SECONDS, 10, 600),
        LEASE_RENEW_INTERVAL_SECONDS("lease_renew_interval_seconds",
                AdminFetchSettings.DEFAULT_LEASE_RENEW_INTERVAL_SECONDS, 1, 300),
        HEARTBEAT_WRITEBACK_INTERVAL_SECONDS("heartbeat_writeback_interval_seconds",
                AdminFetchSettings.DEFAULT_HEARTBEAT_WRITEBACK_INTERVAL_SECONDS, 1, 600),
        LEASE_SCAN_INTERVAL_SECONDS("lease_scan_interval_seconds",
                AdminFetchSettings.DEFAULT_LEASE_SCAN_INTERVAL_SECONDS, 5, 600),
        PENDING_SCAN_INTERVAL_SECONDS("pending_scan_interval_seconds",
                AdminFetchSettings.DEFAULT_PENDING_SCAN_INTERVAL_SECONDS, 5, 600),
        RETRY_SCAN_INTERVAL_SECONDS("retry_scan_interval_seconds",
                AdminFetchSettings.DEFAULT_RETRY_SCAN_INTERVAL_SECONDS, 1, 300),
        REQUEST_TIMEOUT_SECONDS("request_timeout_seconds",
                AdminFetchSettings.DEFAULT_REQUEST_TIMEOUT_SECONDS, 1, 86400),
        UPSTREAM_ERROR_MAX_CHARS("upstream_error_max_chars",
                AdminFetchSettings.DEFAULT_UPSTREAM_ERROR_MAX_CHARS, 100, 20000),
        ERROR_SUMMARY_MAX_CHARS("error_summary_max_chars",
                AdminFetchSettings.DEFAULT_ERROR_SUMMARY_MAX_CHARS, 50, 5000),
        REQUEST_PARAMS_SUMMARY_MAX_CHARS("request_params_summary_max_chars",
                AdminFetchSettings.DEFAULT_REQUEST_PARAMS_SUMMARY_MAX_CHARS, 100, 10000);

        private final String key;
        private final int defaultValue;
        private final int min;
        private final int max;

        Setting(String key, int defaultValue, int min, int max) {
            this.key = key;
            this.defaultValue = defaultValue;
            this.min = min;
            this.max = max;
        }
    }
}
