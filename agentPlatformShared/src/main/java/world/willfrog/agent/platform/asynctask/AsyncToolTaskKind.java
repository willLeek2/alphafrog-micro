package world.willfrog.agent.platform.asynctask;

/**
 * 异步工具任务的种类：沙箱作业、等待子运行，或仍在等待成员形态里的普通同步工具。
 *
 * <p>停机方式不同：沙箱作业按任务编号调沙箱停止接口，等待子运行对子运行发起取消；
 * 普通只读工具在只读工具内联改造已改成内联执行、不再占行；{@code promoteDatasetToPlatform} 在本次改造
 * 改为工具侧先查再登记的内联执行，新运行不再产生 {@link #SYNC_TOOL} 行，枚举值只服务历史行。</p>
 */
public enum AsyncToolTaskKind {
    SANDBOX_TOOL,
    CHILD_RUN_WAIT,
    SYNC_TOOL;

    public static AsyncToolTaskKind fromWire(String wire) {
        if (wire == null) {
            throw new IllegalArgumentException("异步工具任务种类不能为空");
        }
        return valueOf(wire);
    }
}
