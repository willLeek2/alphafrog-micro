package world.willfrog.agent.platform.service;

/**
 * 「这一次工具调用在运行轨迹长期明细里使用哪个调用编号」的线程上下文。
 *
 * <p>双池内联路径中，模型没有给出工具调用编号时，节点执行器与派发层会生成
 * {@code waitcall-<序号>}、{@code inlinecall-<序号>} 这类合成编号。序号在每个模型回合、
 * 每个分段里都从 0 重新开始，同一运行内不同回合、不同分段或不同工具会撞上同一个编号；
 * 长期明细表把 {@code trace_id} 作为唯一键的一部分，后到的写入会被唯一约束整笔忽略，
 * 导致长期明细丢失。</p>
 *
 * <p>为了不改变现有的消息配对编号、SSE 事件里的工具调用编号、观测轨迹编号与各类幂等键，
 * 派发层只把按「分段身份 + 模型回合 + 调用序号 + 工具名」算出的稳定编号装到当前线程；
 * {@code ToolRouter} 写运行轨迹长期明细时优先读取它，其他写入系统仍使用原来的调用编号。</p>
 *
 * <p>它只在当前线程内有效：同步工具的执行与长期明细的入队都在同一线程完成，没有跨线程传递的需要。
 * 调用方必须使用 {@link #install(String)} 返回的 {@link Scope} 在 try-with-resources 中包住工具执行；
 * 调用正常结束或抛出异常时 {@link Scope#close()} 都会把线程上下文恢复成装上之前的样子
 * （原来没有值时清除），避免编号残留到同一线程的下一次工具调用。</p>
 */
public final class ToolTraceDetailIdContext {

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private ToolTraceDetailIdContext() {
    }

    /**
     * 装上本次工具调用在运行轨迹长期明细里使用的稳定编号。
     *
     * <p>传入空值或空白字符串时视为本次不覆盖长期明细编号，并清除当前线程上可能存在的旧值；
     * 返回的收尾器负责恢复装上之前的上下文。</p>
     */
    public static Scope install(String traceDetailId) {
        String previous = CURRENT.get();
        if (traceDetailId == null || traceDetailId.isBlank()) {
            CURRENT.remove();
        } else {
            CURRENT.set(traceDetailId);
        }
        return () -> {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        };
    }

    /** 当前线程上长期明细应使用的调用编号；没有装上或值为空时返回 null。 */
    public static String current() {
        return CURRENT.get();
    }

    /** 收尾器：把线程上下文恢复成装上之前的样子。 */
    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
