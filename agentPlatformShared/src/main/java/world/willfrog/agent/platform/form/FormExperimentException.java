package world.willfrog.agent.platform.form;

/**
 * 形态冻结阶段的业务异常：携带稳定错误码与中文消息。
 *
 * <p>「可上报」的两类拒绝（指定候选值非法被拒 {@code FORM_CANDIDATE_INVALID}、指定候选与既有分配冲突
 * {@code PINNED_CANDIDATE_CONFLICT} 读回既有分配后拒绝）会挂上 {@link FreezeOutcome}，供创建失败收尾第 3 段在
 * 写库未成功时用内存重载同步上报一次；Racing 明确拒绝类分支不挂 {@code FreezeOutcome}，不调用使用上报。</p>
 */
public class FormExperimentException extends RuntimeException {

    private final String code;
    private final FreezeOutcome freezeOutcome;

    public FormExperimentException(String code, String message) {
        this(code, message, (FreezeOutcome) null);
    }

    public FormExperimentException(String code, String message, FreezeOutcome freezeOutcome) {
        super(message);
        this.code = code;
        this.freezeOutcome = freezeOutcome;
    }

    public FormExperimentException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.freezeOutcome = null;
    }

    public String code() {
        return code;
    }

    /** 可上报的冻结结果；明确拒绝类分支为 null。 */
    public FreezeOutcome freezeOutcome() {
        return freezeOutcome;
    }

    public boolean hasReportableOutcome() {
        return freezeOutcome != null;
    }
}
