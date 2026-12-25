package world.willfrog.agent.platform.service;

/**
 * 归档专用步骤失败。携带固定取值的原因码，由持久化 Bean 在 {@code NESTED} 保存点外捕获后
 * 写入运行表轨迹不完整标记，不再传到事件发射点。
 */
public class ArchiveStepFailure extends RuntimeException {

    /** 归档插入、冲突回读、摘要计算或回调内其他运行时异常。 */
    public static final String ARCHIVE_WRITE_FAILED = "ARCHIVE_WRITE_FAILED";

    /** 同序号归档已存在且正文或元数据不同。 */
    public static final String ARCHIVE_CONFLICT = "ARCHIVE_CONFLICT";

    /** 严格密钥清单读取失败，或凭据替换结果未确认完成。 */
    public static final String ARCHIVE_MASK_FAILED = "ARCHIVE_MASK_FAILED";

    private final String reasonCode;

    public ArchiveStepFailure(String reasonCode) {
        super(reasonCode);
        this.reasonCode = reasonCode;
    }

    public ArchiveStepFailure(String reasonCode, Throwable cause) {
        super(reasonCode, cause);
        this.reasonCode = reasonCode;
    }

    public String reasonCode() {
        return reasonCode;
    }
}
