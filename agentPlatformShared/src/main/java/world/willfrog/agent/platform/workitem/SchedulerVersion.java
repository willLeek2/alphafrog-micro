package world.willfrog.agent.platform.workitem;

/**
 * 调度器版本。
 *
 * <p>权威来源是 Run 主记录的 {@code scheduler_version} 列（{@code alphafrog_agent_run.scheduler_version}）；
 * 节点工作项行上只做冗余复制，用来按版本过滤。当前构建只认识 {@link #DUAL_POOL_V2}：完整 DAG 与等待组，
 * 节点分段可以同时挂多个工具，LINEAR 与 DAG 共用同一套节点执行层。</p>
 *
 * <p>旧路径 {@code LEGACY} 与双池骨架 {@code DUAL_POOL_V1} 已经下线：它们的执行器与存储列随
 * 迁移 031 删除，历史行继续留在库里但不再被任何执行链接手。判断历史值时用
 * {@link #isRetiredRaw(String)}，它只看原始字符串，不经过 {@link #fromWire(String)}。</p>
 *
 * <p>未知取值失败关闭：读到一个不认识的版本就抛 {@link UnknownSchedulerVersionException}，既不猜成旧路径
 * （会让旧二进制认领新版本的 Run），也不猜成新路径（会让新二进制接手旧路径的 Run）。MyBatis 只把原始字符串
 * 搬进来，不做默认值映射，解析必须显式经过 {@link #fromWire(String)}。</p>
 */
public enum SchedulerVersion {

    /** 完整 DAG 与等待组：节点分段可挂整组工具，LINEAR 与 DAG 共用节点执行层。 */
    DUAL_POOL_V2;

    /** 新建 Run 的默认版本；存量历史行保留原值，不按这个常量回填。 */
    public static final SchedulerVersion DEFAULT_FOR_EXISTING_ROWS = DUAL_POOL_V2;

    /**
     * 库内原始版本字符串是否属于已经下线的历史版本。
     *
     * <p>历史行继续留在库里，但追问、暂停、恢复三个入口不再支持它们。判断只看原始字符串，
     * 不经过 {@link #fromWire(String)}，这样历史值能给出明确提示，而不是和认不出的值一样报错。</p>
     */
    public static boolean isRetiredRaw(String raw) {
        if (raw == null) {
            return false;
        }
        String trimmed = raw.strip();
        return "LEGACY".equals(trimmed) || "DUAL_POOL_V1".equals(trimmed);
    }

    public static SchedulerVersion fromWire(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new UnknownSchedulerVersionException("调度器版本为空，按失败关闭处理");
        }
        String trimmed = raw.strip();
        for (SchedulerVersion version : values()) {
            if (version.name().equals(trimmed)) {
                return version;
            }
        }
        throw new UnknownSchedulerVersionException("未知的调度器版本：" + raw);
    }

    /**
     * 是否走双池执行层。
     *
     * <p>当前只剩 {@link #DUAL_POOL_V2} 一个版本，所以解析到这里的 Run 都走双池执行层。
     * 历史版本根本解析不到这里，调用方先用 {@link #isRetiredRaw(String)} 挡掉或用 fromWire 的异常处理。</p>
     */
    public boolean isDualPool() {
        return this == DUAL_POOL_V2;
    }

    /**
     * 是否属于双池家族。
     *
     * <p>当前只有 {@link #DUAL_POOL_V2}，返回真。保留这个方法是为了让「走双池入口」和
     * 「用不用等待组」两个判断继续分开写，将来新增版本时不必改所有调用方。</p>
     */
    public boolean isDualPoolFamily() {
        return this == DUAL_POOL_V2;
    }

    /**
     * 是否用等待组与等待成员保存等待事实。
     *
     * <p>当前只有 {@link #DUAL_POOL_V2}，返回真。</p>
     */
    public boolean usesWaitGroups() {
        return this == DUAL_POOL_V2;
    }

}
