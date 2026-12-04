package world.willfrog.agent.platform.asynctask;

/**
 * 异步工具任务的种类：沙箱作业、等待子运行，或仍在等待成员形态里的普通同步工具。
 *
 * <p>停机方式不同：沙箱作业按任务编号调沙箱停止接口，等待子运行对子运行发起取消；
 * 普通同步工具在第四步改成内联执行之前也占一行，但由当前节点线程当轮执行并完成，
 * 不进停机扫描。</p>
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
