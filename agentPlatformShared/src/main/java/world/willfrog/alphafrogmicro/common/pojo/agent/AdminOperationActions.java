package world.willfrog.alphafrogmicro.common.pojo.agent;

/**
 * 人工操作审计的动作、结果、入口和目标类型常量。
 *
 * <p>本版实际写入 {@link #RUN_START}、{@link #EXPORT_DATA}、抓取写操作、
 * {@link #WRITE_DENIED}、{@link #READ_DENIED} 和导出申请三类动作；{@link #VIEW_RUN_DETAIL} 与
 * {@link #ALERT_MUTE} 只预留，本版不写记录、也不新增对应接口。</p>
 */
public final class AdminOperationActions {

    public static final String RUN_START = "RUN_START";
    public static final String EXPORT_DATA = "EXPORT_DATA";
    public static final String VIEW_RUN_DETAIL = "VIEW_RUN_DETAIL";
    public static final String RUN_TRACE_VIEW = "RUN_TRACE_VIEW";
    public static final String RUN_TRACE_CALL_VIEW = "RUN_TRACE_CALL_VIEW";
    public static final String FETCH_JOB_CREATE = "FETCH_JOB_CREATE";
    public static final String FETCH_JOB_CANCEL = "FETCH_JOB_CANCEL";
    public static final String FETCH_JOB_DELETE = "FETCH_JOB_DELETE";
    public static final String FETCH_JOB_RETRY_FAILURES = "FETCH_JOB_RETRY_FAILURES";
    public static final String FETCH_TASK_CREATE = "FETCH_TASK_CREATE";
    public static final String FETCH_TASK_RETRY = "FETCH_TASK_RETRY";
    public static final String ALERT_MUTE = "ALERT_MUTE";
    public static final String WRITE_DENIED = "WRITE_DENIED";
    public static final String READ_DENIED = "READ_DENIED";
    public static final String AUDIT_EXPORT_REQUEST = "AUDIT_EXPORT_REQUEST";
    public static final String AUDIT_EXPORT_APPROVE = "AUDIT_EXPORT_APPROVE";
    public static final String AUDIT_EXPORT_REJECT = "AUDIT_EXPORT_REJECT";

    public static final String RESULT_SUCCESS = "SUCCESS";
    public static final String RESULT_DENIED = "DENIED";
    public static final String RESULT_FAILED = "FAILED";

    public static final String ENTRY_ADMIN = "ADMIN";
    public static final String ENTRY_CONSOLE = "CONSOLE";
    public static final String ENTRY_USER = "USER";

    public static final String TARGET_AGENT_RUN = "AGENT_RUN";
    public static final String TARGET_EXPORT = "EXPORT";
    public static final String TARGET_AUDIT_EXPORT = "AUDIT_EXPORT";
    public static final String TARGET_FETCH_JOB = "FETCH_JOB";
    public static final String TARGET_FETCH_TASK = "FETCH_TASK";
    public static final String TARGET_ALERT = "ALERT";
    public static final String TARGET_USER = "USER";
    public static final String TARGET_CONFIG = "CONFIG";
    public static final String TARGET_CREDIT_APPLICATION = "CREDIT_APPLICATION";

    public static final String EXPORT_STATUS_PENDING = "PENDING";
    public static final String EXPORT_STATUS_APPROVED = "APPROVED";
    public static final String EXPORT_STATUS_REJECTED = "REJECTED";

    public static final int DETAIL_JSON_MAX_BYTES = 16 * 1024;

    private AdminOperationActions() {
    }
}
