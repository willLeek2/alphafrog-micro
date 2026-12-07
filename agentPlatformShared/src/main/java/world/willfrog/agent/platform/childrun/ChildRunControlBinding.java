package world.willfrog.agent.platform.childrun;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;

/**
 * 子运行控制编号的解析入口。
 *
 * <p>父请求可以用 {@code childAcceptanceControls} 为指定子 Run 绑定一条控制行；这段解析只在
 * 验收构建里存在。生产默认实现把上下文解析成空列表，普通请求的上下文不会因此被改写。</p>
 */
public interface ChildRunControlBinding {

    /** 父请求上下文里放绑定列表的字段名。 */
    String CONTEXT_FIELD = "childAcceptanceControls";

    /**
     * 从父请求上下文解析全部绑定。
     *
     * @param context 父请求上下文原文解析后的 JSON
     * @return 绑定列表；默认实现永远返回空列表
     * @throws IllegalArgumentException 上下文里的绑定写法不合法
     */
    default List<ChildRunBinding> parse(JsonNode context) {
        return List.of();
    }

    /**
     * 按父工具成员身份取绑定到该子 Run 的控制编号。
     *
     * @param context 父请求上下文原文解析后的 JSON 对象
     * @param member  父工具成员的七字段身份
     * @return 没有绑定或默认实现时为空
     */
    Optional<String> controlIdFor(JsonNode context, ChildRunMemberIdentity member);

    /** 什么都不解析的默认实现。 */
    ChildRunControlBinding NONE = (context, member) -> Optional.empty();
}
